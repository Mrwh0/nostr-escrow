package com.localpleb.server

import com.localpleb.shared.crypto.secp.PrivateKey
import com.localpleb.shared.crypto.util.sha256
import com.localpleb.shared.escrow.FundingCommitment
import com.localpleb.shared.escrow.FundingCoin
import com.localpleb.shared.escrow.V6Award
import com.localpleb.shared.escrow.Preauthorization
import com.localpleb.shared.escrow.PreauthorizedEscrow
import com.localpleb.shared.nostr.EventFactory
import com.localpleb.shared.nostr.models.NostrEnvelope
import com.localpleb.shared.nostr.nip17.CHAT_MESSAGE
import com.localpleb.shared.nostr.nip17.handleKind1059EventFull
import com.localpleb.shared.nostr.nip17.wrapMessage
import fr.acinq.bitcoin.Transaction
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardCopyOption.REPLACE_EXISTING
import java.nio.file.StandardOpenOption.SYNC
import java.nio.file.StandardOpenOption.TRUNCATE_EXISTING

@Serializable
internal data class AuthorizationCopies(
    val initiatorNonce: NostrEnvelope, val counterpartyNonce: NostrEnvelope,
    val initiatorAuthorization: NostrEnvelope, val counterpartyAuthorization: NostrEnvelope,
    val operatorReceipt: NostrEnvelope? = null
)

@Serializable
private data class ApprovalRecord(
    val invitation: String, val order: String, val outpoint: String, val parentHash: String, val spend: String,
    val attempt: String, val retired: Set<String>, val requests: List<String>,
    val seenNonces: Set<String>, val copies: AuthorizationCopies,
    val previousDigest: String? = null, val retiredReceipts: Set<String> = emptySet(),
    val award: AwardDelivery? = null
)

internal data class AwardDecision(val refund: Boolean, val digest: String, val txid: String)
@Serializable
internal data class AwardDelivery(
    val receipt: NostrEnvelope, val wraps: List<NostrEnvelope>, val consents: List<NostrEnvelope> = emptyList()
)
internal data class CaseResult(val report: String, val delivery: AwardDelivery?)

internal enum class ApprovalWrite { STAGED, CHECKPOINTED, COMMITTED }

/** Opt-in disconnected Regtest only. The caller supplies local approval, not a relay-selected policy. */
internal class PreauthorizationDesk(
    private val key: PrivateKey, home: Path, private val core: RegtestMonitor,
    private val afterWrite: (ApprovalWrite) -> Unit = {}
) {
    private val operator = key.xOnlyPublicKey().value.toHexString()
    private val directory = Files.createDirectories(home.resolve("v6-approvals"))
    private val checkpoints = Files.createDirectories(home.resolve("v6-checkpoints"))
    private fun open(wrap: NostrEnvelope) = requireNotNull(handleKind1059EventFull(wrap, key))

    private fun receiptTag(invitation: String) = "regtest-v6-issued:$invitation"

    private fun receipt(plan: Preauthorization, copies: AuthorizationCopies): NostrEnvelope {
        val digest = sha256(Json.encodeToString(copies).encodeToByteArray()).toHexString()
        val rumor = EventFactory.createUnsignedEvent(operator, CHAT_MESSAGE, "${plan.attempt}:$digest", {
            p(operator)
            e(plan.terms.id)
            raw("lep", receiptTag(plan.terms.invitation))
        })
        return wrapMessage(key, rumor, operator)
    }

    fun retainedReceipts(terms: PreauthorizedEscrow, page: List<NostrEnvelope>): Set<String> {
        require(terms.mediator == operator)
        return page.mapNotNullTo(mutableSetOf()) { wrap ->
            val rumor = handleKind1059EventFull(wrap, key) ?: return@mapNotNullTo null
            // Only a self-sealed receipt can veto local state. Neither trader can create one.
            if (rumor.pubkey == operator && rumor.tags.lastOrNull() == listOf("lep", receiptTag(terms.invitation))) {
                wrap.id
            } else null
        }
    }

    private fun checkedRecord(terms: PreauthorizedEscrow, retained: Set<String>): ApprovalRecord {
        require(terms.mediator == operator)
        val id = terms.invitation
        check(Files.notExists(directory.resolve("$id.pending"))) { "Finish the pending authorization first" }
        val file = directory.resolve("$id.json")
        check(Files.readString(checkpoints.resolve("$id.sha256")) == digest(file))
        val record = read(file)
        require(record.order == terms.id)
        val receipt = checkNotNull(record.copies.operatorReceipt).id
        val known = record.retiredReceipts + receipt + listOfNotNull(record.award?.receipt?.id)
        check(receipt in retained && known.containsAll(retained)) { "Incomplete or conflicting mediator history" }
        return record
    }

    fun savedCopies(terms: PreauthorizedEscrow, retained: Set<String>): AuthorizationCopies? {
        var copies: AuthorizationCopies? = null
        withOperatorLock(directory) {
            val record = checkedRecord(terms, retained)
            // A decided order is still monitored, but never re-offer the earlier cooperative round.
            if (record.award == null) copies = record.copies
            else check(record.award.receipt.id in retained) { "Missing decision receipt" }
        }
        return copies
    }

    fun observe(terms: PreauthorizedEscrow, page: List<NostrEnvelope>): V6Observation =
        withCandidates(listOf(terms), page) { core.observeV6(it.single()) }

    fun settlements(orders: List<PreauthorizedEscrow>, page: List<NostrEnvelope>): Map<String, RatedSettlement> =
        withCandidates(orders, page, core::confirmedRatings)

    private fun <T> withCandidates(
        orders: List<PreauthorizedEscrow>, page: List<NostrEnvelope>, inspect: (List<RatingCandidate>) -> T
    ): T {
        val candidates = mutableListOf<RatingCandidate>()
        val versions = mutableMapOf<Path, String>()
        withOperatorLock(directory) {
            for (terms in orders) {
                val receipts = retainedReceipts(terms, page)
                val record = checkedRecord(terms, receipts)
                val funding = FundingCommitment(record.outpoint.substringBefore(':'),
                    record.outpoint.substringAfter(':').toInt(), record.parentHash)
                val plan = Preauthorization(terms, funding, record.attempt)
                require(plan.spend.txid == record.spend)
                val decision = record.award?.let {
                    check(it.receipt.id in receipts) { "Missing decision receipt" }
                    open(it.wraps.last())
                }
                candidates += RatingCandidate(plan, decision, record.award?.consents.orEmpty().map(::open))
                val file = directory.resolve("${terms.invitation}.json")
                versions[file] = digest(file)
            }
        }
        // A long block scan must not hold the signing lock or race a new decision.
        val confirmed = inspect(candidates)
        withOperatorLock(directory) {
            check(versions.all { (path, version) ->
                Files.notExists(directory.resolve("${path.fileName.toString().removeSuffix(".json")}.pending")) &&
                    digest(path) == version
            })
        }
        return confirmed
    }

    fun reviewDispute(
        policy: V6Policy, retained: Set<String>, page: List<NostrEnvelope>, decision: AwardDecision?, cancelTxid: String?
    ): CaseResult {
        val terms = policy.terms
        require(terms.mediator == operator && !terms.refund)
        require(decision == null || cancelTxid == null)
        val incoming = page.mapNotNull { wrap -> handleKind1059EventFull(wrap, key)?.let { it to wrap } }
        val messages = incoming.map { it.first }
        var review: CaseResult? = null
        withOperatorLock(directory) {
            val id = terms.invitation
            val file = directory.resolve("$id.json")
            val record = checkedRecord(terms, retained)
            require(policy.attempt == null || policy.attempt == record.attempt)
            val coin = checkNotNull(core.receipt(terms.contract(), terms.sats)) { "Missing or spent deposit" }
            require(coin.confirmations > 0 && record.outpoint == "${coin.txid}:${coin.index}")
            val plan = Preauthorization(terms, FundingCommitment(coin.txid, coin.index, record.parentHash), record.attempt)
            require(plan.spend.txid == record.spend)
            val report = if (cancelTxid == null) disputeReport(plan, coin, messages) else null
            if (decision == null && cancelTxid == null) {
                checkNotNull(report)
                review = CaseResult(report.text + if (record.award != null) "\nAward already committed." else "", null)
                return@withOperatorLock
            }
            val saved = record.award
            val consents = when {
                cancelTxid == null -> emptyList()
                saved != null -> saved.consents
                else -> V6Award.consents(plan, messages).map { consent -> incoming.first { it.first.id == consent.id }.second }
            }
            val approvals = consents.map(::open)
            val award = if (decision != null) V6Award(plan, decision.refund, decision.digest)
                else V6Award.cancellation(plan, approvals)
            require((cancelTxid ?: decision?.txid) == award.spend.txid)
            val live = FundingCoin("regtest", coin.txid, coin.index, coin.height + coin.confirmations - 1,
                coin.confirmations, plan.contract.scriptPubKey, terms.sats)
            award.checkFunding(live)
            if (saved != null) {
                // An exact delivery retry may follow later chat evidence. Never sign a second outcome.
                val issued = V6Award.read(plan, open(saved.wraps.last()), saved.consents.map(::open))
                require(issued.outcome == award.outcome && issued.evidence == award.evidence)
                review = CaseResult("Retrying saved award", saved)
                return@withOperatorLock
            }
            if (decision != null) require(checkNotNull(report).digest == decision.digest)
            check(messages.none { it.pubkey == operator && it.tags.contains(listOf("e", terms.id)) &&
                it.tags.lastOrNull()?.firstOrNull() == V6Award.TAG })
            val notice = award.issue(key, live, award.spend)
            val marker = EventFactory.createUnsignedEvent(operator, CHAT_MESSAGE, notice.id, {
                p(operator)
                e(terms.id)
                raw("lep", receiptTag(id))
            })
            val delivery = AwardDelivery(wrapMessage(key, marker, operator),
                terms.members.map { wrapMessage(key, notice, it) }, consents)
            save(file, record.copy(award = delivery, previousDigest = digest(file)))
            review = CaseResult(if (award.cancellation) "Cancellation approved" else "Award committed", delivery)
        }
        return checkNotNull(review)
    }

    fun authorize(
        approved: Preauthorization, strippedParent: Transaction, invitation: NostrEnvelope,
        proposal: NostrEnvelope, traderNonces: List<NostrEnvelope>, replaceAttempt: String? = null,
        retained: Set<String> = emptySet()
    ): AuthorizationCopies {
        require(approved.terms.mediator == operator && traderNonces.size == 2)
        approved.terms.checkInvitation(open(invitation))
        approved.checkProposal(open(proposal))
        val incoming = traderNonces.map(::open)
        val traders = approved.terms.members.take(2).map { author -> incoming.single { it.pubkey == author } }
        val funding = approved.funding
        require(strippedParent.txid.toString() == funding.txid)
        require(strippedParent.txIn.all { it.witness.stack.isEmpty() && it.signatureScript.size() == 0 })
        require(strippedParent.txOut.indices.single {
            strippedParent.txOut[it].publicKeyScript.toHex() == approved.contract.scriptPubKey
        } == funding.vout)
        require(strippedParent.txOut[funding.vout].amount.sat == approved.terms.sats)
        core.checkNetwork()
        var result: AuthorizationCopies? = null
        withOperatorLock(directory) {
            val path = directory.resolve("${approved.terms.invitation}.json")
            val outpoint = "${funding.txid}:${funding.vout}"
            val previous = recover(path)
            check(previous?.award == null) { "Award already committed" }
            val known = previous?.retiredReceipts.orEmpty() + listOfNotNull(previous?.copies?.operatorReceipt?.id)
            check(known.containsAll(retained)) { "Private relay has an issuance missing from local approval history" }
            if (previous == null) {
                require(replaceAttempt == null)
                // Include staged and missing records when checking cross-invitation outpoint reuse.
                val invitations = mutableSetOf<String>()
                for ((dir, suffix) in listOf(directory to ".json", directory to ".pending", checkpoints to ".sha256")) {
                    Files.newDirectoryStream(dir, "*$suffix").use { files ->
                        files.forEach { invitations.add(it.fileName.toString().removeSuffix(suffix)) }
                    }
                }
                for (id in invitations) {
                    require(id.matches(Regex("[0-9a-f]{64}")))
                    require(checkNotNull(recover(directory.resolve("$id.json"))).outpoint != outpoint)
                }
            } else {
                require(previous.order == approved.terms.id && previous.spend == approved.spend.txid)
                require(previous.outpoint == outpoint && previous.parentHash == funding.signedHash)
                require(approved.attempt !in previous.retired)
                if (previous.attempt == approved.attempt) {
                    require(previous.requests == traders.map { it.id })
                    val copies = previous.copies
                    result = if (copies.operatorReceipt != null) copies else {
                        // Enroll pre-receipt records without changing either trader's saved ciphertext.
                        val enrolled = copies.copy(operatorReceipt = receipt(approved, copies))
                        save(path, previous.copy(copies = enrolled, previousDigest = digest(path)))
                        enrolled
                    }
                    return@withOperatorLock
                }
                // Replacement is a local compare-and-set decision, never a command from an incoming rumor.
                require(replaceAttempt == previous.attempt)
            }
            val seen = previous?.seenNonces.orEmpty()
            val fingerprints = traders.map { sha256(it.content.substringAfter(':').encodeToByteArray()).toHexString() }
            require(fingerprints.none { it in seen })
            val live = core.receipt(approved.contract, approved.terms.sats)
            if (live == null) core.checkUnbroadcastParent(strippedParent)
            else require(live.txid == funding.txid && live.index == funding.vout && live.confirmations > 0)
            val retired = previous?.let { it.retired + it.attempt }.orEmpty()
            val replies = issue(approved, traders)
            val copies = replies.copy(operatorReceipt = receipt(approved, replies))
            save(path, ApprovalRecord(approved.terms.invitation, approved.terms.id, outpoint,
                funding.signedHash, approved.spend.txid, approved.attempt, retired, traders.map { it.id },
                seen + fingerprints, copies, if (previous == null) "initial" else digest(path), known))
            result = copies
        }
        return checkNotNull(result)
    }

    private fun issue(plan: Preauthorization, traders: List<NostrEnvelope>): AuthorizationCopies {
        val nonce = plan.prepare(operator)
        try {
            val round = plan.round(traders + nonce.message)
            val authorization = round.authorize(key, nonce, plan.spend)
            round.verifyAuthorization(authorization)
            return AuthorizationCopies(
                wrapMessage(key, nonce.message, plan.terms.initiator),
                wrapMessage(key, nonce.message, plan.terms.counterparty),
                wrapMessage(key, authorization, plan.terms.initiator),
                wrapMessage(key, authorization, plan.terms.counterparty)
            )
        } finally {
            nonce.close()
        }
    }

    private fun read(path: Path): ApprovalRecord {
        val rumor = open(Json.decodeFromString(Files.readString(path)))
        require(rumor.pubkey == operator && rumor.tags == listOf(listOf("p", operator), listOf("lep", "v6-local")))
        val record = Json.decodeFromString<ApprovalRecord>(rumor.content)
        require(path.fileName.toString().substringBeforeLast('.') == record.invitation)
        return record
    }

    private fun digest(path: Path) = sha256(Files.readAllBytes(path)).toHexString()

    private fun sync(directory: Path) = FileChannel.open(directory).use { it.force(true) }

    private fun atomicWrite(path: Path, content: String) {
        val tmp = Files.createTempFile(path.parent, "pending-", ".tmp")
        Files.writeString(tmp, content, TRUNCATE_EXISTING, SYNC)
        Files.move(tmp, path, ATOMIC_MOVE, REPLACE_EXISTING)
        sync(path.parent)
    }

    // Called under the operator lock. Never infer a new invitation from a missing committed file.
    private fun recover(path: Path): ApprovalRecord? {
        val id = path.fileName.toString().removeSuffix(".json")
        val marker = checkpoints.resolve("$id.sha256")
        val pending = directory.resolve("$id.pending")
        val expected = if (Files.notExists(marker)) null else Files.readString(marker)
        val current = if (Files.notExists(path)) null else digest(path)
        if (!Files.notExists(pending)) {
            val next = read(pending)
            val staged = digest(pending)
            check(next.previousDigest == (current ?: "initial")) { "Unexpected staged approval predecessor" }
            check(expected == current || expected == staged) { "Stale staged approval" }
            if (expected != staged) atomicWrite(marker, staged)
            afterWrite(ApprovalWrite.CHECKPOINTED)
            Files.move(pending, path, ATOMIC_MOVE, REPLACE_EXISTING)
            sync(directory)
            afterWrite(ApprovalWrite.COMMITTED)
            return next
        }
        if (current == null && expected == null) return null
        check(current != null) { "Missing checkpointed approval" }
        val record = read(path)
        if (expected == null && record.previousDigest == null) {
            // Existing pre-checkpoint installations: authenticate the old record before first use.
            atomicWrite(marker, current)
        } else check(expected == current) { "Stale approval or checkpoint" }
        return record
    }

    private fun save(path: Path, record: ApprovalRecord) {
        val rumor = EventFactory.createUnsignedEvent(operator, CHAT_MESSAGE, Json.encodeToString(record), {
            p(operator)
            raw("lep", "v6-local")
        })
        val sealed = wrapMessage(key, rumor, operator)
        sync(checkpoints.parent)
        atomicWrite(directory.resolve("${record.invitation}.pending"), Json.encodeToString(sealed))
        afterWrite(ApprovalWrite.STAGED)
        check(recover(path) == record)
    }
}
