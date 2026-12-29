package com.localpleb.server

import com.localpleb.shared.crypto.generateRandomKeyPair
import com.localpleb.shared.crypto.secp.PrivateKey
import com.localpleb.shared.crypto.signHashSchnorr
import com.localpleb.shared.crypto.util.SecureRNG
import com.localpleb.shared.crypto.util.sha256
import com.localpleb.shared.escrow.EscrowAction
import com.localpleb.shared.escrow.EscrowCommand
import com.localpleb.shared.escrow.EscrowPhase
import com.localpleb.shared.escrow.Fallback
import com.localpleb.shared.escrow.FundingCoin
import com.localpleb.shared.escrow.FundingCommitment
import com.localpleb.shared.escrow.NonceJournal
import com.localpleb.shared.escrow.OrderRequest
import com.localpleb.shared.escrow.orderReference
import com.localpleb.shared.escrow.Preauthorization
import com.localpleb.shared.escrow.PreauthorizedEscrow
import com.localpleb.shared.escrow.SigningPacket
import com.localpleb.shared.escrow.SigningRequest
import com.localpleb.shared.escrow.TraderFallback
import com.localpleb.shared.escrow.initiate
import com.localpleb.shared.escrow.refundConsent
import com.localpleb.shared.escrow.release
import com.localpleb.shared.escrow.releaseProposal
import com.localpleb.shared.escrow.signFulfillment
import com.localpleb.shared.nostr.EventFactory
import com.localpleb.shared.nostr.models.NostrEnvelope
import com.localpleb.shared.nostr.nip17.handleKind1059EventFull
import com.localpleb.shared.nostr.nip17.wrapMessage
import fr.acinq.bitcoin.ByteVector
import fr.acinq.bitcoin.ByteVector32
import fr.acinq.bitcoin.Crypto
import fr.acinq.bitcoin.OutPoint
import fr.acinq.bitcoin.Satoshi
import fr.acinq.bitcoin.Script
import fr.acinq.bitcoin.ScriptWitness
import fr.acinq.bitcoin.SigHash
import fr.acinq.bitcoin.SpentOutputs
import fr.acinq.bitcoin.Transaction
import fr.acinq.bitcoin.TxIn
import fr.acinq.bitcoin.TxOut
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assume.assumeTrue
import org.junit.experimental.categories.Category
import java.net.ServerSocket
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFails
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import fr.acinq.bitcoin.PrivateKey as BitcoinKey

internal interface PhysicalBuyer

/** Opt-in. Never connect to the developer's running node or use saved participant keys. */
class KeyPathRegtestTest {
    private val bin = Path.of(System.getenv("BITCOIN_BIN") ?: "build/escrow-core/bin").toAbsolutePath().normalize()
    private val port = ServerSocket(0).use { it.localPort }
    private val data by lazy { Files.createTempDirectory(Path.of("build"), "key-path-").toAbsolutePath() }
    private val cli = bin.resolve("bitcoin-cli")
    private val options by lazy { listOf("-regtest", "-datadir=$data", "-rpcport=$port") }
    private val buyer = generateRandomKeyPair().first
    private val browserClient = System.getenv("LOCALPLEB_WASM_CLIENT")?.takeIf { it.isNotBlank() }
    private val seller = if (browserClient == null) generateRandomKeyPair().first
        else PrivateKey(sha256("LocalPleb disposable Wasm seller".encodeToByteArray()))
    private val operator = generateRandomKeyPair().first
    private fun PrivateKey.pub() = xOnlyPublicKey().value.toHexString()

    private fun rpc(vararg args: String): String {
        val process = ProcessBuilder(listOf(cli.toString()) + options + listOf("-rpcwait", "-rpcwaittimeout=15") + args)
            .redirectErrorStream(true).start()
        val output = process.inputStream.bufferedReader().use { it.readText().trim() }
        check(process.waitFor() == 0) { output }
        return output
    }

    @Test
    fun v6PrivateDispatchRestoresMissingCopyWithoutResigning() = withNode { core, miner ->
        val nak = System.getenv("NAK_BIN")
        assumeTrue(!nak.isNullOrBlank())
        val binary = requireNotNull(nak)
        fun fresh() = SecureRNG.nextBytes(32).toHexString()
        val terms = PreauthorizedEscrow(fresh(), buyer.pub(), seller.pub(), operator.pub(), 100_000, false, 308)
        val tree = terms.contract()
        val draft = rpc("createrawtransaction", "[]", """{"${tree.address}":0.001}""")
        val funded = Json.parseToJsonElement(rpc("fundrawtransaction", draft)).jsonObject
        val signed = Json.parseToJsonElement(rpc("signrawtransactionwithwallet",
            funded.getValue("hex").jsonPrimitive.content)).jsonObject
        val raw = signed.getValue("hex").jsonPrimitive.content
        val tx = Transaction.read(raw)
        val stripped = tx.copy(txIn = tx.txIn.map { it.copy(witness = ScriptWitness.empty) })
        val index = tx.txOut.indices.single { tx.txOut[it].publicKeyScript.toHex() == tree.scriptPubKey }
        val funding = FundingCommitment(tx.txid.toString(), index, sha256(raw.hexToByteArray()).toHexString())
        val plan = Preauthorization(terms, funding, fresh())
        val a = plan.prepare(buyer.pub())
        val b = plan.prepare(seller.pub())
        try {
            val requests = listOf(wrapMessage(buyer, terms.invitationMessage(), operator.pub()),
                wrapMessage(buyer, plan.proposal(), operator.pub()), wrapMessage(buyer, a.message, operator.pub()),
                wrapMessage(seller, b.message, operator.pub()))
            val approval = V6DispatchApproval(terms, funding, plan.attempt, Transaction.write(stripped).toHexString(),
                requests[0].id, requests[1].id, requests[2].id, requests[3].id)
            val home = data.resolve("regtest-bot")
            val desk = PreauthorizationDesk(operator, home, core)
            assertFails { PrivateV6Dispatch(desk, 7777) }
            val delivered = PrivateV6Relay(binary).use { relay ->
                val wrong = wrapMessage(buyer, a.message, operator.pub())
                relay.seed(requests.reversed() + wrong)
                PrivateV6Dispatch(desk, relay.port).use { route ->
                    assertFails { route.dispatch(approval.copy(proposalId = fresh())) }
                    assertFails { route.dispatch(approval.copy(counterpartyNonceId = wrong.id)) }
                    assertFails { route.dispatch(approval.copy(attempt = fresh())) }
                }
                assertEquals(5, relay.all().size)
                val second = Preauthorization(terms, funding, fresh())
                val skeleton = Transaction.write(stripped).toHexString()
                PrivateV6Relay(binary).use { conflicts ->
                    conflicts.seed(requests + listOf(plan, second).map {
                        wrapMessage(buyer, it.setup(skeleton), operator.pub())
                    })
                    PrivateV6Dispatch(desk, conflicts.port).use { route ->
                        val failure = assertFails { route.sync(V6Policy(terms), operator) }
                        assertEquals("Conflicting v6 setup messages", failure.message)
                    }
                    assertEquals(6, conflicts.all().size)
                }
                relay.dispatch(approval, operator, data, bin, port)
                relay.all().filter { it !in requests && it.id != wrong.id && it.id !in approval.ids }
            }
            val replies = delivered.filter { it.tags.single()[1] != operator.pub() }
            assertEquals(4, replies.size)
            val receiptWrap = delivered.single { it.tags.single()[1] == operator.pub() }
            assertEquals(setOf(receiptWrap.id), desk.retainedReceipts(terms, listOf(receiptWrap)))
            val imitation = EventFactory.createUnsignedEvent(buyer.pub(), a.message.kind, fresh(), {
                p(operator.pub())
                e(terms.id)
                raw("lep", "regtest-v6-issued:${terms.invitation}")
            })
            assertTrue(desk.retainedReceipts(terms, listOf(wrapMessage(buyer, imitation, operator.pub()))).isEmpty())
            PrivateV6Relay(binary).use { relay ->
                relay.seed(requests + replies.dropLast(1))
                relay.dispatch(approval, operator, data, bin, port)
                val expected = (requests + delivered).map { it.id }.toSet()
                assertEquals(expected, relay.all().map { it.id }.toSet())
                PrivateV6Dispatch(PreauthorizationDesk(operator, home, core), relay.port).use { route ->
                    assertTrue(route.resume(terms))
                    assertEquals(expected, relay.all().map { it.id }.toSet())
                }
                val empty = PreauthorizationDesk(operator, data.resolve("empty-home"), core)
                PrivateV6Dispatch(empty, relay.port).use { route ->
                    assertFailsWith<IllegalStateException> { route.dispatch(approval) }
                }
                assertEquals(expected, relay.all().map { it.id }.toSet())
                val file = home.resolve("v6-approvals/${terms.invitation}.json")
                val marker = home.resolve("v6-checkpoints/${terms.invitation}.sha256")
                val oldRecord = Files.readString(file)
                val oldDigest = Files.readString(marker)
                val next = Preauthorization(terms, funding, fresh())
                next.prepare(buyer.pub()).use { left ->
                    next.prepare(seller.pub()).use { right ->
                        relay.seed(listOf(
                            wrapMessage(buyer, next.setup(approval.skeleton), operator.pub()),
                            wrapMessage(buyer, next.proposal(), operator.pub()),
                            wrapMessage(buyer, left.message, operator.pub()),
                            wrapMessage(seller, right.message, operator.pub())
                        ))
                    }
                }
                val renewal = V6Policy(terms, next.attempt, plan.attempt)
                PrivateV6Dispatch(desk, relay.port).use { route ->
                    route.sync(renewal, operator)
                    val renewed = relay.all().map { it.id }.toSet()
                    assertEquals(expected.size + 9, renewed.size)
                    route.sync(renewal, operator)
                    assertEquals(renewed, relay.all().map { it.id }.toSet())
                    Files.writeString(file, oldRecord)
                    Files.writeString(marker, oldDigest)
                    val stale = assertFailsWith<IllegalStateException> { route.dispatch(approval) }
                    assertTrue(stale.message.orEmpty().contains("missing from local approval history"))
                    assertFailsWith<IllegalStateException> { route.sync(renewal, operator) }
                    assertEquals(renewed, relay.all().map { it.id }.toSet())
                    assertEquals(oldRecord, Files.readString(file))
                    assertEquals(oldDigest, Files.readString(marker))
                }
            }
            fun received(key: PrivateKey) = replies.filter { it.tags.single()[1] == key.pub() }
                .map { assertNotNull(handleKind1059EventFull(it, key)) }.associateBy { it.tags.last()[1] }
            val inbox = received(buyer)
            assertEquals(inbox, received(seller))
            val round = plan.round(listOf(a.message, b.message, inbox.getValue("regtest-v6-nonce")))
            val auth = inbox.getValue("regtest-v6-authorization")
            round.checkFunding(a, raw.hexToByteArray(), auth, listOf(round.saved(a, auth), round.saved(b, auth)))
            assertTrue(Json.parseToJsonElement(rpc("getrawmempool")).jsonArray.isEmpty())
            assertEquals(funding.txid, rpc("sendrawtransaction", raw))
            rpc("generatetoaddress", "1", miner)
            val receipt = assertNotNull(core.receipt(tree, terms.sats))
            val coin = FundingCoin("regtest", receipt.txid, receipt.index, rpc("getblockcount").toInt(),
                receipt.confirmations, tree.scriptPubKey, terms.sats)
            val part = round.fulfill(seller, b, plan.spend, coin, auth)
            val payout = round.release(buyer, a, plan.spend, coin, auth, part)
            assertEquals(plan.spend.txid, rpc("sendrawtransaction", payout))
            rpc("generatetoaddress", "1", miner)
            assertEquals(payout, rpc("getrawtransaction", plan.spend.txid, "false", rpc("getbestblockhash")))
        } finally {
            a.close()
            b.close()
        }
    }

    @Test
    fun v6ResendsExactCopiesAndRenewsOnlyThePinnedPayout() = withNode { core, miner ->
        fun fresh() = SecureRNG.nextBytes(32).toHexString()
        val terms = PreauthorizedEscrow(fresh(), buyer.pub(), seller.pub(), operator.pub(), 100_000, false, 308)
        val tree = terms.contract()
        val draft = rpc("createrawtransaction", "[]", """{"${tree.address}":0.001}""")
        val funded = Json.parseToJsonElement(rpc("fundrawtransaction", draft)).jsonObject
        val signed = Json.parseToJsonElement(rpc("signrawtransactionwithwallet",
            funded.getValue("hex").jsonPrimitive.content)).jsonObject
        val raw = signed.getValue("hex").jsonPrimitive.content
        val tx = Transaction.read(raw)
        val stripped = tx.copy(txIn = tx.txIn.map { it.copy(witness = ScriptWitness.empty) })
        val index = tx.txOut.indices.single { tx.txOut[it].publicKeyScript.toHex() == tree.scriptPubKey }
        val funding = FundingCommitment(tx.txid.toString(), index, sha256(raw.hexToByteArray()).toHexString())
        val invite = wrapMessage(buyer, terms.invitationMessage(), operator.pub())
        fun request(plan: Preauthorization, messages: List<NostrEnvelope>, replace: String? = null,
                    parent: Transaction = stripped): AuthorizationCopies {
            val proposal = wrapMessage(buyer, plan.proposal(), operator.pub())
            val incoming = listOf(buyer, seller).zip(messages) { key, rumor -> wrapMessage(key, rumor, operator.pub()) }
            return PreauthorizationDesk(operator, data, core).authorize(plan, parent, invite, proposal, incoming, replace)
        }
        val first = Preauthorization(terms, funding, fresh())
        val retired = listOf(first.prepare(buyer.pub()), first.prepare(seller.pub()))
        val messages = retired.map { it.message }
        assertFails { request(first, messages, parent = tx) }
        val replay = RestartedDesk(terms, funding, first.attempt, Transaction.write(stripped).toHexString(),
            invite, wrapMessage(buyer, first.proposal(), operator.pub()),
            listOf(buyer, seller).zip(messages) { key, message -> wrapMessage(key, message, operator.pub()) })
        val directory = data.resolve("v6-approvals")
        val file = directory.resolve("${terms.invitation}.json")
        val pending = directory.resolve("${terms.invitation}.pending")
        val marker = data.resolve("v6-checkpoints/${terms.invitation}.sha256")
        replay.interrupt(operator, cli, data, port, ApprovalWrite.STAGED)
        val original = Files.readString(pending)
        assertTrue(Files.notExists(file) && Files.notExists(marker))
        replay.interrupt(operator, cli, data, port, ApprovalWrite.CHECKPOINTED)
        val initialDigest = Files.readString(marker)
        assertEquals(sha256(original.encodeToByteArray()).toHexString(), initialDigest)
        assertEquals(original, Files.readString(pending))
        replay.interrupt(operator, cli, data, port, ApprovalWrite.COMMITTED)
        assertTrue(Files.notExists(pending))
        assertEquals(original, Files.readString(file))
        val issued = request(first, messages)
        assertEquals(issued, replay.run(operator, cli, data, port))
        assertEquals(issued, request(first, messages))
        val firstRound = first.round(messages + assertNotNull(handleKind1059EventFull(issued.initiatorNonce, buyer)))
        val auth = assertNotNull(handleKind1059EventFull(issued.initiatorAuthorization, buyer))
        firstRound.checkFunding(retired[0], raw.hexToByteArray(), auth, retired.map { firstRound.saved(it, auth) })
        retired.forEach { it.close() }
        fun observe(copies: AuthorizationCopies) = PreauthorizationDesk(operator, data, core)
            .observe(terms, listOf(assertNotNull(copies.operatorReceipt)))
        assertFails { PreauthorizationDesk(operator, data, core).observe(terms, emptyList()) }
        assertEquals(V6Observation.NOT_SEEN, observe(issued))
        assertTrue(Json.parseToJsonElement(rpc("getrawmempool")).jsonArray.isEmpty())
        assertEquals(funding.txid, rpc("sendrawtransaction", raw))
        assertEquals(V6Observation.UNCONFIRMED, observe(issued))
        rpc("generatetoaddress", "1", miner)
        assertEquals(V6Observation.FUNDED, observe(issued))
        assertFails { core.observeV6(RatingCandidate(
            Preauthorization(terms, funding.copy(signedHash = fresh()), first.attempt), null)) }
        val retry = Preauthorization(terms, funding, fresh())
        val handles = listOf(retry.prepare(buyer.pub()), retry.prepare(seller.pub()))
        try {
            val next = handles.map { it.message }
            assertFails { request(first, next) }
            assertFails { request(retry, next) }
            assertFails { request(retry, next, fresh()) }
            assertFails { request(retry, messages, first.attempt) }
            val reused = EventFactory.createUnsignedEvent(buyer.pub(), next[0].kind,
                next[0].content.substringBefore(':') + ":" + messages[0].content.substringAfter(':'), {
                    next[0].tags.forEach { (tag, value) -> raw(tag, value) }
                })
            retry.prepare(operator.pub()).use { retry.round(listOf(reused, next[1], it.message)) }
            assertFails { request(retry, listOf(reused, next[1]), first.attempt) }
            val changed = Preauthorization(terms, funding.copy(signedHash = fresh()), fresh())
            assertFails { request(changed, next, first.attempt) }
            assertEquals(issued, request(first, messages))
            val replacement = replay.copy(
                attempt = retry.attempt, replaceAttempt = first.attempt,
                proposal = wrapMessage(buyer, retry.proposal(), operator.pub()),
                requests = listOf(buyer, seller).zip(next) { key, message -> wrapMessage(key, message, operator.pub()) }
            )
            replacement.interrupt(operator, cli, data, port, ApprovalWrite.STAGED)
            val staged = Files.readString(pending)
            assertEquals(original, Files.readString(file))
            assertEquals(initialDigest, Files.readString(marker))
            // Recovery must finish the durable renewal before evaluating a replay of the old request.
            assertFails { request(first, messages) }
            val renewed = request(retry, next, first.attempt)
            val latest = Files.readString(file)
            assertEquals(staged, latest)
            assertEquals(renewed, replacement.run(operator, cli, data, port))
            val latestDigest = Files.readString(marker)
            assertEquals(sha256(latest.encodeToByteArray()).toHexString(), latestDigest)
            Files.writeString(file, original)
            assertFailsWith<IllegalStateException> { request(first, messages) }
            assertFailsWith<IllegalStateException> { request(retry, next, first.attempt) }
            Files.move(file, directory.resolve("restored-old.snapshot"))
            assertFailsWith<IllegalStateException> { request(first, messages) }
            Files.writeString(file, latest)
            Files.writeString(marker, initialDigest)
            assertFailsWith<IllegalStateException> { request(retry, next) }
            Files.writeString(marker, latestDigest)
            assertFails { request(first, messages, retry.attempt) }
            assertEquals(renewed, request(retry, next))
            val nonce = assertNotNull(handleKind1059EventFull(renewed.initiatorNonce, buyer))
            assertEquals(nonce, handleKind1059EventFull(renewed.counterpartyNonce, seller))
            val approval = assertNotNull(handleKind1059EventFull(renewed.initiatorAuthorization, buyer))
            assertEquals(approval, handleKind1059EventFull(renewed.counterpartyAuthorization, seller))
            val round = retry.round(next + nonce)
            assertFails { round.verifyAuthorization(auth) }
            val receipt = assertNotNull(core.receipt(tree, terms.sats))
            val coin = FundingCoin("regtest", receipt.txid, receipt.index, rpc("getblockcount").toInt(),
                receipt.confirmations, tree.scriptPubKey, terms.sats)
            val contribution = round.fulfill(seller, handles[1], retry.spend, coin, approval)
            val payout = round.release(buyer, handles[0], retry.spend, coin, approval, contribution)
            assertEquals(listOf(98_692L, 1_000L), Transaction.read(payout).txOut.map { it.amount.sat })
            assertEquals(retry.spend.txid, rpc("sendrawtransaction", payout))
            assertFails { observe(issued) }
            assertEquals(V6Observation.SPEND_PENDING, observe(renewed))
            rpc("generatetoaddress", "1", miner)
            assertEquals(payout, rpc("getrawtransaction", retry.spend.txid, "false", rpc("getbestblockhash")))
            assertEquals(V6Observation.COMPLETED, observe(renewed))
            val tip = rpc("getbestblockhash")
            rpc("invalidateblock", tip)
            assertEquals(V6Observation.SPEND_PENDING, observe(renewed))
            rpc("reconsiderblock", tip)
            assertEquals(V6Observation.COMPLETED, observe(renewed))
            val spent = Preauthorization(terms, funding, fresh())
            val freshHandles = terms.members.take(2).map(spent::prepare)
            try {
                assertFails { request(spent, freshHandles.map { it.message }, retry.attempt) }
            } finally {
                freshHandles.forEach { it.close() }
            }
        } finally {
            handles.forEach { it.close() }
        }
    }

    @Test
    fun externalTraderSettlementReview() = withNode { core, miner ->
        for (refund in listOf(false, true)) {
            cycle(core, miner, dispute = false, direct = true, traderRefund = refund)
        }
    }

    @Test
    fun queuedReleaseLosesToTraderRefund() = withNode { core, miner ->
        cycle(core, miner, dispute = false, direct = true, competingRefund = true)
    }

    @Test
    fun disconnectedPayoutWithoutMempoolEntryIsNotSentAgain() {
        withNode { core, miner ->
            cycle(core, miner, dispute = false, direct = true)
            rpc("invalidateblock", rpc("getbestblockhash"))
            assertEquals(1, Json.parseToJsonElement(rpc("getrawmempool")).jsonArray.size)
        }
        withCore { core ->
            fun restart() = OperatorInbox(operator, data.resolve("mailbox.json"), network = true,
                localAgents = true, settlement = core::settle, lookup = core::receipt)
            val bot = restart()
            val order = bot.csvOrders().single().request
            assertNotNull(core.receipt(order.contract(), order.order.sats))
            assertTrue(Json.parseToJsonElement(rpc("getrawmempool")).jsonArray.isEmpty())
            bot.reconcile(core)
            val wrap = bot.outbox().last { it.tags.single()[1] == buyer.pub() }
            val update = order.readReply(assertNotNull(handleKind1059EventFull(wrap, buyer)))
            assertEquals(EscrowPhase.SETTLEMENT_HELD, update.phase)
            assertEquals(null, update.payout)
            assertEquals(listOf("/status"), update.availableCommands)
            val status = EscrowCommand.create(EscrowAction.STATUS, order, update.revision)
            bot.accept(wrapMessage(buyer, status.chatMessage(buyer.pub(), operator.pub(), seller.pub(), "/status"),
                operator.pub()))
            val reply = bot.outbox().last { it.tags.single()[1] == buyer.pub() }
            val held = order.readReply(assertNotNull(handleKind1059EventFull(reply, buyer)))
            assertEquals(EscrowPhase.SETTLEMENT_HELD, held.phase)
            assertEquals(status.requestId, held.state?.requestId)
            val recovered = restart()
            recovered.refresh(core)
            assertEquals(bot.events.value, recovered.events.value)
            assertTrue(assertNotNull(recovered.settlements).isEmpty())
            assertTrue(Json.parseToJsonElement(rpc("getrawmempool")).jsonArray.isEmpty())
        }
    }

    @Test
    fun externalDepositToConfirmedKeyPathSpend() = withNode { core, miner -> cycle(core, miner, dispute = false) }

    @Test
    fun encryptedDatabaseDirectReleaseAndRestart() = encryptedCycle(direct = true)

    @Test
    fun catalogFundsBeforeSellerConnectsAndSettlesAfterPostgresRestart() = encryptedCycle(direct = false)

    @Test
    fun asyncV6SellerLastAfterPostgresRestart() = encryptedCycle(direct = false, asyncV6 = true)

    @Test
    fun genericDirectPayoutAfterClosingAdmissions() = withNode { core, miner ->
        assumeTrue(System.getenv("LOCALPLEB_PG_TEST") == "1")
        withMailbox { socket ->
            cycle(core, miner, dispute = false, direct = true, socket = socket, asyncV6 = true, generic = true)
        }
    }

    @Test
    fun genericListingAgreedRefundAfterClosingAdmissions() = withNode { core, miner ->
        assumeTrue(System.getenv("LOCALPLEB_PG_TEST") == "1")
        withMailbox { socket ->
            cycle(core, miner, dispute = false, agreed = true, award = true, socket = socket,
                asyncV6 = true, generic = true)
        }
    }

    @Test
    fun sameMediatorServesBothEncryptedNetworks() {
        val nak = System.getenv("NAK_BIN")
        assumeTrue(!nak.isNullOrBlank() && System.getenv("LOCALPLEB_PG_TEST") == "1")
        withCore { core -> CombinedCatalog(core, operator, buyer, seller).exercise(requireNotNull(nak)) }
    }

    @Test
    fun hostedMediatorReplaysTestnet3AndRoutesLiveRegtestSeparately() {
        val nak = System.getenv("NAK_BIN")
        assumeTrue(!nak.isNullOrBlank() && System.getenv("LOCALPLEB_PG_TEST") == "1")
        withCore { core -> CombinedCatalog(core, operator, buyer, seller).exercise(requireNotNull(nak), hosted = true) }
    }

    @Test
    fun concurrentSellerLastSettlements() {
        val nak = System.getenv("NAK_BIN")
        assumeTrue(!nak.isNullOrBlank() && System.getenv("LOCALPLEB_PG_TEST") == "1")
        withNode { core, miner ->
            withMailbox { socket ->
                PrivateV6Relay(requireNotNull(nak)).use { relay ->
                    relay.seed(emptyList())
                    SettlementBatch(core, socket, miner, operator, buyer, seller, ::rpc).run(relay)
                }
            }
        }
    }

    @Test
    fun multiSellerRatingPilot() {
        val nak = System.getenv("NAK_BIN")
        assumeTrue(!nak.isNullOrBlank() && System.getenv("LOCALPLEB_PG_TEST") == "1")
        val fixture = System.getenv("LOCALPLEB_RATINGS_FIXTURE")?.takeIf { it.isNotBlank() }?.let { Path.of(it) }
        val pilot = fixture?.let {
            require(it.fileName.toString() == "ratings-market")
            readIdentity(it.resolve("demo-issuer.env"))
        } ?: operator
        try {
            withNode { core, miner ->
                withMailbox(pilot.pub()) { socket ->
                    PrivateV6Relay(requireNotNull(nak)).use { market ->
                        market.seed(emptyList())
                        RatingPilot(core, miner, socket, pilot, buyer, seller, ::rpc).run(market, fixture)
                    }
                }
            }
        } finally {
            pilot.value.fill(0)
        }
    }

    @Test
    fun asyncV6DisputedRefundAfterPostgresRestart() = encryptedCycle(direct = false, asyncV6 = true, refund = true)

    @Test
    fun asyncV6SellerDisputesMissingRelease() =
        encryptedCycle(direct = false, asyncV6 = true, disputedPayout = true)

    @Test
    fun asyncV6AgreedRefundAfterPostgresRestart() =
        encryptedCycle(direct = false, asyncV6 = true, refund = true, agreed = true)

    @Test
    @Category(PhysicalBuyer::class)
    fun androidSellerLastPayout() = androidCycle(false)

    @Test
    @Category(PhysicalBuyer::class)
    fun androidSellerLastRefund() = androidCycle(true)

    private fun androidCycle(refund: Boolean) {
        val serial = System.getenv("LOCALPLEB_ANDROID_BUYER")
        require(!serial.isNullOrBlank() && browserClient != null) {
            "Physical buyer tests require LOCALPLEB_ANDROID_BUYER and LOCALPLEB_WASM_CLIENT"
        }
        encryptedCycle(direct = false, asyncV6 = true, refund = refund, agreed = refund,
            android = AndroidBuyer(requireNotNull(serial), data, operator.pub()))
    }

    private suspend fun browserFulfillment(
        client: String, order: OrderRequest, core: RegtestMonitor, relay: PrivateV6Relay, agreed: Boolean = false
    ): Pair<NostrEnvelope, NostrEnvelope> {
        val (toBuyer, toBot) = browserCopies(client, order, core, relay, agreed)
        val contribution = assertNotNull(handleKind1059EventFull(toBuyer, buyer))
        assertEquals(contribution, handleKind1059EventFull(toBot, operator))
        return contribution to toBot
    }

    private suspend fun browserCopies(
        client: String, order: OrderRequest, core: RegtestMonitor, relay: PrivateV6Relay, agreed: Boolean
    ): Pair<NostrEnvelope, NostrEnvelope> {
        val receipt = assertNotNull(core.receipt(order.contract(), order.order.sats))
        val coin = FundingCoin("regtest", receipt.txid, receipt.index, rpc("getblockcount").toInt(),
            receipt.confirmations, order.contract().scriptPubKey, order.order.sats)
        val fields = mapOf(
            "mediator" to operator.pub(), "listingId" to assertNotNull(order.listing).id,
            "relayPort" to relay.port.toString(), "agreeRefund" to agreed.toString(),
            "coin" to Json.encodeToString(coin)
        )
        val output = data.resolve("browser.log")
        val process = ProcessBuilder("python3", "-B", "scripts/test_device_order.py", "--seller-last")
            .directory(Path.of(client).toFile()).redirectErrorStream(true).redirectOutput(output.toFile()).start()
        process.outputStream.bufferedWriter().use { it.write(Json.encodeToString(fields)) }
        check(process.waitFor(650, TimeUnit.SECONDS) && process.exitValue() == 0) { "See $output" }
        val response = Files.readAllLines(output).single { it.startsWith("FULFILLED:") }.substringAfter(':')
        val copies = Json.decodeFromString<Map<String, String>>(response)
        val toBot = relay.receive(operator.pub(), copies.getValue("operator"))
        return relay.receive(order.initiator, copies.getValue("contribution")) to toBot
    }

    private suspend fun deviceOrder(
        device: AndroidBuyer, relay: PrivateV6Relay, core: RegtestMonitor, miner: String, socket: Path, refund: Boolean
    ) {
        val listing = EventFactory.createSignedEvent(seller.pub(), 30018,
            """{"id":"android","stall_id":"test","name":"Test Juice","currency":"SAT","price":100000}"""
        ) { signHashSchnorr(it, seller) }
        suspend fun deliver(wrap: NostrEnvelope): NostrEnvelope {
            relay.publish(wrap)
            return relay.receive(wrap.tags.single()[1], wrap.id)
        }
        val buy = device.exchange("buy", "listing" to Json.encodeToString(listing))
        val self = "self" to buy.getValue("self")
        val init = deliver(Json.decodeFromString(buy.getValue("operator")))
        val order = OrderRequest.parse(assertNotNull(handleKind1059EventFull(init, operator)), operator.pub())
        val catalog = RehearsalCatalog(order.initiator, seller.pub(), operator.pub(), listOf(listing))
        fun restart() = OperatorInbox(operator, data.resolve("unused.json"), network = true,
            localAgents = true, settlement = core::settle, lookup = core::receipt,
            encrypted = EncryptedOrders(socket, socket.resolve(".env")), admission = catalog)
        var bot = restart()
        val sent = mutableSetOf<String>()
        suspend fun update(): String {
            val pending = bot.outbox().filter { sent.add(it.id) }
            val received = pending.map { deliver(it) }
            return Json.encodeToString(received.single { it.tags.single()[1] == order.initiator })
        }
        bot.accept(init)
        deliver(Json.decodeFromString(buy.getValue("seller")))
        val contract = "contract" to update()
        val payment = device.exchange("payment", self, contract)
        assertEquals(order.contract().address, payment.getValue("address"))
        val funding = rpc("sendtoaddress", payment.getValue("address"), "0.001")
        bot.refresh(core)
        update()
        rpc("generatetoaddress", "1", miner)
        bot.refresh(core)
        val funded = "funded" to update()
        bot = restart()
        val (toBuyer, toBot) = browserCopies(requireNotNull(browserClient), order, core, relay, refund)
        bot.accept(toBot)
        if (refund) {
            update()
            rpc("generatetoaddress", "143", miner)
            bot = restart()
            bot.reconcile(core)
        }
        val approval = "approval" to update()
        val receipt = assertNotNull(core.receipt(order.contract(), order.order.sats))
        assertEquals(funding, receipt.txid)
        val coin = FundingCoin("regtest", funding, receipt.index, rpc("getblockcount").toInt(),
            receipt.confirmations, order.contract().scriptPubKey, order.order.sats)
        fun sign() = device.exchange(if (refund) "claim" else "release", self, contract, funded, approval,
            "contribution" to Json.encodeToString(toBuyer), "coin" to Json.encodeToString(coin))
        val release = sign()
        val retry = sign()
        assertEquals(release.getValue("id"), retry.getValue("id"))
        bot.accept(deliver(Json.decodeFromString(retry.getValue("operator"))))
        bot = restart()
        bot.reconcile(core)
        bot.refresh(core)
        update()
        rpc("generatetoaddress", "1", miner)
        bot.refresh(core)
        val phase = if (refund) EscrowPhase.REFUNDED else EscrowPhase.COMPLETED
        val done = device.exchange("confirm", self, "completed" to update(), "phase" to phase.name,
            "id" to release.getValue("id"))
        assertEquals(release.getValue("txid"), done.getValue("txid"))
        val tx = Json.parseToJsonElement(
            rpc("getrawtransaction", done.getValue("txid"), "true", rpc("getbestblockhash"))
        ).jsonObject
        val amounts = tx.getValue("vout").jsonArray.map {
            it.jsonObject.getValue("value").jsonPrimitive.content.toBigDecimal().movePointRight(8).longValueExact()
        }
        assertEquals(listOf(if (refund) 98514L else 98692L, 1000L), amounts)
        val ratings = aggregate(assertNotNull(bot.settlements))
        assertEquals(setOf(order.initiator, order.counterparty), ratings.keys)
        assertTrue(ratings.values.all { it.positive == 1 && it.negative == 0 })
        println("Android buyer verified $phase: outputs=$amounts, tx=${done.getValue("txid")}")
    }

    private fun fixture(vararg args: String) {
        val process = ProcessBuilder("python3", "-B", "scripts/test_encrypted_orders.py", *args)
            .redirectError(ProcessBuilder.Redirect.INHERIT)
            .redirectOutput(ProcessBuilder.Redirect.DISCARD).start()
        check(process.waitFor(30, TimeUnit.SECONDS) && process.exitValue() == 0)
    }

    private suspend fun withMailbox(mediator: String = operator.pub(), block: suspend (Path) -> Unit) {
        val socket = Files.createTempDirectory("lp-vault-")
        fixture("init", socket.toString(), mediator)
        try {
            block(socket)
        } finally {
            fixture("stop", socket.toString())
            socket.toFile().deleteRecursively()
        }
    }

    private fun encryptedCycle(
        direct: Boolean, asyncV6: Boolean = false, refund: Boolean = false, agreed: Boolean = false,
        android: AndroidBuyer? = null, disputedPayout: Boolean = false
    ) {
        assumeTrue(System.getenv("LOCALPLEB_PG_TEST") == "1")
        withNode { core, miner ->
            withMailbox { socket ->
                val relay = if (asyncV6 && browserClient != null) PrivateV6Relay(requireNotNull(System.getenv("NAK_BIN")))
                    else null
                relay.use {
                    it?.seed(emptyList())
                    if (android != null) deviceOrder(android, requireNotNull(it), core, miner, socket, refund)
                    else cycle(core, miner, dispute = disputedPayout || (refund && !agreed), direct = direct,
                        socket = socket, asyncV6 = asyncV6, award = refund.takeIf { refund || disputedPayout },
                        relay = it, agreed = agreed)
                    it?.all()
                }
                assertTrue(Files.notExists(data.resolve("mailbox.json")))
                fixture(if (refund) "verify-refund" else "verify", socket.toString())
                fun recovered() = OperatorInbox(operator, data.resolve("unused.json"), network = true,
                    localAgents = true, encrypted = EncryptedOrders(socket, socket.resolve(".env")))
                val inbox = recovered()
                val pending = inbox.outbox().map { it.id }
                inbox.acknowledge(pending.first())
                assertEquals(pending.drop(1), recovered().outbox().map { it.id })
                repeat(33) { index ->
                    val product = EventFactory.createSignedEvent(seller.pub(), 30018,
                        """{"id":"item$index","stall_id":"test","name":"Test","currency":"SAT","price":7500}"""
                    ) { signHashSchnorr(it, seller) }
                    val extra = OrderRequest.create(buyer.pub(), operator.pub(), product)
                    inbox.accept(wrapMessage(buyer, extra.rumor, operator.pub()))
                }
                assertEquals(34, recovered().csvOrders().size)
            }
        }
    }

    @Test
    fun fundingReorgRequiresFreshConfirmationAfterRestart() = withNode { core, miner ->
        val listing = EventFactory.createSignedEvent(seller.pub(), 30018,
            """{"id":"demo","stall_id":"test","name":"Test","currency":"SAT","price":7500}"""
        ) { signHashSchnorr(it, seller) }
        val order = OrderRequest.create(buyer.pub(), operator.pub(), listing)
        fun open() = OperatorInbox(operator, data.resolve("funding.json"), network = true, localAgents = true)
        val bot = open()
        bot.accept(wrapMessage(buyer, order.rumor, operator.pub()))
        rpc("sendtoaddress", order.contract().address, "0.00007500")
        rpc("generatetoaddress", "1", miner)
        bot.refresh(core::receipt)
        assertEquals(EscrowPhase.FUNDED, bot.csvOrders().single().phase)
        val block = rpc("getbestblockhash")
        rpc("invalidateblock", block)
        val recovered = open()
        recovered.reconcile(core)
        assertEquals(EscrowPhase.UNCONFIRMED, recovered.csvOrders().single().phase)
        rpc("reconsiderblock", block)
        recovered.refresh(core::receipt)
        assertEquals(EscrowPhase.FUNDED, recovered.csvOrders().single().phase)
    }

    @Test
    fun directRelease() = withNode { core, miner -> cycle(core, miner, dispute = false, direct = true) }

    @Test
    fun directRefund() = withNode { core, miner ->
        cycle(core, miner, dispute = false, cooperativeRefund = true, direct = true)
    }

    @Test
    fun directDispute() = withNode { core, miner ->
        cycle(core, miner, dispute = true, award = false, direct = true)
    }

    @Test
    fun disputedRefundAfterNonceLoss() = withNode { core, miner -> cycle(core, miner, dispute = true) }

    @Test
    fun reviewedRefundAfterRestart() = withNode { core, miner -> cycle(core, miner, dispute = true, award = true) }

    @Test
    fun reviewedPayoutAfterRestart() = withNode { core, miner -> cycle(core, miner, dispute = true, award = false) }

    @Test
    fun cooperativeRefundWithoutDelay() = withNode { core, miner ->
        cycle(core, miner, dispute = false, cooperativeRefund = true)
    }

    @Test
    fun recoverUnsignedRefundRequestAfterUpgrade() = withNode { core, miner ->
        cycle(core, miner, dispute = false, cooperativeRefund = true, pending = true)
    }

    private fun withNode(test: suspend (RegtestMonitor, String) -> Unit) = withCore { core ->
        rpc("createwallet", "disposable")
        val miner = rpc("getnewaddress")
        rpc("generatetoaddress", "101", miner)
        runBlocking { test(core, miner) }
    }

    internal fun withIndexedNode(test: suspend (CoreRpc, (List<String>) -> String) -> Unit) =
        withCore(indexed = true) {
            val client = BitcoinCli(listOf(cli.toString()) + options)
            runBlocking { test(client) { args -> rpc(*args.toTypedArray()) } }
        }

    private fun withCore(indexed: Boolean = false, test: (RegtestMonitor) -> Unit) {
        assumeTrue(System.getenv("LOCALPLEB_CORE_TEST") == "1")
        val node = ProcessBuilder(listOf(bin.resolve("bitcoind").toString()) + options +
            listOf("-listen=0", "-networkactive=0", "-dnsseed=0", "-fallbackfee=0.00002", "-persistmempool=0",
                "-txindex=${if (indexed) 1 else 0}"))
            .redirectErrorStream(true).redirectOutput(data.resolve("node.log").toFile()).start()
        try {
            rpc("getblockchaininfo")
            check(node.isAlive)
            val core = RegtestMonitor(cli, data, port)
            core.checkNetwork()
            test(core)
        } finally {
            node.destroy()
            check(node.waitFor(30, TimeUnit.SECONDS))
        }
    }

    private suspend fun cycle(
        core: RegtestMonitor, miner: String, dispute: Boolean, cooperativeRefund: Boolean = false,
        pending: Boolean = false, award: Boolean? = null, direct: Boolean = false, socket: Path? = null,
        traderRefund: Boolean? = null, competingRefund: Boolean = false, asyncV6: Boolean = false,
        relay: PrivateV6Relay? = null, agreed: Boolean = false, generic: Boolean = false
    ) {
        val catalogOrder = socket != null && !direct
        val amount = if (traderRefund != null || catalogOrder) 100000L else 7500L
        val draft = if (direct) OrderRequest.direct(buyer.pub(), seller.pub(), operator.pub(), amount, "Translate a page")
        else {
            val listing = EventFactory.createSignedEvent(seller.pub(), 30018,
                """{"id":"test","stall_id":"test","name":"Test Juice","currency":"SAT","price":$amount}"""
            ) { signHashSchnorr(it, seller) }
            OrderRequest.create(buyer.pub(), operator.pub(), listing, true)
        }
        val seeds = mutableMapOf<String, ByteArray>()
        val journal = object : NonceJournal {
            override suspend fun insert(binding: String, seed: ByteArray) {
                check(seeds.put(binding, seed.copyOf()) == null)
            }
            override suspend fun take(binding: String) = checkNotNull(seeds.remove(binding))
        }
        val order = journal.initiate(draft, asyncV6 = asyncV6)
        var catalog = if (generic) {
            val other = generateRandomKeyPair().first
            val unrelated = EventFactory.createSignedEvent(other.pub(), 30018,
                """{"id":"other","stall_id":"shop","name":"Other","currency":"SAT","price":12345}"""
            ) { signHashSchnorr(it, other) }
            RehearsalCatalog(generateRandomKeyPair().first.pub(), other.pub(), operator.pub(),
                listOf(unrelated), genericRegtestSince = order.rumor.createdAt)
        } else if (catalogOrder) RehearsalCatalog(buyer.pub(), seller.pub(), operator.pub(),
            listOf(assertNotNull(order.listing))) else null
        val mailbox = if (traderRefund == null) "mailbox.json" else "trader-$traderRefund.json"
        fun restart() = OperatorInbox(operator, data.resolve(mailbox), network = true,
            localAgents = true, settlement = core::settle, lookup = core::receipt,
            encrypted = socket?.let { EncryptedOrders(it, it.resolve(".env")) }, admission = catalog)
        var bot = restart()
        suspend fun send(key: PrivateKey, message: NostrEnvelope) {
            val wrap = wrapMessage(key, message, operator.pub())
            relay?.publish(wrap)
            bot.accept(relay?.receive(operator.pub(), wrap.id) ?: wrap)
        }
        val published = mutableSetOf<String>()
        suspend fun latest(key: PrivateKey): NostrEnvelope {
            val outbox = bot.outbox()
            if (relay != null) for (wrap in outbox) if (published.add(wrap.id)) relay.publish(wrap)
            for (wrap in outbox.asReversed()) {
                if (wrap.tags.single()[1] != key.pub()) continue
                val received = relay?.receive(key.pub(), wrap.id) ?: wrap
                val rumor = assertNotNull(handleKind1059EventFull(received, key))
                if (listOf("e", order.rumor.id) in rumor.tags) return rumor
            }
            error("No reply for order")
        }
        suspend fun reorgPayout(expected: EscrowPhase) {
            val tip = rpc("getbestblockhash")
            rpc("invalidateblock", tip)
            bot = restart()
            bot.reconcile(core)
            assertEquals(EscrowPhase.BROADCAST, order.readReply(latest(buyer)).phase)
            bot.refresh(core)
            assertTrue(assertNotNull(bot.settlements).isEmpty())
            rpc("reconsiderblock", tip)
            bot.refresh(core)
            assertEquals(expected, order.readReply(latest(buyer)).phase)
        }
        if (catalog != null) {
            // A direct draft is just chat until the nonce journal attaches its request tag.
            if (direct) send(buyer, draft.rumor) else assertFails { send(buyer, draft.rumor) }
            assertTrue(bot.csvOrders().isEmpty())
            assertTrue(!catalog.accepts(order, order.rumor.createdAt + 86400))
            assertTrue(!catalog.copy(buyer = generateRandomKeyPair().first.pub()).accepts(order))
            assertTrue(bot.outbox().isEmpty())
        }
        val checkDiscussion = catalog != null && !direct && asyncV6 && (dispute || generic) && relay == null
        if (checkDiscussion) {
            fun discussion(session: String, text: String, at: Long? = null) = EventFactory.createUnsignedEvent(
                buyer.pub(), order.rumor.kind, text, {
                    order.members.forEach { p(it) }
                    subject(requireNotNull(order.listing).id)
                    raw("localpleb-trade-chat", "v2:regtest:$session")
                    raw("localpleb-listing-title", order.title)
                    raw("client-id", "7")
                }, at)
            send(buyer, discussion("d".repeat(64), "Older discussion", order.rumor.createdAt - 600))
            send(buyer, EventFactory.createUnsignedEvent(buyer.pub(), order.rumor.kind, "Other DM", {
                p(buyer.pub()); p(operator.pub()); subject(requireNotNull(order.listing).id)
            }))
            assertTrue(bot.outbox().isEmpty())
            val first = discussion(order.orderId, "Collect on Friday")
            send(buyer, first)
            val pending = bot.outbox()
            assertEquals(2, pending.size)
            val replies = listOf(buyer, seller).map { trader ->
                val copy = pending.single { it.tags.single()[1] == trader.pub() }
                assertNotNull(handleKind1059EventFull(copy, trader))
            }
            assertEquals(replies.first().id, replies.last().id)
            assertEquals(operator.pub(), replies.first().pubkey)
            assertEquals(first.tags.dropLast(1), replies.first().tags.dropLast(1))
            assertEquals(listOf("client-id", "gobot-welcome-v1"), replies.first().tags.last())
            assertTrue("Gobot" in replies.first().content && "Create escrow" in replies.first().content)
            bot = restart()
            send(buyer, first)
            assertEquals(pending.map { it.id }, bot.outbox().map { it.id })
            pending.forEach { bot.acknowledge(it.id) }
            bot = restart()
            bot.replayHistory(listOf(wrapMessage(buyer, first, operator.pub())))
            send(buyer, discussion(order.orderId, "Agreed"))
            assertTrue(bot.csvOrders().isEmpty() && bot.outbox().isEmpty())
        }
        send(buyer, order.rumor)
        if (generic) {
            assertTrue(!requireNotNull(catalog).accepts(order))
            catalog = requireNotNull(catalog).copy(genericRegtestSince = null)
            bot = restart()
            bot.checkRecovery()
            assertEquals(3, bot.outbox().size)
        }
        relay?.publish(wrapMessage(buyer, order.rumor, seller.pub()))
        if (direct) {
            val row = bot.csvOrders().single().row()
            assertEquals("", row.split(',')[9])
            assertTrue(!row.contains("Translate a page"))
            bot = restart()
            assertEquals(order.keyReference, bot.findOrder(order.orderId)?.keyReference)
        }
        val contract = order.readReply(latest(buyer))
        assertEquals(EscrowPhase.AWAITING_FUNDING, contract.phase)
        assertEquals(asyncV6, contract.mediatorPubnonce != null)
        val funding = rpc("sendtoaddress", contract.quote.address, amount.toBigDecimal().movePointLeft(8).toPlainString())
        bot.refresh(core::receipt)
        assertEquals(EscrowPhase.UNCONFIRMED, order.readReply(latest(buyer)).phase)
        rpc("generatetoaddress", "1", miner)
        if (catalogOrder) bot = restart()
        bot.refresh(core::receipt)
        if (catalogOrder) {
            assertEquals(EscrowPhase.FUNDED, order.readReply(latest(buyer)).phase)
            val queued = bot.outbox().map { it.id }
            bot = restart()
            send(buyer, order.rumor)
            assertEquals(queued, bot.outbox().map { it.id })
            for (trader in listOf(buyer, seller)) {
                val history = bot.outbox().filter { it.tags.single()[1] == trader.pub() }
                    .map { assertNotNull(handleKind1059EventFull(it, trader)) }
                val updates = history.map(order::readReply)
                assertEquals(listOf(EscrowPhase.AWAITING_FUNDING, EscrowPhase.UNCONFIRMED, EscrowPhase.FUNDED),
                    updates.map { it.phase })
                if (asyncV6) {
                    assertEquals(listOf("pending", "unconfirmed", "confirmed"), history.map {
                        Json.parseToJsonElement(it.content).jsonObject.getValue("status").jsonPrimitive.content
                    })
                    assertEquals(listOf(null, 0, 1), updates.map { it.receipt?.confirmations })
                    assertEquals(listOf(false, false, true), updates.map { it.signingReady })
                }
            }
        }
        if (pending) {
            // Model the previous bot's unsigned REFUND_REQUESTED record, including its original funding revision.
            val file = data.resolve("mailbox.json")
            val snapshot = Json.parseToJsonElement(Files.readString(file)).jsonObject
            val orders = snapshot.getValue("orders").jsonObject
            val old = orders.getValue(order.orderId).jsonObject
            val stored = JsonObject(old + mapOf("action" to JsonPrimitive("REFUND_REQUESTED"),
                "revision" to JsonPrimitive(4), "actor" to JsonPrimitive(seller.pub())))
            Files.writeString(file, JsonObject(snapshot + ("orders" to JsonObject(mapOf(order.orderId to stored)))).toString())
            bot = restart()
            val status = EscrowCommand.create(EscrowAction.STATUS, order, 4)
            send(seller, status.chatMessage(seller.pub(), operator.pub(), buyer.pub(), "/status"))
        }
        val ready = latest(seller)
        val update = order.readReply(ready)
        if (traderRefund != null) {
            val receipt = assertNotNull(update.receipt)
            val coin = FundingCoin("regtest", funding, receipt.index, receipt.height, 1,
                order.contract().scriptPubKey, amount)
            val plan = TraderFallback(order, receipt, traderRefund, coin)
            val txid = rpc("sendrawtransaction", plan.assemble(coin, plan.sign(buyer, coin, plan.spend),
                plan.sign(seller, coin, plan.spend)))
            val command = "settlement ${order.orderId} ${receipt.height + 1} $txid"
            val status = "settlement ${order.orderId}"
            bot.refresh(core)
            assertEquals("No verified trader settlement", bot.disputeCommand(status))
            bot = restart()
            assertFails { bot.disputeCommand(command, core) }
            rpc("generatetoaddress", "1", miner)
            bot.reconcile(core)
            val expected = if (traderRefund) EscrowPhase.REFUNDED else EscrowPhase.COMPLETED
            val confirmed = order.readReply(latest(buyer))
            assertEquals(expected, confirmed.phase)
            assertEquals(confirmed, order.readReply(latest(seller)))
            assertEquals(txid, confirmed.payout?.txid)
            assertEquals(receipt.height + 1, confirmed.payout?.traderProof?.height)
            assertEquals(expected, bot.csvOrders().single().phase)
            val events = bot.events.value
            bot = restart()
            bot.reconcile(core)
            assertEquals(events, bot.events.value)
            val result = bot.disputeCommand(command, core)
            assertEquals(result, bot.disputeCommand(status))
            assertTrue(result.contains(if (traderRefund) "trader refund" else "trader payout"))
            assertTrue(result.contains(if (traderRefund) "mediator 0 sats" else "mediator 1000 sats"))
            assertFails { bot.disputeCommand("settlement ${order.orderId} ${receipt.height} $funding", core) }
            val block = rpc("getbestblockhash")
            rpc("invalidateblock", block)
            bot.refresh(core)
            val withdrawn = order.readReply(latest(buyer))
            assertEquals(EscrowPhase.OUTPUT_MISSING, withdrawn.phase)
            assertEquals(null, withdrawn.payout)
            assertTrue(withdrawn.revision > confirmed.revision)
            assertEquals("No verified trader settlement", bot.disputeCommand(status))
            assertFails { bot.disputeCommand(command, core) }
            rpc("reconsiderblock", block)
            bot.refresh(core)
            assertEquals(result, bot.disputeCommand(status))
            assertTrue(assertNotNull(bot.settlements).isEmpty())
            val restored = order.readReply(latest(seller))
            assertEquals(expected, restored.phase)
            assertEquals(confirmed.payout, restored.payout)
            assertTrue(restored.revision > withdrawn.revision)
            return
        }
        val advertised = assertNotNull(update.settlement)
        val plan = order.releaseProposal(assertNotNull(update.receipt), update.revision, cooperativeRefund)
        assertEquals(if (pending) order.agentAddresses?.refund else order.agentAddresses?.payout, advertised.destination)
        assertEquals(funding, plan.fundingTxid)
        if (agreed || dispute) {
            val id = order.orderId
            val consent = if (agreed) {
                val browser = relay?.let { browserFulfillment(requireNotNull(browserClient), order, core, it, true) }
                val message = browser?.first ?: SigningRequest(order, update, ready, order.rumor, refund = true)
                    .refundConsent(seller.pub())
                assertFails { send(seller, message.copy(content = message.content.replace("98514", "98000"))) }
                if (browser != null) bot.accept(browser.second) else send(seller, message)
                val queued = bot.outbox().map { it.id }
                bot = restart()
                send(seller, message)
                send(seller, order.signFulfillment(update, ready, order.rumor, seller).message(order))
                assertEquals(queued, bot.outbox().map { it.id })
                rpc("generatetoaddress", "142", miner)
                bot.refresh(core)
                assertEquals(EscrowPhase.REFUND_REQUESTED, order.readReply(latest(buyer)).phase)
                assertTrue(assertNotNull(bot.settlements).isEmpty())
                rpc("generatetoaddress", "1", miner)
                bot = restart()
                bot.reconcile(core)
                bot.refresh(core)
                assertEquals(EscrowPhase.RESOLVED, order.readReply(latest(buyer)).phase)
                assertTrue(Json.parseToJsonElement(rpc("getrawmempool")).jsonArray.isEmpty())
                message.id
            } else null
            if (dispute) {
                val missingRelease = asyncV6 && award == false
                val revision = if (missingRelease) {
                    val signed = order.signFulfillment(update, ready, order.rumor, seller)
                    send(seller, signed.message(order))
                    bot = restart()
                    val fulfilled = order.readReply(latest(seller))
                    assertEquals(EscrowPhase.FULFILLED, fulfilled.phase)
                    assertNotNull(fulfilled.mediatorPartialSig)
                    fulfilled.revision
                } else update.revision
                val command = EscrowCommand.create(EscrowAction.DISPUTE, order, revision)
                val opener = if (missingRelease) seller else buyer
                val peer = if (missingRelease) buyer else seller
                send(opener, command.chatMessage(opener.pub(), operator.pub(), peer.pub(), "/dispute"))
                seeds.values.single().fill(0)
                seeds.clear()
                bot = restart()
                for (party in listOf(buyer, seller)) {
                    val disputed = order.readReply(latest(party))
                    assertEquals(EscrowPhase.DISPUTED, disputed.phase)
                    assertEquals(listOf("/status"), disputed.availableCommands)
                }
                if (!asyncV6) {
                    val late = order.signFulfillment(update, ready, order.rumor, seller).message(order)
                    send(seller, late)
                }
                assertEquals(EscrowPhase.DISPUTED, bot.csvOrders().single().phase)
                if (award != null) {
                    fun evidence(key: PrivateKey, text: String) = EventFactory.createUnsignedEvent(
                        key.pub(), order.rumor.kind, "/evidence $text", {
                            order.members.forEach { p(it) }
                            orderReference(order)
                            raw("localpleb-regtest-chat", "v1")
                            order.listing?.let { subject(it.id) }
                            raw("client-id", "9")
                        })
                    val first = evidence(opener, if (missingRelease) "Delivered, awaiting release" else "Not received")
                    if (checkDiscussion) {
                        val before = bot.review(id, award)
                        assertEquals(setOf("Collect on Friday", "Agreed"), before.discussion.map { it.content }.toSet())
                        assertTrue(before.evidence.isEmpty())
                        assertTrue(!before.display().contains("Older discussion") && !before.display().contains("Other DM"))
                        send(buyer, EventFactory.createUnsignedEvent(buyer.pub(), order.rumor.kind, "Not received yet", {
                            order.members.sorted().forEach { p(it) }
                            orderReference(order)
                            raw("localpleb-regtest-chat", "v1")
                            subject(requireNotNull(order.listing).id)
                            raw("client-id", "8")
                        }))
                        assertTrue(before.token != bot.review(id, award).token)
                    }
                    send(opener, first)
                    send(opener, first)
                    val initial = bot.review(id, award)
                    assertEquals(1, initial.evidence.size)
                    if (checkDiscussion) {
                        assertEquals(setOf("Collect on Friday", "Agreed", "Not received yet"),
                            initial.discussion.map { it.content }.toSet())
                        assertEquals(3, initial.discussion.size)
                    }
                    if (asyncV6 && award) send(buyer, evidence(buyer, "Still awaiting delivery"))
                    else send(seller, evidence(seller, "Delivery record"))
                    bot = restart()
                    val review = bot.review(id, award)
                    assertEquals(2, review.evidence.size)
                    if (checkDiscussion) assertEquals(initial.discussion.map { it.id }, review.discussion.map { it.id })
                    val outcome = if (award) "refund" else "payout"
                    assertTrue(bot.disputeCommand("review $id $outcome").contains(review.token))
                    rpc("generatetoaddress", "142", miner)
                    assertFails { bot.award(id, award, review.token, "Early") }
                    rpc("generatetoaddress", "1", miner)
                    assertFails { bot.award(id, award, initial.token, "Stale evidence") }
                    assertFails { bot.award(id, !award, review.token, "Different path") }
                    bot.disputeCommand("award $id $outcome ${review.token} Reviewed both records")
                    assertFails { bot.award(id, award, review.token, "Duplicate") }
                    val history = bot.disputeCommand("history $id")
                    assertTrue(history.contains("Decision $outcome"))
                    assertEquals(2, history.lines().count { " evidence " in it })
                }
            }
            if (award != null) {
                bot = restart()
                val recipient = if (award) buyer else seller
                val other = if (award) seller else buyer
                val decision = latest(recipient)
                val resolved = order.readReply(decision)
                val result = assertNotNull(resolved.resolution)
                assertEquals(result, order.readReply(latest(other)).resolution)
                assertEquals(award, result.refund)
                assertEquals(consent, result.consentId)
                assertFails { result.claim(order, decision, other) }
                val claim = result.claim(order, decision, recipient)
                assertFails { send(other, claim.message(order)) }
                assertFails { send(recipient, claim.copy(reference = id).message(order)) }
                assertFails { send(recipient, claim.copy(signedTx = claim.signedTx + "00").message(order)) }
                assertTrue(Json.parseToJsonElement(rpc("getrawmempool")).jsonArray.isEmpty())
                send(recipient, claim.message(order))
                bot = restart()
                bot.reconcile(core)
                assertTrue(Json.parseToJsonElement(rpc("getrawmempool")).jsonArray.isEmpty())
                bot.refresh(core)
                val tx = Json.parseToJsonElement(rpc("getrawtransaction", claim.txid, "true")).jsonObject
                val input = tx.getValue("vin").jsonArray.single().jsonObject
                val witness = input.getValue("txinwitness").jsonArray
                assertEquals(4, witness.size)
                val path = if (award) Fallback.BUYER_MEDIATED else Fallback.SELLER_MEDIATED
                assertEquals("144", input.getValue("sequence").jsonPrimitive.content)
                assertEquals(order.contract().script(path), witness[2].jsonPrimitive.content)
                assertEquals(order.contract().controlBlock(path), witness[3].jsonPrimitive.content)
                val outputs = tx.getValue("vout").jsonArray
                assertEquals(if (asyncV6) 2 else 1, outputs.size)
                if (asyncV6) {
                    val service = outputs.last().jsonObject
                    assertEquals(order.mediatorOutput?.address, service.getValue("scriptPubKey").jsonObject["address"]?.jsonPrimitive?.content)
                    assertEquals(1000L, service.getValue("value").jsonPrimitive.content.toBigDecimal().movePointRight(8).longValueExact())
                }
                val output = outputs.first().jsonObject
                assertEquals(result.destination, output.getValue("scriptPubKey").jsonObject["address"]?.jsonPrimitive?.content)
                val net = if (asyncV6) 98514L else amount - 400L
                assertEquals(net, output.getValue("value").jsonPrimitive.content.toBigDecimal().movePointRight(8).longValueExact())
                assertEquals(EscrowPhase.BROADCAST, order.readReply(latest(other)).phase)
                assertTrue(assertNotNull(bot.settlements).isEmpty())
                rpc("generatetoaddress", "1", miner)
                bot = restart()
                bot.refresh(core)
                for (party in listOf(buyer, seller)) {
                    val final = order.readReply(latest(party))
                    assertEquals(if (award) EscrowPhase.REFUNDED else EscrowPhase.COMPLETED, final.phase)
                    assertEquals(true, final.payout?.mediated)
                    assertEquals(1, final.payout?.confirmations)
                }
                reorgPayout(if (award) EscrowPhase.REFUNDED else EscrowPhase.COMPLETED)
                val scores = aggregate(assertNotNull(bot.settlements))
                if (agreed) {
                    assertEquals(setOf(buyer.pub(), seller.pub()), scores.keys)
                    assertTrue(scores.values.all { it.positive == 1 && it.negative == 0 })
                } else {
                    assertEquals(setOf(other.pub()), scores.keys)
                    assertEquals(1, scores.getValue(other.pub()).negative)
                }
                // Disconnect both the claim and the last CSV confirmation.
                val maturity = rpc("getblockhash", (rpc("getblockcount").toInt() - 1).toString())
                rpc("invalidateblock", maturity)
                bot = restart()
                bot.reconcile(core)
                bot.refresh(core)
                val held = order.readReply(latest(recipient))
                assertEquals(EscrowPhase.SETTLEMENT_HELD, held.phase)
                assertEquals(143, held.receipt?.confirmations)
                assertTrue(assertNotNull(bot.settlements).isEmpty())
                assertTrue(Json.parseToJsonElement(rpc("getrawmempool")).jsonArray.isEmpty())
                rpc("reconsiderblock", maturity)
                bot.refresh(core)
                assertEquals(claim.txid, order.readReply(latest(recipient)).payout?.txid)
                println("Verified leaf: refund=$award agreed=$agreed tx=${claim.txid} net=$net depth=1")
                return
            }
            val init = assertNotNull(handleKind1059EventFull(bot.csvOrders().single().wrap, operator))
            val recovered = OrderRequest.parse(init, operator.pub())
            assertEquals(order.agentAddresses, recovered.agentAddresses)
            val deposit = Transaction.read(rpc("getrawtransaction", funding, "false", rpc("getbestblockhash")))
            refund(recovered, deposit, plan.vout, miner)
            return
        }
        val browser = relay?.let { browserFulfillment(requireNotNull(browserClient), order, core, it) }
        val contribution = browser?.first
            ?: order.signFulfillment(update, ready, order.rumor, seller, cooperativeRefund).message(order)
        val signed = assertNotNull(SigningPacket.parse(contribution.content))
        if (asyncV6) {
            assertFails { send(seller, signed.copy(type = "escrow.refund").message(order)) }
            assertEquals(EscrowPhase.FUNDED, order.readReply(latest(buyer)).phase)
        }
        val malformed = signed.copy(partialSig = "00".repeat(32)).message(order)
        assertFails { send(seller, malformed) }
        if (browser != null) bot.accept(browser.second) else send(seller, contribution)
        if (asyncV6) {
            val copies = bot.outbox().map { it.id }
            bot = restart()
            send(seller, contribution)
            assertEquals(copies, bot.outbox().map { it.id })
            assertNotNull(order.readReply(latest(buyer)).mediatorPartialSig)
            assertEquals(contract.mediatorPubnonce, signed.mediatorPubnonce)
        }
        if (cooperativeRefund && !pending) {
            val competing = order.signFulfillment(update, ready, order.rumor, seller)
            send(seller, competing.message(order))
        }
        val fulfilled = latest(buyer)
        val expected = if (cooperativeRefund) EscrowPhase.REFUND_READY else EscrowPhase.FULFILLED
        assertEquals(expected, order.readReply(fulfilled).phase)
        assertEquals(contribution.id, order.readReply(fulfilled).validation?.reference)
        assertEquals(0, Json.parseToJsonElement(rpc("getrawmempool")).jsonArray.size)
        val release = journal.release(order, fulfilled, contribution, buyer)
        assertEquals(cooperativeRefund, release.refund)
        assertFails { journal.release(order, fulfilled, contribution, buyer) }
        if (cooperativeRefund) assertFails { send(buyer, release.copy(type = "escrow.release").message(order)) }
        val invalid = release.copy(signedTx = release.signedTx.replace(
            plan.unsignedTx.takeLast(72).take(64), "00".repeat(32)))
        assertTrue(invalid.signedTx != release.signedTx)
        assertFails { send(buyer, invalid.message(order)) }
        assertEquals(0, Json.parseToJsonElement(rpc("getrawmempool")).jsonArray.size)
        val message = release.message(order)
        send(buyer, message)
        if (competingRefund) {
            val unrelated = journal.initiate(OrderRequest.direct(buyer.pub(), seller.pub(), operator.pub(), amount,
                "Separate deposit"))
            send(buyer, unrelated.rumor)
            val otherFunding = rpc("sendtoaddress", unrelated.contract().address, "0.00007500")
            val receipt = assertNotNull(update.receipt)
            val coin = FundingCoin("regtest", funding, receipt.index, receipt.height, 1,
                order.contract().scriptPubKey, amount)
            val alternative = TraderFallback(order, receipt, true, coin)
            val refund = alternative.assemble(coin, alternative.sign(buyer, coin, alternative.spend),
                alternative.sign(seller, coin, alternative.spend))
            val refundId = rpc("sendrawtransaction", refund)
            rpc("generatetoaddress", "1", miner)
            val block = rpc("getbestblockhash")
            bot = restart()
            bot.reconcile(core)
            assertEquals(EscrowPhase.FUNDED, bot.csvOrders().single { it.request.orderId == unrelated.orderId }.phase)
            val winner = order.readReply(latest(seller))
            assertEquals(EscrowPhase.REFUNDED, winner.phase)
            assertEquals(refundId, winner.payout?.txid)
            assertNotNull(winner.payout?.traderProof)
            val events = bot.events.value
            send(buyer, message)
            bot.refresh(core)
            assertEquals(events, bot.events.value)
            assertTrue(assertNotNull(bot.settlements).isEmpty())

            rpc("invalidateblock", block)
            bot = restart()
            bot.reconcile(core)
            bot.refresh(core)
            val missing = order.readReply(latest(buyer))
            assertEquals(EscrowPhase.OUTPUT_MISSING, missing.phase)
            assertEquals(null, missing.payout)
            assertEquals(EscrowPhase.UNCONFIRMED, bot.csvOrders().single { it.request.orderId == unrelated.orderId }.phase)
            assertEquals(setOf(refundId, otherFunding), Json.decodeFromString<Set<String>>(rpc("getrawmempool")))
            // The signed release is still valid. Simulate a miner choosing it on the replacement branch.
            rpc("generateblock", miner, """["${release.signedTx}"]""")
            bot.refresh(core)
            val replacement = order.readReply(latest(buyer))
            assertEquals(EscrowPhase.COMPLETED, replacement.phase)
            assertEquals(release.txid, replacement.payout?.txid)
            assertEquals(null, replacement.payout?.traderProof)
            assertEquals(1, assertNotNull(bot.settlements).size)
            return
        }
        bot = restart()
        bot.reconcile(core)
        assertTrue(Json.parseToJsonElement(rpc("getrawmempool")).jsonArray.isEmpty())
        bot.refresh(core)
        send(buyer, message)
        assertEquals(plan.txid, Json.parseToJsonElement(rpc("getrawmempool")).jsonArray.single().jsonPrimitive.content)
        val tx = Json.parseToJsonElement(rpc("getrawtransaction", plan.txid, "true")).jsonObject
        val witness = tx.getValue("vin").jsonArray.single().jsonObject.getValue("txinwitness").jsonArray
        assertEquals(128, witness.single().jsonPrimitive.content.length)
        val outputs = tx.getValue("vout").jsonArray
        val output = outputs.first().jsonObject
        val paysService = catalogOrder && !cooperativeRefund
        assertEquals(if (paysService) 2 else 1, outputs.size)
        if (paysService) {
            val service = outputs.last().jsonObject
            assertEquals(order.mediatorOutput?.address, service.getValue("scriptPubKey").jsonObject["address"]?.jsonPrimitive?.content)
            assertEquals(1000L, service.getValue("value").jsonPrimitive.content.toBigDecimal().movePointRight(8).longValueExact())
        }
        val destination = if (cooperativeRefund) order.agentAddresses?.refund else order.agentAddresses?.payout
        assertEquals(destination, output.getValue("scriptPubKey").jsonObject["address"]?.jsonPrimitive?.content)
        val net = if (paysService) 98692L else amount - 222L
        assertEquals(net, output.getValue("value").jsonPrimitive.content.toBigDecimal().movePointRight(8).longValueExact())
        assertTrue(rpc("gettxout", funding, plan.vout.toString()).isBlank())
        for (key in listOf(buyer, seller)) assertEquals(EscrowPhase.BROADCAST, order.readReply(latest(key)).phase)
        assertTrue(assertNotNull(bot.settlements).isEmpty())
        rpc("generatetoaddress", "1", miner)
        bot = restart()
        bot.refresh(core)
        for (key in listOf(buyer, seller)) {
            val completed = order.readReply(latest(key))
            assertEquals(if (cooperativeRefund) EscrowPhase.REFUNDED else EscrowPhase.COMPLETED, completed.phase)
            assertEquals(cooperativeRefund, completed.payout?.refund)
            assertEquals(1, completed.payout?.confirmations)
            assertEquals(plan.txid, completed.payout?.txid)
        }
        reorgPayout(if (cooperativeRefund) EscrowPhase.REFUNDED else EscrowPhase.COMPLETED)
        val scores = aggregate(assertNotNull(bot.settlements))
        assertEquals(setOf(buyer.pub(), seller.pub()), scores.keys)
        assertTrue(scores.values.all { it.positive == 1 && it.negative == 0 })
        println("Verified key path: refund=$cooperativeRefund pending=$pending tx=${plan.txid} sats=$net depth=1")
    }

    private fun policy(tx: Transaction) =
        Json.parseToJsonElement(rpc("testmempoolaccept", """["${Transaction.write(tx).toHexString()}"]"""))
            .jsonArray.single().jsonObject

    // Independent recovery from disposable identities and authenticated v3 terms, not the MuSig2 seed.
    private fun OrderRequest.child(identity: PrivateKey, purpose: String): BitcoinKey {
        val parent = BitcoinKey(identity.value)
        val normalized = if (parent.publicKey().isEven()) parent else -parent
        val context = "regtest\u0000".encodeToByteArray() + keyReference.hexToByteArray() + purpose.encodeToByteArray()
        return normalized + BitcoinKey(Crypto.taggedHash(context, "LocalPleb/AgentEscrow/v1"))
    }

    private fun refund(order: OrderRequest, deposit: Transaction, index: Int, miner: String) {
        val contract = assertNotNull(order.agentEscrow)
        val path = Fallback.BUYER_MEDIATED
        val coin = deposit.txOut[index]
        assertEquals(contract.scriptPubKey, coin.publicKeyScript.toHex())
        assertEquals(Satoshi(order.order.sats), coin.amount)
        val initiator = order.child(buyer, "buyer")
        val mediator = order.child(operator, "operator")
        val recovery = order.child(buyer, "buyer-refund")
        val destination = Script.pay2tr(recovery.xOnlyPublicKey(), Crypto.TaprootTweak.KeyPathTweak)
        val delay = contract.disputeBlocks
        assertEquals(144, delay)
        val input = TxIn(OutPoint(deposit, index.toLong()), delay.toLong())
        val tx = Transaction(2, listOf(input), listOf(TxOut(Satoshi(7100), destination)), 0)
        val leaf = ByteVector32(contract.leafHash(path))
        val prevouts = SpentOutputs(listOf(coin))
        fun sign(key: BitcoinKey) = tx.signInputTaprootScriptPath(key, 0, prevouts, SigHash.SIGHASH_DEFAULT, leaf)
        fun spend(vararg signatures: ByteVector): Transaction {
            val stack = signatures.toList() + listOf(ByteVector(contract.script(path)), ByteVector(contract.controlBlock(path)))
            return tx.updateWitness(0, ScriptWitness(stack))
        }
        val signed = spend(sign(mediator), sign(initiator))
        rpc("generatetoaddress", (delay - 2).toString(), miner)
        assertEquals("non-BIP68-final", policy(signed)["reject-reason"]?.jsonPrimitive?.content)
        rpc("generatetoaddress", "1", miner)
        fun allowed(candidate: Transaction) = policy(candidate).getValue("allowed").jsonPrimitive.boolean
        assertTrue(!allowed(spend(sign(initiator))))
        assertTrue(!allowed(spend(sign(mediator))))
        assertTrue(!allowed(spend(sign(mediator), sign(order.child(seller, "seller")))))
        assertTrue(allowed(signed))
        val id = rpc("sendrawtransaction", Transaction.write(signed).toHexString())
        rpc("generatetoaddress", "1", miner)
        val output = Json.parseToJsonElement(rpc("gettxout", id, "0")).jsonObject
        assertEquals(order.agentAddresses?.refund, output.getValue("scriptPubKey").jsonObject["address"]?.jsonPrimitive?.content)
        assertEquals(7100L, output.getValue("value").jsonPrimitive.content.toBigDecimal().movePointRight(8).longValueExact())
        assertTrue(rpc("gettxout", deposit.txid.toString(), index.toString()).isBlank())
        // Prove the restored initiator can spend the refund without broadcasting another transaction.
        val sweep = Transaction(2, listOf(TxIn(OutPoint(signed, 0), 0xfffffffdL)),
            listOf(TxOut(Satoshi(6800), destination)), 0)
        val sig = sweep.signInputTaprootKeyPath(recovery, 0, signed.txOut, SigHash.SIGHASH_DEFAULT, null)
        assertTrue(allowed(sweep.updateWitness(0, Script.witnessKeyPathPay2tr(sig))))
        println("Verified disputed refund: $id sats=7100 fee=400 CSV=$delay recovery=accepted")
    }
}
