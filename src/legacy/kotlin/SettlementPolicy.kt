package com.localpleb.server

import com.localpleb.shared.escrow.MEDIATION_FEE
import com.localpleb.shared.escrow.OrderRequest
import kotlinx.serialization.json.JsonObjectBuilder
import kotlinx.serialization.json.put

// Older pinned LEP releases cannot parse fee-bearing orders.
internal fun OrderRequest.requireCurrentTerms() = Unit

internal fun JsonObjectBuilder.putAwardFees(order: OrderRequest, refund: Boolean) {
    put("AmountSat", order.order.sats - MEDIATION_FEE)
    put("FeeSat", MEDIATION_FEE)
}
