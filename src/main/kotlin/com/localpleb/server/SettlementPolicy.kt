package com.localpleb.server

import com.localpleb.shared.escrow.OrderRequest
import com.localpleb.shared.escrow.payoutServiceFee
import com.localpleb.shared.escrow.settlementFees
import kotlinx.serialization.json.JsonObjectBuilder
import kotlinx.serialization.json.put

// Admission only. Existing orders are restored under their original signed terms.
internal fun OrderRequest.requireCurrentTerms() {
    require(!asyncV6 || supportsAgreedRefund) { "New async orders require mediated refund terms" }
    require(payoutServiceFee(order.sats) == 0L || feeTerms) { "New payout requires committed service fee terms" }
}

internal fun JsonObjectBuilder.putAwardFees(order: OrderRequest, refund: Boolean) {
    val fees = order.settlementFees(refund, mediated = true)
    put("AmountSat", fees.net)
    put("FeeSat", fees.mining)
    fees.service?.let {
        put("MediatorFeeSat", it.sats)
        put("MediatorAddress", it.address)
    }
}
