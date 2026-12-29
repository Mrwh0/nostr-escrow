package com.localpleb.server

import com.localpleb.shared.crypto.SecureSigner
import com.localpleb.shared.crypto.generateRandomKeyPair
import com.localpleb.shared.crypto.signHashSchnorr
import com.localpleb.shared.data.repository.NostrRelayRepositoryImpl
import com.localpleb.shared.domain.repository.NostrRelayRepository
import com.localpleb.shared.nostr.NostrDataSource
import com.localpleb.shared.nostr.REPUTATION_KIND
import com.localpleb.shared.nostr.REPUTATION_LIFETIME
import com.localpleb.shared.nostr.Reputation
import com.localpleb.shared.nostr.latestAssertions
import com.localpleb.shared.nostr.models.EoseMessage
import com.localpleb.shared.nostr.models.EventMessage
import com.localpleb.shared.nostr.models.Filter
import com.localpleb.shared.nostr.models.NostrEnvelope
import com.localpleb.shared.nostr.models.RelayMessage
import io.ktor.client.HttpClient
import io.ktor.client.engine.cio.CIO
import io.ktor.client.plugins.websocket.WebSockets
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.runBlocking
import org.junit.Assume.assumeTrue
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Clock

class ReputationTest {
    private val buyer = "aa".repeat(32)
    private val seller = "bb".repeat(32)
    private val key = generateRandomKeyPair().first
    private val issuer = SecureSigner(key.xOnlyPublicKey().value.toHexString()) { signHashSchnorr(it, key) }
    private val cooperative = RatedSettlement(issuer.pubKeyHex, buyer, seller, false, false, "funding:0")
    private val markets = listOf("wss://market.example", "wss://mirror.example")

    private fun losses(count: Int) = (1..count).associate { index ->
        val trader = index.toString(16).padStart(64, '0')
        trader to cooperative.copy(counterparty = trader, mediated = true, refund = true, outpoint = "test:$index")
    }

    @Test
    fun publishAcrossOneHundredTradersAndRetainPagedWithdrawals() = runBlocking {
        val transport = NostrRelayRepositoryImpl(NostrDataSource(HttpClient(CIO) { install(WebSockets) }))
        val history = mutableMapOf<String, NostrEnvelope>()
        val orders = losses(101)
        val relay = object : NostrRelayRepository by transport {
            override suspend fun fetchPage(relay: String, filter: Filter) = history.values
                .filter { it.createdAt <= (filter.until ?: Long.MAX_VALUE) }
                .sortedByDescending { it.createdAt }.take(requireNotNull(filter.limit))

            override suspend fun publishEvent(relayUrls: List<String>, event: NostrEnvelope, timeoutMs: Long): Map<String, Boolean> {
                val subject = event.tags.single { it.first() == "d" }.last()
                assertNull(history.put(subject, event), "Unexpected replacement for $subject")
                return relayUrls.associateWith { true }
            }
        }
        try {
            val now = Clock.System.now().epochSeconds
            assertTrue(ReputationPublisher(issuer, relay).sync(orders, now))
            assertEquals(orders.keys, history.keys)
            assertTrue(history.values.groupingBy { it.createdAt }.eachCount().values.all { it < 100 })
            // More than ten pages, with timestamps spanning consecutive page boundaries.
            losses(1_101).keys.drop(101).forEachIndexed { index, trader ->
                history[trader] = Reputation().sign(trader, now - 1 - index / 17, issuer)
            }
            assertTrue(ReputationPublisher(issuer, relay).sync(orders, Clock.System.now().epochSeconds))
            assertEquals(1_101, history.size)
        } finally {
            transport.close()
        }
    }

    @Test
    fun incompleteHistoryNeverPublishesEvenWhenAnotherMarketIsComplete() = runBlocking {
        val transport = NostrRelayRepositoryImpl(NostrDataSource(HttpClient(CIO) { install(WebSockets) }))
        val history = losses(101).keys.mapIndexed { i, key -> Reputation(1).sign(key, if (i == 0) 51 else 50, issuer) }
        var secondPage: List<NostrEnvelope>? = null
        var eose = false
        var expanded = history.drop(1)
        val relay = object : NostrRelayRepository by transport {
            override suspend fun fetchPage(relay: String, filter: Filter): List<NostrEnvelope>? {
                if (relay == markets.first()) return emptyList()
                return when (filter.until) {
                    null -> history.take(100)
                    50L -> secondPage
                    49L -> emptyList()
                    else -> error("Unexpected cursor")
                }
            }

            override suspend fun subscribeToEvents(relayUrls: List<String>, filters: List<Filter>) = flow<RelayMessage> {
                assertEquals(listOf(markets.last()), relayUrls)
                for (event in expanded) emit(EventMessage(event, markets.last()))
                if (eose) emit(EoseMessage(markets.last(), "ratings"))
            }

            override suspend fun publishEvent(relayUrls: List<String>, event: NostrEnvelope, timeoutMs: Long) =
                error("Incomplete reads must not trigger any writes")
        }
        try {
            val publisher = ReputationPublisher.hosted(issuer, relay, markets)
            assertFalse(publisher.sync(emptyMap(), 60)) // Timeout on the second page.
            secondPage = emptyList()
            assertFalse(publisher.sync(emptyMap(), 60)) // Missing the inclusive boundary.
            secondPage = history.drop(1)
            assertFalse(publisher.sync(emptyMap(), 60)) // Missing EOSE on the expanded read.
            eose = true
            expanded = expanded.dropLast(1)
            assertFalse(publisher.sync(emptyMap(), 60)) // EOSE with a known event missing.
            expanded = losses(600).keys.map { Reputation(1).sign(it, 50, issuer) }
            secondPage = expanded.take(100)
            assertFalse(publisher.sync(emptyMap(), 60)) // A saturated second is not proof of completeness.
        } finally {
            transport.close()
        }
    }

    @Test
    fun denseIssuerHistoryReconcilesOlderWithdrawalsAndRestartsOnDisposableRelay() = runBlocking {
        val nak = System.getenv("NAK_BIN")
        assumeTrue(System.getenv("LOCALPLEB_CORE_TEST") == "1" && !nak.isNullOrBlank())
        PrivateV6Relay(requireNotNull(nak)).use { market ->
            market.seed(emptyList())
            val transport = NostrRelayRepositoryImpl(NostrDataSource(HttpClient(CIO) { install(WebSockets) }))
            val writes = mutableListOf<NostrEnvelope>()
            val relay = object : NostrRelayRepository by transport {
                override suspend fun publishEvent(relayUrls: List<String>, event: NostrEnvelope, timeoutMs: Long): Map<String, Boolean> {
                    writes += event
                    return transport.publishEvent(relayUrls, event, timeoutMs)
                }
            }
            try {
                val now = Clock.System.now().epochSeconds - 30
                val orders = losses(212)
                val keys = orders.keys.toList()
                val target = listOf(market.url)
                // A pre-upgrade batch larger than a live frame budget, plus one older score.
                for ((index, key) in keys.dropLast(1).withIndex()) {
                    val score = if (index == 1) Reputation() else Reputation(0, 1)
                    val event = score.sign(key, if (index == 0) now - 10 else now, issuer)
                    assertEquals(true, transport.publishEvent(target, event)[market.url])
                }
                val kept = orders - keys.take(3).toSet()
                fun publisher() = ReputationPublisher(issuer, relay, market.port)
                assertTrue(publisher().sync(kept, now + 5))
                assertEquals(3, writes.size)
                val changed = latestAssertions(writes, issuer.pubKeyHex, now + 10).mapValues { it.value.score }
                assertEquals(mapOf(keys[0] to Reputation(), keys[2] to Reputation(), keys.last() to Reputation(0, 1)), changed)
                assertTrue(publisher().sync(kept, now + 10))
                assertEquals(3, writes.size)
            } finally {
                transport.close()
            }
        }
    }

    @Test
    fun tenThousandSettlementsAreIdempotentAndWinnerExcluded() {
        val orders = (0 until 10_000).associate {
            it.toString() to cooperative.copy(mediated = it % 4 >= 2, refund = it % 2 == 1, outpoint = "funding:$it")
        }
        val scores = aggregate(orders)
        assertEquals(mapOf(buyer to Reputation(5000, 2500), seller to Reputation(5000, 2500)), scores)
        assertEquals(scores, aggregate(orders + orders))
        assertFailsWith<IllegalArgumentException> { aggregate(orders + ("duplicate" to cooperative)) }
        val reversed = aggregate(orders - "3")
        assertEquals(scores[buyer], reversed[buyer])
        assertEquals(Reputation(5000, 2499), reversed[seller])
    }

    @Test
    fun refuseWrongMarketsAndMediatorsBeforeAnyRequest() = runBlocking {
        val transport = NostrRelayRepositoryImpl(NostrDataSource(HttpClient(CIO) { install(WebSockets) }))
        val relay = object : NostrRelayRepository by transport {
            override suspend fun fetchPage(relay: String, filter: Filter): List<NostrEnvelope> =
                error("Unexpected request to $relay")
        }
        try {
            for (bad in listOf(HOSTED_INBOX, "ws://127.0.0.1:7777", "wss://market.example/inbox", markets.first())) {
                assertFailsWith<IllegalArgumentException> { ReputationPublisher.hosted(issuer, relay, markets + bad) }
            }
            val hosted = ReputationPublisher.hosted(issuer, relay, markets)
            assertFailsWith<IllegalArgumentException> {
                hosted.sync(mapOf("one" to cooperative.copy(mediator = "cc".repeat(32))), 50)
            }
            assertFailsWith<IllegalArgumentException> {
                hosted.sync(mapOf("one" to cooperative.copy(initiator = issuer.pubKeyHex)), 50)
            }
            Unit
        } finally {
            transport.close()
        }
    }

    @Test
    fun publicProfileRepairsOnlyMissingCopiesAndWithdrawsAcrossTwoDisposableMarkets() = runBlocking {
        val nak = System.getenv("NAK_BIN")
        assumeTrue(System.getenv("LOCALPLEB_CORE_TEST") == "1" && !nak.isNullOrBlank())
        PrivateV6Relay(requireNotNull(nak)).use { first ->
            first.seed(emptyList())
            PrivateV6Relay(nak).use { second ->
                second.seed(emptyList())
                verifyMarkets(markets.zip(listOf(first.url, second.url)).toMap())
            }
        }
    }

    private suspend fun verifyMarkets(urls: Map<String, String>) {
        val transport = NostrRelayRepositoryImpl(NostrDataSource(HttpClient(CIO) { install(WebSockets) }))
        val writes = mutableListOf<Pair<List<String>, NostrEnvelope>>()
        var missingRead = false
        val relay = object : NostrRelayRepository by transport {
            override suspend fun fetchPage(relay: String, filter: Filter): List<NostrEnvelope>? {
                if (missingRead && relay == markets.last()) return null
                return transport.fetchPage(urls.getValue(relay), filter)
            }

            override suspend fun publishEvent(relayUrls: List<String>, event: NostrEnvelope, timeoutMs: Long): Map<String, Boolean> {
                assertNull(event.relayUrl)
                writes += relayUrls to event
                return relayUrls.associateWith { target ->
                    val url = urls.getValue(target)
                    !(writes.size == 1 && target == markets.last()) && transport.publishEvent(listOf(url), event)[url] == true
                }
            }
        }
        try {
            // Synthetic public-format case only; both logical WSS roots map to fresh loopback relays.
            val loss = cooperative.copy(mediated = true, refund = true, outpoint = "fixture:2")
            val confirmed = mapOf("private order" to loss)
            val now = Clock.System.now().epochSeconds - 10
            fun publisher() = ReputationPublisher.hosted(issuer, relay, markets)
            assertFalse(publisher().sync(confirmed, now))
            val initial = writes.single().second
            assertEquals(markets, writes.single().first)
            assertEquals("", initial.content)
            assertEquals(listOf(listOf("d", seller), listOf("rank", "0"), listOf("localpleb_policy", "cooperation-v1"),
                listOf("localpleb_positive", "0"), listOf("localpleb_negative", "1"),
                listOf("localpleb_trades", "1")), initial.tags)
            val restarted = publisher()
            assertTrue(restarted.sync(confirmed, now + 1))
            assertEquals(listOf(markets.last()) to initial, writes.last())
            assertTrue(restarted.sync(confirmed, now + 2))
            missingRead = true
            assertFalse(restarted.sync(emptyMap(), now + 3))
            assertEquals(2, writes.size)
            missingRead = false
            assertTrue(restarted.sync(emptyMap(), now + 4))
            assertEquals(markets, writes.last().first)
            val withdrawal = writes.last().second
            assertTrue(withdrawal.tags.none { it.first() == "rank" })
            for (url in urls.values) {
                val page = checkNotNull(transport.fetchPage(url, Filter(kinds = listOf(REPUTATION_KIND))))
                val latest = latestAssertions(page, issuer.pubKeyHex, now + 5).getValue(seller)
                assertEquals(Reputation(), latest.score)
                assertEquals(withdrawal.id, latest.event.id)
            }
            val combined = confirmed + (1..3).associate { "$it" to cooperative.copy(outpoint = "deposit:$it") }
            assertTrue(restarted.sync(combined, now + 5))
            assertTrue(publisher().sync(combined, now + 6))
            for (url in urls.values) {
                val page = checkNotNull(transport.fetchPage(url, Filter(kinds = listOf(REPUTATION_KIND))))
                val latest = latestAssertions(page, issuer.pubKeyHex, now + 6)
                assertEquals(Reputation(3, 1), latest.getValue(seller).score)
                assertEquals(75, latest.getValue(seller).score.rank)
                assertEquals(Reputation(3), latest.getValue(buyer).score)
                assertEquals(2, page.size)
            }
        } finally {
            transport.close()
        }
    }

    @Test
    fun retryRestartAndReorgOnDisposableRelay() {
        val nak = Path.of(System.getenv("NAK_BIN") ?: ".gradle/nak-v0.23.0")
        assumeTrue(System.getenv("LOCALPLEB_CORE_TEST") == "1" && Files.isExecutable(nak))
        PrivateV6Relay(nak.toString()).use { market ->
            runBlocking {
                market.seed(emptyList())
                verifyRelay(market.url)
            }
        }
    }

    private suspend fun verifyRelay(url: String) {
        // The test host also provides Apache5. Use the bot distribution's WebSocket engine.
        val transport = NostrRelayRepositoryImpl(NostrDataSource(HttpClient(CIO) { install(WebSockets) }))
        val writes = mutableListOf<NostrEnvelope>()
        val expected = "ws://127.0.0.1:7777"
        val relay = object : NostrRelayRepository by transport {
            override suspend fun fetchPage(relay: String, filter: Filter): List<NostrEnvelope>? {
                assertEquals(expected, relay)
                assertEquals(listOf(issuer.pubKeyHex), filter.authors)
                return transport.fetchPage(url, filter)
            }
            override suspend fun publishEvent(relayUrls: List<String>, event: NostrEnvelope, timeoutMs: Long) =
                mapOf(expected to run {
                    assertEquals(listOf(expected), relayUrls)
                    writes += event
                    writes.size > 1 && transport.publishEvent(listOf(url), event)[url] == true
                })
        }
        try {
            val now = Clock.System.now().epochSeconds - 10
            val publisher = ReputationPublisher(issuer, relay)
            val orders = mapOf("order" to cooperative.copy(mediated = true, refund = true))
            publisher.sync(orders, now)
            publisher.sync(orders, now + 1)
            assertEquals(2, writes.size)
            assertEquals(writes.first(), writes.last())
            val restarted = ReputationPublisher(issuer, relay)
            restarted.sync(orders, now + 2)
            assertEquals(2, writes.size)
            val filter = Filter(kinds = listOf(30382), authors = listOf(issuer.pubKeyHex))
            suspend fun scores() = latestAssertions(checkNotNull(transport.fetchPage(url, filter)),
                issuer.pubKeyHex, now + 5).mapValues { it.value.score }
            assertEquals(mapOf(seller to Reputation(0, 1)), scores())
            assertTrue(writes.none { it.toString().contains(buyer) || it.toString().contains("funding:0") })
            restarted.sync(emptyMap(), now + 3)
            assertEquals(mapOf(seller to Reputation()), scores())
            assertTrue(restarted.sync(emptyMap(), now + 3 + REPUTATION_LIFETIME / 2))
            assertEquals(4, writes.size)
            assertTrue(writes.none { event -> event.tags.any { it.first() == "localpleb_network" } })
        } finally {
            transport.close()
        }
    }
}
