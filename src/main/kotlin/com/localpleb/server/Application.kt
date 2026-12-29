package com.localpleb.server

import com.localpleb.shared.data.repository.useLocalTestRelay
import com.localpleb.shared.escrow.Fallback
import com.localpleb.shared.escrow.RegtestEscrow
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.Application
import io.ktor.server.application.log
import io.ktor.server.cio.CIO
import io.ktor.server.engine.embeddedServer
import io.ktor.server.request.contentType
import io.ktor.server.request.receiveChannel
import io.ktor.server.response.respondText
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import io.ktor.server.routing.routing
import io.ktor.utils.io.readBuffer
import kotlinx.io.readByteArray
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import java.nio.file.Path

private const val MAX_REQUEST_BYTES = 1024
private const val PORT = 8787

fun main(args: Array<String>) {
    if (args.contentEquals(arrayOf("--check-testnet3"))) {
        val (tip, height) = TestnetMonitor().nodeTip()
        println("Bitcoin Core Testnet3 height=$height tip=$tip")
    } else if (args.contentEquals(arrayOf("--check-testnet3-wallet"))) {
        val (tip, height) = TestnetMonitor().fundingCursor()
        println("Bitcoin Core Testnet3 watch-only wallet=$WATCH_WALLET height=$height tip=$tip")
    } else if (args.size == 2 && args[0] == "--regtest-operator-id") {
        val key = readIdentity(Path.of(args[1]))
        try {
            println(key.xOnlyPublicKey().value.toHexString())
        } finally {
            key.value.fill(0)
        }
    } else if (args.size == 2 && args[0] == "--check-regtest-backup") {
        checkRecoveredOperator(Path.of(args[1]))
    } else if (args.contentEquals(arrayOf("--check-localpleb-inbox", "--auth-reads"))) {
        hostedRegistration(publishFor = null)
    } else if (args.size == 3 && args[0] == "--check-localpleb-delivery" && args[2] == "--auth-reads") {
        hostedRegistration(publishFor = null, checkWrap = args[1])
    } else if (args.size == 3 && args[0] == "--publish-localpleb-inbox" && args[2] == "--auth-reads") {
        hostedRegistration(publishFor = args[1])
    } else if (args.size == 3 && args[0] == "--ratings-regtest-v6") {
        v6Ratings(Path.of(args[1]), args[2].toInt(), publish = false)
    } else if (args.size in 3..4 && args[0] == "--publish-ratings-regtest-v6") {
        v6Ratings(Path.of(args[1]), args[2].toInt(), publish = true, marketPort = args.getOrNull(3)?.toInt() ?: 7777)
    } else if (args.size == 3 && args[0] == "--dispatch-regtest-v6") {
        dispatchRegtestV6(Path.of(args[1]), args[2].toInt())
    } else if (args.firstOrNull() == "--cancel-regtest-v6" && args.size == 5) {
        dispatchRegtestV6(Path.of(args[1]), args[2].toInt(), reviewChatPort = args[3].toInt(), cancelTxid = args[4])
    } else if (args.firstOrNull() == "--award-dispute-v6" && args.size == 7) {
        require(args[4] in setOf("refund", "payout"))
        dispatchRegtestV6(Path.of(args[1]), args[2].toInt(), reviewChatPort = args[3].toInt(),
            decision = AwardDecision(args[4] == "refund", args[5], args[6]))
    } else if (args.firstOrNull() == "--review-dispute-v6" && args.size in 3..4) {
        dispatchRegtestV6(Path.of(args[1]), args[2].toInt(), reviewChatPort = args.getOrNull(3)?.toInt() ?: 7777)
    } else if (args.size == 3 && args[0] == "--rehearse-catalog-v6") {
        dispatchRegtestV6(Path.of(args[1]), args[2].toInt(), catalog = true)
    } else if (args.size == 3 && args[0] == "--sync-regtest-v6") {
        dispatchRegtestV6(Path.of(args[1]), args[2].toInt(), discover = true)
    } else if (args.contentEquals(arrayOf("--catalog-bot", "--local-relay"))) {
        useLocalTestRelay()
        startCombinedBot()
    } else if (args.contentEquals(arrayOf("--testnet3-bot", "--local-relay"))) {
        useLocalTestRelay()
        startTestnet3Bot()
    } else if (args.size == 3 && args[1] == "--localpleb-inbox" && args[2] == "--auth-reads") {
        val hosted = RemoteInboxes.hosted()
        when (args[0]) {
            "--regtest-bot" -> startRemoteRegtest(hosted)
            "--testnet3-bot" -> startTestnet3Bot(hosted)
            "--marketplace-bot", "--catalog-bot" -> startCombinedBot(hosted)
            else -> error("Unknown hosted worker")
        }
    } else if (args.contentEquals(arrayOf("--regtest-bot", "--remote-inboxes"))) {
        startRemoteRegtest(RemoteInboxes.parse(requireNotNull(System.getenv("LOCALPLEB_REMOTE_INBOXES"))))
    } else if (args.contentEquals(arrayOf("--regtest-bot", "--local-relay"))) {
        useLocalTestRelay()
        startRegtestBot(network = true, local = true)
    } else if (args.contentEquals(arrayOf("--regtest-bot", "--nostr"))) {
        startRegtestBot(network = true)
    } else if (args.contentEquals(arrayOf("--regtest-bot"))) {
        startRegtestBot(network = false)
    } else {
        require(args.isEmpty())
        embeddedServer(CIO, host = "127.0.0.1", port = PORT) { escrowRoutes() }.start(wait = true)
    }
}

@Serializable
private data class PreviewRequest(
    val buyer: String,
    val seller: String,
    val mediator: String,
    val delayBlocks: Int
)

internal fun Application.escrowRoutes(mode: String = "preview-only") {
    val logger = log
    routing {
        get("/health") {
            val status = if (mode == "local-catalog" || mode == "remote-inboxes-marketplace")
                """{"networks":["regtest","testnet3"],"mode":"$mode"}"""
                else """{"network":"regtest","mode":"$mode"}"""
            call.respondText(status, ContentType.Application.Json)
        }
        post("/v1/regtest/preview") {
            if (!call.request.contentType().match(ContentType.Application.Json)) {
                return@post call.respondText("Expected JSON", status = HttpStatusCode.UnsupportedMediaType)
            }
            val bytes = call.receiveChannel().readBuffer(MAX_REQUEST_BYTES + 1L).readByteArray()
            if (bytes.size > MAX_REQUEST_BYTES) {
                return@post call.respondText("Request too large", status = HttpStatusCode.PayloadTooLarge)
            }
            val contract = try {
                val input = Json.decodeFromString<PreviewRequest>(bytes.decodeToString())
                RegtestEscrow(input.buyer, input.seller, input.mediator, input.delayBlocks)
            } catch (_: IllegalArgumentException) {
                return@post call.respondText("Invalid regtest contract", status = HttpStatusCode.BadRequest)
            }
            logger.info("regtest: computed public contract preview")
            call.respondText(contract.preview().toString(), ContentType.Application.Json)
        }
    }
}

private fun RegtestEscrow.preview() = buildJsonObject {
    put("network", "regtest")
    put("warning", "Unauthenticated preview only. Do not fund.")
    put("delayBlocks", disputeBlocks)
    put("address", address)
    put("scriptPubKey", scriptPubKey)
    put("internalKey", internalKey)
    put("merkleRoot", merkleRoot)
    putJsonObject("leaves") {
        for (path in Fallback.entries) {
            putJsonObject(if (path == Fallback.BUYER_MEDIATED) "buyer" else "seller") {
                put("script", script(path))
                put("leafHash", leafHash(path))
                put("controlBlock", controlBlock(path))
            }
        }
    }
}
