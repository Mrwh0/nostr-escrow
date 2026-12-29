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
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlin.time.Clock

private val hash = Regex("[0-9a-f]{64}")

internal class TestnetMonitor(private val rpc: CoreRpc = testnetRpc()) : SettlementMonitor {
    override val chain = BitcoinNetwork.TESTNET3
    private fun get(method: String, vararg args: String) = checkNotNull(rpc.call(method, *args))
    private fun json(method: String, vararg args: String) = Json.parseToJsonElement(get(method, *args))
    private fun JsonObject.field(key: String) = getValue(key).jsonPrimitive

    private class MovingTip : IllegalStateException("Testnet3 node, index or wallet changed during observation")

    private fun <T> retryRead(read: () -> T): T {
        repeat(2) {
            try {
                return read()
            } catch (_: MovingTip) {
                Thread.sleep(150)
            }
        }
        return read()
    }

    fun nodeTip() = retryRead { readTip() }

    private fun readTip(): Pair<String, String> {
        check(get("getblockhash", "0") == chain.genesis) { "Expected Testnet3 genesis" }
        val info = json("getblockchaininfo").jsonObject
        val height = info.field("blocks").int
        val tip = info.field("bestblockhash").content
        check(info.field("chain").content == "test" && height > 0 && hash.matches(tip))
        check(!info.field("initialblockdownload").boolean)
        if (info.field("headers").int != height) throw MovingTip()
        val network = json("getnetworkinfo").jsonObject
        check(network.field("networkactive").boolean && network.field("connections").int > 0)
        val index = json("getindexinfo", "txindex").jsonObject.getValue("txindex").jsonObject
        check(index.field("synced").boolean) { "Testnet3 txindex not synchronized" }
        if (index.field("best_block_height").int != height || get("getbestblockhash") != tip) throw MovingTip()
        return tip to height.toString()
    }

    override fun fundingCursor() = retryRead { readCursor() }

    private fun readCursor(): Pair<String, String> {
        val tip = readTip()
        val wallet = json("getwalletinfo").jsonObject
        check(wallet.field("walletname").content == WATCH_WALLET && wallet.field("descriptors").boolean &&
            !wallet.field("private_keys_enabled").boolean && !wallet.field("external_signer").boolean)
        check(wallet["scanning"] == JsonPrimitive(false)) { "Watch wallet still scanning" }
        val block = wallet.getValue("lastprocessedblock").jsonObject
        if (block.field("hash").content != tip.first || block.field("height").content != tip.second) throw MovingTip()
        return tip
    }

    private fun <T> stable(read: (Int) -> T): T = retryRead {
        val (tip, height) = readCursor()
        val result = read(height.toInt())
        if (get("getbestblockhash") != tip) throw MovingTip()
        result
    }

    private fun watched(contract: RegtestEscrow): Boolean {
        val info = json("getaddressinfo", contract.address).jsonObject
        check(info.field("scriptPubKey").content == contract.scriptPubKey)
        return info.field("ismine").boolean
    }

    override fun watch(order: OrderRequest) {
        require(order.network == chain)
        val contract = order.contract()
        require(contract.network == chain)
        fundingCursor()
        if (watched(contract)) return
        val descriptor = json("getdescriptorinfo", "addr(${contract.address})").jsonObject.field("descriptor").content
        check(descriptor.substringBefore('#') == "addr(${contract.address})")
        // Replay may be the first time this node sees an already funded contract.
        val since = minOf(order.rumor.createdAt, Clock.System.now().epochSeconds)
        require(since > 0)
        val request = """[{"desc":"$descriptor","timestamp":$since,"active":false}]"""
        check(json("importdescriptors", request).jsonArray.single().jsonObject.field("success").boolean)
        fundingCursor()
        check(watched(contract))
    }

    private data class Indexed(val tx: Transaction, val depth: Int, val block: String?)

    private fun transaction(id: String, tip: Int): Indexed? {
        require(hash.matches(id))
        val raw = rpc.call("getrawtransaction", id, "1") ?: return null
        val row = Json.parseToJsonElement(raw).jsonObject
        val tx = Transaction.read(row.field("hex").content)
        check(tx.txid.toString() == id && row.field("txid").content == id)
        val depth = row["confirmations"]?.jsonPrimitive?.int ?: 0
        val block = row["blockhash"]?.jsonPrimitive?.content
        if (block == null) check(depth == 0)
        else {
            if (depth == 0) return null // Indexed, but only in a disconnected block.
            if (depth !in 1..tip || get("getblockhash", (tip - depth + 1).toString()) != block) throw MovingTip()
        }
        return Indexed(tx, depth, block)
    }

    private fun unspent(id: String, index: Int): JsonObject? {
        require(hash.matches(id) && index >= 0)
        return rpc.call("gettxout", id, index.toString(), "true")?.let { Json.parseToJsonElement(it).jsonObject }
    }

    override fun receipt(contract: RegtestEscrow, amount: Long): RegtestReceipt? {
        require(contract.network == chain)
        return stable { tip ->
            check(watched(contract)) { "Escrow descriptor not registered" }
            val rows = json("listunspent", "0", "9999999", """["${contract.address}"]""", "true").jsonArray
            val matches = rows.mapNotNull {
                val row = it.jsonObject
                if (row.field("amount").content.toBigDecimal().movePointRight(8).longValueExact() != amount) return@mapNotNull null
                val id = row.field("txid").content
                val index = row.field("vout").int
                val coin = unspent(id, index) ?: return@mapNotNull null
                check(matchesOutput(coin, contract.scriptPubKey, amount) && !coin.field("coinbase").boolean)
                val indexed = checkNotNull(transaction(id, tip))
                val output = indexed.tx.txOut[index]
                check(output.amount.sat == amount && output.publicKeyScript.toHex() == contract.scriptPubKey)
                check(coin.field("confirmations").int == indexed.depth && row.field("confirmations").int == indexed.depth)
                RegtestReceipt(id, index, indexed.depth, false, if (indexed.depth == 0) 0 else tip - indexed.depth + 1)
            }
            if (matches.isEmpty()) null else matches.single()
        }
    }

    override fun inspectRelease(
        order: OrderRequest, release: SignedRelease, coin: RegtestReceipt
    ): ReleaseObservation = stable { tip ->
        require(order.network == chain && release.orderId == order.orderId)
        val tx = Transaction.read(release.signedTx)
        val input = tx.txIn.single().outPoint
        require(tx.txid.toString() == release.txid && input.txid.toString() == coin.txid &&
            input.index == coin.index.toLong() && !coin.testBuyer)
        val funding = transaction(coin.txid, tip) ?: return@stable ReleaseObservation.Missing
        val depth = funding.depth
        if (depth == 0) return@stable ReleaseObservation.Missing
        val height = tip - depth + 1
        val parent = funding.tx.txOut[coin.index]
        check(parent.publicKeyScript.toHex() == order.contract().scriptPubKey && parent.amount.sat == order.order.sats)
        val output = unspent(coin.txid, coin.index)
        if (output == null) {
            val spend = transaction(release.txid, tip) ?: return@stable ReleaseObservation.Missing
            check(spend.depth <= depth && spend.tx.txIn.single().outPoint == input)
            return@stable ReleaseObservation.Seen(spend.depth)
        }
        check(matchesOutput(output, parent.publicKeyScript.toHex(), parent.amount.sat) &&
            output.field("confirmations").int == depth)
        val live = coin.copy(height = height, confirmations = depth)
        val indexed = FundingCoin(chain.id, coin.txid, coin.index, tip, depth, parent.publicKeyScript.toHex(), parent.amount.sat)
        val eligible = try {
            indexed.validate(order, coin, release.mediated)
            true
        } catch (_: IllegalArgumentException) {
            // A reorg can leave a signed release temporarily ineligible. Keep it held.
            false
        }
        ReleaseObservation.Unspent(live, eligible)
    }

    override fun settle(order: OrderRequest, release: SignedRelease, coin: RegtestReceipt): Int {
        when (val observed = inspectRelease(order, release, coin)) {
            is ReleaseObservation.Seen -> return observed.depth
            is ReleaseObservation.Unspent -> check(observed.eligible)
            ReleaseObservation.Missing -> error("Deposit unavailable")
        }
        val result = json("testmempoolaccept", """["${release.signedTx}"]""").jsonArray.single().jsonObject
        check(result.field("txid").content == release.txid && result.field("allowed").boolean)
        check(get("sendrawtransaction", release.signedTx) == release.txid)
        return 0
    }

    override fun traderSettlements(deposits: Map<String, Pair<OrderRequest, RegtestReceipt>>): Map<String, TraderSettlement> =
        deposits.mapNotNull { (id, pair) ->
            val (order, receipt) = pair
            require(order.network == chain && order.asyncV6)
            val result = stable { tip ->
                if (tip - receipt.height < V6_RECOVERY_BLOCKS || unspent(receipt.txid, receipt.index) != null) return@stable null
                val funding = transaction(receipt.txid, tip) ?: return@stable null
                if (funding.depth != tip - receipt.height + 1) return@stable null
                val live = receipt.copy(confirmations = funding.depth)
                val contract = order.contract()
                val output = funding.tx.txOut[receipt.index]
                val coin = FundingCoin(chain.id, receipt.txid, receipt.index, tip, live.confirmations,
                    output.publicKeyScript.toHex(), output.amount.sat)
                // txindex can find a swept payout but cannot look up an arbitrary spender by prevout.
                val (plan, spend) = listOf(false, true).mapNotNull { refund ->
                    val plan = TraderFallback(order, live, refund, coin)
                    transaction(plan.spend.txid, tip)?.takeIf { it.depth > 0 }?.let { plan to it }
                }.singleOrNull() ?: return@stable null
                val height = tip - spend.depth + 1
                if (height - receipt.height < V6_RECOVERY_BLOCKS) return@stable null
                val stack = spend.tx.txIn.single().witness.stack.map { it.toHex() }
                if (stack.size != 4 || stack[2] != contract.cooperativeScript ||
                    stack[3] != contract.cooperativeControlBlock) return@stable null
                TraderSettlement(live, PayoutNotice(plan.spend.txid, spend.depth,
                    checkNotNull(spend.block), plan.refund,
                    traderProof = TraderProof(height, stack[0], stack[1])))
            }
            result?.let { id to it }
        }.toMap()

    override fun inspectTraderSpend(order: OrderRequest, receipt: RegtestReceipt, height: Int, txid: String): String {
        val id = order.orderId
        val result = traderSettlements(mapOf(id to (order to receipt))).getValue(id)
        require(result.notice.txid == txid && result.notice.traderProof?.height == height)
        return result.display(order)
    }
}
