package com.localpleb.server

import com.localpleb.shared.data.repository.NostrRelayRepositoryImpl
import com.localpleb.shared.data.repository.PacedInboxPublisher
import com.localpleb.shared.data.repository.discoverInbox
import com.localpleb.shared.data.repository.escrowWriteIntervalMs
import com.localpleb.shared.domain.repository.NostrRelayRepository
import com.localpleb.shared.nostr.NostrDataSource
import com.localpleb.shared.nostr.defaultNostrHttpClient
import com.localpleb.shared.nostr.models.EventMessage
import com.localpleb.shared.nostr.models.Filter
import com.localpleb.shared.nostr.models.NostrEnvelope
import com.localpleb.shared.nostr.verify
import io.ktor.server.application.Application
import io.ktor.server.application.log
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.filterIsInstance
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

private const val LOOKUP_INTERVAL = 60_000L
private const val REFRESH_INTERVAL = 15 * LOOKUP_INTERVAL
private const val HISTORY_SIZE = 200
private const val HISTORY_BYTES = 32 * 1024 * 1024

/** NIP-01 until is inclusive. Re-read the boundary second before moving past it. */
internal suspend fun recoverPages(
    recipient: String,
    receive: (List<NostrEnvelope>) -> Unit,
    fetch: suspend (Filter) -> List<NostrEnvelope>
) {
    var until: Long? = null
    var size = HISTORY_SIZE
    repeat(100) {
        val page = fetch(Filter(kinds = listOf(1059), p = listOf(recipient), until = until, limit = size))
        val valid = page.filter {
            it.kind == 1059 && it.createdAt in 1..(until ?: Long.MAX_VALUE) && it.content.length <= 90_000 &&
                it.tags.singleOrNull { tag -> tag.firstOrNull() == "p" }?.getOrNull(1) == recipient
        }
        receive(valid)
        if (page.size < size) return
        val oldest = valid.minOfOrNull { it.createdAt } ?: return
        if (oldest == until) {
            // Dense timestamps cannot be paged by ID on standard NIP-01 relays.
            if (size < 1600) size *= 2 else {
                until = oldest - 1
                size = HISTORY_SIZE
            }
        } else {
            until = oldest
            size = HISTORY_SIZE
        }
    }
}

internal class NostrOperator(
    private val inbox: OperatorInbox,
    private val relay: NostrRelayRepository,
    private val discovery: List<String>? = null,
    secondary: OperatorInbox? = null
) {
    private val mailboxes = listOfNotNull(inbox, secondary)
    private val publisher = PacedInboxPublisher()

    init {
        require(secondary !== inbox && (secondary == null || secondary.operator == inbox.operator))
    }

    suspend fun listen(): Boolean {
        val urls = relay.discoverInbox(inbox.operator, discovery)
        if (urls.isEmpty()) return false
        val history = linkedMapOf<String, NostrEnvelope>()
        var bytes = 0
        for (url in urls) {
            try {
                recoverPages(inbox.operator, { page ->
                    for (event in page) {
                        if (event.id in history || mailboxes.any { it.contains(event.id) }) continue
                        if (bytes + event.content.length > HISTORY_BYTES) break
                        if (!event.verify()) continue
                        bytes += event.content.length
                        history[event.id] = event
                    }
                }) { page ->
                    relay.fetchEventsTillEose(listOf(url), listOf(page), 10_000, 5_000)
                        .take(requireNotNull(page.limit)).toList()
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                // A missing history relay must not prevent the remaining inboxes going live.
            }
        }
        val filter = Filter(kinds = listOf(1059), p = listOf(inbox.operator), limit = 200)
        coroutineScope {
            // Preserve replay-before-live order per chain without blocking Core on explorer lookups.
            val queues = mailboxes.map { mailbox ->
                val queue = Channel<NostrEnvelope>(HISTORY_SIZE)
                launch(Dispatchers.IO) {
                    mailbox.replayHistory(history.values)
                    for (wrap in queue) {
                        try {
                            mailbox.accept(wrap)
                        } catch (_: IllegalArgumentException) {
                            // Each mailbox checks the signed network and its own order IDs.
                        }
                    }
                }
                queue
            }
            try {
                relay.subscribeToEvents(urls, listOf(filter)).filterIsInstance<EventMessage>().collect { delivery ->
                    for (queue in queues) queue.send(delivery.event)
                }
            } finally {
                queues.forEach { it.close() }
            }
        }
        return true
    }

    suspend fun deliver(wrap: NostrEnvelope, source: OperatorInbox = inbox): Boolean {
        require(source in mailboxes)
        val recipient = wrap.tags.single { it.firstOrNull() == "p" }[1]
        val urls = relay.discoverInbox(recipient, discovery)
        val delivered = publisher.send(relay, urls, wrap)
        if (delivered) source.acknowledge(wrap.id)
        return delivered
    }
}

internal fun Application.nostrWorkers(inbox: OperatorInbox, secondary: OperatorInbox? = null) {
    val logger = log
    launch(Dispatchers.IO) {
        val relay = NostrRelayRepositoryImpl(NostrDataSource(defaultNostrHttpClient()))
        val bot = NostrOperator(inbox, relay, secondary = secondary)
        try {
            coroutineScope {
                launch {
                    while (isActive) {
                        try {
                            val subscribed = withTimeoutOrNull(REFRESH_INTERVAL) { bot.listen() }
                            if (subscribed == false) logger.warn("Waiting for operator kind 10050 inbox list")
                            if (subscribed == null) continue
                        } catch (e: CancellationException) {
                            throw e
                        } catch (_: Exception) {
                            logger.warn("Operator subscription interrupted; retrying in one minute")
                        }
                        delay(LOOKUP_INTERVAL)
                    }
                }
                suspend fun drain(source: OperatorInbox) {
                    val retryAt = mutableMapOf<String, Long>()
                    while (isActive) {
                        val wrap = source.outbox().firstOrNull { (retryAt[it.id] ?: 0L) <= System.currentTimeMillis() }
                        if (wrap != null) {
                            val sent = try {
                                bot.deliver(wrap, source)
                            } catch (e: CancellationException) {
                                throw e
                            } catch (_: Exception) {
                                false
                            }
                            if (sent) {
                                retryAt.remove(wrap.id)
                                logger.info("NIP-17 recipient copy accepted")
                            } else {
                                retryAt[wrap.id] = System.currentTimeMillis() + REFRESH_INTERVAL
                                logger.warn("NIP-17 recipient copy pending; retry in 15 minutes")
                            }
                        }
                        delay(escrowWriteIntervalMs)
                    }
                }
                if (secondary != null) launch { drain(secondary) }
                drain(inbox)
            }
        } finally {
            relay.close()
        }
    }
}
