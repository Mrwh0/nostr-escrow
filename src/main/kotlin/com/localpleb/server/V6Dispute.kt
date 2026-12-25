package com.localpleb.server

import com.localpleb.shared.crypto.util.sha256
import com.localpleb.shared.escrow.MAX_TERMS_LENGTH
import com.localpleb.shared.escrow.Preauthorization
import com.localpleb.shared.escrow.PreauthorizedEscrow
import com.localpleb.shared.escrow.RegtestReceipt
import com.localpleb.shared.escrow.V6Award
import com.localpleb.shared.escrow.recoveryContract
import com.localpleb.shared.nostr.models.NostrEnvelope
import com.localpleb.shared.nostr.nip17.CHAT_MESSAGE
import kotlinx.serialization.json.Json

private val hexId = Regex("[0-9a-f]{64}")

internal fun PreauthorizedEscrow.invitationText(message: NostrEnvelope): Pair<String, String>? {
    if (message.pubkey != initiator || message.kind != CHAT_MESSAGE) return null
    val tag = message.tags.lastOrNull() ?: return null
    if (tag.size != 2 || tag.first() != "localpleb-v6-terms") return null
    if (message.tags != members.map { listOf("p", it) } + listOf(listOf("e", id), tag)) return null
    val fields = tag[1].split(':', limit = 4)
    if (fields.size != 4) return null
    val (salt, amount, listing, description) = fields
    if (!hexId.matches(salt) || amount != sats.toString() || listing.isNotEmpty() && !hexId.matches(listing) ||
        description.isBlank() || description.length > MAX_TERMS_LENGTH || '\u0000' in description) return null
    if (sha256("LocalPleb/v6/$salt/$listing/$description".encodeToByteArray()).toHexString() != invitation) return null
    val text = "Regtest escrow: $sats sats\n$description\n\nPayout: $net sats. Mediator: $serviceSat sats. Mining: $mining sats."
    return if (message.content == text) listing to description else null
}

/** Only authenticated inner rumors from the existing group inbox. Never execute chat text. */
internal data class DisputeReport(val text: String, val digest: String)

internal fun disputeReport(plan: Preauthorization, coin: RegtestReceipt, messages: List<NostrEnvelope>): DisputeReport {
    val terms = plan.terms
    val (listing, description) = messages.mapNotNull(terms::invitationText).distinct().single()
    val tags = terms.members.sorted().map { listOf("p", it) } +
        listOf(listOf("e", terms.id), listOf("localpleb-regtest-chat", "v1")) +
        listOfNotNull(listing.takeIf { it.isNotEmpty() }?.let { listOf("subject", it) })
    val entries = messages.filter { message ->
        val last = message.tags.lastOrNull()
        message.kind == CHAT_MESSAGE && message.pubkey in terms.members.take(2) &&
            message.tags.dropLast(1) == tags && last?.size == 2 && last.first() == "client-id" &&
            last[1].toLongOrNull()?.toString() == last[1] && message.content.length <= 2000 &&
            (message.content == "/dispute" || listOf("/dispute ", "/evidence ").any {
                message.content.startsWith(it) && message.content.removePrefix(it).isNotBlank()
            })
    }.distinctBy { it.id }.sortedBy { it.id }
    require(entries.any { it.content.substringBefore(' ') == "/dispute" }) { "No authenticated dispute" }
    require(entries.size <= MAX_EVIDENCE) { "Too many entries for a complete review" }
    val contract = terms.recoveryContract()
    val delay = plan.contract.disputeBlocks
    val facts = buildString {
        appendLine("Order: ${terms.id}  Attempt: ${plan.attempt}")
        appendLine("Deposit: ${coin.txid}:${coin.index}  ${terms.sats} sats  Height: ${coin.height}")
        appendLine("Initiator: ${terms.initiator}  Counterparty: ${terms.counterparty}")
        appendLine("Refund address: ${contract.refund}  Payout address: ${contract.payout}")
        appendLine("Listing: ${listing.ifEmpty { "direct" }}  Terms: ${Json.encodeToString(description)}")
        entries.forEach {
            val role = if (it.pubkey == terms.initiator) "Initiator" else "Counterparty"
            appendLine("$role ${it.id}: ${Json.encodeToString(it.content)}")
        }
    }
    val token = sha256(facts.encodeToByteArray()).toHexString()
    // Keep terminal controls and bidirectional overrides out of operator output.
    val safe = facts.map { if (it == '\n' || it.code in 32..126) "$it" else "\\u${it.code.toString(16).padStart(4, '0')}" }
        .joinToString("")
    val options = listOf(true, false).joinToString("\n") {
        val award = V6Award(plan, it, token)
        "${award.outcome}: ${award.net} sats; mining ${terms.mining}; service ${award.service?.sats ?: 0}" +
            " ${award.service?.address.orEmpty()}; txid ${award.spend.txid}"
    }
    return DisputeReport(safe + "CSV: ${coin.confirmations}/$delay  First eligible height: ${coin.height.toLong() + delay}\n" +
        "$options\nEvidence digest: $token\nReview only. No award or transaction signed.", token)
}
