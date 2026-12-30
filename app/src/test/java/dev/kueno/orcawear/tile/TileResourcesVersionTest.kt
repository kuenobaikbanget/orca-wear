package dev.kueno.orcawear.tile

import dev.kueno.orcawear.model.BotConfig
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class TileResourcesVersionTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private val botIds = listOf("cola", "betmen", "cimol")

    @Test
    fun `version is deterministic and stable when nothing changes`() {
        val avatarFiles = mapOf(
            "cola" to AvatarFileFingerprint(exists = true, lastModified = 1000L, length = 2000L),
            "betmen" to AvatarFileFingerprint.ABSENT,
            "cimol" to AvatarFileFingerprint.ABSENT
        )
        val bundled = setOf("cola")

        val first = TileResourcesVersion.compute(botIds, avatarFiles, bundled)
        val second = TileResourcesVersion.compute(botIds, avatarFiles, bundled)

        assertEquals("same inputs must produce the same version", first, second)
        assertTrue(first.contains("cola"))
        assertTrue(first.contains("betmen"))
    }

    @Test
    fun `version changes when a runtime avatar file appears`() {
        val withoutAvatar = TileResourcesVersion.compute(
            botIds,
            avatarFiles = emptyMap(),
            bundledAvatarIds = emptySet()
        )
        val withAvatar = TileResourcesVersion.compute(
            botIds,
            avatarFiles = mapOf("betmen" to AvatarFileFingerprint(exists = true, lastModified = 5000L, length = 1234L)),
            bundledAvatarIds = emptySet()
        )

        assertNotEquals("new avatar PNG must change the version", withoutAvatar, withAvatar)
    }

    @Test
    fun `version changes when an avatar file is modified`() {
        val file = File(tempFolder.root, "cola.png").apply { writeText("v1") }
        val before = TileResourcesVersion.compute(
            botIds,
            avatarFiles = mapOf("cola" to AvatarFileFingerprint.of(file)),
            bundledAvatarIds = emptySet()
        )

        // Modify content (length changes) and bump mtime explicitly (coarse mtime
        // granularity on some filesystems must not hide the change).
        file.writeText("v2-with-more-bytes")
        file.setLastModified(file.lastModified() + 10_000L)
        val after = TileResourcesVersion.compute(
            botIds,
            avatarFiles = mapOf("cola" to AvatarFileFingerprint.of(file)),
            bundledAvatarIds = emptySet()
        )

        assertNotEquals("modified avatar PNG must change the version", before, after)
    }

    @Test
    fun `version changes when an avatar file is deleted`() {
        val file = File(tempFolder.root, "cola.png").apply { writeText("v1") }
        val withFile = TileResourcesVersion.compute(
            botIds,
            avatarFiles = mapOf("cola" to AvatarFileFingerprint.of(file)),
            bundledAvatarIds = emptySet()
        )
        file.delete()
        val withoutFile = TileResourcesVersion.compute(
            botIds,
            avatarFiles = mapOf("cola" to AvatarFileFingerprint.of(file)),
            bundledAvatarIds = emptySet()
        )

        assertNotEquals("deleted avatar PNG must change the version", withFile, withoutFile)
    }

    @Test
    fun `version changes when bundled drawable presence changes`() {
        val withoutBundled = TileResourcesVersion.compute(botIds, emptyMap(), emptySet())
        val withBundled = TileResourcesVersion.compute(botIds, emptyMap(), setOf("cola"))

        assertNotEquals("bundled drawable presence must change the version", withoutBundled, withBundled)
    }

    @Test
    fun `version changes when bot ids change`() {
        val first = TileResourcesVersion.compute(listOf("cola", "betmen"), emptyMap(), emptySet())
        val second = TileResourcesVersion.compute(listOf("cola", "cimol"), emptyMap(), emptySet())

        assertNotEquals("different bot lineups must change the version", first, second)
    }

    @Test
    fun `AvatarFileFingerprint of missing file is absent and of real file captures state`() {
        val missing = File(tempFolder.root, "missing.png")
        assertEquals(AvatarFileFingerprint.ABSENT, AvatarFileFingerprint.of(missing))
        assertEquals(AvatarFileFingerprint.ABSENT, AvatarFileFingerprint.of(null))

        val real = File(tempFolder.root, "real.png").apply {
            writeText("12345")
            setLastModified(1_700_000_000_000L)
        }
        val fingerprint = AvatarFileFingerprint.of(real)
        assertTrue(fingerprint.exists)
        assertEquals(1_700_000_000_000L, fingerprint.lastModified)
        assertEquals(5L, fingerprint.length)
    }

    @Test
    fun `avatar dir fingerprint is stable when unchanged and changes on add or modify`() {
        val dir = tempFolder.newFolder("avatars")
        assertEquals("none", TileResourcesVersion.avatarDirFingerprint(null))
        assertEquals("none", TileResourcesVersion.avatarDirFingerprint(File(tempFolder.root, "missing-dir")))
        assertEquals("empty", TileResourcesVersion.avatarDirFingerprint(dir))

        val cola = File(dir, "cola.png").apply {
            writeText("v1")
            setLastModified(1_000L)
        }
        val first = TileResourcesVersion.avatarDirFingerprint(dir)
        assertEquals("unchanged dir must be stable", first, TileResourcesVersion.avatarDirFingerprint(dir))

        // Add a second avatar.
        File(dir, "betmen.png").apply {
            writeText("v1")
            setLastModified(2_000L)
        }
        val afterAdd = TileResourcesVersion.avatarDirFingerprint(dir)
        assertNotEquals("added avatar must change the dir fingerprint", first, afterAdd)

        // Modify the first avatar.
        cola.writeText("v2-longer")
        cola.setLastModified(3_000L)
        val afterModify = TileResourcesVersion.avatarDirFingerprint(dir)
        assertNotEquals("modified avatar must change the dir fingerprint", afterAdd, afterModify)

        // Reverting files restores the original fingerprint deterministically.
        File(dir, "betmen.png").delete()
        cola.writeText("v1")
        cola.setLastModified(1_000L)
        assertEquals("reverting files must restore the original fingerprint", first, TileResourcesVersion.avatarDirFingerprint(dir))
    }

    @Test
    fun `avatar dir fingerprint ignores subdirectories`() {
        val dir = tempFolder.newFolder("avatars")
        File(dir, "nested").mkdir()
        assertEquals("empty", TileResourcesVersion.avatarDirFingerprint(dir))

        File(dir, "cola.png").writeText("v1")
        val fingerprint = TileResourcesVersion.avatarDirFingerprint(dir)
        assertFalse(fingerprint.contains("nested"))
        assertTrue(fingerprint.contains("cola.png"))
    }

    // ---- Live status tile helpers (TileLiveStatus) ----

    private fun state(
        id: String = "cola",
        unread: Int = 0,
        attention: Boolean = false
    ) = TileBotState(
        bot = BotConfig(id = id, name = id),
        unreadCount = unread,
        needsAttention = attention
    )

    @Test
    fun `totalUnread sums positive counts across bot states`() {
        val states = listOf(state("cola", unread = 2), state("betmen", unread = 0), state("cimol", unread = -1))
        assertEquals(2, TileLiveStatus.totalUnread(states))
        assertEquals(0, TileLiveStatus.totalUnread(emptyList()))
    }

    @Test
    fun `badge label is empty when all clear`() {
        assertEquals("", TileLiveStatus.badgeLabel(0, needsAttention = false))
    }

    @Test
    fun `badge label shows count up to 9 and 9+ beyond`() {
        assertEquals("1", TileLiveStatus.badgeLabel(1, needsAttention = false))
        assertEquals("9", TileLiveStatus.badgeLabel(9, needsAttention = false))
        assertEquals("9+", TileLiveStatus.badgeLabel(10, needsAttention = false))
        assertEquals("9+", TileLiveStatus.badgeLabel(250, needsAttention = false))
    }

    @Test
    fun `badge label is exclamation for attention with zero unread and count wins when both`() {
        assertEquals("!", TileLiveStatus.badgeLabel(0, needsAttention = true))
        assertEquals("3", TileLiveStatus.badgeLabel(3, needsAttention = true))
    }

    @Test
    fun `badge color is amber for attention and cyan for plain unread`() {
        assertEquals(TileLiveStatus.AMBER_ARGB, TileLiveStatus.badgeColorArgb(0, needsAttention = true))
        assertEquals(TileLiveStatus.AMBER_ARGB, TileLiveStatus.badgeColorArgb(5, needsAttention = true))
        assertEquals(TileLiveStatus.CYAN_ARGB, TileLiveStatus.badgeColorArgb(5, needsAttention = false))
    }

    @Test
    fun `pill border is highlighted for attention or unread and flat zinc when idle`() {
        val idle = TileLiveStatus.borderColorArgb(0, needsAttention = false)
        assertEquals(TileLiveStatus.ZINC_BORDER_ARGB, idle)
        val attention = TileLiveStatus.borderColorArgb(0, needsAttention = true)
        val unread = TileLiveStatus.borderColorArgb(2, needsAttention = false)
        assertTrue("attention border must differ from flat zinc", attention != idle)
        assertTrue("unread border must differ from flat zinc", unread != idle)
        assertEquals("attention border keeps the amber hue", TileLiveStatus.AMBER_ARGB and 0x00FFFFFF, attention and 0x00FFFFFF)
        assertEquals("unread border keeps the cyan hue", TileLiveStatus.CYAN_ARGB and 0x00FFFFFF, unread and 0x00FFFFFF)
    }

    @Test
    fun `hasAttention detects whether any shown bot needs attention`() {
        assertFalse(TileLiveStatus.hasAttention(emptyList()))
        assertFalse(TileLiveStatus.hasAttention(listOf(state("cola", unread = 2, attention = false))))
        assertTrue(
            TileLiveStatus.hasAttention(
                listOf(state("cola", unread = 0, attention = false), state("betmen", unread = 0, attention = true))
            )
        )
    }

    @Test
    fun `tile header shows ORCA when clear, ORCA bullet exclamation for attention-only, and count for unread`() {
        assertEquals("ORCA", TileLiveStatus.tileHeaderText(0))
        assertEquals("ORCA", TileLiveStatus.tileHeaderText(0, hasAttention = false))
        assertEquals("ORCA • !", TileLiveStatus.tileHeaderText(0, hasAttention = true))
        assertEquals("ORCA • 1 BARU", TileLiveStatus.tileHeaderText(1))
        assertEquals("ORCA • 2 BARU", TileLiveStatus.tileHeaderText(2, hasAttention = true))
        assertEquals("ORCA • 12 BARU", TileLiveStatus.tileHeaderText(12))
        assertEquals("ORCA • 99+ BARU", TileLiveStatus.tileHeaderText(150))
    }

    @Test
    fun `tile header color is cyan with unread, amber when attention-only, and muted when idle`() {
        assertEquals(TileLiveStatus.HEADER_IDLE_ARGB, TileLiveStatus.tileHeaderColorArgb(0))
        assertEquals(TileLiveStatus.HEADER_IDLE_ARGB, TileLiveStatus.tileHeaderColorArgb(0, hasAttention = false))
        assertEquals(TileLiveStatus.AMBER_ARGB, TileLiveStatus.tileHeaderColorArgb(0, hasAttention = true))
        assertEquals(TileLiveStatus.CYAN_ARGB, TileLiveStatus.tileHeaderColorArgb(3))
        assertEquals(TileLiveStatus.CYAN_ARGB, TileLiveStatus.tileHeaderColorArgb(3, hasAttention = true))
    }

    @Test
    fun `tile tap starts voice only when bot is all clear`() {
        assertTrue(TileLiveStatus.shouldStartVoiceOnTileTap(0, needsAttention = false))
        assertFalse(TileLiveStatus.shouldStartVoiceOnTileTap(1, needsAttention = false))
        assertFalse(TileLiveStatus.shouldStartVoiceOnTileTap(0, needsAttention = true))
        assertFalse(TileLiveStatus.shouldStartVoiceOnTileTap(7, needsAttention = true))
    }

    @Test
    fun `withAlpha replaces only the alpha channel`() {
        val color = 0xFF38BDF8.toInt()
        val half = TileLiveStatus.withAlpha(color, 0.5f)
        assertEquals(0x00FFFFFF and color, 0x00FFFFFF and half)
        assertEquals(127, (half ushr 24) and 0xFF)
        assertEquals(0xFF000000.toInt(), TileLiveStatus.withAlpha(color, 2f) and 0xFF000000.toInt())
        assertEquals(0, TileLiveStatus.withAlpha(color, -1f) ushr 24)
    }
}
