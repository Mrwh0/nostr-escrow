package com.localpleb.server

import com.localpleb.shared.crypto.secp.PrivateKey
import com.localpleb.shared.escrow.FundingCommitment
import com.localpleb.shared.escrow.Preauthorization
import com.localpleb.shared.escrow.PreauthorizedEscrow
import com.localpleb.shared.nostr.models.NostrEnvelope
import fr.acinq.bitcoin.Transaction
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.nio.file.Path
import java.util.concurrent.TimeUnit

/** Separate JVM with only the disposable operator identity and the public request, no round handles. */
@Serializable
internal data class RestartedDesk(
    val terms: PreauthorizedEscrow, val funding: FundingCommitment, val attempt: String,
    val skeleton: String, val invitation: NostrEnvelope, val proposal: NostrEnvelope,
    val requests: List<NostrEnvelope>, val replaceAttempt: String? = null
) {
    fun run(key: PrivateKey, cli: Path, directory: Path, port: Int): AuthorizationCopies =
        Json.decodeFromString(execute(key, cli, directory, port, null))

    fun interrupt(key: PrivateKey, cli: Path, directory: Path, port: Int, at: ApprovalWrite) {
        check(execute(key, cli, directory, port, at).isEmpty())
    }

    private fun execute(key: PrivateKey, cli: Path, directory: Path, port: Int, at: ApprovalWrite?): String {
        val java = Path.of(System.getProperty("java.home"), "bin", "java")
        val child = ProcessBuilder(java.toString(), "-cp", System.getProperty("localpleb.testClasspath"),
            RestartedDesk::class.java.name, cli.toString(), directory.toString(), "$port", at?.name.orEmpty())
            .redirectError(ProcessBuilder.Redirect.INHERIT).start()
        try {
            child.outputStream.use {
                it.write(key.value)
                it.write(Json.encodeToString(this).encodeToByteArray())
            }
            val output = child.inputStream.bufferedReader().use { it.readText() }
            check(child.waitFor(20, TimeUnit.SECONDS) && child.exitValue() == if (at == null) 0 else 73)
            return output
        } finally {
            child.destroy()
        }
    }

    companion object {
        @JvmStatic
        fun main(args: Array<String>) {
            check(System.getenv("LOCALPLEB_CORE_TEST") == "1")
            val identity = PrivateKey(System.`in`.readNBytes(32))
            try {
                val request = Json.decodeFromString<RestartedDesk>(System.`in`.bufferedReader().readText())
                val directory = Path.of(args[1])
                val core = RegtestMonitor(Path.of(args[0]), directory, args[2].toInt())
                val desk = PreauthorizationDesk(identity, directory, core) { phase ->
                    if (phase.name == args[3]) Runtime.getRuntime().halt(73)
                }
                with(request) {
                    val plan = Preauthorization(terms, funding, attempt)
                    val copies = desk.authorize(plan, Transaction.read(skeleton), invitation, proposal, requests, replaceAttempt)
                    print(Json.encodeToString(copies))
                }
            } finally {
                identity.value.fill(0)
            }
        }
    }
}
