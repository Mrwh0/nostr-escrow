package com.localpleb.server

import com.localpleb.shared.crypto.encodeNostrBech32
import com.localpleb.shared.crypto.secp.PrivateKey
import com.localpleb.shared.nostr.NostrDataSource
import com.localpleb.shared.nostr.models.Filter
import com.localpleb.shared.nostr.models.NostrEnvelope
import com.localpleb.shared.nostr.models.PublicationStatus
import com.localpleb.shared.nostr.nip17.GIFT_WRAP
import io.ktor.client.HttpClient
import io.ktor.client.engine.cio.CIO
import io.ktor.client.plugins.websocket.WebSockets
import kotlinx.serialization.json.Json
import java.net.ServerSocket
import java.net.Socket
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermissions
import java.util.concurrent.TimeUnit

internal class PrivateV6Relay(private val nak: String) : AutoCloseable {
    val port = ServerSocket(0).use { it.localPort }
    val url = "ws://127.0.0.1:$port"
    private fun start() = ProcessBuilder(nak, "serve", "--hostname", "127.0.0.1", "--port", "$port")
        .redirectOutput(ProcessBuilder.Redirect.DISCARD).redirectError(ProcessBuilder.Redirect.DISCARD).start()
    private var process = start()
    private val client = NostrDataSource(HttpClient(CIO) { install(WebSockets) })

    suspend fun seed(events: List<NostrEnvelope>) {
        process.outputStream.close()
        check((1..100).any {
            Thread.sleep(50)
            runCatching { Socket("127.0.0.1", port).close() }.isSuccess
        } && process.isAlive)
        for (event in events) publish(event)
    }

    suspend fun publish(event: NostrEnvelope) {
        check(event.kind == GIFT_WRAP)
        val result = client.publishEventToRelaysWithStatus(listOf(url), event).getValue(url)
        check(result.status == PublicationStatus.SUCCESS)
    }

    fun disconnect() {
        process.destroy()
        check(process.waitFor(10, TimeUnit.SECONDS))
    }

    suspend fun reconnect() {
        check(!process.isAlive)
        process = start()
        seed(emptyList())
    }

    suspend fun receive(recipient: String, id: String): NostrEnvelope {
        val filter = Filter(kinds = listOf(GIFT_WRAP), p = listOf(recipient), limit = 50)
        return checkNotNull(client.fetchPage(url, filter)).single { it.id == id }
    }

    suspend fun all() = checkNotNull(client.fetchPage(url, Filter(limit = 50))).also { page ->
        check(page.all { it.kind == GIFT_WRAP })
    }

    fun dispatch(approval: V6DispatchApproval, key: PrivateKey, home: Path, bin: Path, corePort: Int) {
        val file = home.resolve("review.json")
        Files.writeString(file, Json.encodeToString(approval))
        val privateMode = PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------"))
        val identity = Files.createTempFile(home, "disposable-operator-", ".env", privateMode)
        try {
            val secret = encodeNostrBech32("nsec", key.value)
            val npub = encodeNostrBech32("npub", key.xOnlyPublicKey().value)
            Files.writeString(identity, "NOSTR_PARTICIPANT_NSEC=$secret\nNOSTR_PARTICIPANT_NPUB=$npub\n")
            val child = ProcessBuilder(Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                "-cp", System.getProperty("localpleb.testClasspath"), "com.localpleb.server.ApplicationKt",
                "--dispatch-regtest-v6", file.toString(), "$port").apply {
                environment().putAll(mapOf("ESCROW_IDENTITY_FILE" to identity.toString(),
                    "LOCALPLEB_OPERATOR_HOME" to home.toString(), "LOCALPLEB_CORE_DATADIR" to home.toString(),
                    "LOCALPLEB_CORE_RPC_PORT" to "$corePort", "BITCOIN_BIN" to bin.toString()))
                redirectError(ProcessBuilder.Redirect.INHERIT)
            }.start()
            try {
                check(child.waitFor(45, TimeUnit.SECONDS) && child.exitValue() == 0)
            } finally {
                child.destroy()
            }
        } finally {
            Files.delete(identity)
        }
    }

    override fun close() {
        try { disconnect() } finally { client.close() }
    }
}
