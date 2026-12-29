package com.localpleb.server

import com.localpleb.shared.bitcoin.BitcoinNetwork

import com.localpleb.shared.crypto.decodeBech32
import com.localpleb.shared.crypto.encodeNostrBech32
import com.localpleb.shared.crypto.secp.PrivateKey
import com.localpleb.shared.nostr.models.Filter
import com.localpleb.shared.nostr.models.NostrEnvelope
import io.ktor.server.application.Application
import io.ktor.server.application.install
import io.ktor.server.application.log
import io.ktor.server.routing.routing
import io.ktor.server.websocket.WebSockets
import io.ktor.server.websocket.webSocket
import io.ktor.websocket.Frame
import io.ktor.websocket.readText
import io.ktor.websocket.send
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.decodeFromJsonElement
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonPrimitive
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermission

internal fun readIdentity(path: Path): PrivateKey {
    val permissions = Files.getPosixFilePermissions(path)
    require(permissions.all { it == PosixFilePermission.OWNER_READ || it == PosixFilePermission.OWNER_WRITE })
    return parseIdentity(Files.readString(path))
}

internal fun parseIdentity(text: String): PrivateKey {
    fun field(name: String) = text.lineSequence().let { lines ->
        lines.single { it.startsWith("$name=") }.substringAfter('=').trim().trim('"', '\'')
    }
    val key = runCatching { PrivateKey(decodeBech32("nsec", field("NOSTR_PARTICIPANT_NSEC"))) }
        .getOrNull() ?: error("Invalid Nostr identity")
    check(encodeNostrBech32("npub", key.xOnlyPublicKey().value) == field("NOSTR_PARTICIPANT_NPUB"))
    return key
}

/** Recovery rehearsal only: never construct a Core client or launch relay workers. */
internal fun checkRecoveredOperator(socket: Path) {
    val chain = when (System.getenv("LOCALPLEB_ESCROW_CHAIN") ?: "regtest") {
        "regtest" -> BitcoinNetwork.REGTEST
        "testnet3" -> BitcoinNetwork.TESTNET3
        else -> error("Unknown escrow chain")
    }
    val store = EncryptedOrders(socket.toAbsolutePath(), operatorHome.resolve(".env"), chain)
    val key = parseIdentity(store.identity())
    try {
        val inbox = OperatorInbox(key, socket.resolve("unused.json"), network = true,
            localAgents = true, encrypted = store, chain = chain, recoveryOnly = true)
        inbox.checkRecovery()
        println("Mediator reopened ${inbox.csvOrders().size} orders and ${inbox.events.value.size} signed events; " +
            "${inbox.outbox().size} deliveries pending.")
    } finally {
        key.value.fill(0)
    }
}

internal fun loadOperator(
    directory: Path, mode: String, core: SettlementMonitor, home: Path = operatorHome,
    sharedCatalog: RehearsalCatalog? = null
): OperatorInbox {
    val secure = directory.resolve("secure-pg")
    val encrypted = if (mode == "local-relay" || mode == "remote-inboxes") {
        EncryptedOrders(secure.toAbsolutePath(), home.resolve(".env"), core.chain)
    } else null
    val key = if (encrypted != null) parseIdentity(encrypted.identity())
        else readIdentity(Path.of(requireNotNull(System.getenv("ESCROW_IDENTITY_FILE")) { "Set ESCROW_IDENTITY_FILE" }))
    val mailbox = if (mode == "isolated") "mailbox.json" else "$mode-mailbox.json"
    val catalog = if (encrypted != null) sharedCatalog ?: System.getenv("LOCALPLEB_${core.chain.id.uppercase()}_CATALOG")?.let {
        Json.decodeFromString<RehearsalCatalog>(Files.readString(Path.of(it)))
    } else null
    if (mode == "remote-inboxes") {
        core.chain.requireSigning()
        require(catalog != null) { "Set LOCALPLEB_${core.chain.id.uppercase()}_CATALOG" }
    }
    return OperatorInbox(key, directory.resolve(mailbox), mode != "isolated",
        localAgents = encrypted != null, settlement = core::settle, lookup = core::receipt, encrypted = encrypted,
        recoveryOnly = encrypted != null && catalog == null, catalog = catalog, chain = core.chain,
        automaticRatings = System.getenv("LOCALPLEB_PUBLISH_RATINGS") == "auto", watch = core::watch)
}

internal fun Application.orderSnapshotWorker(inbox: OperatorInbox, directory: Path) {
    val logger = log
    val socket = System.getenv("LOCALPLEB_PG_SOCKET")
    val export = if (socket == null) OrderCsv(directory.resolve("orders.csv"))::update
        else PostgresOrders(Path.of(socket))::update
    val target = if (socket == null) "CSV" else "PostgreSQL"
    launch(Dispatchers.IO) {
        var ready: Boolean? = null
        while (isActive) {
            try {
                val snapshot = inbox.csvOrders()
                export(snapshot)
                if (ready != true) logger.info("Order snapshot ready: {} ({} orders)", target, snapshot.size)
                ready = true
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (ready != false) logger.warn("Order {} export failed ({}); retrying", target, e.javaClass.simpleName)
                ready = false
            }
            delay(2_000)
        }
    }
}

internal fun Application.fundingWorker(inbox: OperatorInbox, core: SettlementMonitor) {
    val logger = log
    launch(Dispatchers.IO) {
        var cursor: Pair<String, String>? = null
        var count = -1
        while (isActive) {
            try {
                val size = inbox.events.value.size
                if (size > 0) {
                    val latest = core.fundingCursor()
                    if (latest != cursor || size != count || core.chain == BitcoinNetwork.TESTNET3) {
                        inbox.refresh(core)
                        cursor = latest
                        count = size
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                logger.warn("{} lookup failed; keeping the last observed state", core.chain.id)
            }
            delay(if (core.chain == BitcoinNetwork.TESTNET3) 60_000 else 5_000)
        }
    }
}

internal fun Application.operatorRelay(inbox: OperatorInbox) {
    install(WebSockets) { maxFrameSize = 100_000 }
    routing {
        webSocket("/relay") {
            val origin = call.request.headers["Origin"]
            if (origin != null && !localOrigin.matches(origin)) return@webSocket
            val frame = incoming.receive() as? Frame.Text ?: return@webSocket
            val data = Json.parseToJsonElement(frame.readText()).jsonArray
            when (data.first().jsonPrimitive.content) {
                "EVENT" -> {
                    val event = Json.decodeFromJsonElement<NostrEnvelope>(data[1])
                    val saved = withContext(Dispatchers.IO) { runCatching { inbox.accept(event) }.isSuccess }
                    val reason = if (saved) "" else "invalid: rejected by local regtest mailbox"
                    send("""["OK",${Json.encodeToString(event.id)},$saved,"$reason"]""")
                }
                "REQ" -> {
                    val filter = Json.decodeFromJsonElement<Filter>(data[2])
                    val recipient = filter.p?.singleOrNull() ?: return@webSocket
                    if (filter.kinds != listOf(1059) || data.size != 3) return@webSocket
                    val subscription = Json.encodeToString(data[1].jsonPrimitive.content)
                    val writer = launch {
                        var cursor = 0
                        var initial = true
                        inbox.events.collect { events ->
                            val batch = events.drop(cursor).filter { wrap ->
                                wrap.tags.any { it.firstOrNull() == "p" && it.getOrNull(1) == recipient }
                            }
                            val history = if (initial) batch.takeLast((filter.limit ?: 200).coerceIn(1, 200)) else batch
                            for (event in history) send("""["EVENT",$subscription,${Json.encodeToString(event)}]""")
                            if (initial) send("""["EOSE",$subscription]""")
                            initial = false
                            cursor = events.size
                        }
                    }
                    try {
                        incoming.receiveCatching()
                    } finally {
                        writer.cancel()
                    }
                }
            }
        }
    }
}
