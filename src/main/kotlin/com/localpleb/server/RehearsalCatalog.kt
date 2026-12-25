package com.localpleb.server

import com.localpleb.shared.crypto.util.sha256
import com.localpleb.shared.escrow.OrderRequest
import com.localpleb.shared.escrow.PreauthorizedEscrow
import com.localpleb.shared.escrow.expired
import com.localpleb.shared.nostr.models.NostrEnvelope
import kotlinx.serialization.Serializable
import kotlin.time.Clock

/** Offline operator allowlist, never fetched from the marketplace relay. */
@Serializable
internal data class RehearsalCatalog(
    val buyer: String, val seller: String, val operator: String, val listings: List<NostrEnvelope>,
    val directLimitSat: Long = 0
) {
    init {
        require(listings.size in 1..10 && listings.distinctBy { it.id }.size == listings.size)
        require(listOf(buyer, seller, operator).distinct().size == 3)
        require(directLimitSat >= 0)
        listings.forEach {
            require(it.pubkey == seller)
            OrderRequest.create(buyer, operator, it, agent = true)
        }
    }

    fun accepts(order: OrderRequest, now: Long = Clock.System.now().epochSeconds): Boolean {
        if (!order.precommitted || order.members != listOf(buyer, seller, operator)) return false
        if (order.rumor.createdAt > now + 60 || order.expired(now) || order.order.exampleAmount) return false
        if (order.listing == null) return order.order.sats in 1L..directLimitSat
        // OrderRequest.parse verifies the listing signature and reconstructs the exact terms.
        return listings.any { it.id == order.listing?.id }
    }

    fun approved(message: NostrEnvelope): PreauthorizedEscrow? {
        if (message.pubkey != buyer || message.tags.lastOrNull()?.firstOrNull() != "localpleb-v6-terms") return null
        val fields = message.tags.last().getOrNull(1)?.split(':', limit = 4) ?: return null
        if (fields.size != 4 || !fields.first().matches(Regex("[0-9a-f]{64}"))) return null
        val listing = listings.singleOrNull { it.id == fields[2] } ?: return null
        val order = OrderRequest.create(buyer, operator, listing, agent = true)
        val reference = "LocalPleb/v6/${fields.first()}/${listing.id}/${order.title}"
        val terms = PreauthorizedEscrow(sha256(reference.encodeToByteArray()).toHexString(),
            buyer, seller, operator, order.order.sats, false, 308)
        return terms.takeIf { it.invitationText(message) == (listing.id to order.title) }
    }
}
