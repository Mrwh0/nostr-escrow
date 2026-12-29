package com.localpleb.server

import com.localpleb.shared.crypto.generateRandomKeyPair
import com.localpleb.shared.crypto.secp.PrivateKey
import com.localpleb.shared.crypto.signHashSchnorr
import com.localpleb.shared.data.repository.NostrRelayRepositoryImpl
import com.localpleb.shared.escrow.EscrowAction
import com.localpleb.shared.escrow.EscrowCommand
import com.localpleb.shared.escrow.NonceJournal
import com.localpleb.shared.escrow.OrderRequest
import com.localpleb.shared.escrow.orderReference
import com.localpleb.shared.escrow.SigningRequest
import com.localpleb.shared.escrow.initiate
import com.localpleb.shared.escrow.refundConsent
import com.localpleb.shared.escrow.release
import com.localpleb.shared.escrow.signFulfillment
import com.localpleb.shared.nostr.EventFactory
import com.localpleb.shared.nostr.NostrDataSource
import com.localpleb.shared.nostr.REPUTATION_KIND
import com.localpleb.shared.nostr.Reputation
import com.localpleb.shared.nostr.latestAssertions
import com.localpleb.shared.nostr.models.Filter
import com.localpleb.shared.nostr.models.NostrEnvelope
import com.localpleb.shared.nostr.nip17.handleKind1059EventFull
import com.localpleb.shared.nostr.nip17.wrapMessage
import fr.acinq.bitcoin.DeterministicWallet
import fr.acinq.bitcoin.MnemonicCode
import io.ktor.client.HttpClient
import io.ktor.client.engine.cio.CIO
import io.ktor.client.plugins.websocket.WebSockets
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardOpenOption
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Clock

/** Test clients only. OperatorInbox receives signed listings and gift wraps, never seller credentials. */
internal class RatingPilot(
    private val core: RegtestMonitor, private val miner: String, private val socket: Path,
    private val operator: PrivateKey, private val buyer: PrivateKey, private val original: PrivateKey,
    private val command: (Array<out String>) -> String
) {
    private fun PrivateKey.pub() = xOnlyPublicKey().value.toHexString()
    private fun rpc(vararg args: String) = command(args)
    private fun block(count: Int) = rpc("generatetoaddress", count.toString(), miner)
    private fun listing(key: PrivateKey) = EventFactory.createSignedEvent(key.pub(), 30018,
        """{"id":"tea","stall_id":"shop","name":"Tea","price":100000,"currency":"SAT"}"""
    ) { signHashSchnorr(it, key) }

    private fun clients(fixture: Path?): Map<PrivateKey, List<NostrEnvelope>> {
        if (fixture == null) return List(4) { generateRandomKeyPair().first }.associateWith { listOf(listing(it)) }
        require(fixture.fileName.toString() == "ratings-market")
        val products = Files.readAllLines(fixture.resolve("events.jsonl")).map { Json.decodeFromString<NostrEnvelope>(it) }
            .filter { it.kind == 30018 }.groupBy { it.pubkey }
        require(products.size == 20 && products.values.all { events ->
            events.size == 10 && events.all { listOf("t", "ratings-test") in it.tags }
        })
        val actors = Json.parseToJsonElement(Files.readString(fixture.resolve("identities.json"))).jsonArray
        return actors.associate { actor ->
            val phrase = actor.jsonObject.getValue("words").jsonPrimitive.content.split(" ")
            MnemonicCode.validate(phrase)
            val seed = MnemonicCode.toSeed(phrase, "")
            val key = try {
                PrivateKey(DeterministicWallet.generate(seed).derivePrivateKey("m/44'/1237'/0'/0/0")
                    .privateKey.value.toByteArray())
            } finally {
                seed.fill(0)
            }
            key to products.getValue(key.pub())
        }.also { require(it.keys.map { key -> key.pub() }.toSet() == products.keys) }
    }

    suspend fun run(market: PrivateV6Relay, fixture: Path?) {
        val actors = clients(fixture)
        val issuer = operator.pub()
        val relay = NostrRelayRepositoryImpl(NostrDataSource(HttpClient(CIO) { install(WebSockets) }))
        val seeds = mutableMapOf<String, ByteArray>()
        val journal = object : NonceJournal {
            override suspend fun insert(binding: String, seed: ByteArray) {
                check(seeds.put(binding, seed.copyOf()) == null)
            }
            override suspend fun take(binding: String) = checkNotNull(seeds.remove(binding))
        }
        try {
            if (fixture != null) {
                require(issuer == Files.readString(fixture.resolve("demo-issuer.pub")).trim())
                require(actors.keys.none { it.pub() == issuer })
            }
            val catalog = RehearsalCatalog(buyer.pub(), original.pub(), operator.pub(), listOf(listing(original)),
                regtestSellers = actors.mapKeys { it.key.pub() })
            fun open() = OperatorInbox(operator, socket.resolve("unused.json"), network = true, localAgents = true,
                settlement = core::settle, lookup = core::receipt, admission = catalog,
                encrypted = EncryptedOrders(socket, socket.resolve(".env")))
            var bot = open()
            fun send(key: PrivateKey, message: NostrEnvelope) = bot.accept(wrapMessage(key, message, operator.pub()))
            fun latest(order: OrderRequest) = bot.outbox().asReversed().firstNotNullOf { wrap ->
                if (wrap.tags.single()[1] != buyer.pub()) null
                else handleKind1059EventFull(wrap, buyer)?.takeIf { listOf("e", order.rumor.id) in it.tags }
            }
            val sellers = actors.keys.toList()
            suspend fun order(key: PrivateKey): OrderRequest {
                val draft = OrderRequest.create(buyer.pub(), operator.pub(), actors.getValue(key).first(), true)
                val request = journal.initiate(draft, true)
                send(buyer, request.rumor)
                return request
            }
            // The last seller remains unrated. Replay the full scenario, not a delta.
            val extra = if (fixture == null) 0 else System.getenv("LOCALPLEB_RATING_EXTRA")?.toInt() ?: 0
            require(extra in 0..10)
            val repeatSellers = listOf(sellers[sellers.lastIndex - 1], sellers.first(), sellers[1], sellers[2])
            val participants = sellers.dropLast(2) + List(extra) { repeatSellers[it % repeatSellers.size] }
            val payouts = participants.map { it to order(it) }
            val refund = order(sellers[1])
            val disputed = listOf(sellers.first(), sellers[sellers.lastIndex - 1]).map { order(it) }
            // Fund distinct outpoints together, without chaining unconfirmed wallet change.
            val orders = payouts.map { it.second } + refund + disputed
            val deposits = buildJsonObject {
                orders.forEach { put(it.contract().address, it.order.sats.toBigDecimal().movePointLeft(8).toPlainString()) }
            }
            check(deposits.size == orders.size)
            rpc("sendmany", "", deposits.toString())
            block(1)
            bot.refresh(core)
            for ((key, request) in payouts) {
                val ready = latest(request)
                val signed = request.signFulfillment(request.readReply(ready), ready, request.rumor, key).message(request)
                send(key, signed)
                val release = journal.release(request, latest(request), signed, buyer).message(request)
                send(buyer, release)
                send(buyer, release)
            }
            val ready = latest(refund)
            send(sellers[1], SigningRequest(refund, refund.readReply(ready), ready, refund.rumor, refund = true)
                .refundConsent(sellers[1].pub()))
            for (request in disputed) {
                val command = EscrowCommand.create(EscrowAction.DISPUTE, request,
                    request.readReply(latest(request)).revision)
                send(buyer, command.chatMessage(buyer.pub(), operator.pub(), request.counterparty, "/dispute"))
                send(buyer, EventFactory.createUnsignedEvent(buyer.pub(), request.rumor.kind, "/evidence Test order", {
                    request.members.forEach { p(it) }
                    orderReference(request)
                    raw("localpleb-regtest-chat", "v1")
                    subject(checkNotNull(request.listing).id)
                }))
            }
            bot.refresh(core)
            assertTrue(checkNotNull(bot.settlements).isEmpty())
            block(143)
            bot.refresh(core)
            for (request in disputed) {
                val id = request.orderId
                bot.award(id, true, bot.review(id, true).token, "Disposable Regtest dispute")
            }
            for (request in disputed + refund) {
                val decision = latest(request)
                val resolution = checkNotNull(request.readReply(decision).resolution)
                send(buyer, resolution.claim(request, decision, buyer).message(request))
            }
            bot.refresh(core)
            var now = Clock.System.now().epochSeconds - 10
            suspend fun verify(final: Boolean): List<NostrEnvelope> {
                val confirmed = checkNotNull(bot.settlements)
                assertEquals(payouts.size + if (final) 3 else 0, confirmed.size)
                val expected = participants.groupingBy { it.pub() }.eachCount().mapValues { Reputation(it.value) }.toMutableMap()
                expected[buyer.pub()] = Reputation(payouts.size + if (final) 1 else 0)
                if (final) {
                    for (key in listOf(sellers.first(), sellers[sellers.lastIndex - 1])) {
                        expected[key.pub()] = (expected[key.pub()] ?: Reputation()).copy(negative = 1)
                    }
                    val agreed = sellers[1].pub()
                    expected[agreed] = Reputation(expected.getValue(agreed).positive + 1)
                }
                val publisher = bot.ratingPublisher(relay, market.port)
                assertTrue(publisher.sync(confirmed, ++now))
                val events = checkNotNull(relay.fetchPage(market.url,
                    Filter(kinds = listOf(REPUTATION_KIND), authors = listOf(issuer))))
                val assertions = latestAssertions(events, issuer, now)
                assertEquals(expected, assertions.mapValues { it.value.score }.filterValues { it.rank != null })
                return assertions.values.map { it.event }
            }
            verify(false)
            block(1)
            val tip = rpc("getbestblockhash")
            bot.refresh(core)
            verify(true)
            rpc("invalidateblock", tip)
            bot = open()
            bot.reconcile(core)
            bot.refresh(core)
            verify(false)
            rpc("reconsiderblock", tip)
            bot.refresh(core)
            val events = verify(true)
            assertEquals(events.map { it.id }.toSet(), verify(true).map { it.id }.toSet())
            if (fixture != null) {
                val approved = latestAssertions(events, issuer, now).filterKeys { it in catalog.regtestSellers }
                assertEquals(actors.size - 1, approved.size)
                Files.write(fixture.resolve("scores-$issuer-$now.jsonl"),
                    approved.values.map { Json.encodeToString(it.event.copy(relayUrl = null)) },
                    StandardOpenOption.CREATE_NEW)
            }
        } finally {
            relay.close()
            seeds.values.forEach { it.fill(0) }
            actors.keys.forEach { it.value.fill(0) }
        }
    }
}
