package com.localpleb.server

import com.localpleb.shared.crypto.secp.PrivateKey
import com.localpleb.shared.escrow.FundingCommitment
import com.localpleb.shared.escrow.Preauthorization
import com.localpleb.shared.escrow.PreauthorizedEscrow
import com.localpleb.shared.escrow.V6Inbox
import com.localpleb.shared.escrow.contractMessage
import com.localpleb.shared.nostr.NostrDataSource
import com.localpleb.shared.nostr.PAGE_LIMIT
import com.localpleb.shared.nostr.models.Filter
import com.localpleb.shared.nostr.models.NostrEnvelope
import com.localpleb.shared.nostr.models.PublicationStatus
import com.localpleb.shared.nostr.nip17.GIFT_WRAP
import com.localpleb.shared.nostr.nip17.handleKind1059EventFull
import com.localpleb.shared.nostr.nip17.wrapMessage
import com.localpleb.shared.nostr.verify
import fr.acinq.bitcoin.Transaction
import io.ktor.client.HttpClient
import io.ktor.client.engine.cio.CIO
import io.ktor.client.plugins.websocket.WebSockets
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.nio.file.Files
import java.nio.file.Path

/** Operator-local approval. Nothing read from a relay may choose these terms or authorize replacement. */
@Serializable
internal data class V6DispatchApproval(
    val terms: PreauthorizedEscrow, val funding: FundingCommitment, val attempt: String,
    val skeleton: String, val invitationId: String, val proposalId: String,
    val initiatorNonceId: String, val counterpartyNonceId: String, val replaceAttempt: String? = null
) {
    val ids get() = listOf(invitationId, proposalId, initiatorNonceId, counterpartyNonceId)

    init {
        val hex = Regex("[0-9a-f]{64}")
        require(ids.all(hex::matches) && ids.distinct().size == ids.size)
        require(replaceAttempt == null || (hex.matches(replaceAttempt) && replaceAttempt != attempt))
        require(skeleton.length in 2..100_000)
    }
}

@Serializable
internal data class V6Policy(
    val terms: PreauthorizedEscrow, val attempt: String? = null, val replaceAttempt: String? = null
) {
    init {
        require(replaceAttempt == null || (attempt != null && attempt != replaceAttempt))
    }
}

/** Finite, operator-triggered delivery; no marketplace, public discovery or v5 subscriptions. */
internal class PrivateV6Dispatch(private val desk: PreauthorizationDesk, private val port: Int) : AutoCloseable {
    private val url = V6Inbox.loopback(port)
    private val client = NostrDataSource(HttpClient(CIO) {
        followRedirects = false
        install(WebSockets)
    })

    private suspend fun read(recipient: String, ids: List<String>, endpoint: String = url): Map<String, NostrEnvelope> {
        val filter = Filter(kinds = listOf(GIFT_WRAP), p = listOf(recipient), ids = ids, limit = ids.size)
        val page = checkNotNull(client.fetchPage(endpoint, filter)) { "Incomplete relay response" }
        return page.associateBy { wrap ->
            require(wrap.id in ids && wrap.kind == GIFT_WRAP && wrap.content.length <= 90_000)
            require(wrap.tags.singleOrNull { it.firstOrNull() == "p" }?.getOrNull(1) == recipient)
            require(wrap.verify())
            wrap.id
        }
    }

    suspend fun sync(policy: V6Policy, key: PrivateKey, sentContract: Boolean = false): Boolean {
        val terms = policy.terms
        require(key.xOnlyPublicKey().value.toHexString() == terms.mediator)
        val inbox = V6Inbox.fetch(client, port, terms, terms.mediator) { handleKind1059EventFull(it, key) }
        val invitation = checkNotNull(inbox.select(terms.initiator, "init")) { "Waiting for invitation" }
        terms.checkInvitation(invitation.rumor)
        val setup = inbox.select(terms.initiator, "setup") {
            policy.attempt == null || terms.readSetup(it).attempt == policy.attempt
        }
        if (setup == null) {
            check(policy.replaceAttempt == null) { "Waiting for the selected replacement" }
            if (sentContract) return false
            val contract = terms.contractMessage()
            for (trader in terms.members.take(2)) {
                deliver(trader, listOf(wrapMessage(key, contract, trader)))
            }
            return false
        }
        val request = terms.readSetup(setup.rumor)
        val plan = request.plan(terms)
        val proposal = checkNotNull(inbox.select(terms.initiator, "funding") {
            it.content.startsWith("${plan.attempt}:")
        }) { "Waiting for funding proposal" }
        plan.checkProposal(proposal.rumor)
        val nonces = terms.members.take(2).map { author ->
            checkNotNull(inbox.nonce(plan, author)) { "Waiting for both trader nonces" }.wrap
        }
        authorizeAndDeliver(plan, Transaction.read(request.skeleton), invitation.wrap, proposal.wrap,
            nonces, policy.replaceAttempt)
        return true
    }

    // Local fixture only. The private setup and both traders' nonces are still mandatory.
    suspend fun rehearse(catalog: RehearsalCatalog, key: PrivateKey, core: RegtestMonitor) = coroutineScope {
        require(key.xOnlyPublicKey().value.toHexString() == catalog.operator)
        val filter = Filter(kinds = listOf(GIFT_WRAP), p = listOf(catalog.operator), limit = PAGE_LIMIT)
        val announced = mutableSetOf<String>()
        val watching = mutableSetOf<String>()
        val watches = Channel<PreauthorizedEscrow>(Channel.UNLIMITED)
        launch(Dispatchers.IO) { monitor(watches, core) }
        val seen = mutableSetOf<String>()
        val orders = mutableMapOf<String, PreauthorizedEscrow>()
        println("Regtest desk ready: ${catalog.listings.size} local listings. No renewals or dispute decisions.")
        while (true) {
            try {
                val page = checkNotNull(client.fetchPage("ws://127.0.0.1:7777", filter))
                check(page.size < PAGE_LIMIT) { "Incomplete chat history" }
                for (wrap in page) {
                    if (!seen.add(wrap.id)) continue
                    val terms = runCatching {
                        handleKind1059EventFull(wrap, key)?.let(catalog::approved)
                    }.getOrNull() ?: continue
                    orders[terms.id] = terms
                }
                for ((id, terms) in orders) {
                    if (id in watching) continue
                    try {
                        core.checkNetwork()
                        if (resume(terms) || sync(V6Policy(terms), key, id in announced)) {
                            watches.send(terms)
                            watching.add(id)
                            println("Monitoring authorized order ${id.take(8)}")
                        } else if (announced.add(id)) println("Contract delivered ${id.take(8)}")
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        if (e.message !in setOf("Waiting for both trader nonces", "Waiting for funding proposal",
                                "Waiting for invitation")) println("Order ${id.take(8)} paused: ${e.javaClass.simpleName}")
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                println("Catalog poll paused: ${e.javaClass.simpleName}")
            }
            delay(3000)
        }
    }

    suspend fun resume(terms: PreauthorizedEscrow): Boolean {
        val page = history(terms.mediator)
        val retained = desk.retainedReceipts(terms, page)
        if (retained.isEmpty()) return false
        val copies = desk.savedCopies(terms, retained) ?: return true
        deliver(terms.initiator, listOf(copies.initiatorNonce, copies.initiatorAuthorization))
        deliver(terms.counterparty, listOf(copies.counterpartyNonce, copies.counterpartyAuthorization))
        return true
    }

    private suspend fun monitor(watches: Channel<PreauthorizedEscrow>, core: RegtestMonitor) {
        val orders = mutableMapOf<String, PreauthorizedEscrow>()
        val previous = mutableMapOf<String, V6Observation>()
        var cursor: Pair<String, String>? = null
        while (true) {
            if (orders.isEmpty()) watches.receive().let { orders[it.id] = it }
            while (true) {
                val terms = watches.tryReceive().getOrNull() ?: break
                orders[terms.id] = terms
                cursor = null
            }
            try {
                val latest = core.fundingCursor()
                if (cursor != latest) {
                    val page = history(orders.values.first().mediator)
                    var complete = true
                    for ((id, terms) in orders) {
                        try {
                            val state = desk.observe(terms, page)
                            if (previous.put(id, state) != state) println("Regtest ${id.take(8)} $state")
                        } catch (e: CancellationException) {
                            throw e
                        } catch (e: Exception) {
                            complete = false
                            println("Observation ${id.take(8)} paused: ${e.javaClass.simpleName}")
                        }
                    }
                    if (complete) cursor = latest
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                println("Observation paused: ${e.javaClass.simpleName}")
            }
            delay(3000)
        }
    }

    suspend fun dispatch(local: V6DispatchApproval) {
        val plan = Preauthorization(local.terms, local.funding, local.attempt)
        val parent = Transaction.read(local.skeleton)
        require(Transaction.write(parent).toHexString() == local.skeleton)
        val input = read(local.terms.mediator, local.ids)
        check(input.size == local.ids.size) { "Waiting for all four private v6 requests" }
        authorizeAndDeliver(plan, parent, input.getValue(local.invitationId), input.getValue(local.proposalId),
            listOf(input.getValue(local.initiatorNonceId), input.getValue(local.counterpartyNonceId)), local.replaceAttempt)
    }

    private suspend fun history(operator: String): List<NostrEnvelope> {
        val filter = Filter(kinds = listOf(GIFT_WRAP), p = listOf(operator), limit = PAGE_LIMIT)
        val page = checkNotNull(client.fetchPage(url, filter)) { "Incomplete mediator history" }
        check(page.size < PAGE_LIMIT) { "Mediator history may be truncated" }
        return page
    }

    private suspend fun retained(terms: PreauthorizedEscrow) = desk.retainedReceipts(terms, history(terms.mediator))

    suspend fun settlements(orders: List<PreauthorizedEscrow>): Map<String, RatedSettlement> =
        desk.settlements(orders, history(orders.first().mediator))

    suspend fun review(
        policy: V6Policy, key: PrivateKey, chatPort: Int, decision: AwardDecision?, cancelTxid: String?
    ): String {
        require(chatPort in 1..65535 && chatPort != port)
        val terms = policy.terms
        require(key.xOnlyPublicKey().value.toHexString() == terms.mediator)
        val filter = Filter(kinds = listOf(GIFT_WRAP), p = listOf(terms.mediator), limit = PAGE_LIMIT)
        val chat = "ws://127.0.0.1:$chatPort"
        val page = checkNotNull(client.fetchPage(chat, filter))
        check(page.size < PAGE_LIMIT) { "Chat history may be truncated" }
        val result = desk.reviewDispute(policy, retained(terms), page, decision, cancelTxid)
        result.delivery?.let { delivery ->
            deliver(terms.mediator, listOf(delivery.receipt))
            terms.members.forEachIndexed { index, recipient ->
                deliver(recipient, listOf(delivery.wraps[index]), chat)
            }
        }
        return result.report
    }

    private suspend fun authorizeAndDeliver(
        plan: Preauthorization, parent: Transaction, invitation: NostrEnvelope, proposal: NostrEnvelope,
        nonces: List<NostrEnvelope>, replaceAttempt: String?
    ) {
        val terms = plan.terms
        val copies = desk.authorize(plan, parent, invitation, proposal, nonces, replaceAttempt, retained(terms))
        deliver(terms.mediator, listOf(checkNotNull(copies.operatorReceipt)))
        deliver(terms.initiator, listOf(copies.initiatorNonce, copies.initiatorAuthorization))
        deliver(terms.counterparty, listOf(copies.counterpartyNonce, copies.counterpartyAuthorization))
    }

    private suspend fun deliver(recipient: String, events: List<NostrEnvelope>, endpoint: String = url) {
        val ids = events.map { it.id }
        val seen = read(recipient, ids, endpoint)
        if (seen.size == ids.size) return
        for (event in events) {
            if (event.id in seen) continue
            check(event.tags == listOf(listOf("p", recipient)) && event.kind == GIFT_WRAP && event.verify())
            val result = client.publishEventToRelaysWithStatus(listOf(endpoint), event).getValue(endpoint)
            check(result.status == PublicationStatus.SUCCESS || result.status == PublicationStatus.DUPLICATE) {
                "Private delivery incomplete; retry the same approval"
            }
        }
        check(read(recipient, ids, endpoint).keys == ids.toSet()) { "Relay did not retain the requested copies" }
    }

    override fun close() = client.close()
}

internal fun dispatchRegtestV6(
    path: Path, port: Int, discover: Boolean = false, reviewChatPort: Int? = null, decision: AwardDecision? = null,
    cancelTxid: String? = null, catalog: Boolean = false
) {
    require(Files.size(path) in 1..128_000)
    val local = Files.readString(path)
    val home = stateDirectory(operatorHome)
    val data = Path.of(requireNotNull(System.getenv("LOCALPLEB_CORE_DATADIR")))
    val cli = Path.of(requireNotNull(System.getenv("BITCOIN_BIN"))).resolve("bitcoin-cli")
    val core = RegtestMonitor(cli, data, System.getenv("LOCALPLEB_CORE_RPC_PORT")?.toInt() ?: 18788)
    core.checkNetwork()
    val key = readIdentity(Path.of(requireNotNull(System.getenv("ESCROW_IDENTITY_FILE"))))
    try {
        val desk = PreauthorizationDesk(key, home, core)
        PrivateV6Dispatch(desk, port).use { relay ->
            runBlocking {
                if (catalog) relay.rehearse(Json.decodeFromString(local), key, core)
                else if (reviewChatPort != null) println(relay.review(Json.decodeFromString(local), key, reviewChatPort, decision, cancelTxid))
                else if (discover) relay.sync(Json.decodeFromString(local), key)
                else {
                    val approval = Json.decodeFromString<V6DispatchApproval>(local)
                    require(key.xOnlyPublicKey().value.toHexString() == approval.terms.mediator)
                    relay.dispatch(approval)
                }
            }
        }
        if (reviewChatPort == null) println("Private v6 relay retained the encrypted replies for both traders.")
    } finally {
        key.value.fill(0)
    }
}
