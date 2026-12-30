package dev.kueno.orcawear.complication

import dev.kueno.orcawear.model.BotConfig
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class ComplicationStateFormatterTest {

    private fun bot(id: String, name: String = id.replaceFirstChar { it.uppercase() }) =
        BotConfig(id = id, name = name)

    private val bots = listOf(bot("cola", "Cola"), bot("betmen", "Betmen"), bot("cimol", "Cimol"))

    // ---- summarize: totalUnread ----

    @Test
    fun `totalUnread sums positive counts across configured bots only`() {
        val summary = ComplicationStateFormatter.summarize(
            bots,
            mapOf("cola" to 2, "betmen" to 0, "cimol" to 3, "ghost" to 50)
        )
        assertEquals(5, summary.totalUnread)
    }

    @Test
    fun `totalUnread falls back to all map keys when bots list is empty`() {
        val summary = ComplicationStateFormatter.summarize(emptyList(), mapOf("a" to 1, "b" to 4))
        assertEquals(5, summary.totalUnread)
        assertNull(summary.targetBotId)
        assertNull(summary.targetBotName)
    }

    @Test
    fun `zero and negative unread counts are ignored`() {
        val summary = ComplicationStateFormatter.summarize(
            bots,
            mapOf("cola" to -3, "betmen" to 0, "cimol" to -1)
        )
        assertEquals(0, summary.totalUnread)
        assertEquals(0, summary.attentionBotCount)
    }

    // ---- summarize: attentionBotCount ----

    @Test
    fun `attentionBotCount counts unique bots with unread or attention flag`() {
        val summary = ComplicationStateFormatter.summarize(
            bots,
            mapOf("cola" to 1),
            attentionBotIds = setOf("cola", "cimol", "ghost")
        )
        // cola counted once (unread + attention), cimol via attention only;
        // "ghost" is not a configured bot and must not count.
        assertEquals(2, summary.attentionBotCount)
    }

    @Test
    fun `attentionBotCount is zero when idle`() {
        val summary = ComplicationStateFormatter.summarize(bots, emptyMap())
        assertEquals(0, summary.attentionBotCount)
    }

    // ---- summarize: target bot priority ----

    @Test
    fun `target prefers attention bot with highest unread among attention bots`() {
        val summary = ComplicationStateFormatter.summarize(
            bots,
            mapOf("cola" to 1, "cimol" to 4),
            attentionBotIds = setOf("cola", "cimol")
        )
        assertEquals("cimol", summary.targetBotId)
        assertEquals("Cimol", summary.targetBotName)
    }

    @Test
    fun `attention flag wins over a non-attention bot with more unread`() {
        val summary = ComplicationStateFormatter.summarize(
            bots,
            mapOf("betmen" to 9, "cola" to 1),
            attentionBotIds = setOf("cola")
        )
        assertEquals("cola", summary.targetBotId)
    }

    @Test
    fun `target falls back to highest unread bot when no attention flags`() {
        val summary = ComplicationStateFormatter.summarize(
            bots,
            mapOf("cimol" to 4, "betmen" to 7, "cola" to 0)
        )
        assertEquals("betmen", summary.targetBotId)
    }

    @Test
    fun `target falls back to first configured bot when everything is idle`() {
        val summary = ComplicationStateFormatter.summarize(bots, emptyMap())
        assertEquals("cola", summary.targetBotId)
        assertEquals("Cola", summary.targetBotName)
    }

    // ---- shortText ----

    @Test
    fun `shortText is 0 when fully idle`() {
        assertEquals("0", ComplicationStateFormatter.shortText(ComplicationSummary(0, 0, null, null)))
    }

    @Test
    fun `shortText is exclamation when only attention and no unread`() {
        assertEquals("!", ComplicationStateFormatter.shortText(ComplicationSummary(0, 2, "cola", "Cola")))
    }

    @Test
    fun `shortText is the count up to 99 and 99+ beyond`() {
        assertEquals("1", ComplicationStateFormatter.shortText(ComplicationSummary(1, 1, "cola", "Cola")))
        assertEquals("99", ComplicationStateFormatter.shortText(ComplicationSummary(99, 1, "cola", "Cola")))
        assertEquals("99+", ComplicationStateFormatter.shortText(ComplicationSummary(100, 1, "cola", "Cola")))
        assertEquals("99+", ComplicationStateFormatter.shortText(ComplicationSummary(250, 3, "cola", "Cola")))
    }

    // ---- shortTitle ----

    @Test
    fun `shortTitle is Orca when idle`() {
        assertEquals("Orca", ComplicationStateFormatter.shortTitle(ComplicationSummary(0, 0, null, null)))
    }

    @Test
    fun `shortTitle is truncated bot name when exactly one bot needs attention`() {
        assertEquals(
            "Betmen",
            ComplicationStateFormatter.shortTitle(ComplicationSummary(3, 1, "betmen", "Betmen"))
        )
        // Names longer than 7 chars are truncated.
        assertEquals(
            "BetmenL",
            ComplicationStateFormatter.shortTitle(ComplicationSummary(1, 1, "betmen", "BetmenLong"))
        )
    }

    @Test
    fun `shortTitle is Wait when the single attention bot has no name`() {
        assertEquals(
            "Wait",
            ComplicationStateFormatter.shortTitle(ComplicationSummary(0, 1, null, null))
        )
    }

    @Test
    fun `shortTitle is Orca when multiple bots need attention`() {
        assertEquals(
            "Orca",
            ComplicationStateFormatter.shortTitle(ComplicationSummary(5, 2, "cola", "Cola"))
        )
    }

    // ---- contentDescription (Indonesian accessibility) ----

    @Test
    fun `contentDescription announces idle state`() {
        assertEquals(
            "Orca: tidak ada pesan baru",
            ComplicationStateFormatter.contentDescription(ComplicationSummary(0, 0, null, null))
        )
    }

    @Test
    fun `contentDescription announces unread count`() {
        assertEquals(
            "Orca: 2 pesan belum dibaca",
            ComplicationStateFormatter.contentDescription(ComplicationSummary(2, 1, "cola", "Cola"))
        )
    }

    @Test
    fun `contentDescription announces attention-only state`() {
        assertEquals(
            "Orca: 1 bot butuh perhatian",
            ComplicationStateFormatter.contentDescription(ComplicationSummary(0, 1, "cola", "Cola"))
        )
    }

    @Test
    fun `contentDescription prioritizes the unread count when both unread and attention exist`() {
        assertEquals(
            "Orca: 4 pesan belum dibaca",
            ComplicationStateFormatter.contentDescription(ComplicationSummary(4, 2, "cola", "Cola"))
        )
    }

    // ---- rangedValue ----

    @Test
    fun `rangedValue clamps unread into the gauge bounds`() {
        assertEquals(0f, ComplicationStateFormatter.rangedValue(ComplicationSummary(0, 0, null, null)))
        assertEquals(5f, ComplicationStateFormatter.rangedValue(ComplicationSummary(5, 1, "cola", "Cola")))
        assertEquals(
            ComplicationStateFormatter.RANGED_MAX,
            ComplicationStateFormatter.rangedValue(ComplicationSummary(250, 1, "cola", "Cola"))
        )
    }
}
