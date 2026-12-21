package com.localpleb.server

import io.ktor.client.request.get
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.server.testing.testApplication
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse

private const val PREVIEW = "/v1/regtest/preview"

class PreviewTest {
    private val reference = checkNotNull(javaClass.getResourceAsStream("/escrow-v1.json")).bufferedReader().use {
        Json.parseToJsonElement(it.readText()).jsonObject
    }
    private val request = reference.getValue("keys").jsonObject + ("delayBlocks" to reference.getValue("delayBlocks"))

    @Test
    fun publicContractMatchesReference() = testApplication {
        application { escrowRoutes() }
        assertEquals(HttpStatusCode.OK, client.get("/health").status)
        val response = client.post(PREVIEW) {
            contentType(ContentType.Application.Json)
            setBody(JsonObject(request).toString())
        }
        assertEquals(HttpStatusCode.OK, response.status)
        val preview = Json.parseToJsonElement(response.bodyAsText()).jsonObject
        for (field in listOf("network", "address", "scriptPubKey", "internalKey", "merkleRoot", "leaves", "delayBlocks")) {
            assertEquals(reference.getValue(field), preview.getValue(field), field)
        }
    }

    @Test
    fun rejectsAmbiguousRolesNetworkOverridesAndOversizedRequests() = testApplication {
        application { escrowRoutes() }
        val invalid = listOf(
            request + ("mediator" to request.getValue("buyer")),
            request + ("delayBlocks" to JsonPrimitive(0)),
            request + ("network" to JsonPrimitive("mainnet")),
            request + ("seller" to JsonPrimitive("not-a-key"))
        )
        for (body in invalid) {
            val response = client.post(PREVIEW) {
                contentType(ContentType.Application.Json)
                setBody(JsonObject(body).toString())
            }
            assertEquals(HttpStatusCode.BadRequest, response.status)
            assertFalse(response.bodyAsText().contains("not-a-key"))
        }
        val large = client.post(PREVIEW) {
            contentType(ContentType.Application.Json)
            setBody(" ".repeat(1025))
        }
        assertEquals(HttpStatusCode.PayloadTooLarge, large.status)
        assertEquals(HttpStatusCode.UnsupportedMediaType, client.post(PREVIEW) { setBody("text") }.status)
    }
}
