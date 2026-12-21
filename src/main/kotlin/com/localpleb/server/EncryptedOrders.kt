package com.localpleb.server

import kotlinx.serialization.Serializable
import kotlinx.serialization.SerialName
import kotlinx.serialization.json.Json
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermission
import java.security.SecureRandom
import java.util.Base64
import java.util.concurrent.TimeUnit
import javax.crypto.Cipher
import javax.crypto.Mac
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

@Serializable
private data class SealedOrder(
    val lookup: String, val revision: Long, val payload: String, @SerialName("sealed_at") val sealedAt: String? = null
)

@Serializable
private data class JournalEntry(val previous: String, val generation: String, val payload: String)

@Serializable
private data class SealedSnapshot(
    val generation: String, val version: Int, val payload: String, val orders: List<SealedOrder>,
    val checkpoint: String? = null, val journal: List<JournalEntry> = emptyList()
)

private const val READ_SNAPSHOT = "SELECT data FROM localpleb.snapshot;"

private fun privateBytes(path: Path): ByteArray {
    require(Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS))
    require(Files.getPosixFilePermissions(path).all {
        it == PosixFilePermission.OWNER_READ || it == PosixFilePermission.OWNER_WRITE
    })
    return Files.readAllBytes(path)
}

/** The socket contains ciphertext only. Key files are never passed to psql. */
internal class EncryptedOrders(private val socket: Path, private val keys: Path) {
    private val random = SecureRandom()
    private val loaded = Json.decodeFromString<SealedSnapshot>(query(READ_SNAPSHOT))
    private val base = loaded.checkpoint ?: loaded.generation
    private var generation = loaded.generation
    private val version = loaded.version
    private val dataKey = key("data-$version")
    private val indexKey = key("lookup")

    init {
        require(generation.matches(Regex("[0-9a-f]{32}")) && version > 0)
    }

    private fun query(sql: String): String {
        require(socket.isAbsolute && ',' !in socket.toString())
        val builder = ProcessBuilder(
            "psql", "-X", "-w", "-qAt", "-h", socket.toString(), "-p", "5432", "-d", "postgres",
            "-U", "lp_writer", "-v", "ON_ERROR_STOP=1", "-f", "-"
        ).redirectError(ProcessBuilder.Redirect.DISCARD)
        builder.environment().apply {
            clear()
            put("PGCONNECT_TIMEOUT", "5")
            put("PGOPTIONS", "-c statement_timeout=30000 -c lock_timeout=5000 -c search_path=pg_catalog")
        }
        val process = builder.start()
        try {
            process.outputStream.bufferedWriter().use { it.appendLine(sql) }
            val output = process.inputStream.bufferedReader().use { it.readText() }
            check(process.waitFor(35, TimeUnit.SECONDS) && process.exitValue() == 0) {
                "Encrypted operator database unavailable or stale; reload before retrying"
            }
            return output
        } finally {
            if (process.isAlive) process.destroyForcibly()
        }
    }

    private fun key(name: String): ByteArray {
        val variable = "LOCALPLEB_REGTEST_" + name.uppercase().replace('-', '_')
        val entry = Regex("""^\s*(?:export\s+)?$variable\s*=""")
        val line = privateBytes(keys).decodeToString().lineSequence().single { entry.containsMatchIn(it) }
        require(line.matches(Regex("$variable=[0-9a-f]{64}"))) { "Invalid operator key entry" }
        return line.substringAfter('=').hexToByteArray()
    }

    private fun lookup(id: String) = Mac.getInstance("HmacSHA256").run {
        init(SecretKeySpec(indexKey, algorithm))
        doFinal(id.encodeToByteArray()).toHexString()
    }

    private fun cipher(mode: Int, key: ByteArray, nonce: ByteArray, context: String) =
        Cipher.getInstance("AES/GCM/NoPadding").apply {
            init(mode, SecretKeySpec(key, "AES"), GCMParameterSpec(128, nonce))
            updateAAD("localpleb:regtest:$context".encodeToByteArray())
        }

    private fun open(context: String, encoded: String, key: ByteArray = dataKey): String {
        val bytes = Base64.getDecoder().decode(encoded)
        val cipher = cipher(Cipher.DECRYPT_MODE, key, bytes.copyOf(12), context)
        return cipher.doFinal(bytes, 12, bytes.size - 12).decodeToString(throwOnInvalidSequence = true)
    }

    private fun seal(context: String, text: String): String {
        val nonce = ByteArray(12).also(random::nextBytes)
        val encrypted = cipher(Cipher.ENCRYPT_MODE, dataKey, nonce, context).doFinal(text.encodeToByteArray())
        return Base64.getEncoder().encodeToString(nonce + encrypted)
    }

    fun identity() = open("identity", privateBytes(socket.resolve("operator.enc")).decodeToString(), key("identity"))

    fun mailbox() = open("$version:$base:mailbox", loaded.payload)

    fun replay(restore: (String) -> Unit) {
        var cursor = base
        for (entry in loaded.journal) {
            check(entry.previous == cursor)
            restore(open("$version:$cursor:delta:${entry.generation}", entry.payload))
            cursor = entry.generation
        }
        check(cursor == generation) { "Incomplete operator journal" }
    }

    fun verify(orders: List<CsvOrder>) {
        val index = loaded.orders.associateBy { it.lookup }
        check(index.size == orders.size && loaded.orders.size == orders.size)
        for (order in orders) {
            val id = lookup(order.request.rumor.id)
            val item = index.getValue(id)
            check(item.revision == order.revision)
            check(open("$version:${item.sealedAt ?: base}:order:$id:${item.revision}", item.payload) == order.row())
        }
    }

    fun commit(delta: String, orders: List<CsvOrder>) {
        val next = ByteArray(16).also(random::nextBytes).toHexString()
        val rows = orders.map {
            val id = lookup(it.request.rumor.id)
            SealedOrder(id, it.revision, seal("$version:$next:order:$id:${it.revision}", it.row()))
        }
        val snapshot = SealedSnapshot(next, version, seal("$version:$generation:delta:$next", delta), rows)
        // Only hex, integers and Base64 from this process enter the SQL literal.
        val encoded = Json.encodeToString(snapshot)
        check('\'' !in encoded && '\\' !in encoded)
        query("SELECT localpleb.commit_delta('$generation', '$encoded'::jsonb);")
        generation = next
    }
}
