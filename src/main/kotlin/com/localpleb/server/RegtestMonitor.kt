package com.localpleb.server

import com.localpleb.shared.escrow.RegtestEscrow
import com.localpleb.shared.escrow.RegtestReceipt
import com.localpleb.shared.escrow.SignedRelease
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.nio.file.Files
import java.nio.file.Path

internal class RegtestMonitor(private val cli: Path, private val directory: Path, private val rpcPort: Int = 18788) {
    private val pretty = Json { prettyPrint = true }
    private fun rpc(vararg args: String) = checkNotNull(optionalRpc(*args))

    private fun rawRpc(vararg args: String): String {
        val process = ProcessBuilder(
            cli.toString(), "-regtest", "-datadir=${directory.toAbsolutePath()}",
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
        check(!rpc("getnetworkinfo").getValue("networkactive").jsonPrimitive.boolean)
    }

    private fun mempool() = rpc("getrawmempool", "false", "true")

    // Only a locally verified, durable signed release reaches this point. Never invoke wallet signing RPCs.
    fun settle(release: SignedRelease, coin: RegtestReceipt): Int {
        return checkRelease(release, coin, broadcast = true)
    }

    fun inspectRelease(release: SignedRelease, coin: RegtestReceipt): Int =
        checkRelease(release, coin, broadcast = false)

    private fun checkRelease(release: SignedRelease, coin: RegtestReceipt, broadcast: Boolean): Int {
        checkNetwork()
        val output = optionalRpc("gettxout", release.txid, "0", "true")
        if (output != null) return output.getValue("confirmations").jsonPrimitive.int
        if (mempool().getValue("txids").jsonArray.any { it.jsonPrimitive.content == release.txid }) return 0
        val input = optionalRpc("gettxout", coin.txid, coin.index.toString(), "true")
        if (input == null) {
            // The recipient may already have spent vout 0. Check the active chain, not just the UTXO set.
            val height = rpc("getblockchaininfo").getValue("blocks").jsonPrimitive.int
            for (block in height downTo coin.height) {
                val hash = rawRpc("getblockhash", block.toString())
                val ids = rpc("getblock", hash, "1").getValue("tx").jsonArray
                if (ids.any { it.jsonPrimitive.content == release.txid }) return height - block + 1
            }
            error("Funding input unavailable; no matching payout")
        }
        check(input.getValue("confirmations").jsonPrimitive.int > 0)
        val result = rawRpc("testmempoolaccept", """["${release.signedTx}"]""")
        val test = Json.parseToJsonElement(result).jsonArray.single().jsonObject
        check(test.getValue("allowed").jsonPrimitive.boolean)
        check(test.getValue("txid").jsonPrimitive.content == release.txid)
        if (broadcast) check(rawRpc("sendrawtransaction", release.signedTx) == release.txid)
        else return -1 // Eligible for a later retry, not actually in the mempool.
        return 0
    }

    fun fundingCursor() = rpc("getblockchaininfo").getValue("bestblockhash").jsonPrimitive.content to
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
        require(txid.matches(Regex("[0-9a-f]{64}")) && height > 0)
        val block = rpc("getblockstats", height.toString(), """["blockhash"]""")
        val hash = block.getValue("blockhash").jsonPrimitive.content
        val tx = rpc("getrawtransaction", txid, "true", hash)
        check(tx.getValue("in_active_chain").jsonPrimitive.boolean)
        return pretty.encodeToString(tx)
    }

    // scantxoutset is exclusive. Only use it on this tiny disconnected test chain.
    @Synchronized
    fun receipt(contract: RegtestEscrow, amount: Long): RegtestReceipt? {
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
