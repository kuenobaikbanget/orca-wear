package dev.kueno.orcawear

import dev.kueno.orcawear.network.BridgeClient
import dev.kueno.orcawear.network.BridgeConfigSyncResult
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class BridgeClientPairingTest {

    @Test
    fun `parsePairingInput accepts url fragment and normalizes webhook suffix`() {
        val fragment = BridgeClient.parsePairingInput(
            "  https://bridge.example.com/webhook/#482-917  "
        )
        assertEquals("https://bridge.example.com", fragment?.bridgeBaseUrl)
        assertEquals("482917", fragment?.code)

        val prefix = BridgeClient.parsePairingInput(
            "https://bridge.example.com/prefix/webhook#482917"
        )
        assertEquals("https://bridge.example.com/prefix", prefix?.bridgeBaseUrl)
        assertEquals("482917", prefix?.code)
    }

    @Test
    fun `parsePairingInput accepts space separated url and code`() {
        val parsed = BridgeClient.parsePairingInput(
            "https://bridge.example.com/webhook 482-917"
        )
        assertEquals("https://bridge.example.com", parsed?.bridgeBaseUrl)
        assertEquals("482917", parsed?.code)
    }

    @Test
    fun `parsePairingInput accepts code only with valid fallback`() {
        val parsed = BridgeClient.parsePairingInput(
            "482 917",
            fallbackBridgeUrl = "https://fallback.example.com/webhook/"
        )
        assertEquals("https://fallback.example.com", parsed?.bridgeBaseUrl)
        assertEquals("482917", parsed?.code)

        assertNull(BridgeClient.parsePairingInput("482917"))
        assertNull(
            BridgeClient.parsePairingInput(
                "482917",
                fallbackBridgeUrl = "not-a-url"
            )
        )
    }

    @Test
    fun `parsePairingInput rejects malformed urls and non six ascii digit codes`() {
        val invalidInputs = listOf(
            "",
            "12345",
            "1234567",
            "１２３４５６",
            "ftp://bridge.example.com#482917",
            "https://#482917",
            "https://bridge.example.com#12ab56",
            "https://bridge.example.com 482917 extra",
            "https://bridge.example.com#482917#123456"
        )
        invalidInputs.forEach { input ->
            assertNull("input=$input", BridgeClient.parsePairingInput(input))
        }
    }

    @Test
    fun `claimPairing posts public normalized code and parses config`() = runTest {
        val server = MockWebServer()
        server.enqueue(
            MockResponse().setResponseCode(200).setBody(
                """
                {
                  "ok": true,
                  "config": {
                    "ntfyBaseUrl": " https://ntfy.example.com ",
                    "ntfyTopic": " topic-x ",
                    "ntfyToken": " ro-token ",
                    "bots": [{
                      "id": " cola ",
                      "name": " Cola ",
                      "accentHex": "#AABBCC",
                      "webhookUrl": " https://bridge.example.com/webhook ",
                      "webhookToken": " bot-token ",
                      "quickReplies": [" Status? ", "Status?", ""]
                    }]
                  }
                }
                """.trimIndent()
            )
        )
        server.start()
        try {
            val result = BridgeClient().claimPairing(
                server.url("/webhook").toString(),
                "482-917"
            )
            assertTrue(result is BridgeConfigSyncResult.Success)
            val success = result as BridgeConfigSyncResult.Success
            assertEquals("https://ntfy.example.com", success.config.ntfyBaseUrl)
            assertEquals("topic-x", success.config.ntfyTopic)
            assertEquals("ro-token", success.config.ntfyToken)
            assertEquals("cola", success.config.bots.single().id)
            assertEquals("Cola", success.config.bots.single().name)
            assertEquals(listOf("Status?"), success.config.bots.single().quickReplies)
            assertEquals(setOf("cola"), success.explicitQuickReplyBotIds)
            assertEquals(setOf("cola"), success.explicitAccentBotIds)

            val recorded = server.takeRequest()
            assertEquals("POST", recorded.method)
            assertEquals("/pair/claim", recorded.path)
            assertNull(recorded.getHeader("Authorization"))
            assertEquals("orca-wear/1.2", recorded.getHeader("User-Agent"))
            val payload = Json.parseToJsonElement(recorded.body.readUtf8()).jsonObject
            assertEquals("482917", payload["code"]?.jsonPrimitive?.content)
        } finally {
            server.shutdown()
        }
    }

    @Test
    fun `claimPairing maps 404 401 and 429 to concise Indonesian errors`() = runTest {
        val server = MockWebServer()
        server.enqueue(MockResponse().setResponseCode(404))
        server.enqueue(MockResponse().setResponseCode(401))
        server.enqueue(MockResponse().setResponseCode(429))
        server.start()
        try {
            val client = BridgeClient()
            val baseUrl = server.url("/").toString()

            val missing = client.claimPairing(baseUrl, "482917") as BridgeConfigSyncResult.Failure
            assertEquals("Kode pairing tidak valid atau kedaluwarsa", missing.reason)
            val unauthorized = client.claimPairing(baseUrl, "482917") as BridgeConfigSyncResult.Failure
            assertEquals("Kode pairing tidak valid atau kedaluwarsa", unauthorized.reason)
            val lockout = client.claimPairing(baseUrl, "482917") as BridgeConfigSyncResult.Failure
            assertEquals("Terlalu banyak percobaan; buat kode baru", lockout.reason)
        } finally {
            server.shutdown()
        }
    }

    @Test
    fun `claimPairing rejects malformed success responses`() = runTest {
        val server = MockWebServer()
        server.enqueue(MockResponse().setResponseCode(200).setBody("<html>not-json</html>"))
        server.enqueue(MockResponse().setResponseCode(200).setBody("""{"ok":true}"""))
        server.enqueue(
            MockResponse().setResponseCode(200).setBody(
                """{"ok":false,"config":{"bots":[]}}"""
            )
        )
        server.start()
        try {
            val client = BridgeClient()
            val baseUrl = server.url("/").toString()
            repeat(3) {
                val result = client.claimPairing(baseUrl, "482917")
                assertTrue(result is BridgeConfigSyncResult.Failure)
                assertEquals(
                    "Respons config tidak valid",
                    (result as BridgeConfigSyncResult.Failure).reason
                )
            }
        } finally {
            server.shutdown()
        }
    }

    @Test
    fun `claimPairing rejects invalid url or code without http request`() = runTest {
        val server = MockWebServer()
        server.start()
        try {
            val client = BridgeClient()
            val badUrl = client.claimPairing("ftp://bridge.example.com", "482917")
            assertTrue(badUrl is BridgeConfigSyncResult.Failure)
            assertEquals("URL bridge tidak valid", (badUrl as BridgeConfigSyncResult.Failure).reason)

            val badCode = client.claimPairing(server.url("/").toString(), "123")
            assertTrue(badCode is BridgeConfigSyncResult.Failure)
            assertEquals("Kode pairing harus 6 digit", (badCode as BridgeConfigSyncResult.Failure).reason)
            assertEquals(0, server.requestCount)
        } finally {
            server.shutdown()
        }
    }
}
