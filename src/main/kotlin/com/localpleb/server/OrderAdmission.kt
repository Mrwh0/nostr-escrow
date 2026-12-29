package com.localpleb.server

import com.localpleb.shared.escrow.OrderRequest
import com.localpleb.shared.escrow.expired
import com.localpleb.shared.nostr.models.ProductContent
import kotlinx.serialization.json.Json
import kotlin.time.Clock

private val productJson = Json { ignoreUnknownKeys = true }

internal sealed interface OrderAdmission {
    val operator: String

    fun current(order: OrderRequest, now: Long = Clock.System.now().epochSeconds) =
        order.precommitted && order.mediator == operator && order.rumor.createdAt <= now + 60 &&
            !order.expired(now) && !order.order.exampleAmount

    fun acceptsChat(thread: TradeContext, createdAt: Long): Boolean
}

/** LEP has already verified the seal, participant roles, listing signature and exact terms. */
internal class Marketplace(override val operator: String) : OrderAdmission {
    override fun acceptsChat(thread: TradeContext, createdAt: Long) =
        thread.members.last() == operator && createdAt <= Clock.System.now().epochSeconds + 60
}

// A legacy listing without a direction cannot commit its author to funding.
internal fun OrderRequest.hasFundingDirection(): Boolean {
    val product = listing ?: return true
    return product.pubkey == counterparty || (product.pubkey == initiator &&
        productJson.decodeFromString<ProductContent>(product.content).authorFunds == true)
}
