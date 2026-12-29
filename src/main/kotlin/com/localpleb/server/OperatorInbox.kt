package com.localpleb.server

import com.localpleb.shared.bitcoin.BitcoinNetwork
import com.localpleb.shared.crypto.SecureSigner
import com.localpleb.shared.crypto.secp.PrivateKey
import com.localpleb.shared.crypto.signHashSchnorr
import com.localpleb.shared.domain.repository.NostrRelayRepository
import com.localpleb.shared.escrow.DeclineReason
import com.localpleb.shared.escrow.EscrowAction
import com.localpleb.shared.escrow.EscrowCommand
import com.localpleb.shared.escrow.EscrowPhase
import com.localpleb.shared.escrow.EscrowState
import com.localpleb.shared.escrow.OrderRequest
import com.localpleb.shared.escrow.OrderUpdate
import com.localpleb.shared.escrow.PayoutNotice
import com.localpleb.shared.escrow.RegtestEscrow
import com.localpleb.shared.escrow.RegtestReceipt
import com.localpleb.shared.escrow.ReleaseProposal
import com.localpleb.shared.escrow.Resolution
import com.localpleb.shared.escrow.SignedRelease
import com.localpleb.shared.escrow.SigningPacket
import com.localpleb.shared.escrow.SigningValidation
import com.localpleb.shared.escrow.approveRefund
import com.localpleb.shared.escrow.authorizeFulfillment
import com.localpleb.shared.escrow.decline
import com.localpleb.shared.escrow.encodeFields
import com.localpleb.shared.escrow.expired
import com.localpleb.shared.escrow.prepareMediator
import com.localpleb.shared.escrow.initialOffer
import com.localpleb.shared.escrow.initialValidation
import com.localpleb.shared.escrow.orderReference
import com.localpleb.shared.escrow.proposalMessage
import com.localpleb.shared.escrow.readPacket
import com.localpleb.shared.escrow.refundConsentOrderId
import com.localpleb.shared.escrow.releaseProposal
import com.localpleb.shared.escrow.resolveDispute
import com.localpleb.shared.escrow.verifyRefundConsent
import com.localpleb.shared.nostr.EventFactory
import com.localpleb.shared.nostr.models.NostrEnvelope
import com.localpleb.shared.nostr.nip17.handleKind1059EventFull
import com.localpleb.shared.nostr.nip17.wrapMessage
import com.localpleb.shared.nostr.verify
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.encodeToJsonElement
import kotlinx.serialization.json.put
import java.io.FileOutputStream
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption

private const val MAX_ORDERS = 32
private const val MAX_GENERIC_PER_INITIATOR = 30
private const val SECONDS_PER_DAY = 86_400L
private fun NostrEnvelope.declinedPrefix() = "declined:${createdAt / SECONDS_PER_DAY}:"
private const val MAX_EVENTS = 1500
private val keyPattern = Regex("[0-9a-f]{64}")
private val helpJson = Json { prettyPrint = true }

internal fun OrderRequest.contract() = agentEscrow ?: fixtureContract(rumor.id)

@Serializable
private data class Payout(
    val wrapId: String,
    val coin: RegtestReceipt,
    val proof: SigningValidation?,
    val notice: PayoutNotice? = null,
    val decisionWrap: String? = null,
    val heldCoin: RegtestReceipt? = null
)

@Serializable
private data class Record(
    val request: String,
    val revision: Long,
    val outpoint: String?,
    val action: EscrowPhase? = null,
    val actor: String? = null,
    val unconfirmed: Boolean = false,
    val nonceWrap: String? = null,
    val validation: SigningValidation? = null,
    val firstConfirmedRevision: Long? = null,
    val payout: Payout? = null,
    val trader: TraderSettlement? = null,
    val evidence: List<String> = emptyList(),
    val decisions: List<String> = emptyList(),
    @SerialName("mediatorNonce") val mediatorPubnonce: String? = null,
    @SerialName("mediatorPartial") val mediatorPartialSig: String? = null,
    val consentWrap: String? = null,
    val consentHeight: Int? = null,
    val genericRegtest: Boolean = false
) {
    val phase get() = action ?: when {
        unconfirmed -> EscrowPhase.UNCONFIRMED
        outpoint != null -> EscrowPhase.FUNDED
        revision == 1L -> EscrowPhase.AWAITING_FUNDING
        else -> EscrowPhase.OUTPUT_MISSING
    }

    val refundPending get() = consentWrap == null && phase == EscrowPhase.REFUND_REQUESTED &&
        firstConfirmedRevision == revision - 1

    fun observed(receipt: RegtestReceipt?): Record {
        val output = receipt?.let { "${it.txid}:${it.index}" }
        val pending = receipt?.confirmations == 0
        // A reconfirmation at a new height invalidates the seller's pending consent.
        val moved = phase == EscrowPhase.REFUND_REQUESTED && consentWrap != null && receipt?.height != consentHeight
        return if (outpoint == output && pending == unconfirmed && !moved) this
        else Record(request, revision + 1, output, unconfirmed = pending, mediatorPubnonce = mediatorPubnonce,
            genericRegtest = genericRegtest,
            firstConfirmedRevision = firstConfirmedRevision ?: (revision + 1).takeIf { output != null && !pending })
    }

    fun advance(type: EscrowAction, author: String): Record {
        val next = when (type) {
            EscrowAction.FULFILLED -> EscrowPhase.FULFILLED
            EscrowAction.RELEASE -> EscrowPhase.RELEASE_REQUESTED
            EscrowAction.REFUND -> EscrowPhase.REFUND_REQUESTED
            EscrowAction.DISPUTE -> EscrowPhase.DISPUTED
            EscrowAction.STATUS -> return this
        }
        return copy(revision = revision + 1, action = next, actor = author, validation = null,
            consentWrap = null, consentHeight = null)
    }
}

@Serializable
private data class Snapshot(
    val operator: String,
    val events: List<NostrEnvelope> = emptyList(),
    val orders: Map<String, Record> = emptyMap(),
    val pending: Set<String> = emptySet(),
    val processed: Set<String> = emptySet()
)

@Serializable
private data class MailboxChange(
    val events: List<NostrEnvelope>,
    val orders: Map<String, Record>,
    val queued: Set<String>,
    val acknowledged: Set<String>,
    val processed: Set<String>
)

private fun EncryptedOrders.recover(): Snapshot {
    val checkpoint = Json.decodeFromString<Snapshot>(mailbox())
    val events = checkpoint.events.toMutableList()
    val orders = checkpoint.orders.toMutableMap()
    val pending = checkpoint.pending.toMutableSet()
    val processed = checkpoint.processed.toMutableSet()
    replay { text ->
        val change = Json.decodeFromString<MailboxChange>(text)
        events.addAll(change.events)
        orders.putAll(change.orders)
        pending.addAll(change.queued)
        pending.removeAll(change.acknowledged)
        processed.addAll(change.processed)
    }
    return Snapshot(checkpoint.operator, events, orders, pending, processed)
}

/** Single-process regtest mailbox. Acknowledgment follows the atomic commit of all recipient copies. */
internal class OperatorInbox(
    private val key: PrivateKey,
    private val file: Path,
    private val network: Boolean = false,
    private val localAgents: Boolean = false,
    private val settlement: ((OrderRequest, SignedRelease, RegtestReceipt) -> Int)? = null,
    private val lookup: ((RegtestEscrow, Long) -> RegtestReceipt?)? = null,
    private val encrypted: EncryptedOrders? = null,
    private val recoveryOnly: Boolean = false,
    private val admission: OrderAdmission? = null,
    private val chain: BitcoinNetwork = BitcoinNetwork.REGTEST,
    val automaticRatings: Boolean = false,
    private val watch: (OrderRequest) -> Unit = {}
) {
    val operator = key.xOnlyPublicKey().value.toHexString()
    val encryptedStorage get() = encrypted != null
    private val journal by lazy { checkNotNull(encrypted).nonceJournal(file.resolveSibling("async-v6-nonces")) }
    private var state = when {
        encrypted != null -> encrypted.recover()
        Files.exists(file) -> Json.decodeFromString<Snapshot>(Files.readString(file))
        else -> Snapshot(operator)
    }
    private val deliveries = MutableStateFlow(state.events)
    private val byId = state.events.associateByTo(mutableMapOf()) { it.id }
    val events = deliveries.asStateFlow()
    private val orders = mutableMapOf<String, OrderRequest>()
    private val onlineSince = kotlin.time.Clock.System.now().epochSeconds
    private val context = mutableMapOf<TradeContext, MutableMap<String, ContextCopy>>()
    private data class ContextCopy(val author: String, val wrap: String)
    private var indexedEvents = 0
    private val deposits = mutableMapOf<String, MutableMap<Pair<String, Int>, RegtestReceipt>>()
    private var traderResults = emptyMap<String, TraderSettlement>()
    @Volatile
    var settlements: Map<String, RatedSettlement>? = null
        private set

    val canPublishRatings get() = localAgents && encryptedStorage && !recoveryOnly

    @Synchronized
    fun enrolledOrders(): Set<String> = orders.keys.filterTo(mutableSetOf()) { "rating:$it" in state.processed }

    fun inboxReadSigner(url: String, recipient: String): SecureSigner? {
        if (url != HOSTED_INBOX || recipient != operator || !encryptedStorage || !network || !localAgents) {
            return null
        }
        return SecureSigner(operator) { signHashSchnorr(it, key) }
    }

    fun ratingPublisher(relay: NostrRelayRepository, port: Int, hosted: Boolean = false): ReputationPublisher {
        require(canPublishRatings)
        val signer = SecureSigner(operator) { signHashSchnorr(it, key) }
        return if (hosted) ReputationPublisher.hosted(signer, relay, listOf("wss://nostr.read-books.org"))
        else ReputationPublisher(signer, relay, port)
    }

    init {
        if (admission != null) require(network && localAgents && admission.operator == operator && !recoveryOnly)
        if (admission is Marketplace) require(encryptedStorage && settlement != null && lookup != null)
        chain.requireSigning()
        require(encrypted == null || encrypted.chain == chain)
        if (chain != BitcoinNetwork.REGTEST) require(encryptedStorage && (admission != null || recoveryOnly && settlement == null))
        require(state.operator == operator) { "Mailbox belongs to another operator" }
        check(byId.size == state.events.size && byId.keys.containsAll(state.pending))
        state.orders.forEach { (id, record) ->
            val wrap = byId.getValue(record.request)
            val order = OrderRequest.parse(requireNotNull(handleKind1059EventFull(wrap, key)), operator)
            require(order.network == chain)
            require(localAgents || !order.usesAgentKeys)
            check(order.orderId == id)
            check(order.asyncV6 == (record.mediatorPubnonce != null))
            if (record.genericRegtest) check(encryptedStorage && chain == BitcoinNetwork.REGTEST && order.asyncV6)
            orders[id] = order
        }
        if (encrypted != null && admission != null) {
            for (wrap in state.events) {
                if (wrap.tags.none { it.firstOrNull() == "p" && it.getOrNull(1) == operator }) continue
                val message = handleKind1059EventFull(wrap, key) ?: continue
                val thread = message.contextKey(chain, orders, admission) ?: continue
                context.getOrPut(thread) { mutableMapOf() }.putIfAbsent(message.id, ContextCopy(message.pubkey, wrap.id))
            }
        }
        encrypted?.verify(csvOrders())
    }

    @Synchronized
    fun checkRecovery() {
        if (!encryptedStorage) check(state.orders.size <= MAX_ORDERS && state.events.size <= MAX_EVENTS)
        val ids = state.events.map { it.id }.toSet()
        check(ids.size == state.events.size && ids.containsAll(state.pending))
        for (event in state.events) {
            check(event.kind == 1059 && event.verify())
            check(keyPattern.matches(event.tags.single { it.firstOrNull() == "p" }[1]))
        }
        for (record in state.orders.values) {
            val references = record.evidence + record.decisions +
                listOfNotNull(record.nonceWrap, record.consentWrap, record.payout?.wrapId, record.payout?.decisionWrap)
            check(ids.containsAll(references))
            references.forEach { opened(it) }
        }
    }

    @Synchronized
    fun contains(id: String) = id in byId

    // Gift wraps are deliberately backdated. Restore requests before dependent messages,
    // then use authenticated rumor times rather than relay or outer-envelope order.
    fun replayHistory(wraps: Collection<NostrEnvelope>) {
        val messages = wraps.mapNotNull { wrap ->
            if (contains(wrap.id)) return@mapNotNull null
            val rumor = runCatching { handleKind1059EventFull(wrap, key) }.getOrNull() ?: return@mapNotNull null
            val revision = when {
                OrderRequest.isRequest(rumor) -> -1L
                EscrowCommand.isCommand(rumor) -> runCatching { EscrowCommand.parse(rumor, operator).revision }
                    .getOrDefault(Long.MAX_VALUE)
                else -> SigningPacket.parse(rumor.content)?.revision ?: SignedRelease.parse(rumor.content)?.revision
                    ?: Long.MAX_VALUE
            }
            Triple(revision, rumor.createdAt, wrap)
        }.sortedWith(compareBy({ it.first }, { it.second }, { it.third.id }))
        for ((_, _, wrap) in messages) {
            try {
                accept(wrap)
            } catch (_: IllegalArgumentException) {
                // Each command is independently authenticated and checked against the current revision.
            }
        }
    }

    @Synchronized
    fun accept(wrap: NostrEnvelope) {
        require(wrap.kind == 1059 && wrap.content.length <= 90_000 && wrap.verify())
        val recipient = requireNotNull(wrap.tags.singleOrNull { it.firstOrNull() == "p" }?.getOrNull(1))
        require(keyPattern.matches(recipient))
        if (wrap.id in byId) return
        val events = state.events + wrap.copy(relayUrl = null)
        if (recipient != operator) {
            require(!network)
            commit(state.copy(events = events))
            return
        }
        val rumor = requireNotNull(handleKind1059EventFull(wrap, key))
        if (rumor.tags.any { it.firstOrNull() == TRADE_CHAT }) {
            keepContext(rumor, events)
            return
        }
        if (localAgents && settlement != null) {
            refundConsentOrderId(rumor)?.let {
                acceptConsent(it, rumor, events)
                return
            }
            SignedRelease.parse(rumor.content)?.let {
                acceptRelease(it, rumor, events)
                return
            }
        }
        if (localAgents && SigningPacket.parse(rumor.content) != null) {
            handleSigning(rumor, events)
            return
        }
        if (!OrderRequest.isRequest(rumor) && rumor.content == "/help") {
            answerHelp(rumor, events)
            return
        }
        if (localAgents && EscrowCommand.isCommand(rumor)) {
            handleCommand(rumor, events)
            return
        }
        if (!OrderRequest.isRequest(rumor)) {
            if (!network) commit(state.copy(events = events))
            else if (localAgents) {
                if (rumor.content.startsWith("/evidence ")) acceptEvidence(rumor, events)
                else keepContext(rumor, events)
            }
            return
        }
        val order = try {
            OrderRequest.parse(rumor, operator)
        } catch (e: NoSuchElementException) {
            throw IllegalArgumentException("Unknown network or missing order field", e)
        } catch (e: IndexOutOfBoundsException) {
            throw IllegalArgumentException("Incomplete order tags", e)
        } catch (e: IllegalStateException) {
            // Unsupported chains fail LEP's requireSigning check. Do not abort the rest of replay.
            throw IllegalArgumentException("Unsupported order", e)
        }
        require(order.network == chain)
        // Rewrapping cannot admit a second initiation, even with a different timestamp or nonce.
        if (order.orderId in state.orders ||
            state.processed.any { it.startsWith("declined:") && it.endsWith(":${order.orderId}") }) return
        require(!recoveryOnly) { "Recovery mailbox does not accept new orders" }
        require(encryptedStorage || orders.size < MAX_ORDERS)
        require(localAgents || !order.usesAgentKeys)
        if (localAgents && order.usesAgentKeys) order.requireCurrentTerms()
        if (order.precommitted) {
            require(orders.values.none { it.keyReference == order.keyReference })
        }
        val policy = admission
        val generic = policy is RehearsalCatalog && !policy.accepts(order)
        if (policy is Marketplace) {
            require(order.asyncV6 && policy.current(order))
            if (!order.hasFundingDirection()) return decline(order, events, DeclineReason.FUNDING_DIRECTION_REQUIRED)
        } else if (policy is RehearsalCatalog && generic) {
            require(policy.genericOpen(order)) { "Order outside the approved catalog" }
            require(encryptedStorage && settlement != null && lookup != null)
            if (!policy.genericTerms(order)) {
                return decline(order, events, DeclineReason.FUNDING_DIRECTION_REQUIRED)
            }
            if (!hasGenericCapacity(order)) {
                return decline(order, events, DeclineReason.CAPACITY_REACHED)
            }
        }
        // Never issue a payable quote until Core can track this approved contract.
        watch(order)
        val nonce = if (order.asyncV6) {
            require(admission != null && encryptedStorage && settlement != null && lookup != null)
            runBlocking { journal.prepareMediator(order) }
        } else null
        val initial = Record(wrap.id, 1, null, mediatorPubnonce = nonce, genericRegtest = generic)
        val copies = replyCopies(order, initial, null)
        // Commit enrollment with first admission, never on replay or when an older order settles.
        val processed = if (automaticRatings && canPublishRatings) state.processed + "rating:${order.orderId}"
            else state.processed
        commit(state.copy(events = events, orders = state.orders + (order.orderId to initial),
            processed = processed).enqueue(copies), order)
        orders[order.orderId] = order
    }

    private fun hasGenericCapacity(order: OrderRequest): Boolean {
        val recent = orders.values.filter {
            state.orders.getValue(it.orderId).genericRegtest && !it.expired()
        }
        return recent.size < MAX_ORDERS && recent.count { it.initiator == order.initiator } < MAX_GENERIC_PER_INITIATOR
    }

    private fun decline(order: OrderRequest, events: List<NostrEnvelope>, reason: DeclineReason) {
        // No quote, nonce or order record. Never use a rejection to contact a third party.
        val prefix = order.rumor.declinedPrefix()
        if (state.processed.count { it.startsWith(prefix) } >= MAX_ORDERS) return
        val copy = wrapMessage(key, order.decline(reason), order.initiator)
        commit(state.copy(events = events, processed = state.processed + (prefix + order.orderId))
            .enqueue(listOf(copy)))
    }

    private fun authorized(order: OrderRequest, record: Record): Boolean = when (val policy = admission) {
        is Marketplace -> order.asyncV6 && policy.current(order) && order.hasFundingDirection()
        is RehearsalCatalog -> if (record.genericRegtest) policy.genericTerms(order) else policy.accepts(order)
        null -> false
    }

    private fun Snapshot.enqueue(copies: List<NostrEnvelope>): Snapshot {
        val queued = if (network) pending + copies.map { it.id } else pending
        return copy(events = events + copies, pending = queued)
    }

    private fun opened(id: String) = requireNotNull(
        handleKind1059EventFull(byId.getValue(id), key)
    )

    private fun keepContext(message: NostrEnvelope, events: List<NostrEnvelope>) {
        if (!encryptedStorage || admission == null || recoveryOnly) return
        val thread = message.contextKey(chain, orders, admission) ?: return
        val messages = context[thread].orEmpty()
        if (message.id in messages || messages.values.count { it.author == message.pubkey } >= MAX_EVIDENCE) return
        if (messages.isEmpty() && context.size >= MAX_EVENTS) return
        // The first incoming wrap is the durable deduplication record for both outgoing copies.
        val welcome = if (messages.isEmpty() && message.createdAt >= onlineSince &&
            message.tags[4][0] == TRADE_CHAT && orders.values.none { it.contextKey() == thread }) {
            val reply = thread.welcome(message)
            thread.members.take(2).map { wrapMessage(key, reply, it) }
        } else emptyList()
        commit(state.copy(events = events).enqueue(welcome))
        context.getOrPut(thread) { mutableMapOf() }[message.id] = ContextCopy(message.pubkey, events.last().id)
    }

    private fun acceptEvidence(rumor: NostrEnvelope, events: List<NostrEnvelope>) {
        val order = rumor.boundOrder(orders) ?: return
        val id = order.orderId
        val current = state.orders.getValue(id)
        if (current.phase != EscrowPhase.DISPUTED || !order.precommitted || !order.isEvidence(rumor)) return
        if (current.evidence.any { opened(it).id == rumor.id }) return
        require(current.evidence.count { opened(it).pubkey == rumor.pubkey } < MAX_EVIDENCE)
        val next = current.copy(evidence = current.evidence + events.last().id)
        commit(state.copy(events = events, orders = state.orders + (id to next)))
    }

    private fun acceptConsent(id: String, rumor: NostrEnvelope, events: List<NostrEnvelope>) {
        val order = orders[id] ?: return
        val current = state.orders.getValue(id)
        if (current.phase != EscrowPhase.FUNDED || current.payout != null || current.trader != null) return
        require(order.supportsAgreedRefund && authorized(order, current))
        require(current.firstConfirmedRevision == current.revision && current.mediatorPartialSig == null)
        val coin = requireNotNull(requireNotNull(lookup)(order.contract(), order.order.sats))
        require(current.observed(coin) == current)
        order.verifyRefundConsent(coin, current.revision, rumor)
        val next = current.advance(EscrowAction.REFUND, rumor.pubkey).copy(
            consentWrap = events.last().id, consentHeight = coin.height)
        val copies = replyCopies(order, next, coin)
        commit(state.copy(events = events, orders = state.orders + (id to next)).enqueue(copies))
    }

    @Synchronized
    fun caseHistory(id: String): String {
        require(localAgents && settlement != null)
        val order = orders.getValue(id)
        val record = state.orders.getValue(id)
        require(record.phase == EscrowPhase.DISPUTED || record.decisions.isNotEmpty())
        return buildString {
            appendLine("Revision ${record.revision}: ${record.phase}")
            for (wrap in record.evidence) {
                val message = opened(wrap)
                require(order.isEvidence(message))
                val role = if (message.pubkey == order.initiator) "Initiator" else "Counterparty"
                appendLine("$role evidence ${message.id} at ${message.createdAt}")
            }
            for (wrap in record.decisions) {
                val message = opened(wrap)
                val decision = requireNotNull(order.readReply(message).resolution)
                val outcome = when {
                    decision.consentId != null -> "agreed refund ${decision.consentId}"
                    decision.refund -> "refund"
                    else -> "payout"
                }
                appendLine("Decision $outcome ${message.id} at ${message.createdAt}")
            }
            record.payout?.notice?.let { appendLine("Settlement ${it.txid}: ${it.confirmations} confirmations") }
        }.trimEnd()
    }

    @Synchronized
    fun review(id: String, refund: Boolean): CaseReview {
        require(localAgents && settlement != null)
        val order = orders.getValue(id)
        val stored = state.orders.getValue(id)
        require(stored.phase == EscrowPhase.DISPUTED && order.precommitted && stored.decisions.isEmpty())
        val coin = requireNotNull(requireNotNull(lookup)(order.contract(), order.order.sats))
        require(stored.observed(coin) == stored && coin.confirmations > 0)
        val discussion = context[order.contextKey()].orEmpty().values.map { opened(it.wrap) }
            .sortedWith(compareBy({ it.createdAt }, { it.id }))
        return CaseReview(order, stored.revision, coin, refund, requireNotNull(stored.actor),
            stored.evidence.map { opened(it) }, discussion)
    }

    @Synchronized
    fun award(id: String, refund: Boolean, token: String, reason: String) {
        val reviewed = review(id, refund)
        require(token == reviewed.token && reviewed.evidence.isNotEmpty())
        require(reason.isNotBlank() && reason.length <= 500 && reason.none { it.isISOControl() })
        val order = reviewed.order
        val decision = order.resolveDispute(reviewed.coin, refund, reason, token, key)
        saveDecision(order, reviewed.coin, decision)
    }

    private fun saveDecision(order: OrderRequest, coin: RegtestReceipt, decision: Resolution) {
        val id = order.orderId
        val current = state.orders.getValue(id)
        val next = current.copy(revision = current.revision + 1,
            action = EscrowPhase.RESOLVED, actor = operator)
        val copies = replyCopies(order, next, coin, resolution = decision)
        val saved = next.copy(decisions = listOf(copies.last().id))
        commit(state.copy(orders = state.orders + (id to saved)).enqueue(copies))
    }

    private fun answerHelp(message: NostrEnvelope, events: List<NostrEnvelope>) {
        val order = message.boundOrder(orders) ?: return
        val id = order.orderId
        if (message.id in state.processed || message.pubkey !in order.members.take(2)) return
        require(message.tags.filter { it.firstOrNull() == "p" }.map { it[1] }.sorted() == order.members.sorted())
        require(order.matchesSubject(message))
        require(listOf("localpleb-regtest-chat", "v1") in message.tags)
        val record = state.orders.getValue(id)
        val reply = order.helpReply(message.id, record.phase, localAgents)
        val copies = order.members.map { wrapMessage(key, reply, it) }
        commit(state.copy(events = events, processed = state.processed + message.id).enqueue(copies))
    }

    @Synchronized
    fun outbox() = state.pending.map { byId.getValue(it) }

    @Synchronized
    fun findOrder(id: String) = orders[id]

    // OUTPUT_MISSING clears the live outpoint. Recover it only from our own authenticated replies.
    private fun indexDeposits() {
        for (index in indexedEvents until state.events.size) {
            val wrap = state.events[index]
            if (wrap.tags.none { it.firstOrNull() == "p" && it.getOrNull(1) == operator }) continue
            val rumor = handleKind1059EventFull(wrap, key) ?: continue
            if (rumor.pubkey != operator) continue
            val order = rumor.boundOrder(orders)?.takeIf { it.precommitted } ?: continue
            val id = order.orderId
            val receipt = runCatching { order.readReply(rumor).receipt }.getOrNull() ?: continue
            if (receipt.confirmations <= 0 || receipt.testBuyer) continue
            deposits.getOrPut(id) { mutableMapOf() }[receipt.txid to receipt.index] = receipt
        }
        indexedEvents = state.events.size
    }

    @Synchronized
    fun confirmedDeposit(id: String): Pair<OrderRequest, RegtestReceipt> {
        require(localAgents)
        indexDeposits()
        return orders.getValue(id) to deposits.getValue(id).values.single()
    }

    @Synchronized
    fun traderStatus(id: String): String {
        require(localAgents && orders.getValue(id).precommitted)
        return traderResults[id]?.takeIf { state.orders.getValue(id).trader != null }?.display(orders.getValue(id))
            ?: "No verified trader settlement"
    }

    private fun discoverTraderSpends(core: SettlementMonitor) {
        if (!localAgents) return
        val missing = synchronized(this) {
            traderResults = emptyMap()
            indexDeposits()
            deposits.mapNotNull { (id, coins) ->
                val receipt = coins.values.singleOrNull() ?: return@mapNotNull null
                val record = state.orders.getValue(id)
                if (record.phase != EscrowPhase.OUTPUT_MISSING && record.trader == null) return@mapNotNull null
                id to (orders.getValue(id) to receipt)
            }.toMap()
        }
        val results = core.traderSettlements(missing)
        synchronized(this) {
            for ((id, current) in state.orders) {
                if (current.trader == null && current.phase != EscrowPhase.OUTPUT_MISSING) continue
                val result = results[id]
                // Increasing depth alone must not enqueue new NIP-17 copies every block.
                if (current.trader?.notice?.reference == result?.notice?.reference) continue
                val order = orders.getValue(id)
                val phase = when (result?.notice?.refund) {
                    true -> EscrowPhase.REFUNDED
                    false -> EscrowPhase.COMPLETED
                    null -> EscrowPhase.OUTPUT_MISSING
                }
                val next = current.copy(revision = current.revision + 1, trader = result,
                    action = phase, actor = result?.let { operator })
                val copies = replyCopies(order, next, result?.coin)
                commit(state.copy(orders = state.orders + (id to next)).enqueue(copies))
            }
            traderResults = results
        }
    }

    @Synchronized
    fun releasePreview(id: String, receipt: RegtestReceipt?): ReleaseProposal? {
        val record = state.orders[id] ?: return null
        if (record.phase !in setOf(EscrowPhase.FUNDED, EscrowPhase.FULFILLED, EscrowPhase.RELEASE_REQUESTED)) return null
        if (receipt == null || record.observed(receipt) != record) return null
        return orders.getValue(id).proposal(receipt, record.revision)
    }

    private fun OrderRequest.proposal(receipt: RegtestReceipt, revision: Long): ReleaseProposal? {
        if (!localAgents || !usesAgentKeys || order.exampleAmount) return null
        return try {
            releaseProposal(receipt, revision)
        } catch (_: IllegalArgumentException) {
            null
        }
    }

    @Synchronized
    fun csvOrders(): List<CsvOrder> = rows(state.orders, null, emptyList())

    private fun rows(records: Map<String, Record>, added: OrderRequest?, events: List<NostrEnvelope>) =
        records.map { (id, record) ->
        val wrap = byId[record.request] ?: events.single { it.id == record.request }
        val order = if (added != null && added.orderId == id) added else orders.getValue(id)
        val outpoint = record.trader?.coin?.let { "${it.txid}:${it.index}" } ?: record.outpoint
        CsvOrder(order, wrap, record.revision, outpoint, record.phase)
    }

    @Synchronized
    fun acknowledge(id: String) {
        if (id in state.pending) commit(state.copy(pending = state.pending - id))
    }

    private fun handleCommand(rumor: NostrEnvelope, events: List<NostrEnvelope>) {
        val command = EscrowCommand.parse(rumor, operator)
        val id = command.orderId
        val order = orders[id] ?: return
        require(command.initEventId == order.initEventId.takeIf { order.customerAssigned })
        require(rumor.pubkey in order.members.take(2))
        EscrowCommand.peer(rumor)?.let { require(it in order.members.take(2) && it != rumor.pubkey) }
        val token = "$id:${rumor.pubkey}:${command.requestId}"
        if (token in state.processed) return
        val stored = state.orders.getValue(id)
        if ((stored.payout != null || stored.trader != null) && command.type != EscrowAction.STATUS) return
        val receipt = when {
            stored.trader != null -> stored.trader.coin
            stored.phase == EscrowPhase.SETTLEMENT_HELD -> requireNotNull(stored.payout?.heldCoin)
            stored.payout != null -> stored.payout.coin.takeUnless { stored.phase == EscrowPhase.OUTPUT_MISSING }
            else -> requireNotNull(lookup)(order.contract(), order.order.sats)
        }
        val current = if (stored.trader != null || stored.payout != null) stored else stored.observed(receipt)
        val phase = current.phase
        val error = when {
            command.type == EscrowAction.STATUS -> null
            current != stored || command.revision != current.revision -> "stale_revision"
            order.usesAgentKeys && command.type == EscrowAction.FULFILLED -> "action_unavailable"
            order.precommitted && command.type in setOf(EscrowAction.RELEASE, EscrowAction.REFUND) ->
                "action_unavailable"
            command.type !in phase.traderActions(counterparty = rumor.pubkey == order.counterparty) ->
                "action_unavailable"
            else -> null
        }
        val next = when {
            error != null -> current
            command.type == EscrowAction.STATUS -> recoverValidation(order, current, receipt)
            else -> current.advance(command.type, rumor.pubkey)
        }
        val copies = if (next.phase == EscrowPhase.RESOLVED) {
            val decision = requireNotNull(order.readReply(opened(next.decisions.first())).resolution)
            replyCopies(order, next, receipt, command.requestId, error,
                listOf(rumor.pubkey, operator), resolution = decision)
        } else if (next == stored) {
            replyCopies(order, next, receipt, command.requestId, error, listOf(rumor.pubkey))
        } else {
            replyCopies(order, next, receipt, command.requestId, error)
        }
        val saved = if (next.phase == EscrowPhase.RESOLVED) next.copy(decisions = next.decisions + copies.last().id)
        else next
        commit(state.copy(events = events, orders = state.orders + (id to saved),
            processed = state.processed + token).enqueue(copies))
    }

    // A status request can acknowledge a pre-upgrade offer without asking for another nonce.
    private fun recoverValidation(order: OrderRequest, current: Record, receipt: RegtestReceipt?): Record {
        if (current.phase != EscrowPhase.FUNDED || current.validation != null || current.nonceWrap == null) {
            return current
        }
        val wrap = byId.getValue(current.nonceWrap)
        val rumor = requireNotNull(handleKind1059EventFull(wrap, key))
        val plan = order.releaseProposal(requireNotNull(receipt), current.revision)
        val offer = order.readPacket(rumor, plan)
        require(offer.isOffer)
        return if (runCatching { offer.checkTime() }.isSuccess) {
            current.copy(validation = SigningValidation(rumor.id, offer.sessionId, offer.expiresAt))
        } else current
    }

    private fun acceptRelease(release: SignedRelease, rumor: NostrEnvelope, events: List<NostrEnvelope>) {
        val order = orders[release.orderId] ?: return
        val current = state.orders.getValue(release.orderId)
        if (current.payout != null) return
        if (release.mediated) {
            require(current.phase == EscrowPhase.RESOLVED && release.revision == current.revision)
            val coin = requireNotNull(requireNotNull(lookup)(order.contract(), order.order.sats))
            require(current.observed(coin) == current)
            val wrap = requireNotNull(current.decisions.firstOrNull { opened(it).id == release.reference })
            val pending = Payout(events.last().id, coin, null, decisionWrap = wrap)
            verifyClaim(order, pending, release, rumor)
            val queued = current.copy(payout = pending)
            commit(state.copy(events = events, orders = state.orders + (release.orderId to queued)))
            return
        }
        require(!release.refund || order.allowsCooperativeRefund)
        val expected = if (release.refund) EscrowPhase.REFUND_READY else EscrowPhase.FULFILLED
        require(order.precommitted && current.phase == expected && current.revision == release.revision)
        require(current.actor == order.counterparty && current.firstConfirmedRevision != null)
        val coin = requireNotNull(requireNotNull(lookup)(order.contract(), order.order.sats))
        require(current.observed(coin) == current)
        val proof = requireNotNull(current.validation)
        val plan = order.releaseProposal(coin, current.revision - 1, release.refund)
        order.initialOffer(plan).checkTime()
        release.verify(order, rumor, plan, proof)
        // Persist the encrypted submission before the RPC, so restart retries only the identical transaction.
        val queued = current.copy(payout = Payout(events.last().id, coin, proof))
        commit(state.copy(events = events, orders = state.orders + (release.orderId to queued)))
    }

    private fun verifyClaim(order: OrderRequest, payout: Payout, release: SignedRelease, rumor: NostrEnvelope) {
        val approval = opened(requireNotNull(payout.decisionWrap))
        val decision = requireNotNull(order.readReply(approval).resolution)
        val record = state.orders.getValue(order.orderId)
        val consent = record.consentWrap?.let(::opened)
        require(decision.consentId == consent?.id)
        if (consent != null) {
            order.verifyRefundConsent(payout.coin, requireNotNull(record.firstConfirmedRevision), consent)
        }
        decision.verify(order, payout.coin)
        decision.verifyClaim(order, approval, rumor, release)
    }

    private fun verifiedRelease(order: OrderRequest, payout: Payout): Pair<SignedRelease, NostrEnvelope> {
        val wrap = byId.getValue(payout.wrapId)
        val rumor = requireNotNull(handleKind1059EventFull(wrap, key))
        val release = requireNotNull(SignedRelease.parse(rumor.content))
        if (release.mediated) verifyClaim(order, payout, release, rumor)
        else {
            val plan = order.releaseProposal(payout.coin, release.revision - 1, release.refund)
            release.verify(order, rumor, plan, requireNotNull(payout.proof))
        }
        return release to rumor
    }

    /** Do not send a saved transaction or deliver any queued replies until every order has been checked. */
    @Synchronized
    fun reconcile(core: SettlementMonitor) {
        require(core.chain == chain)
        settlements = null
        checkRecovery()
        orders.values.forEach(core::watch)
        val cursor = core.fundingCursor()
        val receipts = mutableMapOf<String, RegtestReceipt?>()
        val observations = mutableMapOf<String, ReleaseObservation>()
        for ((id, order) in orders) {
            val record = state.orders.getValue(id)
            val payout = record.payout
            if (payout == null) {
                receipts[id] = core.receipt(order.contract(), order.order.sats)
            } else {
                val (release, _) = verifiedRelease(order, payout)
                observations[id] = core.inspectRelease(order, release, payout.coin)
            }
        }
        check(core.fundingCursor() == cursor) { "Chain changed during mediator recovery; retry startup" }
        for ((id, order) in orders) {
            val record = state.orders.getValue(id)
            val payout = record.payout
            if (payout != null) {
                refreshPayout(order, record, payout, observations.getValue(id))
            } else observe(id, order, record, receipts.getValue(id))
        }
        discoverTraderSpends(core)
    }

    private fun refreshPayout(
        order: OrderRequest, current: Record, payout: Payout, startup: ReleaseObservation? = null,
        core: SettlementMonitor? = null
    ): RatedSettlement? {
        val (release, rumor) = verifiedRelease(order, payout)
        // Observe already signed regtest.20 refunds, but never submit or rate them.
        val retiredRefund = order.asyncV6 && release.refund && !release.mediated
        val paused = current.trader != null || current.phase == EscrowPhase.OUTPUT_MISSING || payout.heldCoin != null
        val depth = when (val observed = startup ?: core?.inspectRelease(order, release, payout.coin)) {
            is ReleaseObservation.Seen -> observed.depth
            ReleaseObservation.Missing -> {
                suspendPayout(order, current, payout, null)
                return null
            }
            is ReleaseObservation.Unspent -> {
                // A competing spend cannot revoke prior signatures. Only a fresh queue entry can submit.
                if (retiredRefund || paused || payout.notice != null || !observed.eligible || observed.coin.height != payout.coin.height) {
                    suspendPayout(order, current, payout, observed.coin)
                    return null
                }
                if (startup != null) return null
                requireNotNull(settlement)(order, release, payout.coin)
            }
            null -> if (retiredRefund || paused) return null else requireNotNull(settlement)(order, release, payout.coin)
        }
        val phase = when {
            depth == 0 -> EscrowPhase.BROADCAST
            release.refund -> EscrowPhase.REFUNDED
            else -> EscrowPhase.COMPLETED
        }
        if (current.phase != phase || current.trader != null) {
            updatePayout(order, current, payout, release, rumor, depth, phase)
        }
        if (retiredRefund || depth <= 0 || !order.usesAgentKeys || order.order.exampleAmount) return null
        val spent = chain.scoped("${payout.coin.txid}:${payout.coin.index}")
        return RatedSettlement(order.mediator, order.initiator, order.counterparty, release.mediated, release.refund,
            spent, agreedRefund = current.consentWrap != null)
    }

    private fun suspendPayout(order: OrderRequest, current: Record, payout: Payout, live: RegtestReceipt?) {
        // Discovery below rechecks an already observed trader spend, including its block hash.
        if (live == null && current.trader != null) return
        val phase = if (live == null) EscrowPhase.OUTPUT_MISSING else EscrowPhase.SETTLEMENT_HELD
        if (current.phase == phase && payout.heldCoin?.height == live?.height) return
        val next = current.copy(revision = current.revision + 1, action = phase, trader = null,
            actor = live?.let { operator }, validation = null, payout = payout.copy(notice = null, heldCoin = live))
        val copies = replyCopies(order, next, live)
        commit(state.copy(orders = state.orders + (order.orderId to next)).enqueue(copies))
    }

    private fun updatePayout(
        order: OrderRequest, current: Record, payout: Payout, release: SignedRelease,
        rumor: NostrEnvelope, depth: Int, phase: EscrowPhase
    ) {
        val notice = PayoutNotice(release.txid, depth, rumor.id, release.refund, release.mediated)
        val next = current.copy(revision = current.revision + 1, action = phase, actor = rumor.pubkey,
            validation = null, trader = null, payout = payout.copy(notice = notice, heldCoin = null))
        val copies = replyCopies(order, next, payout.coin)
        commit(state.copy(orders = state.orders + (order.orderId to next)).enqueue(copies))
    }

    private fun handleSigning(rumor: NostrEnvelope, events: List<NostrEnvelope>) {
        val incoming = requireNotNull(SigningPacket.parse(rumor.content))
        val id = incoming.orderId
        val order = orders[id] ?: return
        val stored = state.orders.getValue(id)
        if (rumor.pubkey !in order.members.take(2) || stored.payout != null) return
        if (stored.phase != EscrowPhase.FUNDED && !(stored.refundPending && incoming.refund)) return
        require(!incoming.refund || order.allowsCooperativeRefund)
        val receipt = requireNotNull(lookup)(order.contract(), order.order.sats) ?: return
        require(stored.observed(receipt) == stored)
        val proposal = order.releaseProposal(receipt, stored.revision, incoming.refund)
        val packet = order.readPacket(rumor, proposal)
        val token = "$id:${rumor.pubkey}:${packet.sessionId}"
        if (token in state.processed) return
        packet.checkTime()
        val base = state.copy(events = events, processed = state.processed + token)
        val validation = SigningValidation(rumor.id, packet.sessionId, packet.expiresAt)
        if (packet.isOffer) {
            require(packet.commands == null)
            stored.nonceWrap?.let { previousId ->
                val previous = byId.getValue(previousId)
                val old = order.readPacket(requireNotNull(handleKind1059EventFull(previous, key)), proposal)
                require(old.expiresAt <= kotlin.time.Clock.System.now().epochSeconds)
            }
            val next = stored.copy(nonceWrap = events.last().id, validation = validation)
            val copies = replyCopies(order, next, receipt)
            commit(base.copy(orders = state.orders + (id to next)).enqueue(copies))
        } else {
            val offer = acceptedOffer(order, stored, proposal)
            packet.verifyFulfillment(order, receipt, offer)
            val partial = if (order.asyncV6) {
                require(authorized(order, stored) && stored.mediatorPartialSig == null)
                runBlocking {
                    journal.authorizeFulfillment(order, receipt, stored.revision, rumor,
                        requireNotNull(stored.mediatorPubnonce), key)
                }
            } else null
            val outcome = if (packet.refund) EscrowPhase.REFUND_READY else EscrowPhase.FULFILLED
            val next = stored.copy(revision = stored.revision + 1, action = outcome,
                actor = rumor.pubkey, validation = validation, mediatorPartialSig = partial)
            val copies = replyCopies(order, next, receipt, packet.sessionId)
            commit(base.copy(orders = state.orders + (id to next)).enqueue(copies))
        }
    }

    private fun acceptedOffer(order: OrderRequest, stored: Record, proposal: ReleaseProposal): SigningPacket {
        if (order.precommitted) {
            require(stored.firstConfirmedRevision == stored.revision || stored.refundPending)
            return order.initialOffer(proposal)
        }
        val wrap = byId.getValue(requireNotNull(stored.nonceWrap))
        val source = requireNotNull(handleKind1059EventFull(wrap, key))
        val offer = order.readPacket(source, proposal)
        require(stored.validation == SigningValidation(source.id, offer.sessionId, offer.expiresAt))
        return offer
    }

    private fun replyCopies(
        order: OrderRequest,
        record: Record,
        receipt: RegtestReceipt?,
        requestId: String? = null,
        error: String? = null,
        recipients: List<String> = order.members,
        resolution: Resolution? = null
    ): List<NostrEnvelope> {
        val id = order.orderId
        val quote = order.contract().quote(id, order.order.sats)
        val phase = record.phase
        val signed = order.usesAgentKeys && phase == EscrowPhase.FUNDED
        val mayConsent = signed && order.supportsAgreedRefund && record.firstConfirmedRevision == record.revision
        val actions = phase.actions().filterNot {
            (signed && it == EscrowAction.FULFILLED) ||
                (order.precommitted && !mayConsent && phase != EscrowPhase.REFUND_READY && it == EscrowAction.REFUND)
        }
        val details = if (localAgents) EscrowState(
            phase, record.actor, requestId, error, actions, "LEP-01", order.network.id, 1,
            roleCommands = true, signedFulfillment = signed
        ) else null
        val settlement = when {
            phase == EscrowPhase.REFUND_READY ->
                order.releaseProposal(requireNotNull(receipt), record.revision - 1, true)
            order.precommitted && (record.refundPending || signed && record.firstConfirmedRevision == record.revision) -> {
                val plan = order.releaseProposal(requireNotNull(receipt), record.revision, record.refundPending)
                plan.takeIf { runCatching { order.initialOffer(it).checkTime() }.isSuccess }
            }
            else -> null
        }
        val validation = record.validation ?: settlement?.let { order.initialValidation(it) }
        val message = order.reply(OrderUpdate(record.revision, quote, receipt, details,
            validation = validation, settlement = settlement, payout = record.trader?.notice ?: record.payout?.notice,
            resolution = resolution, mediatorPubnonce = record.mediatorPubnonce,
            mediatorPartialSig = record.mediatorPartialSig.takeIf {
                phase == EscrowPhase.FULFILLED || phase == EscrowPhase.REFUND_READY
            }))
        if (record.trader != null) order.readReply(message)
        val copies = recipients.map { wrapMessage(key, message, it) }
        if (order.externalFunding || record.validation != null) return copies
        if (error != null || receipt == null || phase !in setOf(
                EscrowPhase.FUNDED, EscrowPhase.FULFILLED, EscrowPhase.RELEASE_REQUESTED
            )) return copies
        val proposal = order.proposal(receipt, record.revision) ?: return copies
        val preview = order.proposalMessage(proposal, phase == EscrowPhase.FUNDED)
        return copies + recipients.map { wrapMessage(key, preview, it) }
    }

    private fun observe(id: String, order: OrderRequest, current: Record, receipt: RegtestReceipt?) {
        val next = current.observed(receipt)
        if (next != current) {
            val copies = replyCopies(order, next, receipt)
            commit(state.copy(orders = state.orders + (id to next)).enqueue(copies))
        } else if (next.phase == EscrowPhase.REFUND_REQUESTED && next.consentWrap != null &&
            receipt != null && receipt.confirmations >= order.contract().disputeBlocks && !recoveryOnly) {
            // Consent is durable before signing. Reopen the original seal, never infer agreement from state alone.
            val consent = opened(next.consentWrap)
            val decision = order.approveRefund(receipt, requireNotNull(next.firstConfirmedRevision), consent, key)
            saveDecision(order, receipt, decision)
        }
    }

    fun refresh(core: SettlementMonitor) {
        require(core.chain == chain)
        synchronized(this) { traderResults = emptyMap() }
        refreshOrders(core::receipt, core)
        discoverTraderSpends(core)
    }

    fun refresh(lookup: (RegtestEscrow, Long) -> RegtestReceipt?) = refreshOrders(lookup, null)

    private fun refreshOrders(lookup: (RegtestEscrow, Long) -> RegtestReceipt?, core: SettlementMonitor?) {
        settlements = null
        val confirmed = mutableMapOf<String, RatedSettlement>()
        val pending = synchronized(this) { orders.toMap() }
        var payoutFailure: Exception? = null
        for ((id, order) in pending) {
            synchronized(this) {
                val current = state.orders.getValue(id)
                if (current.payout != null) {
                    // A rejected spend must not stall unrelated orders. Retry on the next worker tick.
                    try {
                        refreshPayout(order, current, current.payout, core = core)?.let { confirmed[id] = it }
                    } catch (failure: Exception) {
                        payoutFailure = failure
                    }
                    return@synchronized
                }
                observe(id, order, current, lookup(order.contract(), order.order.sats))
            }
        }
        payoutFailure?.let { throw it }
        settlements = confirmed
    }

    private fun commit(next: Snapshot, added: OrderRequest? = null) {
        val appended = next.events.subList(state.events.size, next.events.size)
        if (encrypted != null) {
            val changes = if (next.orders === state.orders) emptyMap()
                else next.orders.filter { (id, record) -> state.orders[id] != record }
            val delta = MailboxChange(appended, changes, next.pending - state.pending, state.pending - next.pending,
                if (next.processed === state.processed) emptySet() else next.processed - state.processed)
            encrypted.commit(Json.encodeToString(delta), rows(changes, added, appended))
        } else {
            check(next.events.size <= MAX_EVENTS) { "Local mailbox full" }
            saveFile(next)
        }
        appended.forEach { byId[it.id] = it }
        state = next
        deliveries.value = next.events
    }

    private fun saveFile(next: Snapshot) {
        val temp = file.resolveSibling("${file.fileName}.tmp")
        FileOutputStream(temp.toFile()).use {
            it.write(Json.encodeToString(next).encodeToByteArray())
            it.fd.sync()
        }
        Files.move(temp, file, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
    }
}

private fun OrderRequest.helpReply(requestId: String, phase: EscrowPhase, local: Boolean): NostrEnvelope {
    val instructions = buildString {
        if (phase == EscrowPhase.AWAITING_FUNDING) {
            appendLine("Initiator: check the amount and mediator before funding the escrow address.")
            appendLine("Counterparty: wait for confirmation before fulfilling the obligation.")
        } else appendLine(phase.title)
        if (local) {
            for (action in phase.actions()) {
                when (action) {
                    EscrowAction.FULFILLED -> appendLine("Counterparty: use Sign & fulfill on the public nonce")
                    EscrowAction.RELEASE -> appendLine("/release - Initiator requests payout to the counterparty")
                    EscrowAction.REFUND -> appendLine("/refund - Counterparty requests a refund to the initiator")
                    EscrowAction.DISPUTE -> appendLine("/dispute - Ask the mediator for help")
                    EscrowAction.STATUS -> Unit
                }
            }
            appendLine("/status - Check the order")
        }
        append("/help - Show these instructions")
    }
    val help = buildJsonObject {
        put("Type", "escrow.help")
        put("OrderId", orderId)
        val commands = phase.roleCommands(structured).mapValues { (_, actions) ->
            if (usesAgentKeys) actions - EscrowAction.FULFILLED.slash else actions
        }
        put("Commands", Json.encodeToJsonElement(if (local) commands else emptyMap()))
        put("Instructions", Json.encodeToJsonElement(instructions.lines()))
    }
    val content = if (compactWire) encodeFields(help) else helpJson.encodeToString(help)
    return EventFactory.createUnsignedEvent(members.last(), rumor.kind, content, {
        members.forEach { p(it) }
        orderReference(this@helpReply)
        raw("localpleb-regtest-chat", "v1")
        listing?.let { subject(it.id) }
        raw("reply-to", requestId)
    })
}
