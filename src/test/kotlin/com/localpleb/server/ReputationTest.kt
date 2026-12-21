package com.localpleb.server

import com.localpleb.shared.crypto.SecureSigner
import com.localpleb.shared.crypto.generateRandomKeyPair
import com.localpleb.shared.crypto.signHashSchnorr
import com.localpleb.shared.data.repository.NostrRelayRepositoryImpl
import com.localpleb.shared.domain.repository.NostrRelayRepository
import com.localpleb.shared.nostr.NostrDataSource
import com.localpleb.shared.nostr.Reputation
import com.localpleb.shared.nostr.latestAssertions
import com.localpleb.shared.nostr.models.Filter
import com.localpleb.shared.nostr.models.NostrEnvelope
import io.ktor.client.HttpClient
import io.ktor.client.engine.cio.CIO
import io.ktor.client.plugins.websocket.WebSockets
import kotlinx.coroutines.runBlocking
import org.junit.Assume.assumeTrue
import java.net.ServerSocket
import java.net.Socket
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue
import kotlin.time.Clock

class ReputationTest {
    private val buyer = "aa".repeat(32)
    private val seller = "bb".repeat(32)
    private val cooperative = RatedSettlement(buyer, seller, false, false, "funding:0")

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
    fun retryRestartAndReorgOnDisposableRelay() {
        val nak = Path.of(System.getenv("NAK_BIN") ?: ".gradle/nak-v0.23.0")
        assumeTrue(System.getenv("LOCALPLEB_CORE_TEST") == "1" && Files.isExecutable(nak))
        val port = ServerSocket(0).use { it.localPort }
        val process = ProcessBuilder(nak.toString(), "serve", "--hostname", "127.0.0.1", "--port", "$port")
            .redirectOutput(ProcessBuilder.Redirect.DISCARD).redirectError(ProcessBuilder.Redirect.DISCARD).start()
        try {
            // nak consumes piped seed events until EOF before binding its socket.
            process.outputStream.close()
            check((1..100).any {
                Thread.sleep(50)
                runCatching { Socket("127.0.0.1", port).close() }.isSuccess
            } && process.isAlive)
            runBlocking { verifyRelay("ws://127.0.0.1:$port") }
        } finally {
            process.destroy()
            check(process.waitFor(10, TimeUnit.SECONDS))
        }
    }

    private suspend fun verifyRelay(url: String) {
        val key = generateRandomKeyPair().first
        val issuer = SecureSigner(key.xOnlyPublicKey().value.toHexString()) { signHashSchnorr(it, key) }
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
        } finally {
            transport.close()
        }
    }
}
