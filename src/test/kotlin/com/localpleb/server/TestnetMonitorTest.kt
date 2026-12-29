package com.localpleb.server

import com.localpleb.shared.bitcoin.BitcoinNetwork
import com.localpleb.shared.bitcoin.outputAddress
import com.localpleb.shared.crypto.generateRandomKeyPair
import com.localpleb.shared.crypto.secp.PrivateKey
import com.localpleb.shared.crypto.signHashSchnorr
import com.localpleb.shared.escrow.CLAIM_PAYOUT
import com.localpleb.shared.escrow.EscrowPhase
import com.localpleb.shared.escrow.FundingCoin
import com.localpleb.shared.escrow.NonceJournal
import com.localpleb.shared.escrow.OrderRequest
import com.localpleb.shared.escrow.TraderFallback
import com.localpleb.shared.escrow.V6_RECOVERY_BLOCKS
import com.localpleb.shared.escrow.initiate
import com.localpleb.shared.escrow.release
import com.localpleb.shared.escrow.signFulfillment
import com.localpleb.shared.nostr.EventFactory
import com.localpleb.shared.nostr.models.NostrEnvelope
import com.localpleb.shared.nostr.nip17.handleKind1059EventFull
import com.localpleb.shared.nostr.nip17.wrapMessage
import fr.acinq.bitcoin.Transaction
import org.junit.Assume.assumeTrue
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFails
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

internal class WatchFixture(private val script: String) : CoreRpc {
    var tip = "ab".repeat(32)
    var privateKeys = false
    var syncing = false
    var walletTip = tip
    var indexed = 100

    override fun call(method: String, vararg arguments: String): String = when (method) {
        "getblockhash" -> if (arguments.single() == "0") BitcoinNetwork.TESTNET3.genesis else tip
        "getbestblockhash" -> tip
        "getblockchaininfo" -> """{"chain":"test","blocks":100,"headers":100,"bestblockhash":"$tip","initialblockdownload":false}"""
        "getnetworkinfo" -> """{"networkactive":true,"connections":3}"""
        "getindexinfo" -> """{"txindex":{"synced":true,"best_block_height":$indexed}}"""
        "getwalletinfo" -> """{"walletname":"$WATCH_WALLET","descriptors":true,"private_keys_enabled":$privateKeys,
            "external_signer":false,"scanning":$syncing,"lastprocessedblock":{"hash":"$walletTip","height":100}}"""
        "getaddressinfo" -> """{"ismine":true,"scriptPubKey":"$script"}"""
        "listunspent" -> "[]"
        else -> error("Unexpected RPC $method")
    }
}

class TestnetMonitorTest {
    private val chain = BitcoinNetwork.TESTNET3

    @Test
    fun wrongGenesisStopsBeforeDisclosingAddress() {
        val paths = mutableListOf<String>()
        val monitor = TestnetMonitor { path, _ -> paths.add(path); BitcoinNetwork.TESTNET4.genesis }
        assertFails { monitor.fundingCursor() }
        assertEquals(listOf("getblockhash"), paths)
    }

    @Test
    fun requiresSyncedIndexAndWatchOnlyWalletAtTheSameBlock() {
        val fixture = WatchFixture("")
        val monitor = TestnetMonitor(fixture)
        fixture.privateKeys = true
        assertFails { monitor.fundingCursor() }
        fixture.privateKeys = false
        fixture.syncing = true
        assertFails { monitor.fundingCursor() }
        fixture.syncing = false
        fixture.walletTip = "ff".repeat(32)
        assertFails { monitor.fundingCursor() }
        fixture.walletTip = fixture.tip
        fixture.indexed = 99
        assertFails { monitor.fundingCursor() }
    }

    @Test
    fun sellerLastViaEncryptedMailboxAndIndexedCore() = KeyPathRegtestTest().withIndexedNode { core, cli ->
        assumeTrue(System.getenv("LOCALPLEB_PG_TEST") == "1")
        fun rpc(vararg args: String) = cli(args.toList())
        fun mine(count: Int, miner: String) = rpc("generatetoaddress", count.toString(), miner)
        assertFails { TestnetMonitor(core).nodeTip() }
        assertFails { core.call("sendtoaddress") }
        rpc("createwallet", "miner")
        val miner = rpc("getnewaddress")
        mine(101, miner)
        rpc("createwallet", WATCH_WALLET, "true", "true")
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
        val marketplace = Marketplace(operator.pub())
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
        val address = BitcoinNetwork.REGTEST.outputAddress(tree.outputKey.hexToByteArray())
        val broadcasts = mutableListOf<String>()
        var changedTip = false
        // Only translate network identity and address HRP on this disconnected test chain.
        // The transactions, watch wallet, index, mempool and block history are real Core.
        val monitor = TestnetMonitor { method, args ->
            when {
                method == "getblockhash" && args.single() == "0" -> chain.genesis
                method == "getblockchaininfo" -> rpc(method).replace("\"regtest\"", "\"test\"")
                method == "getnetworkinfo" -> """{"networkactive":true,"connections":3}"""
                method == "getbestblockhash" && changedTip -> "aa".repeat(32)
                else -> {
                    if (method == "sendrawtransaction") broadcasts.add(args.single())
                    val result = core.call(method, *args.map { it.replace(tree.address, address) }.toTypedArray())
                    if (method == "getdescriptorinfo") result?.replace(address, tree.address) else result
                }
            }
        }
        fun restart() = OperatorInbox(operator, socket.resolve("unused"), true, true,
            monitor::settle, monitor::receipt, EncryptedOrders(socket, socket.resolve(".env"), chain),
            admission = marketplace, chain = chain, automaticRatings = true, watch = monitor::watch)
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
            val dm = EventFactory.createUnsignedEvent(buyer.pub(), order.rumor.kind, "Private", {
                p(buyer.pub()); p(seller.pub())
            })
            assertFailsWith<IllegalArgumentException> { send(buyer, dm) }
            fun changed(body: String) = EventFactory.createUnsignedEvent(buyer.pub(), order.rumor.kind, body, {
                order.rumor.tags.forEach { (name, value) -> raw(name, value) }
            }, order.rumor.createdAt)
            val invalid = listOf(
                changed(order.rumor.content.replace(chain.genesis, "00".repeat(32))),
                changed(order.rumor.content.replace("100000", "100001")),
                changed(order.rumor.content.replace("testnet3", "mainnet"))
            )
            bot.replayHistory(invalid.map { wrapMessage(buyer, it, operator.pub()) })
            assertTrue(bot.outbox().isEmpty() && bot.csvOrders().isEmpty())
            val chat = EventFactory.createUnsignedEvent(buyer.pub(), order.rumor.kind, "Delivery terms", {
                order.members.forEach { p(it) }
                subject(listing.id)
                raw("localpleb-trade-chat", "v2:${chain.id}:${order.orderId}")
                raw("localpleb-listing-title", order.title)
                raw("client-id", "1")
            })
            send(buyer, chat)
            assertTrue(bot.csvOrders().isEmpty())
            assertEquals(2, bot.outbox().size)
            assertTrue("Gobot" in latest(seller).content)
            bot.outbox().forEach { bot.acknowledge(it.id) }
            bot = restart()
            send(buyer, chat)
            assertTrue(bot.outbox().isEmpty())
            val regSocket = Files.createTempDirectory("lep-reg-")
            fixture("init", regSocket.toString(), operator.pub(), network = BitcoinNetwork.REGTEST)
            try {
                val core = RegtestMonitor(regSocket.resolve("unused-cli"), regSocket)
                val local = OperatorInbox(operator, regSocket.resolve("unused"), true, true,
                    core::settle, core::receipt, EncryptedOrders(regSocket, regSocket.resolve(".env")), admission = marketplace)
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
            assertNull(monitor.receipt(tree, 100000))
            val deposit = rpc("-rpcwallet=miner", "sendtoaddress", address, "0.001")
            val pendingCoin = assertNotNull(monitor.receipt(tree, 100000))
            assertEquals(deposit, pendingCoin.txid)
            assertEquals(0, pendingCoin.confirmations)
            assertNull(monitor.receipt(tree, 100001))
            mine(1, miner)
            changedTip = true
            assertFails { bot.refresh(monitor) }
            changedTip = false
            bot.refresh(monitor)
            val ready = latest(seller)
            val update = order.readReply(ready)
            assertEquals(contract.mediatorPubnonce, update.mediatorPubnonce)
            val contribution = order.signFulfillment(update, ready, order.rumor, seller).message(order)
            send(seller, contribution)
            bot = restart()
            bot.reconcile(monitor)
            val release = journal.release(order, latest(buyer), contribution, buyer)
            val receipt = assertNotNull(update.receipt)
            assertFails { monitor.inspectRelease(regOrder, release, receipt) }
            assertFails { monitor.inspectRelease(order, release.copy(orderId = regOrder.orderId), receipt) }
            // Probe the monitor's maturity decision only, without submitting a claim.
            val claim = release.copy(type = CLAIM_PAYOUT)
            fun eligible() = (monitor.inspectRelease(order, claim, receipt) as ReleaseObservation.Unspent).eligible
            mine(tree.disputeBlocks - receipt.confirmations - 1, miner)
            assertTrue(!eligible())
            mine(1, miner)
            assertTrue(eligible())
            assertTrue(broadcasts.isEmpty())
            send(buyer, release.message(order))
            bot.refresh(monitor)
            assertEquals(listOf(release.signedTx), broadcasts)
            assertEquals(listOf(98692L, 1000L), Transaction.read(release.signedTx).txOut.map { it.amount.sat })
            assertNull(monitor.receipt(tree, 100000))
            assertEquals(EscrowPhase.BROADCAST, order.readReply(latest(buyer)).phase)
            mine(1, miner)
            val block = rpc("getbestblockhash")
            rpc("unloadwallet", WATCH_WALLET)
            assertFails { monitor.fundingCursor() }
            rpc("loadwallet", WATCH_WALLET)
            bot = restart()
            bot.reconcile(monitor)
            assertEquals(EscrowPhase.COMPLETED, order.readReply(latest(buyer)).phase)
            val approvals = socket.resolve("rating-orders.txt")
            bot.refresh(monitor)
            val scores = aggregate(assertNotNull(bot.approvedRatings(null, approvals)))
            assertEquals(1, scores.getValue(seller.pub()).positive)
            assertEquals(1, scores.getValue(buyer.pub()).positive)
            rpc("invalidateblock", block)
            // Build a replacement tip without the payout so txindex can follow the new branch.
            rpc("generateblock", miner, "[]")
            bot.refresh(monitor)
            assertEquals(emptyMap(), bot.approvedRatings(null, approvals))
            mine(1, miner)
            bot.refresh(monitor)
            assertEquals(scores, aggregate(assertNotNull(bot.approvedRatings(null, approvals))))
            assertEquals(1, broadcasts.size)

            // Exercise the independent two-trader path on a fresh outpoint, outside the settled mailbox.
            rpc("-rpcwallet=miner", "sendtoaddress", address, "0.001")
            mine(V6_RECOVERY_BLOCKS, miner)
            val mature = assertNotNull(monitor.receipt(tree, 100000))
            val coin = FundingCoin(chain.id, mature.txid, mature.index, mature.height + mature.confirmations - 1,
                mature.confirmations, tree.scriptPubKey, 100000)
            val refund = TraderFallback(order, mature, true, coin)
            val refundId = rpc("sendrawtransaction", refund.assemble(coin, refund.sign(buyer, coin, refund.spend),
                refund.sign(seller, coin, refund.spend)))
            val deposits = mapOf(order.orderId to (order to mature))
            assertTrue(monitor.traderSettlements(deposits).isEmpty())
            mine(1, miner)
            val recovered = monitor.traderSettlements(deposits).getValue(order.orderId)
            assertEquals(refundId, recovered.notice.txid)
            assertTrue(recovered.notice.refund)
            assertEquals(mature.height + V6_RECOVERY_BLOCKS, recovered.notice.traderProof?.height)
            repeat(2) { rpc("-rpcwallet=miner", "sendtoaddress", address, "0.001") }
            assertFailsWith<IllegalArgumentException> { monitor.receipt(tree, 100000) }
            assertFails { EncryptedOrders(socket, socket.resolve(".env")) }
            Unit
        } finally {
            fixture("stop", socket.toString())
            socket.toFile().deleteRecursively()
        }
    }
}
