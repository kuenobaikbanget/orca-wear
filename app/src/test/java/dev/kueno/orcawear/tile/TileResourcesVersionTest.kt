package dev.kueno.orcawear.tile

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
}
