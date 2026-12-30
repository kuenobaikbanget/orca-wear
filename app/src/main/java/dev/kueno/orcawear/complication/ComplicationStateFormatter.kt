package dev.kueno.orcawear.complication

import dev.kueno.orcawear.model.BotConfig

/**
 * Immutable snapshot of everything a watch-face complication needs to render:
 * aggregate unread count, how many bots need attention, and which bot a tap
 * should open. Pure data — no Android dependencies — so it is unit-testable.
 */
data class ComplicationSummary(
    val totalUnread: Int,
    val attentionBotCount: Int,
    val targetBotId: String?,
    val targetBotName: String?
)

/**
 * Pure state aggregation + formatting for the Orca watch-face complication.
 * Stage 2 feeds `ChatStore.getPendingAttentionBotIds()` into [summarize] via
 * [attentionBotIds]; everything downstream is already attention-aware.
 */
object ComplicationStateFormatter {

    /** Bounds for the RANGED_VALUE complication type (unread shown as a 0–100 gauge). */
    const val RANGED_MIN = 0f
    const val RANGED_MAX = 100f

    private const val SHORT_TITLE_MAX_CHARS = 7

    fun summarize(
        bots: List<BotConfig>,
        unreadCountsByBot: Map<String, Int>,
        attentionBotIds: Set<String> = emptySet()
    ): ComplicationSummary {
        // Scope to configured bots; with no config, fall back to whatever the
        // unread map knows about so the complication still shows real numbers.
        val scopedIds = if (bots.isEmpty()) unreadCountsByBot.keys.toList() else bots.map { it.id }
        val totalUnread = scopedIds.sumOf { id -> (unreadCountsByBot[id] ?: 0).coerceAtLeast(0) }
        val attentionBotCount = scopedIds.count { id ->
            (unreadCountsByBot[id] ?: 0) > 0 || id in attentionBotIds
        }
        val target = pickTargetBot(bots, unreadCountsByBot, attentionBotIds)
        return ComplicationSummary(
            totalUnread = totalUnread,
            attentionBotCount = attentionBotCount,
            targetBotId = target?.id,
            targetBotName = target?.name
        )
    }

    /**
     * Highest-priority bot needing attention: first a bot in [attentionBotIds]
     * (preferring the highest unread among them), else the bot with the highest
     * unread count > 0, else the first configured bot. Null when no bots configured.
     */
    private fun pickTargetBot(
        bots: List<BotConfig>,
        unreadCountsByBot: Map<String, Int>,
        attentionBotIds: Set<String>
    ): BotConfig? {
        if (bots.isEmpty()) return null
        bots.filter { it.id in attentionBotIds }
            .maxByOrNull { unreadCountsByBot[it.id] ?: 0 }
            ?.let { return it }
        bots.filter { (unreadCountsByBot[it.id] ?: 0) > 0 }
            .maxByOrNull { unreadCountsByBot[it.id] ?: 0 }
            ?.let { return it }
        return bots.first()
    }

    fun shortText(summary: ComplicationSummary): String = when {
        summary.totalUnread == 0 && summary.attentionBotCount == 0 -> "0"
        summary.totalUnread == 0 -> "!"
        summary.totalUnread > 99 -> "99+"
        else -> summary.totalUnread.toString()
    }

    fun shortTitle(summary: ComplicationSummary): String = when {
        summary.totalUnread == 0 && summary.attentionBotCount == 0 -> "Orca"
        summary.attentionBotCount <= 1 ->
            summary.targetBotName?.take(SHORT_TITLE_MAX_CHARS) ?: "Wait"
        else -> "Orca"
    }

    /** Indonesian accessibility text for TalkBack. */
    fun contentDescription(summary: ComplicationSummary): String = when {
        summary.totalUnread == 0 && summary.attentionBotCount == 0 ->
            "Orca: tidak ada pesan baru"
        summary.totalUnread == 0 ->
            "Orca: ${summary.attentionBotCount} bot butuh perhatian"
        else ->
            "Orca: ${summary.totalUnread} pesan belum dibaca"
    }

    /** Ranged-value gauge value, clamped into [RANGED_MIN]..[RANGED_MAX]. */
    fun rangedValue(summary: ComplicationSummary): Float =
        summary.totalUnread.coerceIn(RANGED_MIN.toInt(), RANGED_MAX.toInt()).toFloat()
}
