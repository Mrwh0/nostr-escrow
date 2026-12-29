package com.localpleb.server

import com.localpleb.shared.bitcoin.BitcoinNetwork
import com.localpleb.shared.crypto.encodeNostrBech32
import com.localpleb.shared.crypto.generateRandomKeyPair
import com.localpleb.shared.crypto.secp.PrivateKey
import com.localpleb.shared.crypto.signHashSchnorr
import com.localpleb.shared.data.repository.NostrRelayRepositoryImpl
import com.localpleb.shared.domain.repository.NostrRelayRepository
import com.localpleb.shared.escrow.DeclineReason
import com.localpleb.shared.escrow.NonceJournal
import com.localpleb.shared.escrow.OrderRequest
import com.localpleb.shared.escrow.initiate
import com.localpleb.shared.escrow.readDecline
import com.localpleb.shared.nostr.EventFactory
import com.localpleb.shared.nostr.NostrDataSource
import com.localpleb.shared.nostr.models.EoseMessage
import com.localpleb.shared.nostr.models.Filter
import com.localpleb.shared.nostr.models.NostrEnvelope
import com.localpleb.shared.nostr.models.PublicationResult
import com.localpleb.shared.nostr.nip17.handleKind1059EventFull
import com.localpleb.shared.nostr.nip17.wrapMessage
import io.ktor.client.HttpClient
import io.ktor.client.engine.cio.CIO
import io.ktor.client.plugins.websocket.WebSockets
import io.ktor.client.request.get
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpStatusCode
import io.ktor.server.testing.testApplication
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermissions
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

internal class CombinedCatalog(
    private val core: RegtestMonitor, private val operator: PrivateKey,
    private val buyer: PrivateKey, private val seller: PrivateKey
) {
    private fun PrivateKey.pub() = xOnlyPublicKey().value.toHexString()
    private val listing = EventFactory.createSignedEvent(seller.pub(), 30018,
        """{"id":"tea","stall_id":"shop","name":"Tea","currency":"SAT","price":100000}"""
    ) { signHashSchnorr(it, seller) }
    private val pinned = RehearsalCatalog(buyer.pub(), seller.pub(), operator.pub(), listOf(listing))
    private val draft = OrderRequest.create(buyer.pub(), operator.pub(), listing, true)
    private val otherSeller = generateRandomKeyPair().first
    private val otherListing = EventFactory.createSignedEvent(otherSeller.pub(), 30018, listing.content) {
        signHashSchnorr(it, otherSeller)
    }
    private val unlisted = OrderRequest.create(buyer.pub(), operator.pub(), otherListing, true)
    private val journal = object : NonceJournal {
        override suspend fun insert(binding: String, seed: ByteArray) = Unit
        override suspend fun take(binding: String): ByteArray = error("No trader signing in this fixture")
    }
    private val regOrder = runBlocking { journal.initiate(unlisted, true) }
    private val catalog = pinned.copy(genericRegtestSince = regOrder.rumor.createdAt)
    private val testOrder = runBlocking { journal.initiate(draft.draftFor(BitcoinNetwork.TESTNET3), true) }
    private val explorer = TestnetMonitor(WatchFixture(testOrder.contract().scriptPubKey))

    private fun mailbox(chain: BitcoinNetwork, key: PrivateKey, run: (Path) -> Unit) {
        val home = Files.createTempDirectory("combined-")
        val socket = home.resolve("${chain.id}-bot/secure-pg")
        val identity = Files.createTempFile(home, "fixture-", ".env",
            PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------")))
        fun fixture(command: String, vararg args: String) {
            val pb = ProcessBuilder("python3", "-B", "scripts/test_encrypted_orders.py", command, "$socket", *args)
            pb.environment()["LOCALPLEB_ESCROW_CHAIN"] = chain.id
            pb.environment()["LOCALPLEB_OPERATOR_HOME"] = "$home"
            check(pb.inheritIO().start().waitFor() == 0)
        }
        try {
            val secret = encodeNostrBech32("nsec", key.value)
            val npub = encodeNostrBech32("npub", key.xOnlyPublicKey().value)
            Files.writeString(identity, "NOSTR_PARTICIPANT_NSEC=$secret\nNOSTR_PARTICIPANT_NPUB=$npub\n")
            fixture("init-catalog", key.pub(), "$identity")
            Files.delete(identity)
            run(home)
        } finally {
            if (Files.exists(socket.resolve("data/postmaster.pid"))) fixture("stop")
            home.toFile().deleteRecursively()
        }
    }

    fun exercise(nak: String, hosted: Boolean = false) = mailbox(BitcoinNetwork.REGTEST, operator) { reg ->
        val rehearsal = if (hosted) null else catalog
        assertFailsWith<IllegalArgumentException> {
            withCombinedBot(reg, reg, rehearsal, core, explorer) { _, _ -> error("Shared home accepted") }
        }
        mailbox(BitcoinNetwork.TESTNET3, seller) { wrong ->
            val offline = TestnetMonitor { _, _ -> error("Queried before checking the second identity") }
            assertFailsWith<IllegalArgumentException> {
                withCombinedBot(reg, wrong, rehearsal, core, offline) { _, _ -> error("Wrong operator accepted") }
            }
        }
        mailbox(BitcoinNetwork.TESTNET3, operator) { test ->
            val wrongChain = TestnetMonitor { _, _ -> BitcoinNetwork.TESTNET4.genesis }
            assertFailsWith<IllegalStateException> {
                withCombinedBot(reg, test, rehearsal, core, wrongChain) { _, _ ->
                    throw AssertionError("Started on the wrong network")
                }
            }
            withCombinedBot(reg, test, rehearsal, core, explorer) { local, publicTest ->
                for (inbox in listOf(local, publicTest)) {
                    assertNotNull(inbox.inboxReadSigner(HOSTED_INBOX, operator.pub()))
                    assertNull(inbox.inboxReadSigner("$HOSTED_INBOX/", operator.pub()))
                    assertNull(inbox.inboxReadSigner(HOSTED_INBOX, seller.pub()))
                }
                val wrong = if (hosted) regOrder else runBlocking {
                    journal.initiate(unlisted.draftFor(BitcoinNetwork.TESTNET3), true)
                }
                assertFailsWith<IllegalArgumentException> {
                    publicTest.accept(wrapMessage(buyer, wrong.rumor, operator.pub()))
                }
                assertTrue(publicTest.csvOrders().isEmpty() && publicTest.outbox().isEmpty())
                for (directory in listOf(stateDirectory(reg), test.resolve("testnet3-bot"))) {
                    val probe = ProcessBuilder("python3", "-B", "-c", """
                        import fcntl, sys
                        with open(sys.argv[1], 'r+b') as lock:
                            try:
                                fcntl.lockf(lock, fcntl.LOCK_EX | fcntl.LOCK_NB)
                            except BlockingIOError:
                                sys.exit(0)
                            sys.exit(1)
                    """.trimIndent(), directory.resolve("operator.lock").toString()).start()
                    assertEquals(0, probe.waitFor(), "Expected exclusive maintenance lock on $directory")
                }
                PrivateV6Relay(nak).use { exchange(local, publicTest, it, hosted) }
                checkOrders(local, publicTest)
                val mode = if (hosted) "remote-inboxes-marketplace" else "local-catalog"
                testApplication {
                    application {
                        escrowRoutes(mode)
                        regtestRoutes(local, core)
                    }
                    assertEquals("""{"networks":["regtest","testnet3"],"mode":"$mode"}""",
                        client.get("/health").bodyAsText())
                    fun quote(order: OrderRequest) = "/v1/regtest/${order.orderId}/100000/quote"
                    assertEquals(HttpStatusCode.OK, client.get(quote(regOrder)).status)
                    assertEquals(HttpStatusCode.NotFound, client.get(quote(testOrder)).status)
                }
            }
            withCombinedBot(reg, test, if (hosted) null else pinned, core, explorer) { local, publicTest ->
                checkOrders(local, publicTest)
                local.refresh(core)
                val approvals = reg.resolve("regtest-bot/rating-orders.txt")
                assertEquals(emptyMap(), local.approvedRatings(regOrder.orderId, approvals))
                assertFailsWith<IllegalArgumentException> { local.approvedRatings(testOrder.orderId, approvals) }
                assertTrue(local.canPublishRatings)
                assertTrue(publicTest.canPublishRatings)
                val both = "${regOrder.orderId},${testOrder.orderId}"
                assertNull(local.approvedRatings(both, approvals, publicTest))
                publicTest.refresh(explorer)
                assertEquals(emptyMap(), local.approvedRatings(both, approvals, publicTest))
            }
            if (hosted) checkMarketplace(reg, test) else checkAdmissionLimits(reg, test)
        }
    }

    private fun checkMarketplace(reg: Path, test: Path) {
        val newcomer = generateRandomKeyPair().first
        val product = EventFactory.createSignedEvent(newcomer.pub(), 30018,
            """{"id":"new","stall_id":"other","name":"A new product","currency":"SAT","price":15000,"localpleb_direction":"BUY_WITH_BTC"}"""
        ) { signHashSchnorr(it, newcomer) }
        val fresh = listOf(BitcoinNetwork.REGTEST, BitcoinNetwork.TESTNET3).map {
            val offer = OrderRequest.create(newcomer.pub(), operator.pub(), product, true, otherSeller.pub())
            runBlocking { journal.initiate(offer.draftFor(it), true) }
        }
        val history = fresh.map { wrapMessage(newcomer, it.rumor, operator.pub()) }
        // Each signed contract needs its own watch-only address on the simulated node.
        val scripts = listOf(testOrder, fresh.last()).associate { it.contract().address to it.contract().scriptPubKey }
        val monitor = TestnetMonitor { method, args ->
            val script = if (method == "getaddressinfo") scripts.getValue(args.first()) else ""
            WatchFixture(script).call(method, *args)
        }
        repeat(2) { restart ->
            withCombinedBot(reg, test, null, core, monitor) { local, publicTest ->
                for ((inbox, order) in listOf(local, publicTest).zip(fresh)) {
                    val pending = inbox.outbox()
                    inbox.replayHistory(history + history)
                    assertEquals(order.initEventId, inbox.findOrder(order.orderId)?.initEventId)
                    assertEquals(2, inbox.csvOrders().size)
                    if (restart > 0) assertEquals(pending, inbox.outbox())
                    val copy = inbox.outbox().single { it.tags.single()[1] == newcomer.pub() }
                    val reply = order.readReply(assertNotNull(handleKind1059EventFull(copy, newcomer)))
                    assertEquals(order.contract().address, reply.quote.address)
                    assertEquals(15000L, reply.quote.amountSat)
                }
            }
        }
    }

    private fun checkAdmissionLimits(reg: Path, test: Path) {
        val initiator = generateRandomKeyPair().first
        fun request(sender: PrivateKey = initiator) = runBlocking {
            journal.initiate(OrderRequest.direct(sender.pub(), otherSeller.pub(), operator.pub(),
                10_000, "Local repair agreement"), true)
        }
        val first = request()
        val wrap = wrapMessage(initiator, first.rumor, operator.pub())
        withCombinedBot(reg, test, pinned, core, explorer) { local, _ ->
            assertFailsWith<IllegalArgumentException> { local.accept(wrap) }
        }
        val refused = runBlocking {
            journal.initiate(OrderRequest.create(initiator.pub(), operator.pub(), otherListing, true), true)
        }
        withCombinedBot(reg, test, catalog, core, explorer) { local, _ ->
            val bad = first.rumor
            val unknownChain = EventFactory.createUnsignedEvent(initiator.pub(), bad.kind,
                bad.content.replace("regtest", "unknown"), {
                    bad.tags.forEach { (tag, value) -> raw(tag, value) }
                }, bad.createdAt)
            val before = local.outbox()
            assertFailsWith<IllegalArgumentException> {
                local.accept(wrapMessage(initiator, unknownChain, operator.pub()))
            }
            assertEquals(before, local.outbox())
            local.accept(wrap)
            local.accept(wrapMessage(initiator, first.rumor, operator.pub()))
            repeat(29) { local.accept(wrapMessage(initiator, request().rumor, operator.pub())) }
            assertEquals(30, local.csvOrders().count { it.request.initiator == initiator.pub() })
        }
        withCombinedBot(reg, test, catalog, core, explorer) { local, _ ->
            val previous = local.outbox()
            local.accept(wrapMessage(initiator, refused.rumor, operator.pub()))
            val notice = local.outbox().drop(previous.size).single()
            val text = checkNotNull(handleKind1059EventFull(notice, initiator))
            assertEquals(operator.pub(), text.pubkey)
            assertEquals(DeclineReason.CAPACITY_REACHED, refused.readDecline(text))
            assertNull(first.readDecline(text))
            assertTrue(listOf("e", refused.rumor.id) in text.tags)
            assertFalse(OrderRequest.isUpdate(text))
            assertNull(local.findOrder(refused.orderId))
        }
        withCombinedBot(reg, test, catalog, core, explorer) { local, _ ->
            val previous = local.outbox()
            local.accept(wrapMessage(initiator, refused.rumor, operator.pub()))
            assertEquals(previous, local.outbox())
            // The earlier listing and 30 direct requests leave one shared slot.
            assertEquals(31, local.csvOrders().size)
            val last = request(buyer)
            local.accept(wrapMessage(buyer, last.rumor, operator.pub()))
            assertEquals(32, local.csvOrders().size)
            val overflow = request(buyer)
            local.accept(wrapMessage(buyer, overflow.rumor, operator.pub()))
            assertNull(local.findOrder(overflow.orderId))
            assertEquals(32, local.csvOrders().size)
        }
    }

    private fun checkOrders(local: OperatorInbox, test: OperatorInbox) {
        val desks = listOf(local to core, test to explorer)
        for ((inbox, order) in listOf(local to regOrder, test to testOrder)) {
            assertEquals(operator.pub(), inbox.operator)
            assertEquals(order.orderId, inbox.csvOrders().single().request.orderId)
            assertEquals(2, inbox.outbox().size)
            assertEquals("No verified trader settlement", routeDispute(desks, "settlement ${order.orderId}"))
        }
        assertNull(local.findOrder(testOrder.orderId))
        assertNull(test.findOrder(regOrder.orderId))
        assertFailsWith<NoSuchElementException> { routeDispute(desks, "settlement unknown") }
        assertFailsWith<IllegalArgumentException> { routeDispute(desks + desks, "settlement ${testOrder.orderId}") }
    }

    private fun exchange(local: OperatorInbox, test: OperatorInbox, server: PrivateV6Relay, hosted: Boolean) = runBlocking {
        val saved = wrapMessage(buyer, testOrder.rumor, operator.pub())
        val live = wrapMessage(buyer, regOrder.rumor, operator.pub())
        server.seed(listOf(saved))
        val transport = NostrRelayRepositoryImpl(NostrDataSource(HttpClient(CIO) { install(WebSockets) }))
        val endpoint = if (hosted) HOSTED_INBOX else "wss://inbox.example"
        val ready = CompletableDeferred<Unit>()
        var subscriptions = 0
        // Only discovery is synthetic. All history, live messages and replies use the temporary relay.
        val relay = object : NostrRelayRepository by transport {
            override suspend fun fetchPage(relay: String, filter: Filter): List<NostrEnvelope> {
                assertEquals(endpoint, relay)
                val key = if (filter.authors == listOf(operator.pub())) operator else buyer
                return listOf(EventFactory.createSignedEvent(key.pub(), 10050, "", { raw("relay", endpoint) }) {
                    signHashSchnorr(it, key)
                })
            }
            override suspend fun fetchEventsTillEose(
                relayUrls: List<String>, filters: List<Filter>, timeoutMs: Long, frameTimeoutMs: Long?
            ) = transport.fetchEventsTillEose(listOf(server.url), filters, timeoutMs, frameTimeoutMs).also {
                assertFalse(hosted, "Hosted history must use the authenticated subscription path")
            }

            override suspend fun subscribeToEvents(relayUrls: List<String>, filters: List<Filter>) =
                transport.subscribeToEvents(listOf(server.url), filters).also {
                    assertEquals(listOf(endpoint), relayUrls)
                    assertEquals(listOf(operator.pub()), filters.single().p)
                }.onEach {
                    if (it is EoseMessage) {
                        subscriptions++
                        if (!hosted || subscriptions == 2) ready.complete(Unit)
                    }
                }

            override suspend fun publishEventWithStatus(relayUrls: List<String>, event: NostrEnvelope, timeoutMs: Long):
                Map<String, PublicationResult> {
                assertEquals(listOf(endpoint), relayUrls)
                return mapOf(endpoint to transport.publishEventWithStatus(listOf(server.url), event, timeoutMs).getValue(server.url))
            }
        }
        val bot = NostrOperator(local, relay, listOf(endpoint), test, if (hosted) RemoteInboxes.hosted() else null)
        val listener = launch { bot.listen() }
        try {
            withTimeout(20_000) {
                ready.await()
                test.events.first { test.contains(saved.id) }
                server.publish(live)
                local.events.first { local.contains(live.id) }
                for ((source, order) in listOf(local to regOrder, test to testOrder)) {
                    val wrap = source.outbox().single { it.tags.single()[1] == buyer.pub() }
                    assertTrue(bot.deliver(wrap, source))
                    val received = server.receive(buyer.pub(), wrap.id)
                    val reply = order.readReply(checkNotNull(handleKind1059EventFull(received, buyer)))
                    // LEP omits genesis for Regtest compatibility; Testnet3 must name it explicitly.
                    assertEquals(if (order === testOrder) BitcoinNetwork.TESTNET3.genesis else null, reply.genesis)
                    assertEquals(order.contract().address, reply.quote.address)
                }
                assertEquals(if (hosted) 2 else 1, subscriptions)
            }
        } finally {
            listener.cancelAndJoin()
            transport.close()
        }
    }
}
