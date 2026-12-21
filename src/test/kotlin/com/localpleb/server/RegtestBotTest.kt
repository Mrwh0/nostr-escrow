package com.localpleb.server

import com.google.zxing.common.BitMatrix
import com.google.zxing.qrcode.decoder.Decoder
import com.localpleb.shared.escrow.RegtestQuote
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpStatusCode
import io.ktor.server.testing.testApplication
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class RegtestBotTest {
    @Test
    fun existingLegacyHomeMustNotBeShadowed() {
        val home = Files.createTempDirectory("operator-home-")
        try {
            val current = home.resolve("regtest-bot")
            assertEquals(current, stateDirectory(home))
            val legacy = Files.createDirectories(home.resolve(".gradle/regtest-bot"))
            assertEquals(legacy, stateDirectory(home))
            Files.createDirectory(current)
            assertFailsWith<IllegalStateException> { stateDirectory(home) }
        } finally {
            home.toFile().deleteRecursively()
        }
    }

    @Test
    fun mempoolRequiresExactScriptAndSats() {
        val row = Json.parseToJsonElement("""{"value":0.00012500,"scriptPubKey":{"hex":"5120abcd"}}""").jsonObject
        assertTrue(matchesOutput(row, "5120abcd", 12500))
        assertFalse(matchesOutput(row, "5120abcd", 12501))
        assertFalse(matchesOutput(row, "5120abce", 12500))
    }

    @Test
    fun deterministicQuoteAndScannableAddress() = testApplication {
        application { botRoutes { _, _ -> null } }
        val id = "01".repeat(32)
        val url = "/v1/regtest/$id/25000/quote"
        val quote = Json.decodeFromString<RegtestQuote>(client.get(url).bodyAsText())
        quote.validate(id, 25000)
        assertNotEquals(quote.address, fixtureContract("02".repeat(32)).address)
        val qr = quote.qrModules()
        val size = qr.size
        val matrix = BitMatrix(size)
        repeat(size) { y ->
            repeat(size) { x -> if (qr[y][x]) matrix.set(x, y) }
        }
        assertEquals("bitcoin:${quote.address}?amount=0.00025000", Decoder().decode(matrix).text)
        assertEquals(HttpStatusCode.Forbidden, client.get(url) { header("Origin", "https://other.example") }.status)
        assertEquals(HttpStatusCode.BadRequest, client.get("/v1/regtest/$id/0/quote").status)
    }

    @Test
    fun fundingRequiresExactScriptAndAmountAndNeverGuessesThePayer() {
        val id = "ab".repeat(32)
        val scan = Json.parseToJsonElement(
            """{"success":true,"height":10,"unspents":[
              {"scriptPubKey":"5120abcd","amount":0.00025000,"txid":"$id","height":8,"vout":2}
            ]}"""
        ).jsonObject
        assertNull(confirmedOutput(scan, "5120abcd", 24999))
        assertNull(confirmedOutput(scan, "5120ffff", 25000))
        val result = checkNotNull(confirmedOutput(scan, "5120abcd", 25000))
        assertEquals(3, result.confirmations)
        assertEquals(2, result.index)
        assertFalse(result.testBuyer)
    }
}
