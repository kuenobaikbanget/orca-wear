package dev.kueno.orcawear

import dev.kueno.orcawear.data.ConfigLoader
import dev.kueno.orcawear.data.ConfigSource
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayInputStream
import java.io.File

class ConfigLoaderTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun `prefers external bots local json over bundled assets`() {
        val externalFile = File(tempFolder.root, "bots.local.json").apply {
            writeText(
                """
                {
                  "ntfyBaseUrl": "https://ntfy.example.com/",
                  "ntfyTopic": "external-topic",
                  "ntfyToken": "secret-token",
                  "bots": [
                    { "id": "cola", "name": "Cola Ext", "host": "Local", "accentHex": "#38BDF8", "webhookUrl": "https://hook.ext/cola" }
                  ]
                }
                """.trimIndent()
            )
        }

        val assetLocal = """{"ntfyTopic":"asset-local","bots":[{"id":"cola","name":"Cola Asset"}]}"""
        val assetExample = """{"ntfyTopic":"","bots":[{"id":"cola","name":"Cola Example"}]}"""

        val loaded = ConfigLoader.loadFromSources(
            externalFile = externalFile,
            openAsset = { name ->
                when (name) {
                    ConfigLoader.LOCAL_CONFIG_FILENAME -> ByteArrayInputStream(assetLocal.toByteArray())
                    ConfigLoader.EXAMPLE_CONFIG_FILENAME -> ByteArrayInputStream(assetExample.toByteArray())
                    else -> null
                }
            }
        )

        assertEquals(ConfigSource.EXTERNAL_LOCAL, loaded.source)
        assertEquals("external-topic", loaded.config.ntfyTopic)
        assertEquals("secret-token", loaded.config.ntfyToken)
        assertEquals("Cola Ext", loaded.config.bots.single().name)
        assertEquals("https://hook.ext/cola", loaded.config.bots.single().webhookUrl)
    }

    @Test
    fun `falls back to bundled local asset when external file is missing or malformed`() {
        val malformedExternal = File(tempFolder.root, "bots.local.json").apply {
            writeText("{ invalid json")
        }
        val assetLocal = """
            {
              "ntfyBaseUrl": "https://ntfy.sh",
              "ntfyTopic": "bundled-topic",
              "bots": [
                { "id": "betmen", "name": "Betmen", "host": "VPS Dev", "accentHex": "#FBBF24", "webhookUrl": "https://hook.dev/betmen" }
              ]
            }
        """.trimIndent()

        val loaded = ConfigLoader.loadFromSources(
            externalFile = malformedExternal,
            openAsset = { name ->
                if (name == ConfigLoader.LOCAL_CONFIG_FILENAME) {
                    ByteArrayInputStream(assetLocal.toByteArray())
                } else {
                    null
                }
            }
        )

        assertEquals(ConfigSource.ASSET_LOCAL, loaded.source)
        assertEquals("bundled-topic", loaded.config.ntfyTopic)
        assertEquals("betmen", loaded.config.bots.single().id)
    }

    @Test
    fun `falls back to bundled example asset when no local files exist`() {
        val assetExample = """
            {
              "ntfyBaseUrl": "https://ntfy.sh",
              "ntfyTopic": "",
              "ntfyToken": "",
              "bots": [
                { "id": "cola", "name": "Cola", "host": "Local PC", "accentHex": "#38BDF8", "webhookUrl": "" },
                { "id": "betmen", "name": "Betmen", "host": "VPS Dev", "accentHex": "#FBBF24", "webhookUrl": "" },
                { "id": "cimol", "name": "Cimol", "host": "VPS Tencent", "accentHex": "#34D399", "webhookUrl": "" }
              ]
            }
        """.trimIndent()

        val loaded = ConfigLoader.loadFromSources(
            externalFile = File(tempFolder.root, "does-not-exist.json"),
            openAsset = { name ->
                if (name == ConfigLoader.EXAMPLE_CONFIG_FILENAME) {
                    ByteArrayInputStream(assetExample.toByteArray())
                } else {
                    null
                }
            }
        )

        assertEquals(ConfigSource.ASSET_EXAMPLE, loaded.source)
        assertEquals(3, loaded.config.bots.size)
        assertEquals(listOf("cola", "betmen", "cimol"), loaded.config.bots.map { it.id })
    }

    @Test
    fun `falls back to builtin default bots when all sources fail`() {
        val loaded = ConfigLoader.loadFromSources(
            externalFile = null,
            openAsset = { null }
        )

        assertEquals(ConfigSource.BUILTIN_FALLBACK, loaded.source)
        assertTrue(loaded.config.bots.size == 3)
        assertEquals("https://ntfy.sh", loaded.config.ntfyBaseUrl)
    }

    @Test
    fun `parses and trims webhookToken per bot`() {
        val config = ConfigLoader.parseConfig(
            """
            {
              "bots": [
                { "id": "cola", "name": "Cola", "webhookUrl": "https://hook/cola", "webhookToken": "  tok_abc_123  " }
              ]
            }
            """.trimIndent()
        )

        assertEquals("tok_abc_123", config.bots.single().webhookToken)
    }

    @Test
    fun `defaults webhookToken to empty when missing from config`() {
        val config = ConfigLoader.parseConfig(
            """{"bots":[{"id":"cola","name":"Cola","webhookUrl":"https://hook/cola"}]}"""
        )

        assertEquals("", config.bots.single().webhookToken)
    }

    @Test
    fun `configFingerprint is stable for an unchanged file and changes when it is rewritten`() {
        val file = File(tempFolder.root, "bots.local.json").apply {
            writeText("""{"bots":[{"id":"cola","name":"Cola"}]}""")
        }

        val first = ConfigLoader.configFingerprint(file)
        val second = ConfigLoader.configFingerprint(file)
        assertEquals("unchanged file must produce an identical fingerprint", first, second)

        // Rewrite with different content (different length) and a bumped mtime.
        file.writeText("""{"bots":[{"id":"cola","name":"Cola"},{"id":"betmen","name":"Betmen"}]}""")
        file.setLastModified(file.lastModified() + 5_000L)

        val third = ConfigLoader.configFingerprint(file)
        assertTrue("rewritten file must change the fingerprint", first != third)
    }

    @Test
    fun `configFingerprint returns none for null or missing files`() {
        assertEquals("none", ConfigLoader.configFingerprint(null))
        assertEquals("none", ConfigLoader.configFingerprint(File(tempFolder.root, "missing.json")))
    }

    @Test
    fun `quickReplies default to empty list when missing from config`() {
        val config = ConfigLoader.parseConfig(
            """{"bots":[{"id":"cola","name":"Cola","webhookUrl":"https://hook/cola"}]}"""
        )

        assertEquals(emptyList<String>(), config.bots.single().quickReplies)
    }

    @Test
    fun `normalizes quick replies trimming blanks deduping truncating to 32 and capping at 6`() {
        val long = "y".repeat(40)
        val config = ConfigLoader.parseConfig(
            """
            {
              "bots": [
                {
                  "id": "cola",
                  "name": "Cola",
                  "quickReplies": [
                    "  Status?  ",
                    "",
                    "   ",
                    "Status?",
                    "  $long  ",
                    "Cek PR",
                    "Lanjut",
                    "Extra 1",
                    "Extra 2"
                  ]
                }
              ]
            }
            """.trimIndent()
        )

        assertEquals(
            listOf("Status?", "y".repeat(32), "Cek PR", "Lanjut", "Extra 1", "Extra 2"),
            config.bots.single().quickReplies
        )
    }

    @Test
    fun `normalizeQuickReplies handles empty and all-blank input`() {
        assertEquals(emptyList<String>(), ConfigLoader.normalizeQuickReplies(emptyList()))
        assertEquals(emptyList<String>(), ConfigLoader.normalizeQuickReplies(listOf(" ", "", "   ")))
        assertEquals(
            listOf("A", "B"),
            ConfigLoader.normalizeQuickReplies(listOf("A", "A", " B ", "B"))
        )
    }
}
