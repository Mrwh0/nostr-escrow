package com.localpleb.server

import com.localpleb.shared.crypto.SecureSigner
import com.localpleb.shared.crypto.signHashSchnorr
import com.localpleb.shared.data.repository.NostrRelayRepositoryImpl
import com.localpleb.shared.domain.repository.NostrRelayRepository
import com.localpleb.shared.nostr.NostrDataSource
import com.localpleb.shared.nostr.REPUTATION_KIND
import com.localpleb.shared.nostr.REPUTATION_LIFETIME
import com.localpleb.shared.nostr.Reputation
import com.localpleb.shared.nostr.defaultNostrHttpClient
import com.localpleb.shared.nostr.latestAssertions
import com.localpleb.shared.nostr.models.Filter
import com.localpleb.shared.nostr.models.NostrEnvelope
import io.ktor.server.application.Application
import io.ktor.server.application.log
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.nio.file.Path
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
        // The pilot mailbox is bounded to 32 orders (at most 64 subjects).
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

internal fun Application.reputationWorker(inbox: OperatorInbox) {
    val path = System.getenv("LOCALPLEB_RATING_IDENTITY_FILE") ?: return
    val logger = log
    val pilot = System.getenv("LOCALPLEB_RATING_ORDERS").orEmpty().split(',').toSet()
    val signer = try {
        require(pilot.all { it.matches(Regex("[0-9a-f]{64}")) })
        val key = readIdentity(Path.of(path))
        val issuer = key.xOnlyPublicKey().value.toHexString()
        require(issuer != inbox.operator)
        SecureSigner(issuer) { signHashSchnorr(it, key) }
    } catch (_: Exception) {
        logger.warn("Reputation disabled: check the dedicated issuer file and pilot order IDs")
        return
    }
    launch(Dispatchers.IO) {
        val relay = NostrRelayRepositoryImpl(NostrDataSource(defaultNostrHttpClient()))
        try {
            val publisher = ReputationPublisher(signer, relay)
            while (isActive) {
                delay(BATCH_MS)
                try {
                    inbox.settlements?.let {
                        publisher.sync(it.filterKeys(pilot::contains), Clock.System.now().epochSeconds)
                    }
                } catch (cancel: CancellationException) {
                    throw cancel
                } catch (_: Exception) {
                    logger.warn("Local reputation sync unavailable; retrying next batch")
                }
            }
        } finally {
            relay.close()
        }
    }
}
