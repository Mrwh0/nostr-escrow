package com.localpleb.server

import com.localpleb.shared.bitcoin.BitcoinNetwork
import com.localpleb.shared.escrow.FundingCoin
import com.localpleb.shared.escrow.OrderRequest
import com.localpleb.shared.escrow.PayoutNotice
import com.localpleb.shared.escrow.RegtestEscrow
import com.localpleb.shared.escrow.RegtestReceipt
import com.localpleb.shared.escrow.SignedRelease
import com.localpleb.shared.escrow.TraderFallback
import com.localpleb.shared.escrow.TraderProof
import com.localpleb.shared.escrow.V6_RECOVERY_BLOCKS
import fr.acinq.bitcoin.Transaction
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import java.net.HttpURLConnection
import java.net.URI

private const val API = "https://blockstream.info/testnet/api"
private const val LIMIT = 8_000_000
private val hash = Regex("[0-9a-f]{64}")

private fun blockstream(path: String, body: String?): String {
    val connection = URI(API + path).toURL().openConnection() as HttpURLConnection
    try {
        connection.instanceFollowRedirects = false
        connection.connectTimeout = 5000
        connection.readTimeout = 15000
        if (body != null) {
            require(path == "/tx")
            connection.doOutput = true
            connection.setRequestProperty("Content-Type", "text/plain")
            connection.outputStream.use { it.write(body.encodeToByteArray()) }
        }
        check(connection.responseCode == 200) { "Blockstream HTTP ${connection.responseCode}" }
        val bytes = connection.inputStream.use { it.readNBytes(LIMIT + 1) }
        check(bytes.size <= LIMIT)
        return bytes.decodeToString(throwOnInvalidSequence = true).trim()
    } finally {
        connection.disconnect()
    }
}

/** Esplora is trusted for chain inclusion. Reconstruct transaction IDs and outputs locally. */
internal class TestnetMonitor(private val request: (String, String?) -> String = ::blockstream) : SettlementMonitor {
    override val chain = BitcoinNetwork.TESTNET3
    private fun get(path: String) = request(path, null)
    private fun json(path: String) = Json.parseToJsonElement(get(path))

    override fun fundingCursor(): Pair<String, String> {
        check(get("/block-height/0") == chain.genesis)
        val height = get("/blocks/tip/height").toInt().also { require(it > 0) }
        val tip = get("/block-height/$height")
        require(hash.matches(tip) && get("/blocks/tip/hash") == tip)
        return tip to height.toString()
    }

    private fun <T> stable(read: (Int) -> T): T {
        val (tip, height) = fundingCursor()
        val result = read(height.toInt())
        check(get("/blocks/tip/hash") == tip)
        return result
    }

    private fun JsonObject.height(tip: Int): Int {
        if (!getValue("confirmed").jsonPrimitive.boolean) {
            require("block_height" !in this && "block_hash" !in this)
            return 0
        }
        val height = getValue("block_height").jsonPrimitive.int
        val block = getValue("block_hash").jsonPrimitive.content
        require(height in 1..tip && hash.matches(block) && this@TestnetMonitor.get("/block-height/$height") == block)
        return height
    }

    private fun transaction(id: String): Transaction {
        require(hash.matches(id))
        return Transaction.read(get("/tx/$id/hex")).also { require(it.txid.toString() == id) }
    }

    private fun spender(id: String, index: Int): String? {
        val result = json("/tx/$id/outspend/$index").jsonObject
        if (!result.getValue("spent").jsonPrimitive.boolean) return null
        return result.getValue("txid").jsonPrimitive.content.also { require(hash.matches(it)) }
    }

    override fun receipt(contract: RegtestEscrow, amount: Long): RegtestReceipt? {
        require(contract.network == chain)
        return stable { tip ->
            val matches = json("/address/${contract.address}/utxo").jsonArray.map { it.jsonObject }
                .filter { it.getValue("value").jsonPrimitive.long == amount }
            if (matches.isEmpty()) return@stable null
            val row = matches.single()
            val id = row.getValue("txid").jsonPrimitive.content
            val index = row.getValue("vout").jsonPrimitive.int
            val output = transaction(id).txOut[index]
            check(output.amount.sat == amount && output.publicKeyScript.toHex() == contract.scriptPubKey)
            val status = json("/tx/$id/status").jsonObject
            require(status == row.getValue("status"))
            val height = status.height(tip)
            if (spender(id, index) != null) return@stable null
            RegtestReceipt(id, index, if (height == 0) 0 else tip - height + 1, false, height)
        }
    }

    override fun inspectRelease(release: SignedRelease, coin: RegtestReceipt): ReleaseObservation = stable { tip ->
        val tx = Transaction.read(release.signedTx)
        val input = tx.txIn.single().outPoint
        require(tx.txid.toString() == release.txid && input.txid.toString() == coin.txid &&
            input.index == coin.index.toLong() && !coin.testBuyer)
        val height = json("/tx/${coin.txid}/status").jsonObject.height(tip)
        if (height == 0) return@stable ReleaseObservation.Missing
        when (spender(coin.txid, coin.index)) {
            null -> {
                val depth = tip - height + 1
                val live = coin.copy(height = height, confirmations = depth)
                ReleaseObservation.Unspent(live, height == coin.height && depth >= coin.confirmations &&
                    (!release.mediated || depth >= 144))
            }
            release.txid -> {
                val mined = json("/tx/${release.txid}/status").jsonObject.height(tip)
                require(mined == 0 || mined >= height)
                check(transaction(release.txid).txIn.single().outPoint == input)
                ReleaseObservation.Seen(if (mined == 0) 0 else tip - mined + 1)
            }
            else -> ReleaseObservation.Missing
        }
    }

    override fun settle(release: SignedRelease, coin: RegtestReceipt): Int {
        when (val observed = inspectRelease(release, coin)) {
            is ReleaseObservation.Seen -> return observed.depth
            is ReleaseObservation.Unspent -> check(observed.eligible)
            ReleaseObservation.Missing -> error("Deposit unavailable")
        }
        check(request("/tx", release.signedTx) == release.txid)
        return 0
    }

    override fun traderSettlements(deposits: Map<String, Pair<OrderRequest, RegtestReceipt>>): Map<String, TraderSettlement> =
        deposits.mapNotNull { (id, pair) ->
            val (order, receipt) = pair
            require(order.network == chain && order.asyncV6)
            val result = stable { tip ->
                val spend = spender(receipt.txid, receipt.index) ?: return@stable null
                val status = json("/tx/$spend/status").jsonObject
                val height = status.height(tip)
                if (height - receipt.height < V6_RECOVERY_BLOCKS) return@stable null
                require(json("/tx/${receipt.txid}/status").jsonObject.height(tip) == receipt.height)
                val live = receipt.copy(confirmations = tip - receipt.height + 1)
                val contract = order.contract()
                val output = transaction(receipt.txid).txOut[receipt.index]
                val coin = FundingCoin(chain.id, receipt.txid, receipt.index, tip, live.confirmations,
                    output.publicKeyScript.toHex(), output.amount.sat)
                val plan = listOf(false, true).map { TraderFallback(order, live, it, coin) }
                    .singleOrNull { it.spend.txid == spend } ?: return@stable null
                val stack = transaction(spend).txIn.single().witness.stack.map { it.toHex() }
                if (stack.size != 4 || stack[2] != contract.cooperativeScript ||
                    stack[3] != contract.cooperativeControlBlock) return@stable null
                TraderSettlement(live, PayoutNotice(spend, tip - height + 1,
                    status.getValue("block_hash").jsonPrimitive.content, plan.refund,
                    traderProof = TraderProof(height, stack[0], stack[1])))
            }
            result?.let { id to it }
        }.toMap()

    override fun inspectTraderSpend(order: OrderRequest, receipt: RegtestReceipt, height: Int, txid: String): String {
        val id = order.rumor.id
        val result = traderSettlements(mapOf(id to (order to receipt))).getValue(id)
        require(result.notice.txid == txid && result.notice.traderProof?.height == height)
        return result.display(order)
    }
}
