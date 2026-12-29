package com.localpleb.server

import com.localpleb.shared.bitcoin.BitcoinNetwork
import com.localpleb.shared.crypto.generateRandomKeyPair
import com.localpleb.shared.crypto.secp.PrivateKey
import com.localpleb.shared.crypto.signHashSchnorr
import com.localpleb.shared.escrow.EscrowPhase
import com.localpleb.shared.escrow.NonceJournal
import com.localpleb.shared.escrow.OrderRequest
import com.localpleb.shared.escrow.initiate
import com.localpleb.shared.escrow.release
import com.localpleb.shared.escrow.signFulfillment
import com.localpleb.shared.nostr.EventFactory
import com.localpleb.shared.nostr.models.NostrEnvelope
import com.localpleb.shared.nostr.nip17.handleKind1059EventFull
import com.localpleb.shared.nostr.nip17.wrapMessage
import fr.acinq.bitcoin.Transaction
import kotlinx.coroutines.runBlocking
import org.junit.Assume.assumeTrue
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFails
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class TestnetMonitorTest {
    private val chain = BitcoinNetwork.TESTNET3

    @Test
    fun wrongGenesisStopsBeforeDisclosingAddress() {
        val paths = mutableListOf<String>()
        val monitor = TestnetMonitor { path, _ -> paths.add(path); BitcoinNetwork.TESTNET4.genesis }
        assertFails { monitor.fundingCursor() }
        assertEquals(listOf("/block-height/0"), paths)
    }

    @Test
    fun sellerLastViaEncryptedMailboxAndSimulatedExplorer() = runBlocking {
        assumeTrue(System.getenv("LOCALPLEB_PG_TEST") == "1")
        val socket = Files.createTempDirectory("lep-t3-")
        fun fixture(vararg args: String, network: BitcoinNetwork = chain) {
            val process = ProcessBuilder("python3", "-B", "scripts/test_encrypted_orders.py", *args)
            process.environment()["LOCALPLEB_ESCROW_CHAIN"] = network.id
            process.environment()["LOCALPLEB_OPERATOR_HOME"] = args[1]
            check(process.inheritIO().start().waitFor() == 0)
        }
        val (buyer, seller, operator) = List(3) { generateRandomKeyPair().first }
        fun PrivateKey.pub() = xOnlyPublicKey().value.toHexString()
        val listing = EventFactory.createSignedEvent(seller.pub(), 30018,
            """{"id":"t","stall_id":"s","name":"Speaker","currency":"SAT","price":100000}"""
        ) { signHashSchnorr(it, seller) }
        val catalog = RehearsalCatalog(buyer.pub(), seller.pub(), operator.pub(), listOf(listing))
        val journal = object : NonceJournal {
            private val seeds = mutableMapOf<String, ByteArray>()
            override suspend fun insert(binding: String, seed: ByteArray) {
                check(seeds.put(binding, seed.copyOf()) == null)
            }
            override suspend fun take(binding: String) = checkNotNull(seeds.remove(binding))
        }
        val draft = OrderRequest.create(buyer.pub(), operator.pub(), listing, true)
        val order = journal.initiate(draft.draftFor(chain), true)
        val tree = order.contract()
        val raw = "0200000001" + "11".repeat(32) + "0000000000ffffffff01a08601000000000022" +
            tree.scriptPubKey + "00000000"
        val id = Transaction.read(raw).txid.toString()
        val tip = "cd".repeat(32)
        val status = """{"confirmed":true,"block_height":100,"block_hash":"$tip"}"""
        val paths = mutableMapOf("/block-height/0" to chain.genesis, "/blocks/tip/height" to "100",
            "/block-height/100" to tip, "/blocks/tip/hash" to tip,
            "/address/${tree.address}/utxo" to """[{"txid":"$id","vout":0,"value":100000,"status":$status}]""",
            "/tx/$id/status" to status, "/tx/$id/hex" to raw, "/tx/$id/outspend/0" to """{"spent":false}""")
        val broadcasts = mutableListOf<String>()
        val monitor = TestnetMonitor { path, body ->
            if (body == null) paths.getValue(path) else {
                require(path == "/tx")
                broadcasts.add(body)
                Transaction.read(body).txid.toString()
            }
        }
        fun restart() = OperatorInbox(operator, socket.resolve("unused"), true, true,
            monitor::settle, monitor::receipt, EncryptedOrders(socket, socket.resolve(".env"), chain),
            catalog = catalog, chain = chain, automaticRatings = true)
        fixture("init", socket.toString(), operator.pub())
        try {
            var bot = restart()
            assertTrue(bot.canPublishRatings)
            fun send(key: PrivateKey, message: NostrEnvelope) = bot.accept(wrapMessage(key, message, operator.pub()))
            fun latest(key: PrivateKey) = assertNotNull(handleKind1059EventFull(
                bot.outbox().last { it.tags.single()[1] == key.pub() }, key))
            val regOrder = journal.initiate(OrderRequest.create(buyer.pub(), operator.pub(), listing, true), true)
            assertTrue(regOrder.orderId != order.orderId)
            assertFails { send(buyer, regOrder.rumor) }
            val regSocket = Files.createTempDirectory("lep-reg-")
            fixture("init", regSocket.toString(), operator.pub(), network = BitcoinNetwork.REGTEST)
            try {
                val core = RegtestMonitor(regSocket.resolve("unused-cli"), regSocket)
                val local = OperatorInbox(operator, regSocket.resolve("unused"), true, true,
                    core::settle, core::receipt, EncryptedOrders(regSocket, regSocket.resolve(".env")), catalog = catalog)
                val desks = listOf(local to core, bot to monitor)
                val history = listOf(order, regOrder).map { wrapMessage(buyer, it.rumor, operator.pub()) }
                for ((inbox, _) in desks) inbox.replayHistory(history + history)
                assertEquals(regOrder.orderId, local.csvOrders().single().request.orderId)
                assertEquals(order.orderId, bot.csvOrders().single().request.orderId)
                for (request in listOf(order, regOrder)) {
                    assertEquals("No verified trader settlement", routeDispute(desks, "settlement ${request.orderId}"))
                }
                assertFails { routeDispute(desks, "settlement unknown") }
                assertFails { routeDispute(desks + desks, "settlement ${order.orderId}") }
            } finally {
                fixture("stop", regSocket.toString(), network = BitcoinNetwork.REGTEST)
                regSocket.toFile().deleteRecursively()
            }
            val contract = order.readReply(latest(buyer))
            val conflict = journal.initiate(draft.draftFor(chain), true)
            assertEquals(order.orderId, conflict.orderId)
            assertTrue(order.initEventId != conflict.initEventId)
            val pending = bot.outbox()
            bot = restart()
            send(buyer, conflict.rumor)
            assertEquals(pending, bot.outbox())
            assertEquals(order.initEventId, bot.findOrder(order.orderId)?.initEventId)
            assertEquals(chain.genesis, contract.genesis)
            paths["/blocks/tip/hash"] = "aa".repeat(32)
            assertFails { bot.refresh(monitor) }
            paths["/blocks/tip/hash"] = tip
            bot.refresh(monitor)
            val ready = latest(seller)
            val update = order.readReply(ready)
            assertEquals(contract.mediatorPubnonce, update.mediatorPubnonce)
            val contribution = order.signFulfillment(update, ready, order.rumor, seller).message(order)
            send(seller, contribution)
            bot = restart()
            bot.reconcile(monitor)
            val release = journal.release(order, latest(buyer), contribution, buyer)
            send(buyer, release.message(order))
            bot.refresh(monitor)
            assertEquals(listOf(release.signedTx), broadcasts)
            val signed = Transaction.read(release.signedTx)
            assertEquals(listOf(98692L, 1000L), signed.txOut.map { it.amount.sat })
            paths["/tx/$id/outspend/0"] = """{"spent":true,"txid":"${release.txid}"}"""
            paths["/tx/${release.txid}/status"] = status
            paths["/tx/${release.txid}/hex"] = release.signedTx
            bot = restart()
            bot.reconcile(monitor)
            assertEquals(EscrowPhase.COMPLETED, order.readReply(latest(buyer)).phase)
            val approvals = socket.resolve("rating-orders.txt")
            bot.refresh(monitor)
            val scores = aggregate(assertNotNull(bot.approvedRatings(null, approvals)))
            assertEquals(1, scores.getValue(seller.pub()).positive)
            assertEquals(1, scores.getValue(buyer.pub()).positive)
            paths["/tx/${release.txid}/status"] = """{"confirmed":false}"""
            bot.refresh(monitor)
            assertEquals(emptyMap(), bot.approvedRatings(null, approvals))
            paths["/tx/${release.txid}/status"] = status
            bot.refresh(monitor)
            assertEquals(scores, aggregate(assertNotNull(bot.approvedRatings(null, approvals))))
            assertEquals(1, broadcasts.size)
            assertFails { EncryptedOrders(socket, socket.resolve(".env")) }
            Unit
        } finally {
            fixture("stop", socket.toString())
            socket.toFile().deleteRecursively()
        }
    }
}
