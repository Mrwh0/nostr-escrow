package com.localpleb.server

import com.localpleb.shared.crypto.encodeNostrBech32
import com.localpleb.shared.escrow.EscrowPhase
import com.localpleb.shared.escrow.OrderRequest
import com.localpleb.shared.nostr.models.NostrEnvelope
import kotlinx.serialization.json.Json
import java.io.FileOutputStream
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.nio.file.attribute.PosixFilePermissions
import java.util.Base64

internal data class CsvOrder(
    val request: OrderRequest,
    val wrap: NostrEnvelope,
    val revision: Long,
    val outpoint: String?,
    val phase: EscrowPhase
) {
    fun row(): String {
        val contract = request.contract()
        val status = phase.name
        val participants = request.members.map { encodeNostrBech32("npub", it.hexToByteArray()) }
        val encrypted = Base64.getEncoder().encodeToString(Json.encodeToString(wrap).encodeToByteArray())
        // Only validated identifiers, controlled values and encoded data; no free-form listing or chat text.
        return listOf(
            request.rumor.id, status, request.order.sats, revision, request.rumor.createdAt, request.network.id,
            participants[0], participants[1], participants[2], request.listing?.id.orEmpty(), request.order.exampleAmount,
            contract.address, contract.scriptPubKey, contract.disputeBlocks, contract.buyerKey,
            contract.sellerKey, contract.mediatorKey, outpoint?.substringBefore(':').orEmpty(),
            outpoint?.substringAfter(':').orEmpty(), wrap.id, encrypted
        ).joinToString(",")
    }
}

/** One writer, one complete snapshot. A failed export never replaces the last good CSV. */
internal class OrderCsv(private val path: Path) {
    private var exported: List<CsvOrder>? = null

    fun update(orders: List<CsvOrder>) {
        if (orders == exported && Files.exists(path)) return
        val permissions = PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------"))
        val temp = Files.createTempFile(path.parent, ".orders-", ".tmp", permissions)
        try {
            FileOutputStream(temp.toFile()).use { stream ->
                val writer = stream.bufferedWriter()
                writer.appendLine("order_id,status,amount_sat,revision,created_at,network,initiator_npub,counterparty_npub," +
                    "mediator_npub,product_event_id,example_amount,escrow_address,script_pubkey,delay_blocks," +
                    "initiator_btc_pubkey,counterparty_btc_pubkey,mediator_btc_pubkey,funding_txid,funding_vout," +
                    "request_wrap_id,encrypted_request_base64")
                orders.forEach { writer.appendLine(it.row()) }
                writer.flush()
                stream.fd.sync()
            }
            Files.move(temp, path, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
            exported = orders
        } finally {
            Files.deleteIfExists(temp)
        }
    }
}
