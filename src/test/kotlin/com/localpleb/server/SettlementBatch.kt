package com.localpleb.server

import com.localpleb.shared.crypto.secp.PrivateKey
import com.localpleb.shared.crypto.signHashSchnorr
import com.localpleb.shared.data.repository.NostrRelayRepositoryImpl
import com.localpleb.shared.escrow.NonceJournal
import com.localpleb.shared.escrow.OrderRequest
import com.localpleb.shared.escrow.SigningRequest
import com.localpleb.shared.escrow.initiate
import com.localpleb.shared.escrow.recoverFeeKey
import com.localpleb.shared.escrow.refundConsent
import com.localpleb.shared.escrow.release
import com.localpleb.shared.escrow.signFulfillment
import com.localpleb.shared.nostr.EventFactory
import com.localpleb.shared.nostr.NostrDataSource
import com.localpleb.shared.nostr.Reputation
import com.localpleb.shared.nostr.latestAssertions
import com.localpleb.shared.nostr.models.Filter
import com.localpleb.shared.nostr.models.NostrEnvelope
import com.localpleb.shared.nostr.nip17.handleKind1059EventFull
import com.localpleb.shared.nostr.nip17.wrapMessage
import fr.acinq.bitcoin.ByteVector
import fr.acinq.bitcoin.OutPoint
import fr.acinq.bitcoin.Satoshi
import fr.acinq.bitcoin.ScriptWitness
import fr.acinq.bitcoin.SigHash
import fr.acinq.bitcoin.SpentOutputs
import fr.acinq.bitcoin.Transaction
import fr.acinq.bitcoin.TxIn
import fr.acinq.bitcoin.TxOut
import io.ktor.client.HttpClient
import io.ktor.client.engine.cio.CIO
import io.ktor.client.plugins.websocket.WebSockets
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.nio.file.attribute.PosixFilePermissions
import java.util.concurrent.ConcurrentHashMap
import kotlin.test.assertEquals
import kotlin.test.assertFails
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Clock

/** Same participants, listing and amounts. Only authenticated order references distinguish these trades. */
internal class SettlementBatch(
    private val core: RegtestMonitor, private val socket: Path, private val miner: String,
    private val operator: PrivateKey, private val buyer: PrivateKey, private val seller: PrivateKey,
    private val command: (Array<out String>) -> String
) {
    private fun rpc(vararg args: String) = command(args)
    private fun PrivateKey.pub() = xOnlyPublicKey().value.toHexString()
    private val listing = EventFactory.createSignedEvent(seller.pub(), 30018,
        """{"id":"batch","stall_id":"batch","name":"Tea","currency":"SAT","price":100000}"""
    ) { signHashSchnorr(it, seller) }
    private val catalog = RehearsalCatalog(buyer.pub(), seller.pub(), operator.pub(), listOf(listing))
    private val approvals = socket.resolve("rating-orders.txt")
    private fun open(automatic: Boolean = false) =
        OperatorInbox(operator, socket.resolve("unused.json"), network = true, localAgents = true,
            settlement = core::settle, lookup = core::receipt, catalog = catalog,
            encrypted = EncryptedOrders(socket, socket.resolve(".env")), automaticRatings = automatic)
    private val journal = object : NonceJournal {
        val seeds = ConcurrentHashMap<String, ByteArray>()
        override suspend fun insert(binding: String, seed: ByteArray) {
            check(seeds.putIfAbsent(binding, seed.copyOf()) == null)
        }
        override suspend fun take(binding: String) = checkNotNull(seeds.remove(binding))
    }

    private fun OperatorInbox.latest(order: OrderRequest): NostrEnvelope =
        outbox().asReversed().firstNotNullOf { wrap ->
            if (wrap.tags.single()[1] != buyer.pub()) null
            else handleKind1059EventFull(wrap, buyer)?.takeIf { listOf("e", order.rumor.id) in it.tags }
        }

    private suspend fun OperatorInbox.submit(key: PrivateKey, messages: List<NostrEnvelope>) = coroutineScope {
        (messages + messages.reversed()).map { message ->
            async(Dispatchers.IO) { accept(wrapMessage(key, message, operator)) }
        }.awaitAll()
    }

    suspend fun run(relay: PrivateV6Relay) = coroutineScope {
        val orders = List(4) {
            val draft = OrderRequest.create(buyer.pub(), operator.pub(), listing, true)
            journal.initiate(draft, asyncV6 = true).also { assertEquals(draft.orderId, it.orderId) }
        }
        open().submit(buyer, listOf(orders.first().rumor))
        var bot = open(automatic = true)
        bot.submit(buyer, orders.map { it.rumor })
        val automaticIds = orders.drop(1).map { it.orderId }.toSet()
        assertEquals(automaticIds, bot.enrolledOrders())
        assertEquals(4, bot.csvOrders().size)
        assertEquals(12, bot.outbox().size)
        assertEquals(4, orders.map { it.readReply(bot.latest(it)).mediatorPubnonce }.toSet().size)
        orders.forEach { rpc("sendtoaddress", it.contract().address, "0.001") }
        rpc("generatetoaddress", "1", miner)
        bot.refresh(core)
        val contributions = orders.mapIndexed { index, order ->
            val ready = bot.latest(order)
            val update = order.readReply(ready)
            if (index < 2) order.signFulfillment(update, ready, order.rumor, seller).message(order)
            else SigningRequest(order, update, ready, order.rumor, refund = true).refundConsent(seller.pub())
        }
        bot.submit(seller, contributions)
        bot = open()
        val payouts = orders.take(2).mapIndexed { index, order ->
            val approval = bot.latest(order)
            assertFails { journal.release(order, approval, contributions[1 - index], buyer) }
            journal.release(order, approval, contributions[index], buyer)
        }
        bot.submit(buyer, payouts.mapIndexed { i, release -> release.message(orders[i]) })
        bot.refresh(core)
        assertTrue(checkNotNull(bot.settlements).isEmpty())
        rpc("generatetoaddress", "143", miner)
        bot = open()
        bot.reconcile(core)
        bot.refresh(core)
        val refunds = orders.drop(2).mapIndexed { index, order ->
            val approval = bot.latest(order)
            val resolution = checkNotNull(order.readReply(approval).resolution)
            assertEquals(contributions[index + 2].id, resolution.consentId)
            resolution.claim(order, approval, buyer)
        }
        bot.submit(buyer, refunds.mapIndexed { i, release -> release.message(orders[i + 2]) })
        bot.refresh(core)
        val transport = NostrRelayRepositoryImpl(NostrDataSource(HttpClient(CIO) { install(WebSockets) }))
        val ids = orders.map { it.orderId }
        val noList = approvals.resolveSibling("absent.txt")
        fun automaticSnapshot() = open(automatic = true).run {
            assertNull(approvedRatings(null, noList))
            refresh(core)
            checkNotNull(approvedRatings(null, noList)).keys
        }
        assertEquals(setOf(ids[1]), automaticSnapshot())
        fun approve(selected: List<String>, permissions: String = "rw-------") {
            val temp = Files.createTempFile(approvals.parent, "approval", ".tmp")
            Files.write(temp, selected)
            Files.setPosixFilePermissions(temp, PosixFilePermissions.fromString(permissions))
            Files.move(temp, approvals, StandardCopyOption.ATOMIC_MOVE)
        }
        assertNull(bot.approvedRatings(null, approvals))
        assertNull(reputationWorker(bot, approvals, relay.port, ids.first(), separateIssuer = true))
        approve(ids.take(1))
        assertEquals(setOf(ids[1]), bot.approvedRatings(ids[1], approvals)?.keys)
        assertNull(open().approvedRatings(null, approvals))
        val filter = Filter(kinds = listOf(30382))
        suspend fun page() = checkNotNull(transport.fetchPage(relay.url, filter))
        val ticks = Channel<Unit>(Channel.CONFLATED)
        fun start() = checkNotNull(reputationWorker(bot, approvals, relay.port, null, false) {
            ticks.trySend(Unit)
            delay(100)
        })
        var worker = start()
        suspend fun verify(count: Int) {
            val confirmed = checkNotNull(bot.approvedRatings(null, approvals))
            assertEquals(ids.take(count).toSet(), confirmed.keys)
            assertEquals(maxOf(0, count - 2), confirmed.values.count { it.agreedRefund })
            val expected = listOf(buyer.pub(), seller.pub()).associateWith { Reputation(count, 0) }
            withTimeout(10_000) {
                do {
                    ticks.receive()
                    val events = page()
                    assertTrue(events.all { it.pubkey == operator.pub() && it.content.isEmpty() })
                    val scores = latestAssertions(events, operator.pub(), Clock.System.now().epochSeconds)
                } while (scores.mapValues { it.value.score } != expected)
            }
        }
        try {
            verify(1)
            val original = page().map { it.id }.toSet()
            suspend fun paused() {
                // Wait through a full poll even if a previous tick was buffered.
                withTimeout(10_000) { repeat(3) { ticks.receive() } }
                assertEquals(original, page().map { it.id }.toSet())
            }
            Files.delete(approvals)
            paused()
            for (bad in listOf(emptyList(), ids + ids.first(), ids + "ab".repeat(32), listOf("bad"))) {
                approve(bad)
                assertFails { bot.approvedRatings(null, approvals) }
                paused()
            }
            approve(ids, "rw-r--r--")
            assertFails { bot.approvedRatings(null, approvals) }
            paused()
            approve(ids)
            verify(2)
            rpc("generatetoaddress", "1", miner)
            val block = rpc("getbestblockhash")
            bot.refresh(core)
            verify(4)
            worker.cancelAndJoin()
            assertEquals(automaticIds, automaticSnapshot())
            rpc("invalidateblock", block)
            bot = open()
            bot.reconcile(core)
            bot.refresh(core)
            worker = start()
            verify(2)
            assertEquals(setOf(ids[1]), automaticSnapshot())
            rpc("reconsiderblock", block)
            bot.refresh(core)
            verify(4)
            approve(ids.take(1))
            verify(1)
            worker.cancelAndJoin()
            val limited = page().map { it.id }.toSet()
            val restored = open()
            val parents = (payouts + refunds).map { Transaction.read(it.signedTx) }
            withdraw(parents, orders.map { checkNotNull(restored.findOrder(it.orderId)) })
            restored.refresh(core)
            assertEquals(4, checkNotNull(restored.settlements).size)
            bot = restored
            worker = start()
            withTimeout(10_000) { repeat(2) { ticks.receive() } }
            assertEquals(limited, page().map { it.id }.toSet())
            worker.cancelAndJoin()
            bot = open(automatic = true)
            bot.refresh(core)
            assertFails { bot.approvedRatings(null, approvals) }
            assertFails { bot.approvedRatings(ids.first(), noList) }
            worker = checkNotNull(reputationWorker(bot, noList, relay.port, null, false) {
                ticks.trySend(Unit)
                delay(100)
            })
            withTimeout(10_000) {
                val expected = listOf(buyer.pub(), seller.pub()).associateWith { Reputation(3) }
                do {
                    ticks.receive()
                    val scores = latestAssertions(page(), operator.pub(), Clock.System.now().epochSeconds)
                } while (scores.mapValues { it.value.score } != expected)
            }
        } finally {
            worker.cancelAndJoin()
            transport.close()
            journal.seeds.values.forEach { it.fill(0) }
        }
    }

    private fun withdraw(parents: List<Transaction>, orders: List<OrderRequest>) {
        val fees = parents.map { it.txOut[1] }
        assertEquals(4, fees.map { it.publicKeyScript }.distinct().size)
        assertTrue(fees.all { it.amount == Satoshi(1000) })
        val destination = rpc("getnewaddress", "operator", "bech32m")
        val script = Json.parseToJsonElement(rpc("getaddressinfo", destination)).jsonObject
            .getValue("scriptPubKey").jsonPrimitive.content.hexToByteArray()
        val tx = Transaction(2, parents.map { TxIn(OutPoint(it, 1), 0xfffffffdL) },
            listOf(TxOut(Satoshi(3400), script)), 0)
        var signed = tx
        orders.forEachIndexed { index, order ->
            assertFails { order.recoverFeeKey(seller) }
            val key = order.recoverFeeKey(operator)
            try {
                val hash = tx.hashForSigningTaprootKeyPath(index, SpentOutputs(fees), SigHash.SIGHASH_DEFAULT)
                val signature = signHashSchnorr(hash.toByteArray(), key)
                signed = signed.updateWitness(index, ScriptWitness(listOf(ByteVector(signature))))
            } finally {
                key.value.fill(0)
            }
        }
        val id = rpc("sendrawtransaction", Transaction.write(signed).toHexString())
        rpc("generatetoaddress", "1", miner)
        assertEquals(tx.txid.toString(), id)
        assertTrue(parents.all { rpc("gettxout", it.txid.toString(), "1").isBlank() })
        assertTrue(rpc("gettxout", id, "0").isNotBlank())
    }
}
