package com.localpleb.server

import com.localpleb.shared.crypto.SecureSigner
import com.localpleb.shared.data.repository.NostrRelayRepositoryImpl
import com.localpleb.shared.data.repository.remoteRelay
import com.localpleb.shared.domain.repository.NostrRelayRepository
import com.localpleb.shared.nostr.Assertion
import com.localpleb.shared.nostr.NostrDataSource
import com.localpleb.shared.nostr.PAGE_LIMIT
import com.localpleb.shared.nostr.REPUTATION_KIND
import com.localpleb.shared.nostr.REPUTATION_LIFETIME
import com.localpleb.shared.nostr.Reputation
import com.localpleb.shared.nostr.latestAssertions
import com.localpleb.shared.nostr.models.ClosedMessage
import com.localpleb.shared.nostr.models.EoseMessage
import com.localpleb.shared.nostr.models.EventMessage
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
import kotlinx.coroutines.flow.firstOrNull
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import org.slf4j.LoggerFactory
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermissions
import kotlin.time.Clock
import kotlin.time.TimeSource

internal data class RatedSettlement(
    val mediator: String,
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
private const val DENSE_LIMIT = 600 // Public strfry's maximum per filter, not a total subject limit.
private const val MARKET_WRITE_MS = 210L // The hosted relay refills five author tokens per second.
private const val LOCAL_WRITE_MS = 1_000L / PAGE_LIMIT + 1

internal class ReputationPublisher private constructor(
    private val signer: SecureSigner, private val relay: NostrRelayRepository,
    private val markets: List<String>
) {
    constructor(signer: SecureSigner, relay: NostrRelayRepository, port: Int = 7777) :
        this(signer, relay, listOf("ws://127.0.0.1:$port")) {
        require(port in 1..65535)
    }

    companion object {
        fun hosted(signer: SecureSigner, relay: NostrRelayRepository, markets: List<String>): ReputationPublisher {
            require(markets.size in 1..10 && markets.distinct().size == markets.size)
            require(markets.all { remoteRelay(it) == it && '/' !in it.substringAfter("://") })
            return ReputationPublisher(signer, relay, markets.toList())
        }
    }

    private val pending = mutableMapOf<String, Assertion>()

    // A full RelayPage stops at its cap, even without EOSE. Never skip the rest of a tied second.
    private suspend fun denseSecond(market: String, filter: Filter, second: Long): List<NostrEnvelope>? {
        val events = mutableListOf<NostrEnvelope>()
        // Use only until: relays disagree on inclusive since, and LEP caps since-based live bursts.
        val expanded = filter.copy(until = second, limit = DENSE_LIMIT)
        val end = withTimeoutOrNull(10_000) {
            relay.subscribeToEvents(listOf(market), listOf(expanded)).firstOrNull { message ->
                when (message) {
                    is EventMessage -> {
                        val event = message.event
                        if (message.relayUrl != market || event.kind != REPUTATION_KIND ||
                            event.pubkey != signer.pubKeyHex || event.createdAt !in 1..second
                        ) return@firstOrNull true
                        events.add(event)
                        events.size > DENSE_LIMIT
                    }
                    is ClosedMessage, is EoseMessage -> true
                    else -> false
                }
            }
        }
        if (end !is EoseMessage || end.relayUrl != market) return null
        return events.filter { it.createdAt == second }.takeIf { it.size < DENSE_LIMIT }
    }

    private suspend fun read(market: String, now: Long): Map<String, Assertion>? {
        val filter = Filter(kinds = listOf(REPUTATION_KIND), authors = listOf(signer.pubKeyHex), limit = PAGE_LIMIT)
        val scores = mutableMapOf<String, Assertion>()
        var boundary = emptySet<String>()
        var until: Long? = null
        while (true) {
            val page = relay.fetchPage(market, filter.copy(until = until)) ?: return null
            if (page.any { it.createdAt !in 1..(until ?: Long.MAX_VALUE) }) return null
            val full = page.size == PAGE_LIMIT
            val oldest = page.minOfOrNull { it.createdAt } ?: 0L
            val tied = full && page.all { it.createdAt == oldest }
            val rows = if (tied) denseSecond(market, filter, oldest) ?: return null else page
            val ids = rows.mapTo(mutableSetOf()) { it.id }
            if (!ids.containsAll(boundary) || tied && page.any { it.id !in ids }) return null

            // Defer an incomplete boundary second. Verify each complete second just once, newest first.
            val complete = if (full && !tied) rows.filter { it.createdAt > oldest } else rows
            val eligible = complete.filter { event ->
                event.tags.all { it.size == 2 && it.first() in ratingTags } &&
                    event.tags.none { it.first() == "d" && it.last() == signer.pubKeyHex }
            }
            latestAssertions(eligible, signer.pubKeyHex, now).forEach { (key, value) ->
                scores.putIfAbsent(key, value)
            }
            if (!full) break
            if (tied) {
                if (oldest == 1L) break
                until = oldest - 1
                boundary = emptySet()
            } else {
                until = oldest
                boundary = page.filter { it.createdAt == oldest }.mapTo(mutableSetOf()) { it.id }
            }
        }
        return scores
    }

    suspend fun sync(orders: Map<String, RatedSettlement>, now: Long): Boolean {
        require(orders.values.all {
            it.mediator == signer.pubKeyHex &&
                it.initiator != signer.pubKeyHex && it.counterparty != signer.pubKeyHex &&
                orderId.matches(it.initiator) && orderId.matches(it.counterparty)
        })
        val totals = aggregate(orders)
        val pages = markets.associateWith { market ->
            withTimeoutOrNull(BATCH_MS) { read(market, now) } ?: return false
        }
        val subjects = pages.values.flatMap { it.keys }.toSet() + totals.keys
        var complete = true
        pending.keys.retainAll(subjects)
        val started = TimeSource.Monotonic.markNow()
        val interval = if (markets.any { it.startsWith("wss://") }) MARKET_WRITE_MS else LOCAL_WRITE_MS
        var wrote = false
        for (subject in subjects) {
            val score = totals[subject] ?: Reputation()
            val copies = pages.values.mapNotNull { it[subject] } + listOfNotNull(pending[subject])
            val latest = copies.minWithOrNull(compareByDescending<Assertion> { it.event.createdAt }.thenBy { it.event.id })
            val current = latest?.takeIf {
                it.score == score && now - it.event.createdAt in 0 until REPUTATION_LIFETIME / 2
            }
            if (current == null && latest != null && latest.event.createdAt >= now) {
                complete = false
                continue
            }
            if (current != null && pages.values.all { it[subject]?.event?.id == current.event.id }) {
                pending.remove(subject)
                continue
            }
            // Pace only writes, not unchanged subjects. Give long batches real, non-future timestamps.
            if (wrote) delay(interval)
            wrote = true
            val next = current ?: Assertion(subject, score, score.sign(subject, now + started.elapsedNow().inWholeSeconds, signer))
            val missing = markets.filter { pages.getValue(it)[subject]?.event?.id != next.event.id }
            pending[subject] = next
            val delivered = relay.publishEvent(missing, next.event.copy(relayUrl = null))
            if (missing.any { delivered[it] != true }) {
                complete = false
                continue
            }
            pending.remove(subject)
        }
        return complete
    }
}

private val orderId = Regex("[0-9a-f]{64}")
private val ratingTags = setOf("d", "rank", "localpleb_policy", "localpleb_positive", "localpleb_negative", "localpleb_trades")
private const val MAX_APPROVALS = 32

private fun manualApprovals(configured: String?, file: Path): Set<String>? {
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
    return approved
}

/** Missing approvals or an incomplete chain refresh must not retract the last published scores. */
internal fun OperatorInbox.approvedRatings(
    configured: String?, file: Path, second: OperatorInbox? = null
): Map<String, RatedSettlement>? {
    val sources = listOfNotNull(this, second)
    require(sources.all { it.operator == operator && it.automaticRatings == automaticRatings })
    val approved = if (automaticRatings) {
        require(configured == null && Files.notExists(file, NOFOLLOW_LINKS))
        sources.flatMapTo(mutableSetOf()) { it.enrolledOrders() }.ifEmpty { return null }
    } else manualApprovals(configured, file) ?: return null
    // Resolve every approval exactly once. A partial refresh must not erase the other mailbox's history.
    val selected = approved.groupBy { id ->
        require(orderId.matches(id))
        requireNotNull(sources.singleOrNull { it.findOrder(id) != null })
    }
    val confirmed = mutableMapOf<String, RatedSettlement>()
    for ((source, keys) in selected) {
        val snapshot = source.settlements ?: return null
        for (id in keys) snapshot[id]?.let { confirmed[id] = it }
    }
    return confirmed
}

internal fun CoroutineScope.reputationWorker(
    inbox: OperatorInbox, file: Path, port: Int = 7777,
    configured: String? = System.getenv("LOCALPLEB_RATING_ORDERS"),
    separateIssuer: Boolean = System.getenv("LOCALPLEB_RATING_IDENTITY_FILE") != null,
    second: OperatorInbox? = null, hosted: Boolean = false,
    waitForNextBatch: suspend () -> Unit = { delay(BATCH_MS) }
): Job? {
    if (!inbox.canPublishRatings || second != null && (!second.canPublishRatings || second.operator != inbox.operator)) return null
    val logger = LoggerFactory.getLogger(ReputationPublisher::class.java)
    if (separateIssuer) {
        logger.warn("Ratings disabled: unset LOCALPLEB_RATING_IDENTITY_FILE to sign as the mediator")
        return null
    }
    return launch(Dispatchers.IO) {
        val relay = NostrRelayRepositoryImpl(NostrDataSource(HttpClient(CIO) { install(WebSockets) }))
        try {
            val publisher = inbox.ratingPublisher(relay, port, hosted)
            if (inbox.automaticRatings) logger.info("Automatic trader ratings enabled for newly admitted escrows")
            var active: Boolean? = null
            while (isActive) {
                try {
                    val approved = inbox.approvedRatings(configured, file, second)
                    if (approved != null) {
                        check(publisher.sync(approved, Clock.System.now().epochSeconds))
                        if (active != true) logger.info("Trader ratings synced")
                    } else if (active == true) {
                        logger.info("Trader ratings paused: waiting for eligible orders and verified settlements")
                    }
                    active = approved != null
                } catch (cancel: CancellationException) {
                    throw cancel
                } catch (_: Exception) {
                    active = false
                    logger.warn("Trader ratings paused: check approvals and marketplace; retrying next batch")
                }
                waitForNextBatch()
            }
        } finally {
            relay.close()
        }
    }
}
