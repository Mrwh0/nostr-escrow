package com.localpleb.server

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

class RemoteInboxesTest {
    @Test
    fun hostedAuthenticationIsExclusiveToTheInboxPath() {
        val inbox = RemoteInboxes.hosted()
        assertEquals(true, inbox.authenticate)
        assertEquals(emptyList(), inbox.destinations(listOf("wss://nostr.read-books.org", "$HOSTED_INBOX/")))
        assertEquals(listOf(HOSTED_INBOX), inbox.destinations(listOf(HOSTED_INBOX, "wss://other.example")))
        assertFailsWith<IllegalArgumentException> { RemoteInboxes.parse(HOSTED_INBOX) }
    }

    @Test
    fun requiresSecureDistinctNonMarketInboxes() {
        for (bad in listOf("", "ws://127.0.0.1:7777", "wss://127.0.0.1", "wss://localhost",
            "wss://NOSTR.read-books.org:443/other", "wss://a.example,wss://a.example/",
            "wss://a.example,wss://b.example,wss://c.example,wss://d.example")) {
            assertFailsWith<IllegalArgumentException> { RemoteInboxes.parse(bad) }
        }
    }

    @Test
    fun requiresBothOperatorApprovalAndRecipientAnnouncement() {
        val selected = RemoteInboxes.parse("wss://one.example/,wss://two.example")
        val unrelated = listOf("wss://nostr.read-books.org", "wss://other.example")
        assertEquals(emptyList(), selected.destinations(emptyList()))
        assertEquals(emptyList(), selected.destinations(unrelated))
        assertEquals(listOf("wss://two.example"), selected.destinations(unrelated + "wss://two.example"))
    }
}
