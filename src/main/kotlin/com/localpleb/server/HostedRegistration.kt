package com.localpleb.server

import com.localpleb.shared.bitcoin.BitcoinNetwork
import com.localpleb.shared.crypto.signHashSchnorr
import com.localpleb.shared.data.repository.INBOX_LIST
import com.localpleb.shared.data.repository.NostrRelayRepositoryImpl
import com.localpleb.shared.domain.repository.NostrRelayRepository
import com.localpleb.shared.nostr.EventFactory
import com.localpleb.shared.nostr.NostrDataSource
import com.localpleb.shared.nostr.models.Filter
import com.localpleb.shared.nostr.models.NostrEnvelope
import com.localpleb.shared.nostr.nip17.handleKind1059EventFull
import com.localpleb.shared.nostr.verify
import io.ktor.client.HttpClient
import io.ktor.client.plugins.websocket.WebSockets
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import java.nio.file.Files
import java.nio.file.Path

private val hostedTags = listOf(listOf("relay", HOSTED_INBOX))

internal fun NostrEnvelope.isHostedList(owner: String) =
    kind == INBOX_LIST && pubkey == owner && content.isEmpty() && tags == hostedTags && verify()

private suspend fun NostrRelayRepository.hostedList(owner: String): NostrEnvelope? {
    val filter = Filter(kinds = listOf(INBOX_LIST), authors = listOf(owner), limit = 1)
    val page = checkNotNull(fetchPage(HOSTED_INBOX, filter)) { "Incomplete inbox discovery" }
    if (page.isEmpty()) return null
    return page.single().also { check(it.isHostedList(owner)) { "Refusing to replace a different inbox list" } }
}

/** One-shot enrollment. No subscription worker, settlement reconciliation or outbox drain. */
internal fun hostedRegistration(publishFor: String?, checkWrap: String? = null) {
    require(checkWrap == null || publishFor == null && checkWrap.matches(Regex("[0-9a-f]{64}")))
    require(!System.getenv("LOCALPLEB_OPERATOR_HOME").isNullOrBlank())
    val chain = when (System.getenv("LOCALPLEB_ESCROW_CHAIN") ?: "regtest") {
        "regtest" -> BitcoinNetwork.REGTEST
        "testnet3" -> BitcoinNetwork.TESTNET3
        else -> error("Unknown escrow chain")
    }
    val directory = if (chain == BitcoinNetwork.TESTNET3) {
        require(!Files.exists(stateDirectory(operatorHome)))
        operatorHome.resolve("testnet3-bot")
    } else stateDirectory(operatorHome)
    withOperatorLock(directory) {
        if (chain == BitcoinNetwork.TESTNET3) TestnetMonitor().fundingCursor() else localCore(directory).checkNetwork()
        val store = EncryptedOrders(directory.resolve("secure-pg"), operatorHome.resolve(".env"), chain)
        val key = parseIdentity(store.identity())
        try {
            val inbox = OperatorInbox(key, directory.resolve("unused.json"), network = true,
                localAgents = true, encrypted = store, recoveryOnly = true, chain = chain)
            val owner = inbox.operator
            require(publishFor == null || publishFor == owner) { "Expected the encrypted operator's public key" }
            inbox.checkRecovery()
            check(inbox.outbox().isEmpty()) { "Review pending deliveries before switching transport" }
            val client = HttpClient { followRedirects = false; install(WebSockets) }
            var challenged = false
            val relay = NostrRelayRepositoryImpl(NostrDataSource(client) { url, recipient ->
                checkNotNull(inbox.inboxReadSigner(url, recipient)).also { challenged = true }
            })
            try {
                runBlocking {
                    val page = relay.authenticatedPage(Filter(kinds = listOf(1059), p = listOf(owner),
                        limit = if (checkWrap == null) 1 else 200))
                    check(challenged) { "Expected NIP-42 recipient challenge" }
                    println("Authenticated recipient read complete: $owner at $HOSTED_INBOX")
                    if (checkWrap != null) {
                        // Only the explicit three-party delivery fixture has predetermined peers.
                        val policy = Path.of(requireNotNull(System.getenv("LOCALPLEB_${chain.id.uppercase()}_CATALOG")))
                        val catalog = Json.decodeFromString<RehearsalCatalog>(Files.readString(policy))
                        check(owner == catalog.operator)
                        val wrap = page.single { it.id == checkWrap }
                        val rumor = checkNotNull(handleKind1059EventFull(wrap, key))
                        val peers = setOf(catalog.buyer, catalog.seller, owner)
                        check(rumor.pubkey == catalog.buyer && rumor.content == "LocalPleb delivery check")
                        check(rumor.tags.size == peers.size && rumor.tags.toSet() == peers.map { listOf("p", it) }.toSet())
                        println("Verified hosted delivery: ${rumor.id}")
                        return@runBlocking
                    }
                    if (relay.hostedList(owner) != null) {
                        println("Verified existing hosted inbox list. No publication.")
                        return@runBlocking
                    }
                    val list = EventFactory.createSignedEvent(owner, INBOX_LIST, "", {
                        raw("relay", HOSTED_INBOX)
                    }) { signHashSchnorr(it, key) }
                    check(list.isHostedList(owner))
                    if (publishFor == null) {
                        println("Signed kind 10050 preview verified in memory. No publication.")
                        return@runBlocking
                    }
                    check(relay.publishEvent(listOf(HOSTED_INBOX), list)[HOSTED_INBOX] == true)
                    check(relay.hostedList(owner)?.id == list.id)
                    println("Published kind 10050 and verified signed readback.")
                }
            } finally {
                relay.close()
            }
        } finally {
            key.value.fill(0)
        }
    }
}
