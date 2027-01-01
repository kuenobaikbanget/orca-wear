package dev.kueno.orcawear

import dev.kueno.orcawear.model.BotConfig
import dev.kueno.orcawear.network.BridgeAutomationResult
import dev.kueno.orcawear.network.BridgeClient
import dev.kueno.orcawear.network.BridgeConfigSyncResult
import dev.kueno.orcawear.network.BridgeStatusResult
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class BridgeClientTest {

    private val json = Json { ignoreUnknownKeys = true }

    // --- deriveBridgeBaseUrl ---------------------------------------------------

    @Test
    fun `deriveBridgeBaseUrl strips trailing webhook segment preserving host port and prefix`() {
        assertEquals("https://host:10000", BridgeClient.deriveBridgeBaseUrl("https://host:10000/webhook"))
        assertEquals("https://host:10000", BridgeClient.deriveBridgeBaseUrl("https://host:10000/webhook/"))
        assertEquals("https://host/prefix", BridgeClient.deriveBridgeBaseUrl("https://host/prefix/webhook/"))
        assertEquals("https://host/prefix", BridgeClient.deriveBridgeBaseUrl("https://host/prefix/webhook"))
        assertEquals("https://host:10000", BridgeClient.deriveBridgeBaseUrl("https://host:10000/"))
        assertEquals("https://host", BridgeClient.deriveBridgeBaseUrl("https://host"))
        assertEquals("http://host", BridgeClient.deriveBridgeBaseUrl("  http://host/webhook  "))
        assertEquals("https://host/webhook", BridgeClient.deriveBridgeBaseUrl("https://host/webhook/webhook"))
        assertEquals("https://host:10000", BridgeClient.deriveBridgeBaseUrl("https://host:10000/webhook?a=1#frag"))
    }

    @Test
    fun `deriveBridgeBaseUrl returns null for blank or non-http input`() {
        assertNull(BridgeClient.deriveBridgeBaseUrl(""))
        assertNull(BridgeClient.deriveBridgeBaseUrl("   "))
        assertNull(BridgeClient.deriveBridgeBaseUrl("ftp://host/webhook"))
        assertNull(BridgeClient.deriveBridgeBaseUrl("host/webhook"))
        assertNull(BridgeClient.deriveBridgeBaseUrl("https://"))
        assertNull(BridgeClient.deriveBridgeBaseUrl("https:///webhook"))
    }

    // --- fetchStatus -----------------------------------------------------------

    @Test
    fun `fetchStatus parses 200 snapshot and sends bearer token and user agent`() = runTest {
        val server = MockWebServer()
        server.enqueue(
            MockResponse().setResponseCode(200).setBody(
                """
                {
                  "ok": true,
                  "host": "pc-local",
                  "updatedAtMs": 1700000000000,
                  "agents": [
                    {"id":"a1","name":"Cola","repo":"orca","workspace":"ws-1","state":"running","summary":"fixing bug"}
                  ],
                  "automations": [
                    {"id":"deploy","name":"Deploy","schedule":"0 9 * * *","enabled":false,"lastStatus":"ok"}
                  ],
                  "pendingGates": [
                    {"id":"g1","title":"Approve PR #42","runId":"run-9"}
                  ]
                }
                """.trimIndent()
            )
        )
        server.start()
        try {
            val client = BridgeClient()
            val bot = BotConfig(
                id = "cola",
                name = "Cola",
                webhookUrl = server.url("/webhook").toString(),
                webhookToken = "  bridge_tok  "
            )

            val result = client.fetchStatus(bot)
            assertTrue(result is BridgeStatusResult.Success)
            val snapshot = (result as BridgeStatusResult.Success).snapshot
            assertTrue(snapshot.ok)
            assertEquals("pc-local", snapshot.host)
            assertEquals(1700000000000L, snapshot.updatedAtMs)
            assertEquals(1, snapshot.agents.size)
            assertEquals("a1", snapshot.agents[0].id)
            assertEquals("Cola", snapshot.agents[0].name)
            assertEquals("orca", snapshot.agents[0].repo)
            assertEquals("ws-1", snapshot.agents[0].workspace)
            assertEquals("running", snapshot.agents[0].state)
            assertEquals("fixing bug", snapshot.agents[0].summary)
            assertEquals(1, snapshot.automations.size)
            assertEquals("deploy", snapshot.automations[0].id)
            assertEquals("0 9 * * *", snapshot.automations[0].schedule)
            assertFalse(snapshot.automations[0].enabled)
            assertEquals("ok", snapshot.automations[0].lastStatus)
            assertEquals(1, snapshot.pendingGates.size)
            assertEquals("g1", snapshot.pendingGates[0].id)
            assertEquals("Approve PR #42", snapshot.pendingGates[0].title)
            assertEquals("run-9", snapshot.pendingGates[0].runId)

            val recorded = server.takeRequest()
            assertEquals("GET", recorded.method)
            assertEquals("/status", recorded.path)
            assertEquals("Bearer bridge_tok", recorded.getHeader("Authorization"))
            assertEquals("orca-wear/1.2", recorded.getHeader("User-Agent"))
        } finally {
            server.shutdown()
        }
    }

    @Test
    fun `fetchStatus returns Failure on 401`() = runTest {
        val server = MockWebServer()
        server.enqueue(MockResponse().setResponseCode(401).setBody("Unauthorized"))
        server.start()
        try {
            val client = BridgeClient()
            val bot = BotConfig(
                id = "cola",
                name = "Cola",
                webhookUrl = server.url("/webhook").toString(),
                webhookToken = "bad-tok"
            )

            val result = client.fetchStatus(bot)
            assertTrue(result is BridgeStatusResult.Failure)
            assertEquals("HTTP 401", (result as BridgeStatusResult.Failure).reason)
        } finally {
            server.shutdown()
        }
    }

    @Test
    fun `fetchStatus returns DemoMode and performs no request when webhookUrl is blank`() = runTest {
        val server = MockWebServer()
        server.start()
        try {
            val client = BridgeClient()
            val bot = BotConfig(id = "cola", name = "Cola", webhookUrl = "")

            val result = client.fetchStatus(bot)
            assertEquals(BridgeStatusResult.DemoMode, result)
            assertEquals(0, server.requestCount)
        } finally {
            server.shutdown()
        }
    }

    @Test
    fun `fetchStatus omits authorization header when webhookToken is blank`() = runTest {
        val server = MockWebServer()
        server.enqueue(MockResponse().setResponseCode(200).setBody("""{"ok":true}"""))
        server.start()
        try {
            val client = BridgeClient()
            val bot = BotConfig(
                id = "cola",
                name = "Cola",
                webhookUrl = server.url("/webhook").toString(),
                webhookToken = "  "
            )

            val result = client.fetchStatus(bot)
            assertTrue(result is BridgeStatusResult.Success)
            val recorded = server.takeRequest()
            assertNull(recorded.getHeader("Authorization"))
            assertEquals("orca-wear/1.2", recorded.getHeader("User-Agent"))
        } finally {
            server.shutdown()
        }
    }

    // --- runAutomation ---------------------------------------------------------

    @Test
    fun `runAutomation posts id and bot payload and returns Queued on 202`() = runTest {
        val server = MockWebServer()
        server.enqueue(MockResponse().setResponseCode(202).setBody("""{"ok":true,"queued":true}"""))
        server.start()
        try {
            val client = BridgeClient()
            val bot = BotConfig(
                id = "cola",
                name = "Cola",
                webhookUrl = server.url("/webhook").toString(),
                webhookToken = "bridge_tok"
            )

            val result = client.runAutomation(bot, "deploy")
            assertEquals(BridgeAutomationResult.Queued("deploy"), result)

            val recorded = server.takeRequest()
            assertEquals("POST", recorded.method)
            assertEquals("/automations/run", recorded.path)
            assertEquals("Bearer bridge_tok", recorded.getHeader("Authorization"))
            assertEquals("orca-wear/1.2", recorded.getHeader("User-Agent"))
            val body = json.parseToJsonElement(recorded.body.readUtf8()).jsonObject
            assertEquals("deploy", body["id"]!!.jsonPrimitive.content)
            assertEquals("cola", body["bot"]!!.jsonPrimitive.content)
        } finally {
            server.shutdown()
        }
    }

    @Test
    fun `runAutomation returns Failure on 429`() = runTest {
        val server = MockWebServer()
        server.enqueue(MockResponse().setResponseCode(429).setBody("Too Many Requests"))
        server.start()
        try {
            val client = BridgeClient()
            val bot = BotConfig(
                id = "cola",
                name = "Cola",
                webhookUrl = server.url("/webhook").toString()
            )

            val result = client.runAutomation(bot, "deploy")
            assertTrue(result is BridgeAutomationResult.Failure)
            assertEquals("HTTP 429", (result as BridgeAutomationResult.Failure).reason)
        } finally {
            server.shutdown()
        }
    }

    @Test
    fun `runAutomation returns Failure on 400`() = runTest {
        val server = MockWebServer()
        server.enqueue(MockResponse().setResponseCode(400).setBody("Bad Request"))
        server.start()
        try {
            val client = BridgeClient()
            val bot = BotConfig(
                id = "cola",
                name = "Cola",
                webhookUrl = server.url("/webhook").toString()
            )

            val result = client.runAutomation(bot, "unknown-automation")
            assertTrue(result is BridgeAutomationResult.Failure)
            assertEquals("HTTP 400", (result as BridgeAutomationResult.Failure).reason)
        } finally {
            server.shutdown()
        }
    }

    @Test
    fun `runAutomation rejects blank automationId without any network call`() = runTest {
        val server = MockWebServer()
        server.start()
        try {
            val client = BridgeClient()
            val bot = BotConfig(
                id = "cola",
                name = "Cola",
                webhookUrl = server.url("/webhook").toString()
            )

            val result = client.runAutomation(bot, "   ")
            assertTrue(result is BridgeAutomationResult.Failure)
            assertEquals(0, server.requestCount)
        } finally {
            server.shutdown()
        }
    }

    @Test
    fun `runAutomation returns DemoMode when webhookUrl is blank`() = runTest {
        val client = BridgeClient()
        val bot = BotConfig(id = "cola", name = "Cola", webhookUrl = "")

        val result = client.runAutomation(bot, "deploy")
        assertEquals(BridgeAutomationResult.DemoMode, result)
    }

    // --- fetchClientConfig -----------------------------------------------------

    @Test
    fun `fetchClientConfig parses 200 response and normalizes the config`() = runTest {
        val server = MockWebServer()
        server.enqueue(
            MockResponse().setResponseCode(200).setBody(
                """
                {
                  "ok": true,
                  "config": {
                    "ntfyBaseUrl": " https://ntfy.vps.example ",
                    "ntfyTopic": " topic-x ",
                    "ntfyToken": "",
                    "bots": [
                      {
                        "id": " cola ",
                        "name": " Cola ",
                        "webhookUrl": " https://bridge.example/webhook ",
                        "webhookToken": " tok_123 ",
                        "quickReplies": ["  Status?  ", "Status?", "", "  Cek PR  "]
                      }
                    ]
                  }
                }
                """.trimIndent()
            )
        )
        server.start()
        try {
            val client = BridgeClient()
            val bot = BotConfig(
                id = "cola",
                name = "Cola",
                webhookUrl = server.url("/webhook").toString(),
                webhookToken = "bridge_tok"
            )

            val result = client.fetchClientConfig(bot)
            assertTrue(result is BridgeConfigSyncResult.Success)
            val config = (result as BridgeConfigSyncResult.Success).config
            assertEquals("https://ntfy.vps.example", config.ntfyBaseUrl)
            assertEquals("topic-x", config.ntfyTopic)
            assertEquals("", config.ntfyToken)
            val syncedBot = config.bots.single()
            assertEquals("cola", syncedBot.id)
            assertEquals("Cola", syncedBot.name)
            assertEquals("https://bridge.example/webhook", syncedBot.webhookUrl)
            assertEquals("tok_123", syncedBot.webhookToken)
            // normalization: trim, dedupe, drop blanks
            assertEquals(listOf("Status?", "Cek PR"), syncedBot.quickReplies)

            val recorded = server.takeRequest()
            assertEquals("GET", recorded.method)
            assertEquals("/client-config", recorded.path)
            assertEquals("Bearer bridge_tok", recorded.getHeader("Authorization"))
            assertEquals("orca-wear/1.2", recorded.getHeader("User-Agent"))
        } finally {
            server.shutdown()
        }
    }

    @Test
    fun `fetchClientConfig returns Failure on 401`() = runTest {
        val server = MockWebServer()
        server.enqueue(MockResponse().setResponseCode(401).setBody("Unauthorized"))
        server.start()
        try {
            val client = BridgeClient()
            val bot = BotConfig(
                id = "cola",
                name = "Cola",
                webhookUrl = server.url("/webhook").toString(),
                webhookToken = "bad-tok"
            )

            val result = client.fetchClientConfig(bot)
            assertTrue(result is BridgeConfigSyncResult.Failure)
            assertEquals("HTTP 401", (result as BridgeConfigSyncResult.Failure).reason)
        } finally {
            server.shutdown()
        }
    }

    @Test
    fun `fetchStatus returns Failure on malformed 200 JSON or ok false`() = runTest {
        val server = MockWebServer()
        server.enqueue(MockResponse().setResponseCode(200).setBody("<html>not json</html>"))
        server.enqueue(MockResponse().setResponseCode(200).setBody("""{"ok":false}"""))
        server.start()
        try {
            val client = BridgeClient()
            val bot = BotConfig(
                id = "cola",
                name = "Cola",
                webhookUrl = server.url("/webhook").toString()
            )

            val malformed = client.fetchStatus(bot)
            assertTrue(malformed is BridgeStatusResult.Failure)

            val notOk = client.fetchStatus(bot)
            assertTrue(notOk is BridgeStatusResult.Failure)
        } finally {
            server.shutdown()
        }
    }

    @Test
    fun `fetchClientConfig returns Failure when 200 body has no config or ok false`() = runTest {
        val server = MockWebServer()
        server.enqueue(MockResponse().setResponseCode(200).setBody("""{"ok":true}"""))
        server.enqueue(MockResponse().setResponseCode(200).setBody("""{"ok":false,"config":{"ntfyTopic":"x"}}"""))
        server.start()
        try {
            val client = BridgeClient()
            val bot = BotConfig(
                id = "cola",
                name = "Cola",
                webhookUrl = server.url("/webhook").toString()
            )

            assertTrue(client.fetchClientConfig(bot) is BridgeConfigSyncResult.Failure)
            assertTrue(client.fetchClientConfig(bot) is BridgeConfigSyncResult.Failure)
        } finally {
            server.shutdown()
        }
    }

    @Test
    fun `fetchClientConfig tracks explicit quickReplies and accentHex keys`() = runTest {
        val server = MockWebServer()
        server.enqueue(
            MockResponse().setResponseCode(200).setBody(
                """
                {
                  "ok": true,
                  "config": {
                    "bots": [
                      {"id": "cola", "name": "Cola", "accentHex": "#AABBCC", "quickReplies": []},
                      {"id": "betmen", "name": "Betmen", "accentHex": ""}
                    ]
                  }
                }
                """.trimIndent()
            )
        )
        server.enqueue(
            MockResponse().setResponseCode(200).setBody(
                """{"ok": true, "config": {"ntfyBaseUrl": "   ", "bots": []}}"""
            )
        )
        server.enqueue(
            MockResponse().setResponseCode(200).setBody(
                """{"ok": true, "config": {"ntfyBaseUrl": "https://ntfy.vps.example", "bots": []}}"""
            )
        )
        server.start()
        try {
            val client = BridgeClient()
            val bot = BotConfig(id = "cola", name = "Cola", webhookUrl = server.url("/webhook").toString())

            val result = client.fetchClientConfig(bot) as BridgeConfigSyncResult.Success
            assertEquals(setOf("cola"), result.explicitQuickReplyBotIds)
            assertEquals(setOf("cola"), result.explicitAccentBotIds)
            assertEquals(false, result.explicitNtfyBaseUrl)

            val blankUrlResult = client.fetchClientConfig(bot) as BridgeConfigSyncResult.Success
            assertEquals(false, blankUrlResult.explicitNtfyBaseUrl)

            val explicitUrlResult = client.fetchClientConfig(bot) as BridgeConfigSyncResult.Success
            assertEquals(true, explicitUrlResult.explicitNtfyBaseUrl)
        } finally {
            server.shutdown()
        }
    }

    @Test
    fun `fetchClientConfig returns DemoMode when webhookUrl is blank`() = runTest {
        val client = BridgeClient()
        val bot = BotConfig(id = "cola", name = "Cola", webhookUrl = "")

        val result = client.fetchClientConfig(bot)
        assertEquals(BridgeConfigSyncResult.DemoMode, result)
    }

    @Test
    fun `fetchClientConfig parses group bot fields and tracks explicitGroupBotIds`() = runTest {
        val server = MockWebServer()
        server.enqueue(
            MockResponse().setResponseCode(200).setBody(
                """
                {
                  "ok": true,
                  "config": {
                    "ntfyBaseUrl": "https://ntfy.example",
                    "ntfyTopic": "topic-group",
                    "bots": [
                      {
                        "id": "cola",
                        "name": "Cola",
                        "accentHex": "#38BDF8"
                      },
                      {
                        "id": "assembit",
                        "name": "Assembit",
                        "accentColor": "#A78BFA",
                        "isGroup": true,
                        "defaultMember": "tiko",
                        "members": [
                          {"id": "tiko", "name": "Tiko", "accentColor": "#38BDF8"},
                          {"id": "pixa", "name": "Pixa", "accentColor": "#F472B6"}
                        ]
                      }
                    ]
                  }
                }
                """.trimIndent()
            )
        )
        server.start()
        try {
            val client = BridgeClient()
            val bot = BotConfig(id = "assembit", name = "Assembit", webhookUrl = server.url("/webhook").toString())

            val result = client.fetchClientConfig(bot) as BridgeConfigSyncResult.Success
            assertEquals(setOf("assembit"), result.explicitGroupBotIds)
            assertEquals(setOf("cola", "assembit"), result.explicitAccentBotIds)

            val group = result.config.bots.first { it.id == "assembit" }
            assertTrue(group.isGroup)
            assertEquals("#A78BFA", group.accentHex)
            assertEquals("tiko", group.defaultMember)
            assertEquals(listOf("tiko", "pixa"), group.members.map { it.id })
            assertEquals(listOf("#38BDF8", "#F472B6"), group.members.map { it.accentColor })
        } finally {
            server.shutdown()
        }
    }
}
