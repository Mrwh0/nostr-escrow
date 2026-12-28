package com.localpleb.server

import com.localpleb.shared.bitcoin.BitcoinNetwork
import com.localpleb.shared.crypto.util.sha256
import com.localpleb.shared.escrow.OrderRequest
import com.localpleb.shared.escrow.PreauthorizedEscrow
import com.localpleb.shared.escrow.expired
import com.localpleb.shared.nostr.models.NostrEnvelope
import com.localpleb.shared.nostr.models.ProductContent
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlin.time.Clock

private val productJson = Json { ignoreUnknownKeys = true }

/** Offline operator allowlist, never fetched from the marketplace relay. */
@Serializable
internal data class RehearsalCatalog(
    val buyer: String, val seller: String, val operator: String, val listings: List<NostrEnvelope>,
    val directLimitSat: Long = 0,
    val genericRegtestSince: Long? = null,
    val regtestSellers: Map<String, List<NostrEnvelope>> = emptyMap()
) {
    init {
        require(listings.size in 1..10 && listings.distinctBy { it.id }.size == listings.size)
        require(listOf(buyer, seller, operator).distinct().size == 3)
        require(directLimitSat >= 0)
        require(genericRegtestSince == null || genericRegtestSince > 0)
        listings.forEach {
            // Never infer a buyer's intent from legacy listings with no signed direction.
            if (it.pubkey == buyer) require(productJson.decodeFromString<ProductContent>(it.content).authorFunds == true)
            OrderRequest.create(buyer, operator, it, agent = true, counterparty = seller)
        }
        require(regtestSellers.size <= 20)
        for ((author, products) in regtestSellers) {
            require(author !in listOf(buyer, seller, operator))
            require(products.size in 1..10 && products.distinctBy { it.id }.size == products.size)
            products.forEach {
                require(it.pubkey == author)
                OrderRequest.create(buyer, operator, it, agent = true)
            }
        }
    }

    private fun current(order: OrderRequest, now: Long) =
        order.precommitted && order.mediator == operator && order.rumor.createdAt <= now + 60 &&
            !order.expired(now) && !order.order.exampleAmount

    fun accepts(order: OrderRequest, now: Long = Clock.System.now().epochSeconds): Boolean {
        if (!current(order, now) || order.initiator != buyer) return false
        val listing = order.listing ?: return order.counterparty == seller && order.order.sats in 1L..directLimitSat
        if (order.counterparty != seller) {
            return order.asyncV6 && order.network == BitcoinNetwork.REGTEST &&
                regtestSellers[order.counterparty].orEmpty().any { it.id == listing.id }
        }
        if (listing.pubkey == buyer && !order.asyncV6) return false
        // OrderRequest.parse verifies the listing signature and reconstructs the exact terms.
        return listings.any { it.id == listing.id }
    }

    // Only called on authenticated, parsed requests. A signed direction is mandatory
    // when the listing author is the funder, just as in the pinned catalog.
    fun genericTerms(order: OrderRequest, now: Long = Clock.System.now().epochSeconds): Boolean {
        if (order.network != BitcoinNetwork.REGTEST || !order.asyncV6 || !current(order, now)) return false
        val listing = order.listing ?: return true
        return listing.pubkey == order.counterparty || (listing.pubkey == order.initiator &&
            productJson.decodeFromString<ProductContent>(listing.content).authorFunds == true)
    }

    fun genericOpen(order: OrderRequest, now: Long = Clock.System.now().epochSeconds): Boolean {
        val start = genericRegtestSince ?: return false
        return order.network == BitcoinNetwork.REGTEST && order.asyncV6 && current(order, now) &&
            now >= start && order.rumor.createdAt >= start
    }

    fun acceptsChat(thread: TradeContext, createdAt: Long): Boolean {
        val now = Clock.System.now().epochSeconds
        if (createdAt > now + 60) return false
        if (thread.members == listOf(buyer, seller, operator) && listings.any { it.id == thread.listing }) return true
        if (thread.network == BitcoinNetwork.REGTEST && thread.members.first() == buyer &&
            thread.members.last() == operator && regtestSellers[thread.members[1]].orEmpty().any { it.id == thread.listing }) return true
        val start = genericRegtestSince ?: return false
        return thread.network == BitcoinNetwork.REGTEST && now >= start && createdAt >= start
    }

    fun approved(message: NostrEnvelope): PreauthorizedEscrow? {
        if (message.pubkey != buyer || message.tags.lastOrNull()?.firstOrNull() != "localpleb-v6-terms") return null
        val fields = message.tags.last().getOrNull(1)?.split(':', limit = 4) ?: return null
        if (fields.size != 4 || !fields.first().matches(Regex("[0-9a-f]{64}"))) return null
        // The separate preauthorization desk only supports seller-authored offers.
        val listing = listings.singleOrNull { it.pubkey == seller && it.id == fields[2] } ?: return null
        val order = OrderRequest.create(buyer, operator, listing, agent = true)
        val reference = "LocalPleb/v6/${fields.first()}/${listing.id}/${order.title}"
        val terms = PreauthorizedEscrow(sha256(reference.encodeToByteArray()).toHexString(),
            buyer, seller, operator, order.order.sats, false, 308)
        return terms.takeIf { it.invitationText(message) == (listing.id to order.title) }
    }
}
