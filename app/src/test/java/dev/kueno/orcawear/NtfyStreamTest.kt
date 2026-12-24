package dev.kueno.orcawear

import dev.kueno.orcawear.model.BotConfig
import dev.kueno.orcawear.model.NtfyAttachment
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
}
