package dev.kueno.orcawear.tile

import java.io.File

/**
 * Pure (JVM-testable) fingerprinting for Tile avatar resources. No Android
 * dependencies — [File] is java.io, so unit tests can use real temp files.
 */

/** Snapshot of a runtime avatar PNG's identity-relevant file state. */
data class AvatarFileFingerprint(
    val exists: Boolean,
    val lastModified: Long,
    val length: Long
) {
    companion object {
        val ABSENT = AvatarFileFingerprint(exists = false, lastModified = 0L, length = 0L)

        fun of(file: File?): AvatarFileFingerprint {
            return if (file != null && file.isFile) {
                AvatarFileFingerprint(
                    exists = true,
                    lastModified = file.lastModified(),
                    length = file.length()
                )
            } else {
                ABSENT
            }
        }
    }
}

object TileResourcesVersion {

    /**
     * Deterministic resourcesVersion for the Tile, computed from the shown bot ids
     * plus each bot's runtime avatar file state (exists/lastModified/length) and
     * bundled drawable presence. Wear OS re-fetches Tile resources whenever this
     * string changes, so pushing a new avatar PNG via push-config.sh automatically
     * refreshes the Tile on the next tile update.
     */
    fun compute(
        botIds: List<String>,
        avatarFiles: Map<String, AvatarFileFingerprint>,
        bundledAvatarIds: Set<String>
    ): String {
        val sb = StringBuilder()
        botIds.forEach { rawId ->
            val id = rawId.lowercase()
            val file = avatarFiles[id] ?: AvatarFileFingerprint.ABSENT
            sb.append(id)
                .append("|file:").append(file.exists)
                .append(',').append(file.lastModified)
                .append(',').append(file.length)
                .append("|bundled:").append(id in bundledAvatarIds)
                .append(';')
        }
        return sb.toString()
    }

    /**
     * Lightweight fingerprint of the whole avatars directory (file name +
     * lastModified + length per file). Used by ChatRepository to detect
     * push-config.sh avatar pushes independently of bots.local.json changes.
     */
    fun avatarDirFingerprint(dir: File?): String {
        if (dir == null || !dir.isDirectory) return "none"
        val files = dir.listFiles()?.filter { it.isFile } ?: emptyList()
        if (files.isEmpty()) return "empty"
        return files.sortedBy { it.name }.joinToString(";") {
            "${it.name}:${it.lastModified()}:${it.length()}"
        }
    }
}
