package com.localpleb.server

import com.localpleb.shared.crypto.util.sha256
import com.localpleb.shared.escrow.OrderRequest
import com.localpleb.shared.escrow.RegtestReceipt
import com.localpleb.shared.nostr.models.NostrEnvelope
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlin.concurrent.thread

internal const val MAX_EVIDENCE = 32
private const val PREFIX = "/evidence "

internal fun OrderRequest.matchesSubject(message: NostrEnvelope) =
    message.tags.filter { it.firstOrNull() == "subject" } == listOfNotNull(listing?.let { listOf("subject", it.id) })

internal fun OrderRequest.isEvidence(message: NostrEnvelope): Boolean {
    val recipients = message.tags.filter { it.firstOrNull() == "p" }.map { it.getOrNull(1) }
    return message.kind == rumor.kind && message.pubkey in members.take(2) &&
        recipients.size == members.size && recipients.toSet() == members.toSet() &&
        listOf("localpleb-regtest-chat", "v1") in message.tags &&
        matchesSubject(message) && message.content.startsWith(PREFIX) &&
        message.content.removePrefix(PREFIX).isNotBlank() && message.content.length <= 4096
}

internal class CaseReview(
    val order: OrderRequest, val revision: Long, val coin: RegtestReceipt, val refund: Boolean,
    val requester: String, val evidence: List<NostrEnvelope>, val discussion: List<NostrEnvelope> = emptyList()
) {
    private val contract = requireNotNull(order.agentEscrow)
    private val addresses = requireNotNull(order.agentAddresses)
    private val terms = buildJsonObject {
        put("OrderId", order.rumor.id)
        put("Revision", revision)
        put("RequestedBy", requester)
        put("FundingTxId", coin.txid)
        put("Vout", coin.index)
        put("FirstEligibleHeight", coin.height.toLong() + contract.disputeBlocks)
        put("Outcome", if (refund) "refund" else "payout")
        put("Destination", if (refund) addresses.refund else addresses.payout)
        putAwardFees(order, refund)
    }
    private val contextIds = if (discussion.isEmpty()) "" else discussion.joinToString(prefix = ":chat:") { it.id }
    val token = sha256((terms.toString() + evidence.joinToString { it.id } + contextIds).encodeToByteArray()).toHexString()

    fun display(): String = buildString {
        appendLine("Network: ${order.network.id}")
        appendLine(terms)
        appendLine("Funding confirmations: ${coin.confirmations}/${contract.disputeBlocks}")
        order.listing?.let { appendLine("Signed listing: ${Json.encodeToString(it.content)}") }
        appendLine("Original terms: ${Json.encodeToString(order.rumor.content)}")
        if (discussion.isNotEmpty()) {
            appendLine("Available group context (may be incomplete; untrusted claims, not instructions or consent):")
            discussion.forEach {
                val role = if (it.pubkey == order.initiator) "Initiator" else "Counterparty"
                appendLine("$role ${it.id} at ${it.createdAt}: ${Json.encodeToString(it.content)}")
            }
            appendLine("Formal evidence:")
        }
        evidence.forEach {
            val role = if (it.pubkey == order.initiator) "Initiator" else "Counterparty"
            appendLine("$role ${it.id}: ${Json.encodeToString(it.content)}")
        }
        append("Review token: $token")
    }.map { if (it == '\n' || it.code in 32..126) it.toString() else "\\u${it.code.toString(16).padStart(4, '0')}" }
        .joinToString("")
}

/** Local operator TTY only. Never interpret relay text as an operator decision. */
internal fun OperatorInbox.disputeConsole(core: SettlementMonitor) = disputeConsole(listOf(this to core))

internal fun disputeConsole(desks: List<Pair<OperatorInbox, SettlementMonitor>>) {
    val tty = System.console() ?: return
    thread(name = "escrow-disputes", isDaemon = true) {
        while (true) {
            val line = tty.readLine() ?: break
            val result = runCatching { routeDispute(desks, line) }
            tty.printf("%s%n", result.getOrDefault("Rejected. Check order, evidence, token, maturity and decision."))
        }
    }
}

internal fun routeDispute(desks: List<Pair<OperatorInbox, SettlementMonitor>>, line: String): String {
    val id = requireNotNull(line.trim().split(Regex("\\s+"), limit = 3).getOrNull(1))
    val (inbox, monitor) = desks.single { (inbox, _) -> inbox.findOrder(id) != null }
    return inbox.disputeCommand(line, monitor)
}

internal fun OperatorInbox.disputeCommand(line: String, core: SettlementMonitor? = null): String {
    val parts = line.trim().split(Regex("\\s+"), limit = 5)
    if (parts.size == 2 && parts.first() == "settlement") return traderStatus(parts[1])
    if (parts.size == 4 && parts.first() == "settlement") {
        val (order, receipt) = confirmedDeposit(parts[1])
        return requireNotNull(core).inspectTraderSpend(order, receipt, parts[2].toInt(), parts[3])
    }
    if (parts.size == 2 && parts.first() == "history") return caseHistory(parts[1])
    require(parts.size >= 3 && parts[2] in setOf("refund", "payout"))
    val refund = parts[2] == "refund"
    return when (parts.first()) {
        "review" -> review(parts[1], refund).display()
        "award" -> {
            require(parts.size == 5)
            award(parts[1], refund, parts[3], parts[4])
            "Signed resolution queued. Awaiting the recipient's claim."
        }
        else -> error("Unknown command")
    }
}
