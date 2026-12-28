package com.localpleb.server

import com.localpleb.shared.bitcoin.BitcoinNetwork
import com.localpleb.shared.escrow.OrderRequest
import com.localpleb.shared.nostr.EventFactory
import com.localpleb.shared.nostr.models.NostrEnvelope
import com.localpleb.shared.nostr.nip17.CHAT_MESSAGE

internal const val TRADE_CHAT = "localpleb-trade-chat"
private val tradeTags = listOf("p", "p", "p", "subject", TRADE_CHAT, "localpleb-listing-title", "client-id")
private val orderTags = listOf("p", "p", "p", "e", "localpleb-regtest-chat", "subject", "client-id")
private val reference = Regex("[0-9a-f]{64}")
private const val WELCOME = "Hello, I'm Gobot, your escrow mediator. This chat is private to the three of us. " +
    "If there's a dispute, I'll use the available messages here to help resolve it.\n\n" +
    "Once you agree, the initiator can tap Create escrow, review the terms, then tap Start escrow. " +
    "That sends escrow.init. Payment is a separate step."

/** Only authenticated group messages are eligible. No unbound text or private DMs. */
internal data class TradeContext(
    val members: List<String>, val listing: String, val invitation: String, val network: BitcoinNetwork
) {
    fun welcome(first: NostrEnvelope) = EventFactory.createUnsignedEvent(members.last(), CHAT_MESSAGE, WELCOME, {
        first.tags.dropLast(1).forEach { (key, value) -> raw(key, value) }
        raw("client-id", "gobot-welcome-v1")
    })
}

internal fun OrderRequest.contextKey() = listing?.takeIf { precommitted }?.let {
    TradeContext(members, it.id, invitationId, network)
}

internal fun NostrEnvelope.contextKey(
    chain: BitcoinNetwork, orders: Map<String, OrderRequest>, catalog: RehearsalCatalog?
): TradeContext? {
    if (kind != CHAT_MESSAGE || content.isBlank() || content.length > 2000 ||
        tags.size != tradeTags.size || tags.any { it.size != 2 }) return null
    val participants = tags.take(3).map { it[1] }
    if (pubkey !in participants || participants.distinct().size != 3) return null
    return when (tags.map { it[0] }) {
        tradeTags -> {
            val token = tags[4][1].removePrefix("v1:${chain.id}:")
            if (!reference.matches(token) || tags[4][1] != "v1:${chain.id}:$token") return null
            val listing = tags[3][1]
            if (catalog == null || participants.last() != catalog.operator || pubkey !in participants.take(2) ||
                !participants.all(reference::matches) || !reference.matches(listing) ||
                tags[5][1].length > 120 || tags[6][1].toLongOrNull() == null) return null
            val thread = TradeContext(participants, listing, token, chain)
            thread.takeIf { catalog.acceptsChat(it, createdAt) || orders.values.any { order -> order.contextKey() == it } }
        }
        orderTags -> {
            if (content.startsWith("/evidence ") || content == "/help") return null
            val order = orders[tags[3][1]] ?: return null
            if (tags[4][1] != "v1" || order.network != chain || pubkey !in order.members.take(2) ||
                participants.toSet() != order.members.toSet() || !order.matchesSubject(this)) return null
            order.contextKey()
        }
        else -> null
    }
}
