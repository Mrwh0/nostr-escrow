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

    private suspend fun read(market: String, now: Long): Map<String, Assertion>? {
        val filter = Filter(kinds = listOf(REPUTATION_KIND), authors = listOf(signer.pubKeyHex), limit = PAGE_LIMIT)
        val page = relay.fetchPage(market, filter) ?: return null
        if (page.size >= PAGE_LIMIT) return null
        // Never forward an old signed event with additional tags to another market.
        val eligible = page.filter { event ->
            event.tags.all { it.size == 2 && it.first() in ratingTags } &&
                event.tags.none { it.first() == "d" && it.last() == signer.pubKeyHex }
        }
        return latestAssertions(eligible, signer.pubKeyHex, now)
    }

    suspend fun sync(orders: Map<String, RatedSettlement>, now: Long): Boolean {
        require(orders.values.all {
            it.mediator == signer.pubKeyHex &&
                it.initiator != signer.pubKeyHex && it.counterparty != signer.pubKeyHex &&
                orderId.matches(it.initiator) && orderId.matches(it.counterparty)
        })
        val totals = aggregate(orders)
        val pages = markets.associateWith { read(it, now) ?: return false }
        val subjects = pages.values.flatMap { it.keys }.toSet() + totals.keys
        if (subjects.size >= PAGE_LIMIT) return false
        var complete = true
        pending.keys.retainAll(subjects)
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
            val next = current ?: Assertion(subject, score, score.sign(subject, now, signer))
            val missing = markets.filter { pages.getValue(it)[subject]?.event?.id != next.event.id }
            if (missing.isNotEmpty()) {
                pending[subject] = next
                val delivered = relay.publishEvent(missing, next.event.copy(relayUrl = null))
                if (missing.any { delivered[it] != true }) {
                    complete = false
                    continue
                }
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
