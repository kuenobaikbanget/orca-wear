package dev.kueno.orcawear

import dev.kueno.orcawear.data.ConfigLoader
import dev.kueno.orcawear.data.ConfigSource
import dev.kueno.orcawear.model.AppConfig
import dev.kueno.orcawear.model.BotConfig
import dev.kueno.orcawear.model.GroupMember
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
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

    @Test
    fun `mergeSyncedConfig preserves ntfy fields and bots when synced payload is blank`() {
        val current = AppConfig(
            ntfyBaseUrl = "https://ntfy.vps.example",
            ntfyTopic = "topic-current",
            ntfyToken = "watch-ro-token",
            bots = listOf(
                BotConfig(
                    id = "cola",
                    name = "Cola",
                    webhookUrl = "https://bridge.example/webhook",
                    webhookToken = "web-tok"
                )
            )
        )
        // Bridge intentionally omits ntfyToken; blank fields must never clobber current values.
        val synced = AppConfig(ntfyBaseUrl = "", ntfyTopic = "  ", ntfyToken = "", bots = emptyList())

        val merged = ConfigLoader.mergeSyncedConfig(current, synced)

        assertEquals("https://ntfy.vps.example", merged.ntfyBaseUrl)
        assertEquals("topic-current", merged.ntfyTopic)
        assertEquals("watch-ro-token", merged.ntfyToken)
        assertEquals(current.bots, merged.bots)
    }

    @Test
    fun `mergeSyncedConfig overrides ntfy fields when synced provides non-blank values`() {
        val current = AppConfig(
            ntfyBaseUrl = "https://ntfy.sh",
            ntfyTopic = "old-topic",
            ntfyToken = "old-tok",
            bots = emptyList()
        )
        val synced = AppConfig(
            ntfyBaseUrl = "https://ntfy.vps.example",
            ntfyTopic = "new-topic",
            ntfyToken = "new-tok",
            bots = emptyList()
        )

        val merged = ConfigLoader.mergeSyncedConfig(current, synced)

        assertEquals("https://ntfy.vps.example", merged.ntfyBaseUrl)
        assertEquals("new-topic", merged.ntfyTopic)
        assertEquals("new-tok", merged.ntfyToken)
    }

    @Test
    fun `mergeSyncedConfig preserves per-bot webhookUrl and webhookToken when blank in synced`() {
        val current = AppConfig(
            bots = listOf(
                BotConfig(
                    id = "cola",
                    name = "Cola",
                    webhookUrl = "https://old.example/webhook",
                    webhookToken = "old-webhook-tok",
                    quickReplies = listOf("Old")
                )
            )
        )
        // Case-insensitive id match; synced bot omits webhook credentials -> keep existing.
        val synced = AppConfig(
            bots = listOf(
                BotConfig(
                    id = "COLA",
                    name = "Cola Renamed",
                    webhookUrl = "",
                    webhookToken = "",
                    quickReplies = emptyList()
                )
            )
        )

        val merged = ConfigLoader.mergeSyncedConfig(current, synced)

        val bot = merged.bots.single()
        assertEquals("Cola Renamed", bot.name)
        assertEquals("https://old.example/webhook", bot.webhookUrl)
        assertEquals("old-webhook-tok", bot.webhookToken)
        // An explicitly synced empty quickReplies list clears the old ones.
        assertEquals(emptyList<String>(), bot.quickReplies)
    }

    @Test
    fun `mergeSyncedConfig applies synced webhook credentials quick replies and new bots`() {
        val current = AppConfig(
            bots = listOf(
                BotConfig(
                    id = "cola",
                    name = "Cola",
                    webhookUrl = "https://old.example/webhook",
                    webhookToken = "old-tok"
                )
            )
        )
        val synced = AppConfig(
            bots = listOf(
                BotConfig(
                    id = "cola",
                    name = "Cola",
                    webhookUrl = "https://new.example/webhook",
                    webhookToken = "new-tok",
                    quickReplies = listOf("Hi", "Status?")
                ),
                BotConfig(id = "betmen", name = "Betmen", webhookUrl = "https://b.example/webhook")
            )
        )

        val merged = ConfigLoader.mergeSyncedConfig(current, synced)

        assertEquals(2, merged.bots.size)
        assertEquals("https://new.example/webhook", merged.bots[0].webhookUrl)
        assertEquals("new-tok", merged.bots[0].webhookToken)
        assertEquals(listOf("Hi", "Status?"), merged.bots[0].quickReplies)
        assertEquals("betmen", merged.bots[1].id)
        assertEquals("https://b.example/webhook", merged.bots[1].webhookUrl)
    }

    @Test
    fun `mergeSyncedConfig normalizes synced bot fields`() {
        val current = AppConfig(bots = emptyList())
        val synced = AppConfig(
            ntfyBaseUrl = "   ",
            bots = listOf(
                BotConfig(
                    id = "  cola  ",
                    name = "  Cola  ",
                    accentHex = " ",
                    quickReplies = listOf("  X  ", "X", "   ", "Y".repeat(40))
                )
            )
        )

        val merged = ConfigLoader.mergeSyncedConfig(current, synced)

        // Blank synced baseUrl keeps the current one (the default ntfy.sh here).
        assertEquals(current.ntfyBaseUrl, merged.ntfyBaseUrl)
        val bot = merged.bots.single()
        assertEquals("cola", bot.id)
        assertEquals("Cola", bot.name)
        assertEquals("#38BDF8", bot.accentHex)
        assertEquals(listOf("X", "Y".repeat(32)), bot.quickReplies)
    }

    @Test
    fun `saveConfigToFile writes atomically creates parent dirs and round-trips through loadFromSources`() {
        val file = File(tempFolder.root, "nested/bots.local.json")
        val config = AppConfig(
            ntfyBaseUrl = "https://ntfy.vps.example",
            ntfyTopic = "topic-x",
            ntfyToken = "tok-x",
            bots = listOf(
                BotConfig(
                    id = "cola",
                    name = "Cola",
                    webhookUrl = "https://bridge.example/webhook",
                    webhookToken = "wt",
                    quickReplies = listOf("A")
                )
            )
        )

        assertTrue(ConfigLoader.saveConfigToFile(file, config))
        assertTrue(file.isFile)
        assertFalse("tmp file must be renamed away", File(tempFolder.root, "nested/bots.local.json.tmp").exists())

        val loaded = ConfigLoader.loadFromSources(externalFile = file, openAsset = { null })
        assertEquals(ConfigSource.EXTERNAL_LOCAL, loaded.source)
        assertEquals(config, loaded.config)
    }

    @Test
    fun `mergeSyncedConfig preserves host accentHex and omitted quickReplies`() {
        val current = AppConfig(
            bots = listOf(
                BotConfig(
                    id = "betmen",
                    name = "Betmen",
                    host = "VPS Dev",
                    accentHex = "#FBBF24",
                    webhookUrl = "https://b.example/webhook",
                    webhookToken = "b-tok",
                    quickReplies = listOf("Status?")
                ),
                BotConfig(
                    id = "cola",
                    name = "Cola",
                    host = "Local PC",
                    accentHex = "#38BDF8",
                    quickReplies = listOf("Old")
                )
            )
        )
        val synced = AppConfig(
            bots = listOf(
                BotConfig(id = "betmen", name = "Betmen", host = "", accentHex = "", quickReplies = emptyList()),
                BotConfig(id = "cola", name = "Cola", host = "New PC", accentHex = "#34D399", quickReplies = emptyList())
            )
        )

        val merged = ConfigLoader.mergeSyncedConfig(
            current = current,
            synced = synced,
            explicitQuickReplyBotIds = setOf("cola"),
            explicitAccentBotIds = setOf("cola")
        )

        val betmen = merged.bots[0]
        assertEquals("VPS Dev", betmen.host)
        assertEquals("#FBBF24", betmen.accentHex)
        assertEquals(listOf("Status?"), betmen.quickReplies)

        val cola = merged.bots[1]
        assertEquals("New PC", cola.host)
        assertEquals("#34D399", cola.accentHex)
        assertEquals(emptyList<String>(), cola.quickReplies)
    }

    @Test
    fun `mergeSyncedConfig preserves ntfyBaseUrl when explicitNtfyBaseUrl is false`() {
        val current = AppConfig(ntfyBaseUrl = "https://ntfy.vps.example")
        // Simulates BridgeClient normalizing an omitted/blank ntfyBaseUrl to default ntfy.sh.
        val normalizedSynced = AppConfig(ntfyBaseUrl = "https://ntfy.sh")

        val preserved = ConfigLoader.mergeSyncedConfig(
            current = current,
            synced = normalizedSynced,
            explicitNtfyBaseUrl = false
        )
        assertEquals("https://ntfy.vps.example", preserved.ntfyBaseUrl)

        val overridden = ConfigLoader.mergeSyncedConfig(
            current = current,
            synced = normalizedSynced,
            explicitNtfyBaseUrl = true
        )
        assertEquals("https://ntfy.sh", overridden.ntfyBaseUrl)
    }

    @Test
    fun `saveConfigToFile returns false when the target path is not writable`() {
        val blocker = File(tempFolder.root, "blocker")
        blocker.writeText("i am a file, not a directory")
        val target = File(blocker, "bots.local.json")

        assertFalse(ConfigLoader.saveConfigToFile(target, AppConfig()))
    }

    @Test
    fun `parses and normalizes group bot json with members and defaultMember`() {
        val config = ConfigLoader.parseConfig(
            """
            {
              "ntfyBaseUrl": "https://ntfy.example",
              "ntfyTopic": "my-topic",
              "bots": [
                {
                  "id": "cola",
                  "name": "Cola"
                },
                {
                  "id": " assembit ",
                  "name": " Assembit ",
                  "accentColor": "#A78BFA",
                  "isGroup": true,
                  "defaultMember": " tiko ",
                  "members": [
                    { "id": " tiko ", "name": " Tiko ", "accentColor": " #38BDF8 " },
                    { "id": "pixa", "name": "Pixa", "accentHex": "#F472B6" },
                    { "id": "TIKO", "name": "Duplicate Tiko" },
                    { "id": "  ", "name": "Blank ID" }
                  ]
                }
              ]
            }
            """.trimIndent()
        )

        val cola = config.bots[0]
        assertFalse(cola.isGroup)
        assertTrue(cola.members.isEmpty())
        assertNull(cola.defaultMember)

        val group = config.bots[1]
        assertEquals("assembit", group.id)
        assertEquals("Assembit", group.name)
        assertEquals("#A78BFA", group.accentHex)
        assertTrue(group.isGroup)
        assertEquals("tiko", group.defaultMember)
        assertEquals(
            listOf(
                GroupMember(id = "tiko", name = "Tiko", accentColor = "#38BDF8"),
                GroupMember(id = "pixa", name = "Pixa", accentColor = "#F472B6")
            ),
            group.members
        )
    }

    @Test
    fun `mergeSyncedConfig applies group metadata and preserves it when omitted by older bridge`() {
        val currentGroup = BotConfig(
            id = "assembit",
            name = "Assembit",
            webhookUrl = "https://bridge.example/webhook",
            webhookToken = "tok",
            isGroup = true,
            members = listOf(GroupMember("tiko", "Tiko", "#38BDF8")),
            defaultMember = "tiko"
        )
        val current = AppConfig(bots = listOf(currentGroup))

        // Older bridge omits isGroup/members -> preserve existing group config.
        val fromOlderBridge = AppConfig(
            bots = listOf(BotConfig(id = "assembit", name = "Assembit"))
        )
        val preserved = ConfigLoader.mergeSyncedConfig(
            current = current,
            synced = fromOlderBridge,
            explicitGroupBotIds = emptySet()
        )
        assertTrue(preserved.bots.single().isGroup)
        assertEquals(currentGroup.members, preserved.bots.single().members)
        assertEquals("tiko", preserved.bots.single().defaultMember)

        // Newer bridge adds Pixa -> updates members cleanly.
        val fromNewerBridge = AppConfig(
            bots = listOf(
                BotConfig(
                    id = "assembit",
                    name = "Assembit",
                    isGroup = true,
                    members = listOf(
                        GroupMember("tiko", "Tiko", "#38BDF8"),
                        GroupMember("pixa", "Pixa", "#F472B6")
                    ),
                    defaultMember = "pixa"
                )
            )
        )
        val updated = ConfigLoader.mergeSyncedConfig(
            current = current,
            synced = fromNewerBridge,
            explicitGroupBotIds = setOf("assembit")
        )
        val mergedGroup = updated.bots.single()
        assertTrue(mergedGroup.isGroup)
        assertEquals(2, mergedGroup.members.size)
        assertEquals("pixa", mergedGroup.defaultMember)
        assertEquals("https://bridge.example/webhook", mergedGroup.webhookUrl)
        assertEquals("tok", mergedGroup.webhookToken)
    }

    @Test
    fun `saveConfigToFile round-trips group bots cleanly`() {
        val file = File(tempFolder.root, "group-bots.local.json")
        val config = AppConfig(
            ntfyTopic = "topic-g",
            bots = listOf(
                BotConfig(
                    id = "assembit",
                    name = "Assembit",
                    isGroup = true,
                    members = listOf(
                        GroupMember("tiko", "Tiko", "#38BDF8"),
                        GroupMember("pixa", "Pixa", "#F472B6")
                    ),
                    defaultMember = "tiko"
                )
            )
        )
        assertTrue(ConfigLoader.saveConfigToFile(file, config))
        val loaded = ConfigLoader.loadFromSources(externalFile = file, openAsset = { null })
        assertEquals(config, loaded.config)
    }
}
