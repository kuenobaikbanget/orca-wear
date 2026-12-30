package dev.kueno.orcawear

import dev.kueno.orcawear.model.BotConfig
import dev.kueno.orcawear.model.WebhookPayload
import dev.kueno.orcawear.network.WebhookClient
import dev.kueno.orcawear.network.WebhookResult
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class WebhookClientTest {

    private val json = Json { ignoreUnknownKeys = true }

    @Test
    fun `serializes expected webhook payload JSON with source orca-wear`() {
        val client = WebhookClient()
        val payloadJson = client.buildPayloadJson(
            botId = "cola",
            via = "voice",
            text = "Cek status deploy"
        )

        val decoded = json.decodeFromString(WebhookPayload.serializer(), payloadJson)
        assertEquals("cola", decoded.bot)
        assertEquals("orca-wear", decoded.source)
        assertEquals("voice", decoded.via)
        assertEquals("Cek status deploy", decoded.text)
        assertTrue(payloadJson.contains("\"source\":\"orca-wear\""))
    }

    @Test
    fun `returns DemoMode when webhookUrl is blank`() = runTest {
        val client = WebhookClient()
        val bot = BotConfig(id = "cola", name = "Cola", webhookUrl = "")

        val result = client.sendMessage(bot = bot, via = "voice", text = "Halo")
        assertEquals(WebhookResult.DemoMode, result)
    }

    @Test
    fun `posts JSON payload and returns Success on 2xx`() = runTest {
        val server = MockWebServer()
        server.enqueue(MockResponse().setResponseCode(200).setBody("""{"ok":true}"""))
        server.start()
        try {
            val client = WebhookClient()
            val bot = BotConfig(
                id = "betmen",
                name = "Betmen",
                webhookUrl = server.url("/webhook/betmen").toString()
            )

            val result = client.sendMessage(bot = bot, via = "keyboard", text = "Cek PR")
            assertEquals(WebhookResult.Success, result)

            val recorded = server.takeRequest()
            assertEquals("POST", recorded.method)
            assertEquals("/webhook/betmen", recorded.path)
            val bodyText = recorded.body.readUtf8()
            val decoded = json.decodeFromString(WebhookPayload.serializer(), bodyText)
            assertEquals("betmen", decoded.bot)
            assertEquals("orca-wear", decoded.source)
            assertEquals("keyboard", decoded.via)
            assertEquals("Cek PR", decoded.text)
        } finally {
            server.shutdown()
        }
    }

    @Test
    fun `returns Failure on non-2xx HTTP status`() = runTest {
        val server = MockWebServer()
        server.enqueue(MockResponse().setResponseCode(502).setBody("Bad Gateway"))
        server.start()
        try {
            val client = WebhookClient()
            val bot = BotConfig(
                id = "cimol",
                name = "Cimol",
                webhookUrl = server.url("/webhook/cimol").toString()
            )

            val result = client.sendMessage(bot = bot, via = "voice", text = "Status?")
            assertTrue(result is WebhookResult.Failure)
            assertEquals("HTTP 502", (result as WebhookResult.Failure).reason)
        } finally {
            server.shutdown()
        }
    }

    @Test
    fun `includes Bearer authorization header when webhookToken is set`() = runTest {
        val server = MockWebServer()
        server.enqueue(MockResponse().setResponseCode(200).setBody("""{"ok":true}"""))
        server.start()
        try {
            val client = WebhookClient()
            val bot = BotConfig(
                id = "cola",
                name = "Cola",
                webhookUrl = server.url("/webhook/cola").toString(),
                webhookToken = "  tok_secret_123  "
            )

            val result = client.sendMessage(bot = bot, via = "voice", text = "Halo")
            assertEquals(WebhookResult.Success, result)

            val recorded = server.takeRequest()
            assertEquals("Bearer tok_secret_123", recorded.getHeader("Authorization"))
        } finally {
            server.shutdown()
        }
    }

    @Test
    fun `omits authorization header when webhookToken is blank`() = runTest {
        val server = MockWebServer()
        server.enqueue(MockResponse().setResponseCode(200).setBody("""{"ok":true}"""))
        server.start()
        try {
            val client = WebhookClient()
            val bot = BotConfig(
                id = "betmen",
                name = "Betmen",
                webhookUrl = server.url("/webhook/betmen").toString(),
                webhookToken = "   "
            )

            val result = client.sendMessage(bot = bot, via = "keyboard", text = "Cek PR")
            assertEquals(WebhookResult.Success, result)

            val recorded = server.takeRequest()
            assertNull(recorded.getHeader("Authorization"))
        } finally {
            server.shutdown()
        }
    }

    @Test
    fun `omits actionId from payload json when null so plain texts stay clean`() {
        val client = WebhookClient()
        val payloadJson = client.buildPayloadJson(botId = "cola", via = "voice", text = "Halo")

        assertFalse(payloadJson.contains("actionId"))
        val decoded = json.decodeFromString(WebhookPayload.serializer(), payloadJson)
        assertNull(decoded.actionId)
    }

    @Test
    fun `includes actionId in payload json when set`() {
        val client = WebhookClient()
        val payloadJson = client.buildPayloadJson(
            botId = "cola",
            via = "action",
            text = "approve 42",
            actionId = "ap42"
        )

        assertTrue(payloadJson.contains("\"actionId\":\"ap42\""))
        val decoded = json.decodeFromString(WebhookPayload.serializer(), payloadJson)
        assertEquals("action", decoded.via)
        assertEquals("approve 42", decoded.text)
        assertEquals("ap42", decoded.actionId)
    }

    @Test
    fun `posts actionId in webhook body when triggering a message action`() = runTest {
        val server = MockWebServer()
        server.enqueue(MockResponse().setResponseCode(200).setBody("""{"ok":true}"""))
        server.start()
        try {
            val client = WebhookClient()
            val bot = BotConfig(
                id = "cola",
                name = "Cola",
                webhookUrl = server.url("/webhook/cola").toString()
            )

            val result = client.sendMessage(
                bot = bot,
                via = "action",
                text = "approve 42",
                actionId = "ap42"
            )
            assertEquals(WebhookResult.Success, result)

            val recorded = server.takeRequest()
            val decoded = json.decodeFromString(WebhookPayload.serializer(), recorded.body.readUtf8())
            assertEquals("cola", decoded.bot)
            assertEquals("action", decoded.via)
            assertEquals("approve 42", decoded.text)
            assertEquals("ap42", decoded.actionId)
        } finally {
            server.shutdown()
        }
    }
}
