package com.localpleb.server

import com.localpleb.shared.crypto.generateRandomKeyPair
import com.localpleb.shared.crypto.secp.PrivateKey
import com.localpleb.shared.crypto.signHashSchnorr
import com.localpleb.shared.escrow.EscrowAction
import com.localpleb.shared.escrow.EscrowCommand
import com.localpleb.shared.escrow.EscrowPhase
import com.localpleb.shared.escrow.Fallback
import com.localpleb.shared.escrow.NonceJournal
import com.localpleb.shared.escrow.OrderRequest
import com.localpleb.shared.escrow.SigningPacket
import com.localpleb.shared.escrow.initiate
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
import java.net.ServerSocket
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFails
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import fr.acinq.bitcoin.PrivateKey as BitcoinKey

/** Opt-in. Never connect to the developer's running node or use saved participant keys. */
class KeyPathRegtestTest {
    private val bin = Path.of(System.getenv("BITCOIN_BIN") ?: "build/escrow-core/bin").toAbsolutePath().normalize()
    private val port = ServerSocket(0).use { it.localPort }
    private val data by lazy { Files.createTempDirectory(Path.of("build"), "key-path-").toAbsolutePath() }
    private val cli = bin.resolve("bitcoin-cli")
    private val options by lazy { listOf("-regtest", "-datadir=$data", "-rpcport=$port") }
    private val buyer = generateRandomKeyPair().first
    private val seller = generateRandomKeyPair().first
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
    fun externalDepositToConfirmedKeyPathSpend() = withNode { core, miner -> cycle(core, miner, dispute = false) }

    @Test
    fun encryptedDatabaseDirectReleaseAndRestart() {
        assumeTrue(System.getenv("LOCALPLEB_PG_TEST") == "1")
        withNode { core, miner ->
            val socket = Files.createTempDirectory("lp-vault-")
            fun fixture(vararg args: String) {
                val process = ProcessBuilder("python3", "-B", "scripts/test_encrypted_orders.py", *args)
                    .redirectError(ProcessBuilder.Redirect.INHERIT)
                    .redirectOutput(ProcessBuilder.Redirect.DISCARD).start()
                check(process.waitFor(30, TimeUnit.SECONDS) && process.exitValue() == 0)
            }
            fixture("init", socket.toString(), operator.pub())
            try {
                cycle(core, miner, dispute = false, direct = true, socket = socket)
                assertTrue(Files.notExists(data.resolve("mailbox.json")))
                fixture("verify", socket.toString())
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
            } finally {
                fixture("stop", socket.toString())
                socket.toFile().deleteRecursively()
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

    private fun withNode(test: suspend (RegtestMonitor, String) -> Unit) {
        assumeTrue(System.getenv("LOCALPLEB_CORE_TEST") == "1")
        val node = ProcessBuilder(listOf(bin.resolve("bitcoind").toString()) + options +
            listOf("-listen=0", "-networkactive=0", "-dnsseed=0", "-fallbackfee=0.00002"))
            .redirectErrorStream(true).redirectOutput(data.resolve("node.log").toFile()).start()
        try {
            rpc("getblockchaininfo")
            check(node.isAlive)
            val core = RegtestMonitor(cli, data, port)
            core.checkNetwork()
            rpc("createwallet", "disposable")
            val miner = rpc("getnewaddress")
            rpc("generatetoaddress", "101", miner)
            runBlocking { test(core, miner) }
        } finally {
            node.destroy()
            check(node.waitFor(30, TimeUnit.SECONDS))
        }
    }

    private suspend fun cycle(
        core: RegtestMonitor, miner: String, dispute: Boolean, cooperativeRefund: Boolean = false,
        pending: Boolean = false, award: Boolean? = null, direct: Boolean = false, socket: Path? = null
    ) {
        val draft = if (direct) OrderRequest.direct(buyer.pub(), seller.pub(), operator.pub(), 7500, "Translate a page")
        else {
            val listing = EventFactory.createSignedEvent(seller.pub(), 30018,
                """{"id":"test","stall_id":"test","name":"Test Juice","currency":"SAT","price":7500}"""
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
        val order = journal.initiate(draft)
        fun restart() = OperatorInbox(operator, data.resolve("mailbox.json"), network = true,
            localAgents = true, settlement = core::settle, lookup = core::receipt,
            encrypted = socket?.let { EncryptedOrders(it, it.resolve(".env")) })
        var bot = restart()
        fun send(key: PrivateKey, message: NostrEnvelope) = bot.accept(wrapMessage(key, message, operator.pub()))
        fun latest(key: PrivateKey): NostrEnvelope {
            val wrap = bot.outbox().last { it.tags.single()[1] == key.pub() }
            return assertNotNull(handleKind1059EventFull(wrap, key))
        }
        fun reorgPayout(expected: EscrowPhase) {
            val tip = rpc("getbestblockhash")
            rpc("invalidateblock", tip)
            bot = restart()
            bot.reconcile(core)
            assertEquals(EscrowPhase.BROADCAST, order.readReply(latest(buyer)).phase)
            bot.refresh(core::receipt)
            assertTrue(assertNotNull(bot.settlements).isEmpty())
            rpc("reconsiderblock", tip)
            bot.refresh(core::receipt)
            assertEquals(expected, order.readReply(latest(buyer)).phase)
        }
        send(buyer, order.rumor)
        if (direct) {
            val row = bot.csvOrders().single().row()
            assertEquals("", row.split(',')[9])
            assertTrue(!row.contains("Translate a page"))
            bot = restart()
            assertEquals(order.keyReference, bot.findOrder(order.rumor.id)?.keyReference)
        }
        val contract = order.readReply(latest(buyer))
        assertEquals(EscrowPhase.AWAITING_FUNDING, contract.phase)
        val funding = rpc("sendtoaddress", contract.quote.address, "0.00007500")
        bot.refresh(core::receipt)
        assertEquals(EscrowPhase.UNCONFIRMED, order.readReply(latest(seller)).phase)
        rpc("generatetoaddress", "1", miner)
        bot.refresh(core::receipt)
        if (pending) {
            // Model the previous bot's unsigned REFUND_REQUESTED record, including its original funding revision.
            val file = data.resolve("mailbox.json")
            val snapshot = Json.parseToJsonElement(Files.readString(file)).jsonObject
            val orders = snapshot.getValue("orders").jsonObject
            val old = orders.getValue(order.rumor.id).jsonObject
            val stored = JsonObject(old + mapOf("action" to JsonPrimitive("REFUND_REQUESTED"),
                "revision" to JsonPrimitive(4), "actor" to JsonPrimitive(seller.pub())))
            Files.writeString(file, JsonObject(snapshot + ("orders" to JsonObject(mapOf(order.rumor.id to stored)))).toString())
            bot = restart()
            val status = EscrowCommand.create(EscrowAction.STATUS, order.rumor.id, 4)
            send(seller, status.chatMessage(seller.pub(), operator.pub(), buyer.pub(), "/status"))
        }
        val ready = latest(seller)
        val update = order.readReply(ready)
        val advertised = assertNotNull(update.settlement)
        val plan = order.releaseProposal(assertNotNull(update.receipt), update.revision, cooperativeRefund)
        assertEquals(if (pending) order.agentAddresses?.refund else order.agentAddresses?.payout, advertised.destination)
        assertEquals(funding, plan.fundingTxId)
        if (dispute) {
            val command = EscrowCommand.create(EscrowAction.DISPUTE, order.rumor.id, update.revision)
            send(buyer, command.chatMessage(buyer.pub(), operator.pub(), seller.pub(), "/dispute"))
            seeds.values.single().fill(0)
            seeds.clear()
            bot = restart()
            for (party in listOf(buyer, seller)) {
                val disputed = order.readReply(latest(party))
                assertEquals(EscrowPhase.DISPUTED, disputed.phase)
                assertEquals(listOf("/status"), disputed.availableCommands)
            }
            val late = order.signFulfillment(update, ready, order.rumor, seller).message(order)
            send(seller, late)
            assertEquals(EscrowPhase.DISPUTED, bot.csvOrders().single().phase)
            val init = assertNotNull(handleKind1059EventFull(bot.csvOrders().single().wrap, operator))
            val recovered = OrderRequest.parse(init, operator.pub())
            assertEquals(order.agentAddresses, recovered.agentAddresses)
            if (award != null) {
                val id = order.rumor.id
                fun evidence(key: PrivateKey, text: String) = EventFactory.createUnsignedEvent(
                    key.pub(), order.rumor.kind, "/evidence $text", {
                        order.members.forEach { p(it) }
                        e(id)
                        raw("localpleb-regtest-chat", "v1")
                        order.listing?.let { subject(it.id) }
                    })
                val first = evidence(buyer, "Not received")
                send(buyer, first)
                send(buyer, first)
                val initial = bot.review(id, award)
                assertEquals(1, initial.evidence.size)
                send(seller, evidence(seller, "Delivery record"))
                bot = restart()
                val review = bot.review(id, award)
                assertEquals(2, review.evidence.size)
                val outcome = if (award) "refund" else "payout"
                assertTrue(bot.disputeCommand("review $id $outcome").contains(review.token))
                rpc("generatetoaddress", "142", miner)
                assertFails { bot.award(id, award, review.token, "Early") }
                rpc("generatetoaddress", "1", miner)
                assertFails { bot.award(id, award, initial.token, "Stale evidence") }
                assertFails { bot.award(id, !award, review.token, "Different path") }
                bot.disputeCommand("award $id $outcome ${review.token} Reviewed both records")
                assertFails { bot.award(id, award, review.token, "Duplicate") }
                bot = restart()
                val recipient = if (award) buyer else seller
                val history = bot.disputeCommand("history $id")
                assertTrue(history.contains("Decision $outcome"))
                assertEquals(2, history.lines().count { " evidence " in it })
                val other = if (award) seller else buyer
                val decision = latest(recipient)
                val resolved = order.readReply(decision)
                val result = assertNotNull(resolved.resolution)
                assertEquals(result, order.readReply(latest(other)).resolution)
                assertEquals(award, result.refund)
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
                bot.refresh(core::receipt)
                val tx = Json.parseToJsonElement(rpc("getrawtransaction", claim.txid, "true")).jsonObject
                val witness = tx.getValue("vin").jsonArray.single().jsonObject.getValue("txinwitness").jsonArray
                assertEquals(4, witness.size)
                val output = tx.getValue("vout").jsonArray.single().jsonObject
                assertEquals(result.destination, output.getValue("scriptPubKey").jsonObject["address"]?.jsonPrimitive?.content)
                assertEquals(7100L, output.getValue("value").jsonPrimitive.content.toBigDecimal().movePointRight(8).longValueExact())
                assertEquals(EscrowPhase.BROADCAST, order.readReply(latest(other)).phase)
                assertTrue(assertNotNull(bot.settlements).isEmpty())
                rpc("generatetoaddress", "1", miner)
                bot = restart()
                bot.refresh(core::receipt)
                for (party in listOf(buyer, seller)) {
                    val final = order.readReply(latest(party))
                    assertEquals(if (award) EscrowPhase.REFUNDED else EscrowPhase.COMPLETED, final.phase)
                    assertEquals(true, final.payout?.mediated)
                    assertEquals(1, final.payout?.confirmations)
                }
                reorgPayout(if (award) EscrowPhase.REFUNDED else EscrowPhase.COMPLETED)
                val scores = aggregate(assertNotNull(bot.settlements))
                assertEquals(setOf(other.pub()), scores.keys)
                assertEquals(1, scores.getValue(other.pub()).negative)
                println("Verified reviewed $outcome: ${claim.txid}, 7100 sats, depth=1")
                return
            }
            val deposit = Transaction.read(rpc("getrawtransaction", funding, "false", rpc("getbestblockhash")))
            refund(recovered, deposit, plan.vout, miner)
            return
        }
        val contribution = order.signFulfillment(update, ready, order.rumor, seller, cooperativeRefund).message(order)
        val signed = assertNotNull(SigningPacket.parse(contribution.content))
        val malformed = signed.copy(partialSignature = "00".repeat(32)).message(order)
        assertFails { send(seller, malformed) }
        send(seller, contribution)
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
        bot = restart()
        bot.reconcile(core)
        assertTrue(Json.parseToJsonElement(rpc("getrawmempool")).jsonArray.isEmpty())
        bot.refresh(core::receipt)
        send(buyer, message)
        assertEquals(plan.txid, Json.parseToJsonElement(rpc("getrawmempool")).jsonArray.single().jsonPrimitive.content)
        val tx = Json.parseToJsonElement(rpc("getrawtransaction", plan.txid, "true")).jsonObject
        val witness = tx.getValue("vin").jsonArray.single().jsonObject.getValue("txinwitness").jsonArray
        assertEquals(128, witness.single().jsonPrimitive.content.length)
        val output = tx.getValue("vout").jsonArray.single().jsonObject
        val destination = if (cooperativeRefund) order.agentAddresses?.refund else order.agentAddresses?.payout
        assertEquals(destination, output.getValue("scriptPubKey").jsonObject["address"]?.jsonPrimitive?.content)
        assertEquals(7278L, output.getValue("value").jsonPrimitive.content.toBigDecimal().movePointRight(8).longValueExact())
        assertTrue(rpc("gettxout", funding, plan.vout.toString()).isBlank())
        for (key in listOf(buyer, seller)) assertEquals(EscrowPhase.BROADCAST, order.readReply(latest(key)).phase)
        assertTrue(assertNotNull(bot.settlements).isEmpty())
        rpc("generatetoaddress", "1", miner)
        bot = restart()
        bot.refresh(core::receipt)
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
        println("Verified key path: refund=$cooperativeRefund pending=$pending tx=${plan.txid} sats=7278 fee=222 depth=1")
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
