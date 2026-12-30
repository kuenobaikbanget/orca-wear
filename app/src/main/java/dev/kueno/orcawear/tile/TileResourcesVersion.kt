package dev.kueno.orcawear.tile

import dev.kueno.orcawear.model.BotConfig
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

/** Per-bot live state rendered on the Tile: unread badge + attention highlight. */
data class TileBotState(
    val bot: BotConfig,
    val unreadCount: Int,
    val needsAttention: Boolean
)

/**
 * Pure (JVM-testable) helpers for the Tile's live status surface: unread/attention
 * badge label + color, pill border highlight, header text, and smart tap behavior.
 * No Android dependencies. Stage 2 plugs `ChatStore.getPendingAttentionBotIds()`
 * into [TileBotState.needsAttention] at load time.
 */
object TileLiveStatus {

    /** Amber — "this bot is waiting for your attention". */
    val AMBER_ARGB: Int = 0xFFF59E0B.toInt()

    /** Crisp cyan — unread message count (matches the default bot accent). */
    val CYAN_ARGB: Int = 0xFF38BDF8.toInt()

    /** Flat zinc pill border when nothing needs attention. */
    val ZINC_BORDER_ARGB: Int = 0xFF27272A.toInt()

    /** Muted header color when all clear. */
    val HEADER_IDLE_ARGB: Int = 0xFF71717A.toInt()

    /** Total unread across the shown bots (drives the tile header). */
    fun totalUnread(states: List<TileBotState>): Int =
        states.sumOf { it.unreadCount.coerceAtLeast(0) }

    /** Whether at least one shown bot currently needs attention. */
    fun hasAttention(states: List<TileBotState>): Boolean =
        states.any { it.needsAttention }

    /**
     * Badge label shown on the right of a bot row: "" when no badge,
     * "9+" past 9 unread, the count itself below, "!" for an attention-only bot.
     */
    fun badgeLabel(unreadCount: Int, needsAttention: Boolean): String = when {
        unreadCount > 0 -> if (unreadCount > 9) "9+" else unreadCount.toString()
        needsAttention -> "!"
        else -> ""
    }

    /** Amber when the bot needs attention (wins over plain unread), cyan otherwise. */
    fun badgeColorArgb(unreadCount: Int, needsAttention: Boolean): Int =
        if (needsAttention) AMBER_ARGB else CYAN_ARGB

    /** Highlighted pill border when there is something to see at a glance, flat zinc otherwise. */
    fun borderColorArgb(unreadCount: Int, needsAttention: Boolean): Int = when {
        needsAttention -> withAlpha(AMBER_ARGB, 0.55f)
        unreadCount > 0 -> withAlpha(CYAN_ARGB, 0.55f)
        else -> ZINC_BORDER_ARGB
    }

    /**
     * Header text: "ORCA • N BARU" when unread exists, "ORCA • !" when zero
     * unread but at least one bot needs attention, or "ORCA" when all clear.
     */
    fun tileHeaderText(totalUnread: Int, hasAttention: Boolean = false): String = when {
        totalUnread > 0 -> {
            val n = if (totalUnread > 99) "99+" else totalUnread.toString()
            "ORCA • $n BARU"
        }
        hasAttention -> "ORCA • !"
        else -> "ORCA"
    }

    /**
     * Header color: cyan when there are new messages, amber when attention-only
     * (zero unread, at least one bot needing attention), muted zinc when idle.
     */
    fun tileHeaderColorArgb(totalUnread: Int, hasAttention: Boolean = false): Int = when {
        totalUnread > 0 -> CYAN_ARGB
        hasAttention -> AMBER_ARGB
        else -> HEADER_IDLE_ARGB
    }

    /**
     * Smart tap behavior: a bot with unread or attention opens the thread to read
     * first (EXTRA_START_VOICE=false); only an all-clear bot keeps the instant
     * voice workflow (EXTRA_START_VOICE=true).
     */
    fun shouldStartVoiceOnTileTap(unreadCount: Int, needsAttention: Boolean): Boolean =
        unreadCount == 0 && !needsAttention

    /** Replaces the alpha channel of an ARGB color (alpha in 0..1). */
    fun withAlpha(argb: Int, alpha: Float): Int {
        val a = (alpha.coerceIn(0f, 1f) * 255f).toInt()
        return (a shl 24) or (argb and 0x00FFFFFF)
    }
}
