package com.localpleb.server

import com.localpleb.shared.crypto.SecureSigner
import com.localpleb.shared.data.repository.NostrRelayRepositoryImpl
import com.localpleb.shared.domain.repository.NostrRelayRepository
import com.localpleb.shared.nostr.NostrDataSource
import com.localpleb.shared.nostr.REPUTATION_KIND
import com.localpleb.shared.nostr.REPUTATION_LIFETIME
import com.localpleb.shared.nostr.Reputation
import com.localpleb.shared.nostr.latestAssertions
import com.localpleb.shared.nostr.models.Filter
import com.localpleb.shared.nostr.models.NostrEnvelope
import io.ktor.client.HttpClient
import io.ktor.client.engine.cio.CIO
import io.ktor.client.plugins.websocket.WebSockets
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import org.slf4j.LoggerFactory
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermissions
import kotlin.time.Clock

internal data class RatedSettlement(
    val initiator: String, val counterparty: String, val mediated: Boolean, val refund: Boolean, val outpoint: String,
    val agreedRefund: Boolean = false
)

/** Rebuild rather than increment: a retry, restart or reorg cannot count an order twice. */
internal fun aggregate(confirmed: Map<String, RatedSettlement>): Map<String, Reputation> {
    val scores = mutableMapOf<String, Reputation>()
    val spent = mutableSetOf<String>()
    for (order in confirmed.values) {
        require(order.initiator != order.counterparty && spent.add(order.outpoint))
        require(!order.agreedRefund || (order.mediated && order.refund))
        if (order.mediated && !order.agreedRefund) {
            val loser = if (order.refund) order.counterparty else order.initiator
            val old = scores[loser] ?: Reputation()
            scores[loser] = old.copy(negative = old.negative + 1)
        } else {
            for (trader in listOf(order.initiator, order.counterparty)) {
                val old = scores[trader] ?: Reputation()
                scores[trader] = old.copy(positive = old.positive + 1)
            }
        }
    }
    return scores
}

private const val BATCH_MS = 60_000L

internal class ReputationPublisher(
    private val signer: SecureSigner, private val relay: NostrRelayRepository, port: Int = 7777
) {
    private val endpoint = "ws://127.0.0.1:$port"
    private val pending = mutableMapOf<String, NostrEnvelope>()

    suspend fun sync(orders: Map<String, RatedSettlement>, now: Long): Boolean {
        val totals = aggregate(orders)
        require(orders.values.none { signer.pubKeyHex == it.initiator || signer.pubKeyHex == it.counterparty })
        // Each approved pilot is bounded to 32 orders (at most 64 subjects).
        val filter = Filter(kinds = listOf(REPUTATION_KIND), authors = listOf(signer.pubKeyHex), limit = 100)
        val page = relay.fetchPage(endpoint, filter) ?: return false
        if (page.size >= 100) return false
        var complete = true
        val previous = latestAssertions(page, signer.pubKeyHex, now)
        pending.keys.retainAll(previous.keys + totals.keys)
        for (subject in previous.keys + totals.keys) {
            val score = totals[subject] ?: Reputation()
            val old = previous[subject]
            if (old != null && old.score == score && now - old.event.createdAt < REPUTATION_LIFETIME / 2) {
                pending.remove(subject)
                continue
            }
            if (old != null && old.event.createdAt >= now) {
                complete = false
                continue
            }
            val event = pending[subject]?.takeIf {
                now - it.createdAt < REPUTATION_LIFETIME / 2 && it.createdAt > (old?.event?.createdAt ?: 0) &&
                    latestAssertions(listOf(it), signer.pubKeyHex, now)[subject]?.score == score
            } ?: score.sign(subject, now, signer).also { pending[subject] = it }
            if (relay.publishEvent(listOf(endpoint), event)[endpoint] == true) pending.remove(subject)
            else complete = false
        }
        return complete
    }
}

private val orderId = Regex("[0-9a-f]{64}")
private const val MAX_APPROVALS = 32

/** Missing approvals or an incomplete chain refresh must not retract the last published scores. */
internal fun OperatorInbox.approvedRatings(configured: String?, file: Path): Map<String, RatedSettlement>? {
    val ids = if (configured != null) configured.split(',') else {
        if (Files.notExists(file, NOFOLLOW_LINKS)) return null
        require(Files.isRegularFile(file, NOFOLLOW_LINKS))
        require(Files.getPosixFilePermissions(file, NOFOLLOW_LINKS) == PosixFilePermissions.fromString("rw-------"))
        val limit = MAX_APPROVALS * 66 // hex ID plus CRLF
        val bytes = Files.newInputStream(file, NOFOLLOW_LINKS).use { it.readNBytes(limit + 1) }
        require(bytes.size <= limit)
        bytes.inputStream().bufferedReader().readLines()
    }
    val approved = ids.toSet()
    require(ids.size in 1..MAX_APPROVALS && approved.size == ids.size)
    require(approved.all { orderId.matches(it) && findOrder(it) != null })
    return settlements?.filterKeys(approved::contains)
}

internal fun CoroutineScope.reputationWorker(
    inbox: OperatorInbox, file: Path, port: Int = 7777,
    configured: String? = System.getenv("LOCALPLEB_RATING_ORDERS"),
    separateIssuer: Boolean = System.getenv("LOCALPLEB_RATING_IDENTITY_FILE") != null,
    waitForNextBatch: suspend () -> Unit = { delay(BATCH_MS) }
): Job? {
    if (!inbox.canPublishRatings) return null
    val logger = LoggerFactory.getLogger(ReputationPublisher::class.java)
    if (separateIssuer) {
        logger.warn("Ratings disabled: unset LOCALPLEB_RATING_IDENTITY_FILE to sign as the mediator")
        return null
    }
    return launch(Dispatchers.IO) {
        val relay = NostrRelayRepositoryImpl(NostrDataSource(HttpClient(CIO) { install(WebSockets) }))
        try {
            val publisher = inbox.ratingPublisher(relay, port)
            var active: Boolean? = null
            while (isActive) {
                try {
                    val approved = inbox.approvedRatings(configured, file)
                    if (approved != null) {
                        check(publisher.sync(approved, Clock.System.now().epochSeconds))
                        if (active != true) logger.info("Regtest ratings synced")
                    } else if (active == true) {
                        logger.info("Regtest ratings paused: waiting for approvals and chain verification")
                    }
                    active = approved != null
                } catch (cancel: CancellationException) {
                    throw cancel
                } catch (_: Exception) {
                    active = false
                    logger.warn("Regtest ratings paused: check approvals and local relay; retrying next batch")
                }
                waitForNextBatch()
            }
        } finally {
            relay.close()
        }
    }
}
