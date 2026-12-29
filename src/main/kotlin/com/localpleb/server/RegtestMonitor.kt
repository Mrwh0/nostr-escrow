package com.localpleb.server

import com.localpleb.shared.bitcoin.BitcoinNetwork
import com.localpleb.shared.crypto.util.sha256
import com.localpleb.shared.escrow.FundingCoin
import com.localpleb.shared.escrow.OrderRequest
import com.localpleb.shared.escrow.PayoutNotice
import com.localpleb.shared.escrow.RegtestEscrow
import com.localpleb.shared.escrow.RegtestReceipt
import com.localpleb.shared.escrow.SignedRelease
import com.localpleb.shared.escrow.TraderFallback
import com.localpleb.shared.escrow.TraderProof
import com.localpleb.shared.escrow.traderFees
import fr.acinq.bitcoin.Transaction
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.nio.file.Files
import java.nio.file.Path

@Serializable
internal data class TraderSettlement(val coin: RegtestReceipt, val notice: PayoutNotice) {
    fun display(order: OrderRequest): String {
        val outcome = if (notice.refund) "refund" else "payout"
        val fees = order.traderFees(notice.refund)
        return "Confirmed trader $outcome ${notice.txid}: ${notice.confirmations} confirmations; " +
            "recipient ${fees.net} sats, mediator ${fees.service?.sats ?: 0} sats (unrated)"
    }
}

internal sealed interface ReleaseObservation {
    data class Seen(val depth: Int) : ReleaseObservation
    data class Unspent(val coin: RegtestReceipt, val eligible: Boolean) : ReleaseObservation
    data object Missing : ReleaseObservation
}

internal enum class V6Observation { NOT_SEEN, UNCONFIRMED, FUNDED, SPEND_PENDING, UNRESOLVED, COMPLETED, REFUNDED }

internal interface SettlementMonitor {
    val chain: BitcoinNetwork
    fun fundingCursor(): Pair<String, String>
    fun watch(order: OrderRequest) = Unit
    fun receipt(contract: RegtestEscrow, amount: Long): RegtestReceipt?
    fun inspectRelease(order: OrderRequest, release: SignedRelease, coin: RegtestReceipt): ReleaseObservation
    fun settle(order: OrderRequest, release: SignedRelease, coin: RegtestReceipt): Int
    fun traderSettlements(deposits: Map<String, Pair<OrderRequest, RegtestReceipt>>): Map<String, TraderSettlement>
    fun inspectTraderSpend(order: OrderRequest, receipt: RegtestReceipt, height: Int, txid: String): String
}

internal class RegtestMonitor(private val cli: Path, private val directory: Path, private val rpcPort: Int = 18788) : SettlementMonitor {
    override val chain = BitcoinNetwork.REGTEST
    private val pretty = Json { prettyPrint = true }
    private fun rpc(vararg args: String) = checkNotNull(optionalRpc(*args))

    private fun rawRpc(vararg args: String): String {
        val process = ProcessBuilder(
            cli.toString(), "-regtest", "-rpcconnect=127.0.0.1", "-datadir=${directory.toAbsolutePath()}",
            "-rpcport=$rpcPort", "-rpcclienttimeout=5", *args
        ).redirectError(ProcessBuilder.Redirect.DISCARD).start()
        val text = process.inputStream.bufferedReader().use { it.readText() }
        check(process.waitFor() == 0)
        return text.trim()
    }

    private fun optionalRpc(vararg args: String): JsonObject? {
        val text = rawRpc(*args)
        if (text.isBlank() || text.trim() == "null") return null
        return Json.parseToJsonElement(text).jsonObject
    }

    fun checkNetwork() {
        check(rpc("getblockchaininfo").getValue("chain").jsonPrimitive.content == "regtest")
        check(rawRpc("getblockhash", "0") == "0f9188f13cb7b2c71f2a335e3a4fc328bf5beb436012afca590b1a11466e2206")
        check(!rpc("getnetworkinfo").getValue("networkactive").jsonPrimitive.boolean)
    }

    private fun mempool() = rpc("getrawmempool", "false", "true")

    /** Public parent skeleton only. The funding wallet still checks signatures and policy before broadcast. */
    fun checkUnbroadcastParent(parent: Transaction) {
        checkNetwork()
        val inputs = parent.txIn.map { it.outPoint }
        require(inputs.isNotEmpty() && inputs.distinct().size == inputs.size)
        for (input in inputs) {
            val coin = requireNotNull(optionalRpc("gettxout", input.txid.toString(), input.index.toString(), "true"))
            require(coin.getValue("confirmations").jsonPrimitive.int > 0)
            val type = coin.getValue("scriptPubKey").jsonObject.getValue("type").jsonPrimitive.content
            require(type in setOf("witness_v0_keyhash", "witness_v0_scripthash", "witness_v1_taproot"))
        }
    }

    // Only a locally verified, durable signed release reaches this point. Never invoke wallet signing RPCs.
    override fun settle(order: OrderRequest, release: SignedRelease, coin: RegtestReceipt): Int {
        return when (val observed = inspectRelease(order, release, coin)) {
            is ReleaseObservation.Seen -> observed.depth
            is ReleaseObservation.Unspent -> {
                check(observed.eligible)
                check(rawRpc("sendrawtransaction", release.signedTx) == release.txid)
                0
            }
            ReleaseObservation.Missing -> error("Funding input unavailable")
        }
    }

    override fun inspectRelease(order: OrderRequest, release: SignedRelease, coin: RegtestReceipt): ReleaseObservation {
        require(order.network == chain && release.orderId == order.orderId)
        checkNetwork()
        val output = optionalRpc("gettxout", release.txid, "0", "true")
        if (output != null) return ReleaseObservation.Seen(output.getValue("confirmations").jsonPrimitive.int)
        if (mempool().getValue("txids").jsonArray.any { it.jsonPrimitive.content == release.txid }) {
            return ReleaseObservation.Seen(0)
        }
        val input = optionalRpc("gettxout", coin.txid, coin.index.toString(), "true")
        if (input == null) {
            // The recipient may already have spent vout 0. Check the active chain, not just the UTXO set.
            val height = rpc("getblockchaininfo").getValue("blocks").jsonPrimitive.int
            for (block in height downTo coin.height) {
                val hash = rawRpc("getblockhash", block.toString())
                val ids = rpc("getblock", hash, "1").getValue("tx").jsonArray
                if (ids.any { it.jsonPrimitive.content == release.txid }) return ReleaseObservation.Seen(height - block + 1)
            }
            return ReleaseObservation.Missing
        }
        val depth = input.getValue("confirmations").jsonPrimitive.int
        if (depth == 0) return ReleaseObservation.Missing
        val result = rawRpc("testmempoolaccept", """["${release.signedTx}"]""")
        val test = Json.parseToJsonElement(result).jsonArray.single().jsonObject
        check(test.getValue("txid").jsonPrimitive.content == release.txid)
        val tip = rpc("getblockchaininfo")
        check(input.getValue("bestblock") == tip.getValue("bestblockhash"))
        val live = coin.copy(height = tip.getValue("blocks").jsonPrimitive.int - depth + 1, confirmations = depth)
        return ReleaseObservation.Unspent(live, test.getValue("allowed").jsonPrimitive.boolean)
    }

    override fun fundingCursor() = rpc("getblockchaininfo").getValue("bestblockhash").jsonPrimitive.content to
        mempool().getValue("mempool_sequence").jsonPrimitive.content

    private fun pendingOutput(script: String, amount: Long): RegtestReceipt? {
        for (id in mempool().getValue("txids").jsonArray) {
            val txid = id.jsonPrimitive.content
            val tx = rpc("getrawtransaction", txid, "true")
            for (output in tx.getValue("vout").jsonArray) {
                val row = output.jsonObject
                if (!matchesOutput(row, script, amount)) continue
                val index = row.getValue("n").jsonPrimitive.int
                // A mempool child may already spend this output. Recheck the live UTXO.
                val coin = optionalRpc("gettxout", txid, index.toString(), "true") ?: continue
                if (coin.getValue("confirmations").jsonPrimitive.int == 0 && matchesOutput(coin, script, amount)) {
                    return RegtestReceipt(txid, index, 0, false, 0)
                }
            }
        }
        return null
    }

    fun transaction(txid: String, height: Int): String {
        return pretty.encodeToString(confirmedTransaction(txid, height))
    }

    private fun confirmedTransaction(txid: String, height: Int): JsonObject {
        require(txid.matches(Regex("[0-9a-f]{64}")) && height > 0)
        checkNetwork()
        val block = rpc("getblockstats", height.toString(), """["blockhash"]""")
        val hash = block.getValue("blockhash").jsonPrimitive.content
        val tx = rpc("getrawtransaction", txid, "true", hash)
        check(tx.getValue("in_active_chain").jsonPrimitive.boolean)
        check(tx.getValue("txid").jsonPrimitive.content == txid)
        return tx
    }

    override fun inspectTraderSpend(order: OrderRequest, receipt: RegtestReceipt, height: Int, txid: String): String {
        val tip = rpc("getblockchaininfo")
        val blocks = tip.getValue("blocks").jsonPrimitive.int
        require(height in receipt.height..blocks)
        val plan = traderPlans(order, receipt, blocks).single { it.spend.txid == txid }
        val result = requireNotNull(traderResult(order, receipt, plan, height, blocks))
        check(rpc("getblockchaininfo")["bestblockhash"] == tip["bestblockhash"])
        return result.display(order)
    }

    // One backwards pass for all missing deposits. No txindex or wallet history required.
    override fun traderSettlements(deposits: Map<String, Pair<OrderRequest, RegtestReceipt>>): Map<String, TraderSettlement> {
        if (deposits.isEmpty()) return emptyMap()
        checkNetwork()
        val tip = rpc("getblockchaininfo")
        val blocks = tip.getValue("blocks").jsonPrimitive.int
        val candidates = mutableMapOf<String, Pair<String, TraderFallback>>()
        for ((id, deposit) in deposits) {
            val (order, receipt) = deposit
            if (receipt.height !in 1..blocks) continue
            // A mempool-only spend still has a confirmed UTXO when mempool changes are excluded.
            if (optionalRpc("gettxout", receipt.txid, receipt.index.toString(), "false") != null) continue
            for (plan in traderPlans(order, receipt, blocks)) {
                candidates[plan.spend.txid] = id to plan
            }
        }
        val results = mutableMapOf<String, TraderSettlement>()
        val first = deposits.values.minOf { it.second.height }
        for (height in blocks downTo first) {
            if (candidates.isEmpty()) break
            val hash = rawRpc("getblockhash", height.toString())
            for (tx in rpc("getblock", hash, "1").getValue("tx").jsonArray) {
                val (id, plan) = candidates[tx.jsonPrimitive.content] ?: continue
                val (order, receipt) = deposits.getValue(id)
                candidates.entries.removeAll { it.value.first == id }
                if (height < receipt.height) continue
                val fundingHash = rawRpc("getblockhash", receipt.height.toString())
                val ids = rpc("getblock", fundingHash, "1").getValue("tx").jsonArray
                if (ids.none { it.jsonPrimitive.content == receipt.txid }) continue
                results[id] = traderResult(order, receipt, plan, height, blocks) ?: continue
            }
        }
        check(rpc("getblockchaininfo")["bestblockhash"] == tip["bestblockhash"])
        return results
    }

    /** Read-only. An absent output never establishes settlement or permission to fund again. */
    fun observeV6(candidate: RatingCandidate): V6Observation {
        checkNetwork()
        val cursor = fundingCursor()
        val plan = candidate.plan
        val funding = plan.funding
        val coin = optionalRpc("gettxout", funding.txid, funding.vout.toString(), "true")
        val confirmed = if (coin == null) optionalRpc("gettxout", funding.txid, funding.vout.toString(), "false") else coin
        val depth = confirmed?.getValue("confirmations")?.jsonPrimitive?.int
        val parent = when {
            depth == 0 -> rpc("getrawtransaction", funding.txid, "true")
            depth != null -> confirmedTransaction(funding.txid, rawRpc("getblockcount").toInt() - depth + 1)
            else -> null
        }
        val observation = if (parent != null) {
            check(sha256(parent.getValue("hex").jsonPrimitive.content.hexToByteArray()).toHexString() == funding.signedHash)
            check(matchesOutput(parent.getValue("vout").jsonArray[funding.vout].jsonObject,
                plan.contract.scriptPubKey, plan.terms.sats))
            when {
                coin == null -> V6Observation.SPEND_PENDING
                depth == 0 -> V6Observation.UNCONFIRMED
                else -> V6Observation.FUNDED
            }
        } else {
            // A spent output is absent from the UTXO set. Look up both transactions on the active branch.
            var hash = cursor.first
            var outcome: RatedSettlement? = null
            var result = V6Observation.NOT_SEEN
            while (true) {
                val block = rpc("getblock", hash, "1")
                val ids = block.getValue("tx").jsonArray.map { it.jsonPrimitive.content }
                if (candidate.txid in ids) {
                    outcome = candidate.confirmed(rpc("getrawtransaction", candidate.txid, "true", hash))
                }
                if (funding.txid in ids) {
                    val raw = rawRpc("getrawtransaction", funding.txid, "false", hash)
                    check(sha256(raw.hexToByteArray()).toHexString() == funding.signedHash)
                    result = when (outcome?.refund) {
                        null -> V6Observation.UNRESOLVED
                        true -> V6Observation.REFUNDED
                        false -> V6Observation.COMPLETED
                    }
                    break
                }
                hash = block["previousblockhash"]?.jsonPrimitive?.content ?: break
            }
            result
        }
        check(fundingCursor() == cursor) { "Regtest changed during observation" }
        return observation
    }

    /** One backwards pass on the small disconnected pilot chain, including already swept payouts. */
    fun confirmedRatings(candidates: List<RatingCandidate>): Map<String, RatedSettlement> {
        checkNetwork()
        val tip = rpc("getblockchaininfo").getValue("bestblockhash").jsonPrimitive.content
        val pending = candidates.associateBy { it.txid }.toMutableMap()
        require(pending.size == candidates.size)
        // Excluding the mempool keeps broadcast-only payouts pending without scanning old blocks.
        pending.values.removeAll { candidate ->
            val funding = candidate.plan.funding
            optionalRpc("gettxout", funding.txid, funding.vout.toString(), "false") != null
        }
        val result = mutableMapOf<String, RatedSettlement>()
        var hash = tip
        while (pending.isNotEmpty()) {
            val block = rpc("getblock", hash, "1")
            for (id in block.getValue("tx").jsonArray) {
                val txid = id.jsonPrimitive.content
                val candidate = pending.remove(txid) ?: continue
                val tx = rpc("getrawtransaction", txid, "true", hash)
                check(tx.getValue("in_active_chain").jsonPrimitive.boolean)
                candidate.confirmed(tx)?.let { result[candidate.plan.terms.id] = it }
            }
            hash = block["previousblockhash"]?.jsonPrimitive?.content ?: break
        }
        check(rpc("getblockchaininfo").getValue("bestblockhash").jsonPrimitive.content == tip)
        return result
    }

    private fun traderPlans(order: OrderRequest, receipt: RegtestReceipt, blocks: Int): List<TraderFallback> {
        val depth = blocks - receipt.height + 1
        val coin = FundingCoin("regtest", receipt.txid, receipt.index, blocks, depth,
            order.contract().scriptPubKey, order.order.sats)
        return listOf(false, true).map { TraderFallback(order, receipt.copy(confirmations = depth), it, coin) }
    }

    private fun traderResult(
        order: OrderRequest, receipt: RegtestReceipt, plan: TraderFallback, height: Int, blocks: Int
    ): TraderSettlement? {
        val contract = requireNotNull(order.agentEscrow)
        val funding = confirmedTransaction(receipt.txid, receipt.height)
        val output = funding.getValue("vout").jsonArray[receipt.index].jsonObject
        require(matchesOutput(output, contract.scriptPubKey, order.order.sats))
        val txid = plan.spend.txid
        val tx = confirmedTransaction(txid, height)
        // The txid commits to the outpoint and every output, but not the witness.
        val stack = tx.getValue("vin").jsonArray.single().jsonObject.getValue("txinwitness").jsonArray
            .map { it.jsonPrimitive.content }
        if (stack.size != 4 || stack.take(2).any { it.length != 128 }) return null
        if (stack[2] != contract.cooperativeScript || stack[3] != contract.cooperativeControlBlock) return null
        val notice = PayoutNotice(txid, blocks - height + 1, tx.getValue("blockhash").jsonPrimitive.content,
            plan.refund, traderProof = TraderProof(height, stack[0], stack[1]))
        return TraderSettlement(receipt.copy(confirmations = blocks - receipt.height + 1), notice)
    }

    // scantxoutset is exclusive. Only use it on this tiny disconnected test chain.
    @Synchronized
    override fun receipt(contract: RegtestEscrow, amount: Long): RegtestReceipt? {
        require(contract.network == chain)
        checkNetwork()
        val scan = rpc("scantxoutset", "start", """["addr(${contract.address})"]""")
        val match = confirmedOutput(scan, contract.scriptPubKey, amount)
            ?: pendingOutput(contract.scriptPubKey, amount) ?: return null
        // scantxoutset ignores mempool spends. Never propose a second spend of a pending input.
        val coin = optionalRpc("gettxout", match.txid, match.index.toString(), "true") ?: return null
        check(matchesOutput(coin, contract.scriptPubKey, amount))
        check(coin.getValue("confirmations").jsonPrimitive.int == match.confirmations)
        val marker = directory.resolve("test-buyer-${match.txid}")
        return match.copy(testBuyer = Files.isRegularFile(marker) && Files.readString(marker).trim() == contract.address)
    }
}

internal fun matchesOutput(row: JsonObject, script: String, sats: Long): Boolean =
    row.getValue("scriptPubKey").jsonObject.getValue("hex").jsonPrimitive.content == script &&
        row.getValue("value").jsonPrimitive.content.toBigDecimal().movePointRight(8).longValueExact() == sats

internal fun confirmedOutput(scan: JsonObject, script: String, sats: Long): RegtestReceipt? {
    check(scan.getValue("success").jsonPrimitive.boolean)
    val height = scan.getValue("height").jsonPrimitive.int
    return scan.getValue("unspents").jsonArray.firstNotNullOfOrNull { item ->
        val row = item.jsonObject
        val amount = row.getValue("amount").jsonPrimitive.content.toBigDecimal().movePointRight(8).longValueExact()
        val depth = height - row.getValue("height").jsonPrimitive.int + 1
        if (amount == sats && depth > 0 && row.getValue("scriptPubKey").jsonPrimitive.content == script) {
            RegtestReceipt(row.getValue("txid").jsonPrimitive.content, row.getValue("vout").jsonPrimitive.int,
                depth, false, row.getValue("height").jsonPrimitive.int)
        } else null
    }
}
