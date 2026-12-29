package com.localpleb.server

import com.localpleb.shared.crypto.SecureSigner
import com.localpleb.shared.crypto.signHashSchnorr
import com.localpleb.shared.data.repository.NostrRelayRepositoryImpl
import com.localpleb.shared.escrow.Fallback
import com.localpleb.shared.escrow.Preauthorization
import com.localpleb.shared.escrow.V6Award
import com.localpleb.shared.nostr.NostrDataSource
import com.localpleb.shared.nostr.defaultNostrHttpClient
import com.localpleb.shared.nostr.models.NostrEnvelope
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.nio.file.Files
import java.nio.file.Path
import kotlin.time.Clock

internal class RatingCandidate(
    val plan: Preauthorization, private val decision: NostrEnvelope?, approvals: List<NostrEnvelope> = emptyList()
) {
    private val award = decision?.let { V6Award.read(plan, it, approvals) }
    val txid = award?.spend?.txid ?: plan.spend.txid

    // Core validates the active chain. The locally rebuilt txid commits to every output,
    // but not the witness: a different script path must never count as this decision.
    fun confirmed(tx: JsonObject): RatedSettlement? {
        require(tx.getValue("txid").jsonPrimitive.content == txid)
        val input = tx.getValue("vin").jsonArray.single().jsonObject
        val funding = plan.funding
        require(input.getValue("txid").jsonPrimitive.content == funding.txid &&
            input.getValue("vout").jsonPrimitive.int == funding.vout)
        val stack = input.getValue("txinwitness").jsonArray.map { it.jsonPrimitive.content }
        if (award == null) {
            if (stack.singleOrNull()?.length != 128) return null
        } else {
            val path = if (award.refund) Fallback.BUYER_MEDIATED else Fallback.SELLER_MEDIATED
            if (stack.size != 4 || stack[0] != checkNotNull(decision).tags.last().last().substringAfterLast(':') ||
                stack[1].length != 128 || stack[2] != plan.contract.script(path) ||
                stack[3] != plan.contract.controlBlock(path)) return null
        }
        return RatedSettlement(plan.terms.mediator, plan.terms.initiator, plan.terms.counterparty,
            award != null && !award.cancellation,
            award?.refund ?: plan.terms.refund, "${funding.txid}:${funding.vout}")
    }
}

/** One complete v6-only pilot per dedicated issuer. Never publish per-order assertions. */
internal fun v6Ratings(path: Path, privatePort: Int, publish: Boolean, marketPort: Int = 7777) {
    require(marketPort in 1..65535 && marketPort != privatePort && Files.size(path) in 1..128_000)
    val orders = Json.decodeFromString<List<V6Policy>>(Files.readString(path)).map { it.terms }
    val ids = orders.map { it.id }.toSet()
    require(orders.size in 1..32 && ids.size == orders.size)
    val core = RegtestMonitor(Path.of(requireNotNull(System.getenv("BITCOIN_BIN"))).resolve("bitcoin-cli"),
        Path.of(requireNotNull(System.getenv("LOCALPLEB_CORE_DATADIR"))),
        System.getenv("LOCALPLEB_CORE_RPC_PORT")?.toInt() ?: 18788)
    val operator = readIdentity(Path.of(requireNotNull(System.getenv("ESCROW_IDENTITY_FILE"))))
    try {
        val issuer = operator.xOnlyPublicKey().value.toHexString()
        require(orders.all { it.mediator == issuer })
        val desk = PreauthorizationDesk(operator, stateDirectory(operatorHome), core)
        val confirmed = PrivateV6Dispatch(desk, privatePort).use { route -> runBlocking { route.settlements(orders) } }
        if (!publish) {
            for ((subject, score) in aggregate(confirmed).toSortedMap()) {
                println("$subject positive=${score.positive} negative=${score.negative} trades=${score.trades} rank=${score.rank}")
            }
            println("Confirmed: ${confirmed.size}/${orders.size}. Preview only.")
            return
        }
        require(System.getenv("LOCALPLEB_RATING_ORDERS")?.split(',')?.toSet() == ids)
        require(System.getenv("LOCALPLEB_RATING_IDENTITY_FILE") == null) {
            "Unset LOCALPLEB_RATING_IDENTITY_FILE to publish as the mediator"
        }
        withOperatorLock(stateDirectory(operatorHome)) {
            val signer = SecureSigner(issuer) { signHashSchnorr(it, operator) }
            val relay = NostrRelayRepositoryImpl(NostrDataSource(defaultNostrHttpClient()))
            try {
                val publisher = ReputationPublisher(signer, relay, marketPort)
                runBlocking { check(publisher.sync(confirmed, Clock.System.now().epochSeconds)) { "Incomplete rating batch; retry" } }
            } finally {
                relay.close()
            }
        }
    } finally {
        operator.value.fill(0)
    }
}
