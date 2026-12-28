package com.localpleb.server

import com.localpleb.shared.escrow.DEMO_DELAY
import com.localpleb.shared.escrow.RegtestEscrow
import com.localpleb.shared.escrow.RegtestQuote
import com.localpleb.shared.escrow.RegtestReceipt
import fr.acinq.bitcoin.ByteVector
import fr.acinq.bitcoin.ByteVector32
import fr.acinq.bitcoin.DeterministicWallet.ExtendedPublicKey
import fr.acinq.bitcoin.KeyPath
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.Application
import io.ktor.server.cio.CIO
import io.ktor.server.engine.embeddedServer
import io.ktor.server.response.header
import io.ktor.server.response.respondText
import io.ktor.server.routing.get
import io.ktor.server.routing.routing
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.StandardOpenOption

private const val BOT_PORT = 8788
internal val localOrigin = Regex("""https?://(localhost|127\.0\.0\.1)(:[0-9]+)?""")
private val reference = Regex("[0-9a-f]{64}")

// Public test point, not an operator wallet. Never use these outputs outside disposable regtest.
private val fixturePoint = ByteVector.fromHex("0279be667ef9dcbbac55a06295ce870b07029bfcdb2dce28d959f2815b16f81798")

internal fun fixtureContract(id: String): RegtestEscrow {
    require(reference.matches(id))
    val root = ExtendedPublicKey(fixturePoint, ByteVector32(id.hexToByteArray()), 0, KeyPath(emptyList()), 0)
    fun role(index: Long) = root.derivePublicKey(index).publickeybytes.toByteArray().toHexString()
    return RegtestEscrow(role(0), role(1), role(2), DEMO_DELAY)
}

internal fun RegtestEscrow.quote(id: String, amount: Long): RegtestQuote {
    return RegtestQuote(id, buyerKey, sellerKey, mediatorKey, address, amount, disputeBlocks)
}

internal val operatorHome = (System.getenv("LOCALPLEB_OPERATOR_HOME")?.let { Path.of(it) }
    ?: Path.of(System.getProperty("user.home"), ".local/share/nostr-escrow")).toAbsolutePath().normalize()

internal fun stateDirectory(home: Path): Path {
    val current = home.resolve("regtest-bot")
    val legacy = home.resolve(".gradle/regtest-bot")
    check(!Files.exists(legacy) || !Files.exists(current)) { "Ambiguous operator state" }
    return if (Files.exists(legacy)) legacy else current
}

internal fun startCatalogBot() {
    require(!System.getenv("LOCALPLEB_OPERATOR_HOME").isNullOrBlank())
    val testHome = Path.of(requireNotNull(System.getenv("LOCALPLEB_TESTNET3_HOME"))).toRealPath()
    require(!Files.isSameFile(operatorHome, testHome) && !Files.exists(stateDirectory(testHome)))
    val catalogFile = Path.of(requireNotNull(System.getenv("LOCALPLEB_CATALOG")))
    val catalog = Json.decodeFromString<RehearsalCatalog>(Files.readString(catalogFile))
    val regtest = stateDirectory(operatorHome)
    val testnet = testHome.resolve("testnet3-bot")
    withOperatorLock(regtest) {
        withOperatorLock(testnet) {
            val core = localCore(regtest)
            core.checkNetwork()
            val explorer = TestnetMonitor()
            // Both encrypted mailboxes must match the same pinned catalog before either can act.
            val local = loadOperator(regtest, "local-relay", core, operatorHome, catalog)
            val publicTest = loadOperator(testnet, "local-relay", explorer, testHome, catalog)
            val desks = listOf(local to core, publicTest to explorer)
            desks.forEach { (inbox, monitor) -> inbox.reconcile(monitor) }
            disputeConsole(desks)
            embeddedServer(CIO, host = "127.0.0.1", port = BOT_PORT) {
                // Independent workers let Regtest process orders during slow explorer lookups.
                desks.forEach { (inbox, monitor) ->
                    nostrWorkers(inbox)
                    fundingWorker(inbox, monitor)
                }
                reputationWorker(local, regtest.resolve("rating-orders.txt"))
                escrowRoutes("local-catalog", testnet3 = true)
                regtestRoutes(local, core)
                println("Regtest and Testnet3 ready: ${catalog.listings.size} listings, one mediator.")
            }.start(wait = true)
        }
    }
}

internal fun startTestnet3Bot() {
    require(System.getenv("LOCALPLEB_ESCROW_CHAIN") == "testnet3")
    require(!System.getenv("LOCALPLEB_OPERATOR_HOME").isNullOrBlank())
    val directory = operatorHome.resolve("testnet3-bot")
    require(!Files.exists(stateDirectory(operatorHome)))
    withOperatorLock(directory) {
        val monitor = TestnetMonitor()
        val inbox = loadOperator(directory, "local-relay", monitor)
        inbox.reconcile(monitor)
        inbox.disputeConsole(monitor)
        embeddedServer(CIO, host = "127.0.0.1", port = 8789) {
            nostrWorkers(inbox)
            fundingWorker(inbox, monitor)
        }.start(wait = true)
    }
}

internal fun startRegtestBot(network: Boolean, local: Boolean = false) {
    val directory = stateDirectory(operatorHome)
    if (local) withOperatorLock(directory) { runBot(directory, network, local) }
    else runBot(directory, network, local)
}

// FileChannel and Python lockf use the same POSIX record lock on Linux.
internal fun withOperatorLock(directory: Path, action: () -> Unit) {
    FileChannel.open(directory.resolve("operator.lock"), StandardOpenOption.CREATE,
        StandardOpenOption.WRITE, LinkOption.NOFOLLOW_LINKS).use { channel ->
        checkNotNull(channel.tryLock()) { "Local mediator or database maintenance already running" }.use {
            action()
        }
    }
}

private fun localCore(directory: Path): RegtestMonitor {
    val coreData = System.getenv("LOCALPLEB_CORE_DATADIR")?.let { Path.of(it) } ?: directory
    val cli = Path.of(System.getenv("BITCOIN_BIN") ?: "build/escrow-core/bin").resolve("bitcoin-cli")
    return RegtestMonitor(cli, coreData)
}

private fun runBot(directory: Path, network: Boolean, local: Boolean) {
    val core = localCore(directory)
    core.checkNetwork()
    val mode = when {
        local -> "local-relay"
        network -> "nostr"
        else -> "isolated"
    }
    val inbox = loadOperator(directory, mode, core)
    if (inbox.encryptedStorage) inbox.reconcile(core)
    if (local) inbox.disputeConsole(core)
    embeddedServer(CIO, host = "127.0.0.1", port = BOT_PORT) {
        if (network) nostrWorkers(inbox) else operatorRelay(inbox)
        fundingWorker(inbox, core)
        if (local) reputationWorker(inbox)
        if (local && !inbox.encryptedStorage) orderSnapshotWorker(inbox, directory)
        escrowRoutes("$mode-regtest")
        regtestRoutes(if (local) inbox else null, core)
    }.start(wait = true)
}

private fun Application.regtestRoutes(inbox: OperatorInbox?, core: RegtestMonitor) {
    botRoutes(inbox, core::receipt)
    routing {
        get("/tx/{height}/{txid}") {
            val data = withContext(Dispatchers.IO) {
                runCatching {
                    core.transaction(call.parameters["txid"].orEmpty(), call.parameters["height"]!!.toInt())
                }.getOrNull()
            }
            call.response.header("Cache-Control", "no-store")
            if (data == null) call.respondText("Transaction unavailable", status = HttpStatusCode.NotFound)
            else call.respondText(data, ContentType.Application.Json)
        }
    }
}

internal fun Application.botRoutes(inbox: OperatorInbox? = null, lookup: (RegtestEscrow, Long) -> RegtestReceipt?) {
    routing {
        get("/v1/regtest/{id}/{amount}/{action}") {
            val origin = call.request.headers["Origin"]
            if (origin != null) {
                if (origin != "null" && !localOrigin.matches(origin)) {
                    return@get call.respondText("Local clients only", status = HttpStatusCode.Forbidden)
                }
                call.response.header("Access-Control-Allow-Origin", origin)
            }
            call.response.header("Cache-Control", "no-store")
            val id = call.parameters["id"].orEmpty()
            val amount = call.parameters["amount"]?.toLongOrNull()
            if (!reference.matches(id) || amount == null || amount !in 1..100_000_000L) {
                return@get call.respondText("Invalid test order", status = HttpStatusCode.BadRequest)
            }
            val order = inbox?.findOrder(id)
            if (inbox != null && order?.order?.sats != amount) {
                return@get call.respondText("Unknown local order or amount", status = HttpStatusCode.NotFound)
            }
            val contract = order?.contract() ?: fixtureContract(id)
            val body = when (call.parameters["action"]) {
                "quote" -> Json.encodeToString(contract.quote(id, amount))
                "release-preview" -> {
                    if (inbox == null || origin != null) {
                        return@get call.respondText("Local diagnostics only", status = HttpStatusCode.Forbidden)
                    }
                    val preview = withContext(Dispatchers.IO) {
                        inbox.releasePreview(id, lookup(contract, amount))
                    } ?: return@get call.respondText("Release unavailable", status = HttpStatusCode.Conflict)
                    Json.encodeToString(preview)
                }
                "status" -> try {
                    withContext(Dispatchers.IO) { Json.encodeToString(lookup(contract, amount)) }
                } catch (_: Exception) {
                    return@get call.respondText("Regtest node unavailable", status = HttpStatusCode.ServiceUnavailable)
                }
                else -> return@get call.respondText("Not found", status = HttpStatusCode.NotFound)
            }
            call.respondText(body, ContentType.Application.Json)
        }
    }
}
