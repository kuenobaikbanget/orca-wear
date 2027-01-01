package dev.kueno.orcawear

import dev.kueno.orcawear.model.ActionStyle
import dev.kueno.orcawear.model.BotConfig
import dev.kueno.orcawear.model.ChatAction
import dev.kueno.orcawear.model.GroupMember
import dev.kueno.orcawear.model.NtfyAction
import dev.kueno.orcawear.model.NtfyAttachment
import dev.kueno.orcawear.model.NtfyEvent
import dev.kueno.orcawear.network.NtfyStreamClient
import dev.kueno.orcawear.network.NtfyStreamParser
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.test.runTest
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.TimeUnit

class NtfyStreamTest {

    private val bots = listOf(
        BotConfig(id = "cola", name = "Cola", host = "Local PC"),
        BotConfig(id = "betmen", name = "Betmen", host = "VPS Dev"),
        BotConfig(id = "cimol", name = "Cimol", host = "VPS Tencent")
    )

    @Test
    fun `builds expected ntfy stream url`() {
        assertEquals(
            "https://ntfy.sh/orca-demo/json?since=24h",
            NtfyStreamParser.buildStreamUrl("https://ntfy.sh/", "/orca-demo/")
        )
    }

    @Test
    fun `builds stream url with custom since cursor`() {
        assertEquals(
            "https://ntfy.sh/orca-demo/json?since=1700000010",
            NtfyStreamParser.buildStreamUrl("https://ntfy.sh", "orca-demo", since = "1700000010")
        )
        assertEquals(
            "https://ntfy.sh/orca-demo/json?since=24h",
            NtfyStreamParser.buildStreamUrl("https://ntfy.sh", "orca-demo", since = "  ")
        )
    }

    @Test
    fun `parses message events and ignores open keepalive or invalid lines`() {
        val openLine = """{"id":"1","time":1700000000,"event":"open","topic":"mytopic"}"""
        val keepaliveLine = """{"id":"2","time":1700000005,"event":"keepalive","topic":"mytopic"}"""
        val messageLine = """{"id":"abc123","time":1700000010,"event":"message","topic":"mytopic","title":"Cola","message":"Build hijau!"}"""

        assertNull(NtfyStreamParser.parseLine(""))
        assertNull(NtfyStreamParser.parseLine("not-json"))
        assertNull(NtfyStreamParser.parseLine(openLine))
        assertNull(NtfyStreamParser.parseLine(keepaliveLine))

        val parsed = NtfyStreamParser.parseLine(messageLine)
        assertNotNull(parsed)
        assertEquals("abc123", parsed!!.id)
        assertEquals("Cola", parsed.title)
        assertEquals("Build hijau!", parsed.message)
    }

    @Test
    fun `parses image-only attachment events with missing or blank message`() {
        val missingMessage = """{"id":"a1","time":1700000010,"event":"message","topic":"mytopic","attachment":{"name":"photo.png","type":"image/png","size":1234,"url":"https://ntfy.sh/file/photo.png"}}"""
        val parsed = NtfyStreamParser.parseLine(missingMessage)
        assertNotNull(parsed)
        assertEquals("a1", parsed!!.id)
        assertNull(parsed.message)
        assertNotNull(parsed.attachment)
        assertEquals("photo.png", parsed.attachment!!.name)
        assertEquals("image/png", parsed.attachment!!.type)
        assertEquals("https://ntfy.sh/file/photo.png", parsed.attachment!!.url)
        assertEquals(1234L, parsed.attachment!!.size)

        val blankMessage = """{"id":"a2","time":1700000011,"event":"message","topic":"mytopic","message":"   ","attachment":{"name":"photo.png","type":"image/png","url":"https://ntfy.sh/file/photo.png"}}"""
        assertNotNull(NtfyStreamParser.parseLine(blankMessage))
    }

    @Test
    fun `parses text plus image attachment events`() {
        val line = """{"id":"b1","time":1700000010,"event":"message","topic":"mytopic","title":"Cola","message":"Lihat foto ini","attachment":{"name":"photo.jpg","type":"image/jpeg","size":999,"url":"https://ntfy.sh/file/photo.jpg"}}"""
        val parsed = NtfyStreamParser.parseLine(line)
        assertNotNull(parsed)
        assertEquals("Lihat foto ini", parsed!!.message)
        assertEquals("Cola", parsed.title)
        assertEquals("photo.jpg", parsed.attachment?.name)
        assertEquals("https://ntfy.sh/file/photo.jpg", parsed.attachment?.url)
    }

    @Test
    fun `parses non-image file attachment events`() {
        val line = """{"id":"c1","time":1700000010,"event":"message","topic":"mytopic","attachment":{"name":"report.pdf","type":"application/pdf","size":4096,"url":"https://ntfy.sh/file/report.pdf"}}"""
        val parsed = NtfyStreamParser.parseLine(line)
        assertNotNull(parsed)
        assertEquals("report.pdf", parsed!!.attachment?.name)
        assertEquals("application/pdf", parsed.attachment?.type)
        assertFalse(NtfyStreamParser.isImageAttachment(parsed.attachment))
    }

    @Test
    fun `drops message events with neither message nor attachment url`() {
        val noContent = """{"id":"d1","time":1700000010,"event":"message","topic":"mytopic"}"""
        assertNull(NtfyStreamParser.parseLine(noContent))

        val blankBoth = """{"id":"d2","time":1700000010,"event":"message","topic":"mytopic","message":"  ","attachment":{"name":"x.png","type":"image/png","url":""}}"""
        assertNull(NtfyStreamParser.parseLine(blankBoth))
    }

    @Test
    fun `isImageAttachment detects images by mime type or file extension`() {
        assertFalse(NtfyStreamParser.isImageAttachment(null))
        assertFalse(NtfyStreamParser.isImageAttachment(NtfyAttachment()))

        // MIME type checks (case-insensitive).
        assertTrue(NtfyStreamParser.isImageAttachment(NtfyAttachment(type = "image/png")))
        assertTrue(NtfyStreamParser.isImageAttachment(NtfyAttachment(type = "IMAGE/JPEG")))
        assertTrue(NtfyStreamParser.isImageAttachment(NtfyAttachment(type = "image/webp")))

        // Extension checks on name (case-insensitive).
        assertTrue(NtfyStreamParser.isImageAttachment(NtfyAttachment(name = "photo.PNG")))
        assertTrue(NtfyStreamParser.isImageAttachment(NtfyAttachment(name = "scan.jpeg")))
        assertTrue(NtfyStreamParser.isImageAttachment(NtfyAttachment(name = "anim.gif")))

        // Extension checks on URL, ignoring query strings and fragments.
        assertTrue(NtfyStreamParser.isImageAttachment(NtfyAttachment(url = "https://ntfy.sh/file/pic.webp?size=2")))
        assertTrue(NtfyStreamParser.isImageAttachment(NtfyAttachment(url = "https://ntfy.sh/file/pic.jpg#frag")))

        // Non-image files stay false even with plausible names.
        assertFalse(NtfyStreamParser.isImageAttachment(NtfyAttachment(name = "report.pdf", type = "application/pdf", url = "https://ntfy.sh/file/report.pdf")))
        assertFalse(NtfyStreamParser.isImageAttachment(NtfyAttachment(name = "notes.txt", url = "https://ntfy.sh/file/notes.txt")))
        assertFalse(NtfyStreamParser.isImageAttachment(NtfyAttachment(type = "video/mp4", url = "https://ntfy.sh/file/clip.mp4")))
    }

    @Test
    fun `routes incoming title case-insensitively to matching bot or falls back to active bot`() {
        assertEquals("cola", NtfyStreamParser.resolveTargetBotId("cola", bots, "betmen"))
        assertEquals("betmen", NtfyStreamParser.resolveTargetBotId("BETMEN", bots, "cola"))
        assertEquals("cimol", NtfyStreamParser.resolveTargetBotId("[Cimol] Deploy OK", bots, "cola"))
        assertEquals("betmen", NtfyStreamParser.resolveTargetBotId("Betmen: PR merged", bots, "cola"))
        assertEquals("cola", NtfyStreamParser.resolveTargetBotId("Unknown System", bots, "cola"))
        assertEquals("cimol", NtfyStreamParser.resolveTargetBotId(null, bots, "cimol"))
    }

    @Test
    fun `streams NDJSON messages with optional bearer token`() = runTest {
        val ndjson = listOf(
            """{"id":"open1","time":1700000000,"event":"open","topic":"orca-watch"}""",
            """{"id":"msg1","time":1700000010,"event":"message","topic":"orca-watch","title":"Cola","message":"Halo dari Cola"}""",
            """{"id":"ka1","time":1700000015,"event":"keepalive","topic":"orca-watch"}""",
            """{"id":"msg2","time":1700000020,"event":"message","topic":"orca-watch","title":"Betmen","message":"PR #42 siap"}"""
        ).joinToString("\n") + "\n"

        val server = MockWebServer()
        server.enqueue(MockResponse().setResponseCode(200).setBody(ndjson))
        server.start()
        try {
            val client = NtfyStreamClient()
            val baseUrl = server.url("/").toString().trimEnd('/')

            val events = client.streamMessages(
                ntfyBaseUrl = baseUrl,
                ntfyTopic = "orca-watch",
                ntfyToken = "tk_test_123"
            ).take(2).toList()

            assertEquals(2, events.size)
            assertEquals("msg1", events[0].id)
            assertEquals("Halo dari Cola", events[0].message)
            assertEquals("msg2", events[1].id)
            assertEquals("Betmen", events[1].title)

            val recorded = server.takeRequest()
            assertEquals("/orca-watch/json?since=24h", recorded.path)
            assertEquals("Bearer tk_test_123", recorded.getHeader("Authorization"))
        } finally {
            server.shutdown()
        }
    }

    @Test
    fun `seeds first request from initial since cursor`() = runTest {
        val ndjson = """{"id":"msg1","time":1700000010,"event":"message","topic":"orca-watch","title":"Cola","message":"Halo"}""" + "\n"

        val server = MockWebServer()
        server.enqueue(MockResponse().setResponseCode(200).setBody(ndjson))
        server.start()
        try {
            val client = NtfyStreamClient()
            val baseUrl = server.url("/").toString().trimEnd('/')

            val events = client.streamMessages(
                ntfyBaseUrl = baseUrl,
                ntfyTopic = "orca-watch",
                initialSinceSec = 1700000005L
            ).take(1).toList()

            assertEquals(1, events.size)
            val recorded = server.takeRequest()
            assertEquals("/orca-watch/json?since=1700000005", recorded.path)
        } finally {
            server.shutdown()
        }
    }

    @Test
    fun `reconnects with last received event time as since cursor`() = runTest {
        val firstBody = """{"id":"msg1","time":1700000010,"event":"message","topic":"orca-watch","title":"Cola","message":"Satu"}""" + "\n"
        val secondBody = """{"id":"msg2","time":1700000020,"event":"message","topic":"orca-watch","title":"Cola","message":"Dua"}""" + "\n"

        val server = MockWebServer()
        server.enqueue(MockResponse().setResponseCode(200).setBody(firstBody))
        server.enqueue(MockResponse().setResponseCode(200).setBody(secondBody))
        server.start()
        try {
            val client = NtfyStreamClient()
            val baseUrl = server.url("/").toString().trimEnd('/')

            val events = client.streamMessages(
                ntfyBaseUrl = baseUrl,
                ntfyTopic = "orca-watch"
            ).take(2).toList()

            assertEquals(2, events.size)
            assertEquals("msg1", events[0].id)
            assertEquals("msg2", events[1].id)

            val firstRequest = server.takeRequest()
            assertEquals("/orca-watch/json?since=24h", firstRequest.path)

            val secondRequest = server.takeRequest(10, TimeUnit.SECONDS)
            assertNotNull("expected a reconnect request", secondRequest)
            assertEquals("/orca-watch/json?since=1700000010", secondRequest!!.path)
        } finally {
            server.shutdown()
        }
    }

    @Test
    fun `parses priority tags and actions from ntfy message json`() {
        val line = """{"id":"p1","time":1700000010,"event":"message","topic":"t","title":"Cola","message":"Deploy PR #42?","priority":5,"tags":["approval"],"actions":[{"id":"a1","action":"broadcast","label":"Setuju","extras":{"payload":"approve pr 42","action_id":"approve_42","style":"primary"}},{"id":"a2","action":"broadcast","label":"Tolak","extras":{"payload":"reject pr 42","style":"danger"}}]}"""

        val parsed = NtfyStreamParser.parseLine(line)
        assertNotNull(parsed)
        assertEquals(5, parsed!!.priority)
        assertEquals(listOf("approval"), parsed.tags)
        assertEquals(2, parsed.actions.size)
        assertEquals("Setuju", parsed.actions[0].label)
        assertEquals("approve pr 42", parsed.actions[0].extras["payload"])
        assertEquals("reject pr 42", parsed.actions[1].extras["payload"])
    }

    @Test
    fun `parses message json without priority or actions using defaults`() {
        val parsed = NtfyStreamParser.parseLine(
            """{"id":"p2","time":1700000010,"event":"message","topic":"t","message":"halo"}"""
        )
        assertNotNull(parsed)
        assertEquals(3, parsed!!.priority)
        assertTrue(parsed.actions.isEmpty())
    }

    @Test
    fun `extractChatActions maps broadcast actions with payload id and style`() {
        val event = NtfyEvent(
            id = "e1",
            actions = listOf(
                NtfyAction(
                    id = "a1",
                    action = "broadcast",
                    label = "  Setuju  ",
                    extras = mapOf(
                        "payload" to "approve 42",
                        "action_id" to " ap42 ",
                        "style" to "PRIMARY"
                    )
                ),
                NtfyAction(
                    action = "broadcast",
                    label = "Tolak",
                    extras = mapOf("payload" to "  reject 42  ", "style" to "danger")
                ),
                NtfyAction(action = "broadcast", label = "Buka")
            )
        )

        val actions = NtfyStreamParser.extractChatActions(event)
        assertEquals(3, actions.size)

        assertEquals("ap42", actions[0].id)
        assertEquals("Setuju", actions[0].label)
        assertEquals("approve 42", actions[0].payload)
        assertEquals(ActionStyle.PRIMARY, actions[0].style)

        // Blank ntfy id and no action_id extra -> positional fallback id.
        assertEquals("act_1", actions[1].id)
        assertEquals("reject 42", actions[1].payload)
        assertEquals(ActionStyle.DANGER, actions[1].style)

        // No payload extra -> payload falls back to the label.
        assertEquals("Buka", actions[2].payload)
        assertEquals(ActionStyle.DEFAULT, actions[2].style)
    }

    @Test
    fun `extractChatActions ignores pure view actions and blank labels but keeps view with payload`() {
        val event = NtfyEvent(
            id = "e2",
            actions = listOf(
                NtfyAction(id = "v1", action = "view", label = "Buka di browser", url = "https://example.com"),
                NtfyAction(
                    id = "v2",
                    action = "view",
                    label = "Lihat",
                    url = "https://example.com",
                    extras = mapOf("payload" to "open it")
                ),
                NtfyAction(id = "b1", action = "broadcast", label = "   "),
                NtfyAction(id = "b2", action = "broadcast", label = "OK")
            )
        )

        val actions = NtfyStreamParser.extractChatActions(event)
        assertEquals(2, actions.size)
        assertEquals("Lihat", actions[0].label)
        assertEquals("open it", actions[0].payload)
        assertEquals("b2", actions[1].id)
        assertEquals("OK", actions[1].label)
    }

    @Test
    fun `extractChatActions truncates labels to 24 chars and caps at 3 actions`() {
        val longLabel = "Label nomor satu yang sangat panjang sekali"
        val event = NtfyEvent(
            id = "e3",
            actions = (1..5).map { i ->
                NtfyAction(id = "a$i", action = "broadcast", label = "$longLabel $i")
            }
        )

        val actions = NtfyStreamParser.extractChatActions(event)
        assertEquals(3, actions.size)
        assertEquals("$longLabel 1".take(24), actions[0].label)
        assertTrue(actions.all { it.label.length <= 24 })
    }

    @Test
    fun `isNeedsAttention flags actions high priority and attention tags`() {
        val plain = NtfyEvent(id = "e", message = "halo")
        assertFalse(NtfyStreamParser.isNeedsAttention(plain, emptyList()))
        assertTrue(NtfyStreamParser.isNeedsAttention(plain, listOf(ChatAction("a", "OK", "ok"))))
        assertTrue(NtfyStreamParser.isNeedsAttention(plain.copy(priority = 4), emptyList()))
        assertTrue(NtfyStreamParser.isNeedsAttention(plain.copy(priority = 5), emptyList()))
        assertFalse(NtfyStreamParser.isNeedsAttention(plain.copy(priority = 3), emptyList()))
        assertTrue(NtfyStreamParser.isNeedsAttention(plain.copy(tags = listOf("APPROVAL")), emptyList()))
        assertTrue(NtfyStreamParser.isNeedsAttention(plain.copy(tags = listOf("needs-attention")), emptyList()))
        assertTrue(NtfyStreamParser.isNeedsAttention(plain.copy(tags = listOf("warning")), emptyList()))
        assertTrue(NtfyStreamParser.isNeedsAttention(plain.copy(tags = listOf("Action")), emptyList()))
        assertFalse(NtfyStreamParser.isNeedsAttention(plain.copy(tags = listOf("info")), emptyList()))
    }

    @Test
    fun `extractGroupSenderAndText extracts sender from tag or prefix and strips redundant prefix`() {
        val groupBot = BotConfig(
            id = "assembit",
            name = "Assembit",
            isGroup = true,
            members = listOf(
                GroupMember("tiko", "Tiko", "#38BDF8"),
                GroupMember("pixa", "Pixa", "#F472B6")
            ),
            defaultMember = "tiko"
        )
        val oneToOneBot = BotConfig(id = "cola", name = "Cola")

        // 1. sender:<Name> tag + **Name:** prefix -> strips prefix, keeps clean body
        val tagAndBold = NtfyStreamParser.extractGroupSenderAndText(
            event = NtfyEvent(id = "g1", tags = listOf("sender:Tiko", "ci")),
            rawText = "**Tiko:** Backend siap deploy!",
            bot = groupBot
        )
        assertEquals("Tiko", tagAndBold.senderName)
        assertEquals("Backend siap deploy!", tagAndBold.bodyText)

        // 2. sender:<id> canonicalized to member display name + multi-chunk prefix preserved
        val tagIdMultiChunk = NtfyStreamParser.extractGroupSenderAndText(
            event = NtfyEvent(id = "g2", tags = listOf("sender:pixa")),
            rawText = "**Pixa:** [1/2]\nRender part 1",
            bot = groupBot
        )
        assertEquals("Pixa", tagIdMultiChunk.senderName)
        assertEquals("[1/2]\nRender part 1", tagIdMultiChunk.bodyText)

        // 3. sender:<Name> tag with no body prefix -> preserves body
        val tagOnly = NtfyStreamParser.extractGroupSenderAndText(
            event = NtfyEvent(id = "g3", tags = listOf("sender:Pixa")),
            rawText = "Render selesai!",
            bot = groupBot
        )
        assertEquals("Pixa", tagOnly.senderName)
        assertEquals("Render selesai!", tagOnly.bodyText)

        // 4. No tag, leading **Pixa:** prefix -> extracts sender and strips prefix
        val boldOnly = NtfyStreamParser.extractGroupSenderAndText(
            event = NtfyEvent(id = "g4"),
            rawText = "**Pixa:** Preview sudah diupload",
            bot = groupBot
        )
        assertEquals("Pixa", boldOnly.senderName)
        assertEquals("Preview sudah diupload", boldOnly.bodyText)

        // 5. No tag, plain `Tiko: ...` prefix -> extracts sender and strips prefix
        val plainPrefix = NtfyStreamParser.extractGroupSenderAndText(
            event = NtfyEvent(id = "g5"),
            rawText = "Tiko: Semua test hijau",
            bot = groupBot
        )
        assertEquals("Tiko", plainPrefix.senderName)
        assertEquals("Semua test hijau", plainPrefix.bodyText)

        // 6. URLs and Error: lines are not misidentified as speakers
        val urlBody = NtfyStreamParser.extractGroupSenderAndText(
            event = NtfyEvent(id = "g6"),
            rawText = "https://example.com/status",
            bot = groupBot
        )
        assertNull(urlBody.senderName)
        assertEquals("https://example.com/status", urlBody.bodyText)

        val errorBody = NtfyStreamParser.extractGroupSenderAndText(
            event = NtfyEvent(id = "g7"),
            rawText = "Error: timeout",
            bot = groupBot
        )
        assertNull(errorBody.senderName)
        assertEquals("Error: timeout", errorBody.bodyText)

        // 7. 1-to-1 bot is completely untouched
        val dm = NtfyStreamParser.extractGroupSenderAndText(
            event = NtfyEvent(id = "dm1", tags = listOf("sender:Tiko")),
            rawText = "**Tiko:** Halo",
            bot = oneToOneBot
        )
        assertNull(dm.senderName)
        assertEquals("**Tiko:** Halo", dm.bodyText)
    }

    @Test
    fun `routes group title Assembit to group bot id`() {
        val allBots = bots + BotConfig(
            id = "assembit",
            name = "Assembit",
            isGroup = true,
            members = listOf(GroupMember("tiko", "Tiko"), GroupMember("pixa", "Pixa"))
        )
        assertEquals("assembit", NtfyStreamParser.resolveTargetBotId("Assembit", allBots, "cola"))
        assertEquals("assembit", NtfyStreamParser.resolveTargetBotId("assembit", allBots, "cola"))
    }
}
