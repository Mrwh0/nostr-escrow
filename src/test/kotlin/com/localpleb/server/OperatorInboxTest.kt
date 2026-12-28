package com.localpleb.server

import com.localpleb.shared.bitcoin.BitcoinNetwork
import com.localpleb.shared.crypto.generateRandomKeyPair
import com.localpleb.shared.crypto.secp.PrivateKey
import com.localpleb.shared.crypto.signHashSchnorr
import com.localpleb.shared.crypto.util.sha256
import com.localpleb.shared.data.repository.NostrRelayRepositoryImpl
import com.localpleb.shared.domain.repository.NostrRelayRepository
import com.localpleb.shared.escrow.EscrowAction
import com.localpleb.shared.escrow.EscrowCommand
import com.localpleb.shared.escrow.EscrowPhase
import com.localpleb.shared.escrow.NonceJournal
import com.localpleb.shared.escrow.OrderRequest
import com.localpleb.shared.escrow.OrderUpdate
import com.localpleb.shared.escrow.PreauthorizedEscrow
import com.localpleb.shared.escrow.RegtestQuote
import com.localpleb.shared.escrow.RegtestReceipt
import com.localpleb.shared.escrow.initiate
import com.localpleb.shared.escrow.prepare
import com.localpleb.shared.escrow.readRelease
import com.localpleb.shared.escrow.signFulfillment
import com.localpleb.shared.nostr.EventFactory
import com.localpleb.shared.nostr.NostrDataSource
import com.localpleb.shared.nostr.models.EoseMessage
import com.localpleb.shared.nostr.models.EventMessage
import com.localpleb.shared.nostr.models.Filter
import com.localpleb.shared.nostr.models.NostrEnvelope
import com.localpleb.shared.nostr.models.PublicationResult
import com.localpleb.shared.nostr.models.PublicationStatus
import com.localpleb.shared.nostr.nip17.CHAT_MESSAGE
import com.localpleb.shared.nostr.nip17.handleKind1059EventFull
import com.localpleb.shared.nostr.nip17.wrapMessage
import io.ktor.client.HttpClient
import io.ktor.client.engine.cio.CIO
import io.ktor.client.plugins.websocket.WebSockets
import io.ktor.client.request.get
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpStatusCode
import io.ktor.client.plugins.websocket.webSocket
import io.ktor.server.testing.testApplication
import io.ktor.websocket.Frame
import io.ktor.websocket.readText
import io.ktor.websocket.send
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.decodeFromJsonElement
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assume.assumeTrue
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermissions
import java.util.Base64
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFails
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class OperatorInboxTest {
    private val buyer = generateRandomKeyPair().first
    private val seller = generateRandomKeyPair().first
    private val operator = generateRandomKeyPair().first
    private fun PrivateKey.pub() = xOnlyPublicKey().value.toHexString()
    private val listing = EventFactory.createSignedEvent(
        seller.pub(), 30018, """{"id":"p","stall_id":"s","name":"Private Tea Fixture","currency":"SAT","price":2400}"""
    ) { signHashSchnorr(it, seller) }
    private val request = OrderRequest.create(buyer.pub(), operator.pub(), listing)
    private val path = Files.createTempDirectory("localpleb-inbox-").also { it.toFile().deleteOnExit() }
        .resolve("mailbox.json").also { it.toFile().deleteOnExit() }

    @Test
    fun registrationOnlyReusesAnExactSignedOperatorInboxList() {
        fun signed(vararg urls: String) = EventFactory.createSignedEvent(operator.pub(), 10050, "", {
            urls.forEach { raw("relay", it) }
        }) { signHashSchnorr(it, operator) }

        val hosted = signed(HOSTED_INBOX)
        assertTrue(hosted.isHostedList(operator.pub()))
        assertFalse(hosted.isHostedList(buyer.pub()))
        assertFalse(hosted.copy(sig = "0".repeat(128)).isHostedList(operator.pub()))
        assertFalse(signed("wss://nostr.read-books.org").isHostedList(operator.pub()))
        assertFalse(signed(HOSTED_INBOX, "wss://other.example").isHostedList(operator.pub()))
    }

    @Test
    fun rehearsalAcceptsOnlyThePinnedBuyerAndExactLocalListing() {
        val policy = RehearsalCatalog(buyer.pub(), seller.pub(), operator.pub(), listOf(listing))
        val salt = "ab".repeat(32)
        fun invite(price: Long = 2400, title: String = request.title, product: String = listing.id): NostrEnvelope {
            val input = "LocalPleb/v6/$salt/$product/$title"
            val terms = PreauthorizedEscrow(sha256(input.encodeToByteArray()).toHexString(),
                buyer.pub(), seller.pub(), operator.pub(), price, false, 308)
            val text = "Regtest escrow: $price sats\n$title\n\n" +
                "Payout: ${terms.net} sats. Mediator: ${terms.serviceSat} sats. Mining: 308 sats."
            return EventFactory.createUnsignedEvent(buyer.pub(), CHAT_MESSAGE, text, {
                terms.members.forEach { p(it) }
                e(terms.id)
                raw("localpleb-v6-terms", "$salt:$price:$product:$title")
            })
        }
        val message = invite()
        val sealed = wrapMessage(buyer, message, operator.pub())
        val opened = assertNotNull(handleKind1059EventFull(sealed, operator))
        assertEquals(2400L, policy.approved(opened)?.sats)
        assertEquals(null, policy.approved(invite(price = 2500)))
        assertEquals(null, policy.approved(invite(title = "Different terms")))
        assertEquals(null, policy.approved(invite(product = "ff".repeat(32))))
        assertEquals(null, policy.approved(message.copy(pubkey = seller.pub())))
        assertFails { policy.copy(listings = listOf(listing.copy(content = "{}"))) }
    }

    @Test
    fun authorFundedCatalogPinsTheRespondentAndRequiresExplicitDirection() = runBlocking {
        fun wanted(direction: String, author: PrivateKey = buyer) = EventFactory.createSignedEvent(
            author.pub(), 30018, listing.content.dropLast(1) + ""","localpleb_direction":"$direction"}"""
        ) { signHashSchnorr(it, author) }
        val item = wanted("BUY_WITH_BTC")
        val policy = RehearsalCatalog(buyer.pub(), seller.pub(), operator.pub(), listOf(item, listing))
        val journal = object : NonceJournal {
            override suspend fun insert(binding: String, seed: ByteArray) = Unit
            override suspend fun take(binding: String): ByteArray = error("Admission never signs")
        }
        suspend fun order(product: NostrEnvelope, peer: String = seller.pub(), async: Boolean = true) =
            journal.initiate(OrderRequest.create(buyer.pub(), operator.pub(), product, true, peer), async)
        assertTrue(policy.accepts(order(item)))
        assertTrue(policy.accepts(order(listing)))
        assertFalse(policy.accepts(order(item, generateRandomKeyPair().first.pub())))
        assertFalse(policy.accepts(order(item, async = false)))
        assertFalse(policy.accepts(order(wanted("SELL_BTC"))))
        val legacy = EventFactory.createSignedEvent(buyer.pub(), 30018, listing.content) { signHashSchnorr(it, buyer) }
        assertFails { policy.copy(listings = listOf(legacy)) }
        assertFails { policy.copy(listings = listOf(wanted("SELL_FOR_BTC"))) }
        assertFails { policy.copy(listings = listOf(wanted("BUY_WITH_BTC", operator))) }
        assertFails { policy.copy(listings = listOf(item.copy(sig = "00".repeat(64)))) }
        val unlisted = order(wanted("SELL_BTC"), generateRandomKeyPair().first.pub())
        val created = unlisted.rumor.createdAt
        val open = policy.copy(genericRegtestSince = created)
        assertFails { policy.copy(genericRegtestSince = 0) }
        assertFalse(policy.genericOpen(unlisted))
        assertFalse(open.copy(genericRegtestSince = created + 1).genericOpen(unlisted, created + 2))
        assertFalse(open.genericOpen(unlisted, created + 86400))
        assertTrue(open.genericOpen(unlisted, created) && open.genericTerms(unlisted, created))
        assertTrue(open.genericTerms(order(item)))
        assertFalse(open.genericTerms(order(legacy)))
        assertFalse(open.genericTerms(order(listing, async = false)))
        assertFalse(open.copy(operator = generateRandomKeyPair().first.pub()).genericTerms(unlisted))
        assertFails { order(listing.copy(content = listing.content.replace("2400", "2500"))) }
        Unit
    }

    @Test
    fun recoveryMailboxDoesNotAdmitNewInvitations() {
        val inbox = OperatorInbox(operator, path, network = true, localAgents = true, recoveryOnly = true)
        val invitation = wrapMessage(buyer, request.rumor, operator.pub())
        assertFails { inbox.accept(invitation) }
        inbox.replayHistory(listOf(invitation))
        assertTrue(inbox.csvOrders().isEmpty())
        assertTrue(inbox.outbox().isEmpty())
    }

    @Test
    fun localOperatorExcludesPythonMaintenanceUntilExit() {
        org.junit.Assume.assumeTrue(System.getenv("LOCALPLEB_PG_TEST") == "1")
        val directory = path.parent
        fun probe(): Int {
            val code = """
                from pathlib import Path
                import sys
                sys.path.insert(0, 'scripts')
                from migrate_postgres import maintenance_lock
                with maintenance_lock(Path(sys.argv[1])):
                    pass
            """.trimIndent()
            return ProcessBuilder("python3", "-B", "-c", code, directory.toString()).start().waitFor()
        }
        directory.resolve("operator.lock").toFile().deleteOnExit()
        withOperatorLock(directory) { assertEquals(1, probe()) }
        assertEquals(0, probe())
    }

    @Test
    fun postgresRejectsStaleSnapshotsAndRetriesAfterRollback() {
        org.junit.Assume.assumeTrue(System.getenv("LOCALPLEB_PG_TEST") == "1")
        val socket = Files.createTempDirectory("lp-pg-")
        val bin = ProcessBuilder("pg_config", "--bindir").start().inputStream.bufferedReader().readLine()
        fun run(vararg args: String): String {
            val process = ProcessBuilder(*args).redirectError(ProcessBuilder.Redirect.INHERIT).start()
            val output = process.inputStream.bufferedReader().use { it.readText() }
            check(process.waitFor() == 0)
            return output.trim()
        }
        val data = socket.resolve("data").toString()
        run("$bin/initdb", "-D", data, "--auth-local=peer", "--auth-host=reject", "--no-locale", "-E", "UTF8",
            "-c", "listen_addresses=", "-c", "unix_socket_directories=$socket")
        run("$bin/pg_ctl", "-D", data, "-l", socket.resolve("server.log").toString(), "-w", "start")
        try {
            fun query(sql: String) = run("$bin/psql", "-X", "-w", "-h", socket.toString(), "-d", "postgres",
                "-At", "-v", "ON_ERROR_STOP=1", "-c", sql)
            val worker = PostgresOrders(socket)
            val bot = OperatorInbox(operator, path, network = true, localAgents = true)
            bot.accept(wrapMessage(buyer, request.rumor, operator.pub()))
            val initial = bot.csvOrders()
            assertFails { worker.update(initial) }
            query("CREATE SCHEMA localpleb; " + Files.readString(Path.of("scripts/migrations/001_orders.sql")))
            worker.update(initial)
            val state = "SELECT status || ':' || revision FROM localpleb.orders"
            assertEquals("AWAITING_FUNDING:1", query(state))
            bot.refresh { _, _ -> RegtestReceipt("c6".repeat(32), 0, 1, true, 123) }
            worker.update(bot.csvOrders())
            assertEquals("FUNDED:2", query(state))
            assertFails { worker.update(initial) }
            assertEquals("FUNDED:2", query(state))
            bot.refresh { _, _ -> null }
            worker.update(bot.csvOrders())
            PostgresOrders(socket).update(bot.csvOrders())
            assertEquals("OUTPUT_MISSING:3", query(state))
            assertEquals("1", query("SELECT count(*) FROM localpleb.order_summary WHERE funding_vout IS NULL"))
        } finally {
            run("$bin/pg_ctl", "-D", data, "-m", "fast", "-w", "stop")
            socket.toFile().deleteRecursively()
        }
    }

    @Test
    fun listingAuthorCanInitiateAndRecoverTheSameContract() {
        val draft = OrderRequest.create(seller.pub(), operator.pub(), listing, true, buyer.pub())
        val order = OrderRequest.parse(draft.rumor, operator.pub())
        fun load() = OperatorInbox(operator, path, network = true, localAgents = true)
        load().accept(wrapMessage(seller, order.rumor, operator.pub()))
        val restored = load()
        val copy = restored.outbox().single { it.tags.single()[1] == buyer.pub() }
        val message = assertNotNull(handleKind1059EventFull(copy, buyer))
        val contract = Json.parseToJsonElement(message.content).jsonObject
        assertEquals("escrow.contract", contract.getValue("Type").jsonPrimitive.content)
        assertEquals(setOf("Initiator", "Counterparty"), contract.getValue("Commands").jsonObject.keys)
        assertEquals(order.agentAddresses?.escrow, order.readReply(message).quote.address)
        assertEquals(seller.pub(), restored.csvOrders().single().request.initiator)
        assertEquals(buyer.pub(), restored.csvOrders().single().request.counterparty)
    }

    @Test
    fun mempoolPaymentConfirmsOnSameOutpointWithoutDuplicateNotifications() {
        val pending = RegtestReceipt("c6".repeat(32), 0, 0, true, 0)
        val initial = OperatorInbox(operator, path, network = true, localAgents = true)
        initial.accept(wrapMessage(buyer, request.rumor, operator.pub()))
        initial.refresh { _, _ -> pending }
        assertTrue(initial.csvOrders().single().row().contains(",UNCONFIRMED,"))
        val bot = OperatorInbox(operator, path, network = true, localAgents = true, lookup = { _, _ -> pending })
        bot.refresh { _, _ -> pending }
        assertEquals(6, bot.outbox().size)
        val release = EscrowCommand.create(EscrowAction.RELEASE, request, 2)
        bot.accept(wrapMessage(buyer, release.message(buyer.pub(), operator.pub()), operator.pub()))
        val denial = request.readReply(assertNotNull(handleKind1059EventFull(bot.outbox().last(), buyer)))
        assertEquals("action_unavailable", denial.state?.error)
        assertEquals("unconfirmed", denial.funding?.status)
        assertEquals(request.order.sats, denial.funding?.amountSat)
        assertEquals(listOf("/status"), denial.availableCommands)
        assertEquals(null, denial.paymentUri)
        bot.refresh { _, _ -> pending.copy(confirmations = 1, height = 123) }
        bot.refresh { _, _ -> pending.copy(confirmations = 2, height = 123) }
        assertEquals(10, bot.outbox().size)
        val sellerUpdates = bot.outbox().filter { it.tags.single()[1] == seller.pub() }.map {
            request.readReply(assertNotNull(handleKind1059EventFull(it, seller)))
        }
        assertEquals(listOf(1L, 2L, 3L), sellerUpdates.map { it.revision })
        assertEquals(listOf(null, "unconfirmed", "confirmed"), sellerUpdates.map { it.funding?.status })
        assertEquals(listOf(pending.txid, pending.txid), sellerUpdates.mapNotNull { it.funding?.txid })
        assertTrue(bot.csvOrders().single().row().contains(",FUNDED,"))
        bot.refresh { _, _ -> pending }
        assertTrue(bot.csvOrders().single().row().contains(",UNCONFIRMED,"))
        bot.refresh { _, _ -> null }
        assertTrue(bot.csvOrders().single().row().contains(",OUTPUT_MISSING,"))
    }

    @Test
    fun helpRepliesOnceToTheOriginalGroupWithoutChangingTheOrder() {
        val bot = OperatorInbox(operator, path, network = true, localAgents = true)
        bot.accept(wrapMessage(buyer, request.rumor, operator.pub()))
        fun help(key: PrivateKey) = EventFactory.createUnsignedEvent(key.pub(), 14, "/help", {
            request.members.sorted().forEach { p(it) }
            e(request.rumor.id)
            raw("localpleb-regtest-chat", "v1")
            subject(listing.id)
        })
        val other = generateRandomKeyPair().first
        bot.accept(wrapMessage(other, help(other), operator.pub()))
        assertEquals(3, bot.outbox().size)
        val question = help(buyer)
        repeat(2) { bot.accept(wrapMessage(buyer, question, operator.pub())) }
        assertEquals(6, bot.outbox().size)
        for (key in listOf(buyer, seller, operator)) {
            val copy = bot.outbox().last { it.tags.single()[1] == key.pub() }
            val reply = assertNotNull(handleKind1059EventFull(copy, key))
            assertTrue(reply.content.contains("/status"))
            assertTrue(listOf("e", request.rumor.id) in reply.tags)
            assertEquals(operator.pub(), reply.pubkey)
        }
        assertEquals(1L, bot.csvOrders().single().revision)
    }

    @Test
    fun conflictingCommandsAdvanceOnlyOnceAndReplaysStaySilent() = runBlocking {
        val coin = RegtestReceipt("fa".repeat(32), 0, 1, false, 103)
        fun open() = OperatorInbox(operator, path, network = true, localAgents = true, lookup = { _, _ -> coin })
        val inbox = open()
        inbox.accept(wrapMessage(buyer, request.rumor, operator.pub()))
        inbox.refresh { _, _ -> coin }
        fun command(key: PrivateKey, type: EscrowAction, revision: Long) =
            EscrowCommand.create(type, request, revision).message(key.pub(), operator.pub())
        inbox.accept(wrapMessage(seller, command(seller, EscrowAction.FULFILLED, 2), operator.pub()))
        val messages = listOf(buyer to EscrowAction.RELEASE, seller to EscrowAction.REFUND,
            buyer to EscrowAction.DISPUTE).map { (key, action) -> key to command(key, action, 3) }
        messages.map { (key, rumor) ->
            async(Dispatchers.Default) { inbox.accept(wrapMessage(key, rumor, operator.pub())) }
        }.awaitAll()
        val restarted = open()
        assertEquals(4L, restarted.csvOrders().single().revision)
        val ids = restarted.outbox().map { it.id }
        restarted.replayHistory(messages.reversed().map { (key, rumor) -> wrapMessage(key, rumor, operator.pub()) })
        assertEquals(ids, restarted.outbox().map { it.id })
    }

    @Test
    fun commandsSurviveRestartWithoutDuplicatingOrAuthorizingStaleActions() {
        var payment: RegtestReceipt? = RegtestReceipt("da".repeat(32), 0, 1, false, 101)
        fun load() = OperatorInbox(operator, path, network = true, localAgents = true, lookup = { _, _ -> payment })
        var bot = load()
        bot.accept(wrapMessage(buyer, request.rumor, operator.pub()))
        fun command(type: EscrowAction, revision: Long) = EscrowCommand.create(type, request, revision)
        fun send(key: PrivateKey, cmd: EscrowCommand) {
            bot.accept(wrapMessage(key, cmd.message(key.pub(), operator.pub()), operator.pub()))
        }
        fun latest(key: PrivateKey): OrderUpdate {
            val wrap = bot.outbox().last { it.tags.single()[1] == key.pub() }
            return request.readReply(assertNotNull(handleKind1059EventFull(wrap, key)))
        }
        val status = command(EscrowAction.STATUS, 0)
        assertFails { send(generateRandomKeyPair().first, status) }
        assertFails { send(operator, status) }
        bot.refresh { _, _ -> payment }
        send(buyer, command(EscrowAction.RELEASE, 2))
        assertEquals("action_unavailable", latest(buyer).state?.error)
        send(buyer, command(EscrowAction.FULFILLED, 2))
        assertEquals("action_unavailable", latest(buyer).state?.error)
        send(buyer, command(EscrowAction.REFUND, 2))
        assertEquals("action_unavailable", latest(buyer).state?.error)
        val fulfilled = command(EscrowAction.FULFILLED, 2)
        send(seller, fulfilled)
        assertEquals(EscrowPhase.FULFILLED, latest(buyer).phase)
        assertEquals(seller.pub(), latest(buyer).state?.requestedBy)
        bot = load()
        send(seller, fulfilled)
        send(seller, command(EscrowAction.RELEASE, 3))
        assertEquals("action_unavailable", latest(seller).state?.error)
        val release = command(EscrowAction.RELEASE, 3)
        send(buyer, release)
        assertEquals(EscrowPhase.RELEASE_REQUESTED, latest(seller).phase)
        assertEquals(listOf(EscrowAction.DISPUTE), latest(seller).state?.availableActions)
        val count = bot.outbox().size
        bot = load()
        send(buyer, release)
        assertEquals(count, bot.outbox().size)
        send(seller, status)
        assertEquals(count + 1, bot.outbox().size)
        assertEquals(status.requestId, latest(seller).state?.requestId)
        send(seller, command(EscrowAction.REFUND, 2))
        assertEquals("stale_revision", latest(seller).state?.error)
        send(seller, command(EscrowAction.REFUND, 4))
        assertEquals("action_unavailable", latest(seller).state?.error)
        send(seller, command(EscrowAction.DISPUTE, 4))
        assertEquals(EscrowPhase.DISPUTED, latest(buyer).phase)
        assertEquals(seller.pub(), latest(buyer).state?.requestedBy)
        assertEquals("DISPUTED", bot.csvOrders().single().row().split(',')[1])
        payment = null
        send(buyer, command(EscrowAction.RELEASE, 5))
        assertEquals(EscrowPhase.OUTPUT_MISSING, latest(seller).phase)
        payment = RegtestReceipt("ab".repeat(32), 1, 1, false, 104)
        bot.refresh { _, _ -> payment }
        send(seller, command(EscrowAction.REFUND, 7))
        assertEquals(EscrowPhase.REFUND_REQUESTED, latest(buyer).phase)
    }

    @Test
    fun changedFundingResetsFulfillmentEvenIfTheBuyerGuessesTheNextRevision() {
        var coin = RegtestReceipt("ab".repeat(32), 0, 1, false, 717)
        val bot = OperatorInbox(operator, path, network = true, localAgents = true, lookup = { _, _ -> coin })
        bot.accept(wrapMessage(buyer, request.rumor, operator.pub()))
        bot.refresh { _, _ -> coin }
        fun send(key: PrivateKey, action: EscrowAction, revision: Long) {
            val command = EscrowCommand.create(action, request, revision)
            bot.accept(wrapMessage(key, command.message(key.pub(), operator.pub()), operator.pub()))
        }
        send(seller, EscrowAction.FULFILLED, 2)
        assertEquals(EscrowPhase.FULFILLED, bot.csvOrders().single().phase)
        coin = coin.copy(index = 1)
        send(buyer, EscrowAction.RELEASE, 4)
        val wrap = bot.outbox().last { it.tags.single()[1] == buyer.pub() }
        val replaced = request.readReply(assertNotNull(handleKind1059EventFull(wrap, buyer)))
        assertEquals("stale_revision", replaced.state?.error)
        assertEquals(EscrowPhase.FUNDED, replaced.phase)
        assertEquals(coin, replaced.receipt)
        assertEquals(null, replaced.state?.requestedBy)
    }

    @Test
    fun confirmationCarriesSettlementAndNeedsNoFundingMessage() {
        val order = newPrecommittedOrder()
        val coin = RegtestReceipt("ac".repeat(32), 0, 1, false, 720)
        fun load() = OperatorInbox(operator, path, network = true, localAgents = true, lookup = { _, _ -> coin })
        val bot = load()
        bot.accept(wrapMessage(buyer, order.rumor, operator.pub()))
        bot.refresh { _, _ -> coin.copy(confirmations = 0, height = 0) }
        bot.refresh { _, _ -> coin }
        val replies = bot.outbox().filter { it.tags.single()[1] == seller.pub() }
            .map { assertNotNull(handleKind1059EventFull(it, seller)) }
        assertEquals(3, replies.size)
        assertTrue(replies.dropLast(1).none { it.content.contains("\"PSBT\"") })
        val ready = replies.last()
        val current = order.readReply(ready)
        assertEquals(order.rumor.id, current.validation?.reference)
        assertEquals(coin.txid, current.settlement?.fundingTxid)
        assertTrue(ready.content.contains("\"/fulfilled\""))
        val signed = order.signFulfillment(current, ready, order.rumor, seller).message(order)
        val restarted = load()
        restarted.accept(wrapMessage(seller, signed, operator.pub()))
        assertEquals(EscrowPhase.FULFILLED, restarted.csvOrders().single().phase)
        val last = restarted.outbox().last { it.tags.single()[1] == buyer.pub() }
        val update = order.readReply(assertNotNull(handleKind1059EventFull(last, buyer)))
        assertEquals(signed.id, update.validation?.reference)
    }

    @Test
    fun additionalSellersArePinnedToTheirOwnRegtestV6Listings() {
        val extra = generateRandomKeyPair().first
        fun product(name: String) = EventFactory.createSignedEvent(extra.pub(), 30018,
            """{"id":"p","stall_id":"s","name":"$name","currency":"SAT","price":100000}"""
        ) { signHashSchnorr(it, extra) }
        val signed = product("Tea")
        val base = RehearsalCatalog(buyer.pub(), seller.pub(), operator.pub(), listOf(listing), 100000)
        val policy = base.copy(regtestSellers = mapOf(extra.pub() to listOf(signed)))
        val draft = OrderRequest.create(buyer.pub(), operator.pub(), signed, true)
        val order = newPrecommittedOrder(draft, true)
        assertFalse(base.accepts(order))
        assertTrue(policy.accepts(order))
        assertFalse(policy.accepts(newPrecommittedOrder(draft.draftFor(BitcoinNetwork.TESTNET3), true)))
        assertFalse(policy.accepts(newPrecommittedOrder(draft)))
        assertFalse(policy.accepts(newPrecommittedOrder(
            OrderRequest.create(buyer.pub(), operator.pub(), product("Coffee"), true), true)))
        assertFalse(policy.accepts(newPrecommittedOrder(
            OrderRequest.direct(buyer.pub(), extra.pub(), operator.pub(), 100000, "Tea"), true)))
        assertFails { base.copy(regtestSellers = mapOf(extra.pub() to listOf(listing))) }
        assertFails { base.copy(regtestSellers = mapOf(extra.pub() to listOf(signed.copy(sig = "00".repeat(64))))) }
    }

    @Test
    fun directOrdersRequireExplicitCatalogLimit() {
        val catalog = RehearsalCatalog(buyer.pub(), seller.pub(), operator.pub(), listOf(listing))
        val order = newPrecommittedOrder(OrderRequest.direct(buyer.pub(), seller.pub(), operator.pub(), 7500, "Delivery"))
        assertTrue(!catalog.accepts(order))
        assertTrue(!catalog.copy(directLimitSat = 7499).accepts(order))
        assertTrue(catalog.copy(directLimitSat = 7500).accepts(order))
    }

    private fun newPrecommittedOrder(
        draft: OrderRequest = OrderRequest.create(buyer.pub(), operator.pub(), listing, true),
        asyncV6: Boolean = false
    ): OrderRequest {
        val journal = object : NonceJournal {
            override suspend fun insert(binding: String, seed: ByteArray) = Unit
            override suspend fun take(binding: String): ByteArray = error("No initiator signature")
        }
        return runBlocking { journal.initiate(draft, asyncV6) }
    }

    @Test
    fun replacementOutpointCannotReuseTheInitialSigningSession() {
        val order = newPrecommittedOrder()
        val coin = RegtestReceipt("ac".repeat(32), 0, 1, false, 720)
        val bot = OperatorInbox(operator, path, network = true, localAgents = true)
        bot.accept(wrapMessage(buyer, order.rumor, operator.pub()))
        bot.refresh { _, _ -> coin }
        bot.refresh { _, _ -> null }
        bot.refresh { _, _ -> coin.copy(index = 1) }
        val last = bot.outbox().last { it.tags.single()[1] == seller.pub() }
        val update = order.readReply(assertNotNull(handleKind1059EventFull(last, seller)))
        assertFalse(update.signingReady)
        assertEquals(null, update.settlement)
    }

    @Test
    fun releaseProposalUsesOnlyTheStoredConfirmedAgentOutput() {
        val draft = OrderRequest.create(buyer.pub(), operator.pub(), listing, agent = true)
        val order = OrderRequest.parse(draft.rumor, operator.pub())
        val id = order.orderId
        val coin = RegtestReceipt("c6".repeat(32), 1, 1, false, 716)
        fun load() = OperatorInbox(operator, path, network = true, localAgents = true, lookup = { _, _ -> coin })
        var bot = load()
        bot.accept(wrapMessage(buyer, order.rumor, operator.pub()))
        assertEquals(null, bot.releasePreview(id, coin))
        bot.refresh { _, _ -> coin }
        assertEquals(null, bot.releasePreview(id, coin.copy(index = 0)))
        assertEquals(null, bot.releasePreview(id, null))
        val preview = assertNotNull(bot.releasePreview(id, coin))
        assertEquals(order.agentAddresses?.seller, preview.destination)
        assertEquals(2400L, preview.feeSat + preview.payoutSat)
        val fulfillment = EscrowCommand.create(EscrowAction.FULFILLED, id, preview.revision)
        val declaration = fulfillment.chatMessage(seller.pub(), operator.pub(), buyer.pub(), "/fulfilled")
        val notices = bot.outbox().filter { it.tags.single()[1] == buyer.pub() }
        assertEquals(2, notices.size)
        val plan = assertNotNull(handleKind1059EventFull(notices.last(), buyer))
        val current = order.readReply(plan)
        bot.accept(wrapMessage(seller, declaration, operator.pub()))
        assertEquals(EscrowPhase.FUNDED, bot.csvOrders().single().phase)
        val journal = object : NonceJournal {
            override suspend fun insert(binding: String, seed: ByteArray) = Unit
            override suspend fun take(binding: String): ByteArray = error("Seller must not consume buyer nonce")
        }
        val offer = runBlocking { journal.prepare(order, current, plan, buyer.pub()) }.message(order)
        assertFails { order.signFulfillment(current, plan, offer, seller) }
        assertFalse(offer.content.contains("\"Commands\""))
        assertTrue(offer.content.contains("\"PayoutSat\""))
        assertTrue(offer.content.contains("\"escrow.fund\""))
        assertFalse(offer.content.contains("SellerSat"))
        assertTrue(offer.content.contains(preview.unsignedTx))
        assertTrue(offer.content.contains(preview.psbt))
        val changed = offer.copy(content = offer.content.replace(preview.unsignedTx, "00"))
        val altered = EventFactory.createUnsignedEvent(buyer.pub(), 14, changed.content, {
            offer.tags.forEach { (name, value) -> raw(name, value) }
        })
        assertFails { bot.accept(wrapMessage(buyer, altered, operator.pub())) }
        bot.accept(wrapMessage(buyer, offer, operator.pub()))
        bot = load()
        fun latest() = assertNotNull(handleKind1059EventFull(bot.outbox().last { it.tags.single()[1] == seller.pub() },
            seller))
        val ready = latest()
        val verified = order.readReply(ready)
        assertEquals(offer.id, verified.validation?.reference)
        assertTrue(ready.content.contains("\"Status\": \"ready\""))
        assertTrue(ready.content.contains("\"PartialSignatures\": 0"))
        assertTrue(ready.content.contains("\"/fulfilled\""))
        val signed = order.signFulfillment(verified, ready, offer, seller)
        val contribution = signed.message(order)
        assertTrue(contribution.content.contains("\"InitiatorNonce\""))
        assertFalse(contribution.content.contains("\"Commands\""))
        val invalid = signed.copy(partialSig = "00".repeat(32)).message(order)
        assertFails { bot.accept(wrapMessage(seller, invalid, operator.pub())) }
        assertEquals(EscrowPhase.FUNDED, bot.csvOrders().single().phase)
        repeat(2) { bot.accept(wrapMessage(seller, contribution, operator.pub())) }
        assertEquals(EscrowPhase.FULFILLED, bot.csvOrders().single().phase)
        assertEquals(contribution.id, order.readReply(latest()).validation?.reference)
        assertTrue(latest().content.contains("\"CounterpartySignature\": \"verified\""))
        assertTrue(latest().content.contains("\"PartialSignatures\": 1"))
        val command = EscrowCommand.create(EscrowAction.RELEASE, id, preview.revision + 1)
        val release = command.chatMessage(buyer.pub(), operator.pub(), seller.pub(), "/release")
        val self = checkNotNull(handleKind1059EventFull(wrapMessage(buyer, release, buyer.pub()), buyer))
        assertEquals("/release", self.content)
        assertEquals(release.id, self.id)
        bot.accept(wrapMessage(buyer, release, operator.pub()))
        val count = bot.outbox().size
        bot.accept(wrapMessage(buyer, release, operator.pub()))
        assertEquals(count, bot.outbox().size)
        for (party in listOf(buyer, seller)) {
            val replies = bot.outbox().filter { it.tags.single()[1] == party.pub() }
                .map { assertNotNull(handleKind1059EventFull(it, party)) }
            assertTrue(replies.none { it.content.contains("escrow.proposal") })
            assertEquals(EscrowPhase.RELEASE_REQUESTED, order.readReply(replies.last()).phase)
        }
    }

    @Test
    fun agentOrderPinsContractAcrossReplayMonitoringAndLocalDiagnostics() = testApplication {
        // Replaying a v1 order must still deliver the separate mediator proposal.
        val fresh = OrderRequest.create(buyer.pub(), operator.pub(), listing, agent = true).rumor
        val legacy = EventFactory.createUnsignedEvent(buyer.pub(), 14, fresh.content, {
            fresh.tags.dropLast(1).forEach { (name, value) -> raw(name, value) }
            raw("localpleb-escrow-init-v1", fresh.tags.last().last())
        })
        val agent = OrderRequest.parse(legacy, operator.pub())
        val wrap = wrapMessage(buyer, agent.rumor, operator.pub())
        assertFails { OperatorInbox(operator, path).accept(wrap) }
        val local = OperatorInbox(operator, path, network = true, localAgents = true)
        local.accept(wrap)
        val id = agent.orderId
        val quote = assertNotNull(agent.agentEscrow).quote(id, agent.order.sats)
        for (key in listOf(buyer, seller, operator)) {
            val copy = local.outbox().single { it.tags.single()[1] == key.pub() }
            assertEquals(quote, agent.readReply(assertNotNull(handleKind1059EventFull(copy, key))).quote)
        }
        val substitute = fixtureContract(id).quote(id, agent.order.sats)
        assertFails { agent.readReply(agent.reply(OrderUpdate(1, substitute, null))) }
        val replay = OperatorInbox(operator, path, network = true, localAgents = true)
        val addresses = assertNotNull(replay.findOrder(id)?.agentAddresses)
        assertEquals(quote.address, addresses.escrow)
        assertEquals(agent.agentAddresses, addresses)
        replay.accept(wrap)
        assertEquals(3, replay.outbox().size)
        assertTrue(replay.csvOrders().single().row().split(',').contains(quote.address))
        val receipt = RegtestReceipt("dc".repeat(32), 1, 1, false, 10)
        replay.refresh { contract, sats ->
            assertEquals(quote, contract.quote(id, sats))
            receipt
        }
        val (latest, preview) = replay.outbox().filter { it.tags.single()[1] == buyer.pub() }.takeLast(2)
        assertEquals(receipt, agent.readReply(assertNotNull(handleKind1059EventFull(latest, buyer))).receipt)
        val funded = agent.readReply(assertNotNull(handleKind1059EventFull(latest, buyer)))
        assertEquals(EscrowPhase.FUNDED, funded.phase)
        val proposal = agent.readRelease(funded, assertNotNull(handleKind1059EventFull(preview, buyer)))
        assertEquals(addresses.seller, proposal.destination)
        application { botRoutes(replay) { _, _ -> receipt } }
        val result = client.get("/v1/regtest/$id/2400/quote")
        assertEquals(quote, Json.decodeFromString<RegtestQuote>(result.bodyAsText()))
        assertEquals(HttpStatusCode.NotFound, client.get("/v1/regtest/$id/2401/quote").status)
    }

    @Test
    fun encryptedRelayDeliversSameContractToBothOfflineParticipants() = testApplication {
        val inbox = OperatorInbox(operator, path)
        application { operatorRelay(inbox) }
        val transport = createClient { install(WebSockets) }
        val wrap = wrapMessage(buyer, request.rumor, operator.pub())
        transport.webSocket("/relay") {
            send("""["EVENT",${Json.encodeToString(wrap)}]""")
            assertTrue((incoming.receive() as Frame.Text).readText().contains(""","${wrap.id}",true"""))
        }
        val received = mutableListOf<NostrEnvelope>()
        for (participant in listOf(buyer, seller)) {
            transport.webSocket("/relay") {
                send("""["REQ","sub",{"kinds":[1059],"#p":["${participant.pub()}"]}]""")
                val data = Json.parseToJsonElement((incoming.receive() as Frame.Text).readText()).jsonArray
                val event = Json.decodeFromJsonElement<NostrEnvelope>(data[2])
                received += assertNotNull(handleKind1059EventFull(event, participant))
                assertEquals("""["EOSE","sub"]""", (incoming.receive() as Frame.Text).readText())
            }
        }
        assertEquals(received.first(), received.last())
        val quote = request.readReply(received.first()).quote
        assertEquals(2400L, quote.amountSat)
        assertEquals(fixtureContract(request.orderId).address, quote.address)
        assertFalse(Files.readString(path).contains(quote.address))
        assertFalse(Files.readString(path).contains(request.title))
    }

    @Test
    fun privateCsvBackfillsAndReplacesOneRowPerOrder() {
        val mailbox = OperatorInbox(operator, path)
        val wrap = wrapMessage(buyer, request.rumor, operator.pub())
        mailbox.accept(wrap)
        val csvPath = path.resolveSibling("orders.csv").also { it.toFile().deleteOnExit() }
        val csv = OrderCsv(csvPath)
        val restarted = OperatorInbox(operator, path)
        fun row(): Map<String, String> {
            csv.update(restarted.csvOrders())
            val lines = Files.readAllLines(csvPath)
            assertEquals(2, lines.size)
            val columns = lines.first().split(',')
            val values = lines.last().split(',')
            assertEquals(columns.size, values.size)
            return columns.zip(values).toMap()
        }
        val first = row()
        assertEquals("rw-------", PosixFilePermissions.toString(Files.getPosixFilePermissions(csvPath)))
        assertEquals("AWAITING_FUNDING", first["status"])
        assertEquals(request.orderId, first["order_id"])
        assertEquals(listing.id, first["product_event_id"])
        assertEquals("2400", first["amount_sat"])
        assertEquals("", first["funding_txid"])
        assertFalse(Files.readString(csvPath).contains(request.title))
        val encoded = Base64.getDecoder().decode(first.getValue("encrypted_request_base64"))
        val restored = Json.decodeFromString<NostrEnvelope>(encoded.decodeToString())
        assertEquals(request.rumor.id, handleKind1059EventFull(restored, operator)?.id)
        val receipt = RegtestReceipt("ab".repeat(32), 2, 1, false, 10)
        restarted.refresh { _, _ -> receipt }
        val funded = row()
        assertEquals("FUNDED", funded["status"])
        assertEquals(receipt.txid, funded["funding_txid"])
        assertEquals("2", funded["funding_vout"])
        restarted.refresh { _, _ -> null }
        val missing = row()
        assertEquals("OUTPUT_MISSING", missing["status"])
        assertEquals("", missing["funding_txid"])
    }

    @Test
    fun restartRewrapFundingAndRollbackOnlyPublishStateChanges() {
        val mailbox = OperatorInbox(operator, path)
        mailbox.accept(wrapMessage(buyer, request.rumor, operator.pub()))
        val restarted = OperatorInbox(operator, path)
        restarted.accept(wrapMessage(buyer, request.rumor, operator.pub()))
        assertEquals(4, restarted.events.value.size)
        assertFails { OperatorInbox(seller, path) }
        val payment = RegtestReceipt("cd".repeat(32), 1, 1, false, 102)
        restarted.refresh { _, _ -> payment }
        restarted.refresh { _, _ -> payment.copy(confirmations = 2) }
        val recovered = OperatorInbox(operator, path)
        recovered.refresh { _, _ -> payment }
        recovered.refresh { _, _ -> null }
        val updates = recovered.events.value.filter { it.tags.single()[1] == buyer.pub() }.map {
            request.readReply(assertNotNull(handleKind1059EventFull(it, buyer)))
        }
        assertEquals(listOf(1L, 2L, 3L), updates.map { it.revision })
        assertEquals(listOf(null, payment, null), updates.map { it.receipt })
        assertEquals(1, updates.map { it.quote.address }.distinct().size)
    }

    @Test
    fun historyRecoversOlderPagesOverlappingSecondsAndDuplicateWraps() = runBlocking {
        val original = wrapMessage(buyer, request.rumor, operator.pub())
        val history = List(620) {
            original.copy(id = it.toString(), createdAt = if (it in 100..380) 520L else 620L - it)
        }
        val received = mutableSetOf<String>()
        var calls = 0
        recoverPages(operator.pub(), { page -> received.addAll(page.map { it.id }) }) { filter ->
            calls++
            history.filter { it.createdAt <= (filter.until ?: Long.MAX_VALUE) }.take(requireNotNull(filter.limit))
        }
        assertEquals(620, received.size)
        assertTrue(calls in 4..9)
        val mailbox = OperatorInbox(operator, path, network = true)
        mailbox.replayHistory(listOf(original.copy(sig = null), original, original))
        assertEquals(1, mailbox.csvOrders().size)
        assertEquals(3, mailbox.outbox().size)
    }

    @Test
    fun liveOperatorResubscribesAfterRelayRestart() = runBlocking {
        val nak = System.getenv("NAK_BIN")
        assumeTrue(!nak.isNullOrBlank())
        PrivateV6Relay(requireNotNull(nak)).use { server ->
            server.seed(emptyList())
            val transport = NostrRelayRepositoryImpl(NostrDataSource(HttpClient(CIO) { install(WebSockets) }))
            val endpoint = "wss://inbox.example"
            val subscriptions = Channel<Unit>(Channel.UNLIMITED)
            // Route the signed test endpoint to a random loopback port, never the developer's relay.
            val relay = object : NostrRelayRepository by transport {
                override suspend fun fetchPage(relay: String, filter: Filter): List<NostrEnvelope>? {
                    assertEquals(endpoint, relay)
                    return transport.fetchPage(server.url, filter)
                }
                override suspend fun fetchEventsTillEose(
                    relayUrls: List<String>, filters: List<Filter>, timeoutMs: Long, frameTimeoutMs: Long?
                ) = transport.fetchEventsTillEose(listOf(server.url), filters, timeoutMs, frameTimeoutMs)
                override suspend fun subscribeToEvents(relayUrls: List<String>, filters: List<Filter>) =
                    transport.subscribeToEvents(listOf(server.url), filters).onEach {
                        if (it is EoseMessage) subscriptions.send(Unit)
                    }
                override suspend fun publishEventWithStatus(
                    relayUrls: List<String>, event: NostrEnvelope, timeoutMs: Long
                ): Map<String, PublicationResult> {
                    assertEquals(listOf(endpoint), relayUrls)
                    return mapOf(endpoint to transport.publishEventWithStatus(listOf(server.url), event, timeoutMs)
                        .getValue(server.url))
                }
            }
            suspend fun announce(key: PrivateKey) {
                val signed = EventFactory.createSignedEvent(key.pub(), 10050, "", { raw("relay", endpoint) }) {
                    signHashSchnorr(it, key)
                }
                assertTrue(transport.publishEvent(listOf(server.url), signed).getValue(server.url))
            }
            val inbox = OperatorInbox(operator, path, network = true, localAgents = true, lookup = { _, _ -> null })
            val bot = NostrOperator(inbox, relay, listOf(endpoint))
            val listener = launch {
                announce(operator)
                bot.listen()
            }
            try {
                withTimeout(30_000) {
                    subscriptions.receive()
                    val init = wrapMessage(buyer, request.rumor, operator.pub())
                    server.publish(init)
                    inbox.events.first { inbox.findOrder(request.orderId) != null }
                    val pending = inbox.outbox()
                    assertEquals(3, pending.size)
                    val copy = pending.single { it.tags.single()[1] == seller.pub() }
                    server.disconnect()
                    assertFalse(runCatching { bot.deliver(copy) }.getOrDefault(false))
                    assertEquals(pending, inbox.outbox())
                    server.reconnect()
                    announce(seller)
                    subscriptions.receive()
                    server.publish(init)
                    val status = EscrowCommand.create(EscrowAction.STATUS, request, 1)
                    val query = wrapMessage(buyer, status.message(buyer.pub(), operator.pub()), operator.pub())
                    server.publish(query)
                    inbox.events.first { inbox.contains(query.id) }
                    assertEquals(1, inbox.csvOrders().size)
                    assertTrue(bot.deliver(copy))
                    assertEquals(copy.id, server.receive(seller.pub(), copy.id).id)
                    assertEquals(3, inbox.outbox().size)
                    assertEquals(pending - copy, inbox.outbox().filter { it in pending })
                }
            } finally {
                listener.cancelAndJoin()
                transport.close()
            }
        }
    }

    @Test
    fun relayClientUsesSignedRecipientInboxesAndResumesOnlyMissingCopies() = runBlocking {
        val requestWrap = wrapMessage(buyer, request.rumor, operator.pub())
        val addresses = mapOf(operator to "wss://operator.example", buyer to "wss://buyer.example",
            seller to "wss://seller.example")
        val lists = addresses.map { (key, url) ->
            EventFactory.createSignedEvent(key.pub(), 10050, "", { raw("relay", url) }) { signHashSchnorr(it, key) }
        }
        val delivered = mutableListOf<String>()
        val writes = mutableListOf<Long>()
        val relay = object : NostrRelayRepository {
            override suspend fun fetchPage(relay: String, filter: Filter) = lists
            override suspend fun subscribeToEvents(relayUrls: List<String>, filters: List<Filter>) =
                flowOf(EventMessage(requestWrap, relayUrls.single())).also {
                    assertEquals(listOf(addresses[operator]), relayUrls)
                    assertEquals(listOf(operator.pub()), filters.single().p)
                    assertEquals(listOf(1059), filters.single().kinds)
                }
            override suspend fun publishEventWithStatus(
                relayUrls: List<String>, event: NostrEnvelope, timeoutMs: Long
            ): Map<String, PublicationResult> {
                val recipient = addresses.keys.single { it.pub() == event.tags.single()[1] }
                assertEquals(addresses[recipient], relayUrls.single())
                writes += System.nanoTime()
                val rumor = assertNotNull(handleKind1059EventFull(event, recipient))
                assertEquals(request.orderId, request.readReply(rumor).quote.reference)
                val status = if (recipient == seller && event.id !in delivered) PublicationStatus.FAILED
                    else PublicationStatus.SUCCESS
                delivered += event.id
                return mapOf(relayUrls.single() to PublicationResult(status))
            }
            override suspend fun publishEvent(relayUrls: List<String>, event: NostrEnvelope, timeoutMs: Long) =
                error("Unexpected direct publication")
            override suspend fun fetchEventsTillEose(
                relayUrls: List<String>, filters: List<Filter>, timeoutMs: Long, frameTimeoutMs: Long?
            ) = flowOf(requestWrap)
            override fun close() = Unit
        }
        val inbox = OperatorInbox(operator, path, network = true)
        val discovery = listOf("wss://discovery.example")
        val bot = NostrOperator(inbox, relay, discovery)
        assertTrue(bot.listen())
        inbox.outbox().forEach { bot.deliver(it) }
        assertTrue(writes.zipWithNext().all { (previous, next) -> next - previous >= 5_000_000_000L })
        val restarted = OperatorInbox(operator, path, network = true)
        val resumed = NostrOperator(restarted, relay, discovery)
        assertTrue(resumed.listen())
        val missing = restarted.outbox().single()
        assertEquals(seller.pub(), missing.tags.single()[1])
        assertTrue(resumed.deliver(missing))
        assertTrue(restarted.outbox().isEmpty())
        assertEquals(4, delivered.size)
        assertEquals(3, delivered.distinct().size)
    }

    @Test
    fun wrongSenderListingOrSignatureNeverCreatesOrder() {
        val mailbox = OperatorInbox(operator, path)
        val wrap = wrapMessage(buyer, request.rumor, operator.pub())
        assertFails { mailbox.accept(wrap.copy(sig = null)) }
        assertFails { mailbox.accept(wrapMessage(seller, request.rumor, operator.pub())) }
        assertFails { OrderRequest.create(buyer.pub(), operator.pub(), listing.copy(content = "changed")) }
        assertTrue(mailbox.events.value.isEmpty())
    }
}
