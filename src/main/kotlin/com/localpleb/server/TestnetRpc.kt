package com.localpleb.server

import java.util.concurrent.TimeUnit

internal const val WATCH_WALLET = "gobot-testnet3-watch"

internal fun interface CoreRpc {
    fun call(method: String, vararg arguments: String): String?
}

internal fun testnetRpc(): CoreRpc {
    val cli = System.getenv("LOCALPLEB_TESTNET3_CLI") ?: "bitcoin-cli"
    val host = System.getenv("LOCALPLEB_TESTNET3_SSH")
    // SSH joins command arguments into a shell command. Only fixed flags, a
    // validated executable and a known RPC method go there; data goes on stdin.
    require(cli == "bitcoin-cli" || cli.matches(Regex("/[a-zA-Z0-9_./-]+")))
    val ssh = if (host == null) emptyList() else {
        require(host.matches(Regex("[a-zA-Z0-9_][a-zA-Z0-9_.@-]*")))
        listOf("ssh", "-T", "-oBatchMode=yes", "-oStrictHostKeyChecking=yes", "-oConnectTimeout=7",
            "-oClearAllForwardings=yes", "-oForwardAgent=no", "-oControlMaster=auto",
            "-oControlPersist=30s", "-oControlPath=~/.ssh/gobot-%C", host)
    }
    return BitcoinCli(ssh + listOf(cli, "-testnet", "-rpcconnect=127.0.0.1", "-rpcport=18332"))
}

internal class BitcoinCli(private val command: List<String>) : CoreRpc {
    private val wallet = setOf("getwalletinfo", "getaddressinfo", "importdescriptors", "listunspent")
    private val node = setOf("getblockhash", "getbestblockhash", "getblockchaininfo", "getnetworkinfo",
        "getindexinfo", "getdescriptorinfo", "getrawtransaction", "gettxout", "testmempoolaccept", "sendrawtransaction")

    override fun call(method: String, vararg arguments: String): String? {
        require(method in node || method in wallet)
        require(arguments.none { '\n' in it || '\r' in it })
        val timeout = if (method == "importdescriptors") 300 else 15
        val flags = if (method in wallet) listOf("-rpcwallet=$WATCH_WALLET") else emptyList()
        val process = ProcessBuilder(command + flags + listOf("-rpcclienttimeout=$timeout", "-stdin", method))
            .redirectErrorStream(true).start()
        val watchdog = Thread.startVirtualThread {
            if (!process.waitFor(timeout + 10L, TimeUnit.SECONDS)) process.destroyForcibly()
        }
        try {
            process.outputStream.bufferedWriter().use { writer ->
                arguments.forEach { writer.write(it); writer.newLine() }
            }
            val bytes = process.inputStream.use { it.readNBytes(16_000_001) }
            check(bytes.size <= 16_000_000)
            val text = bytes.decodeToString(throwOnInvalidSequence = true).trim()
            if (process.waitFor() != 0) {
                // Only Core's specific "not found" response is a missing transaction.
                if (method == "getrawtransaction" && text.startsWith("error code: -5\nerror message:\nNo such mempool or blockchain transaction.")) {
                    return null
                }
                error("Testnet3 Core $method failed")
            }
            if (method == "gettxout" && (text.isEmpty() || text == "null")) return null
            return text.also { check(it.isNotBlank()) }
        } finally {
            if (process.isAlive) process.destroyForcibly()
            watchdog.join()
        }
    }
}
