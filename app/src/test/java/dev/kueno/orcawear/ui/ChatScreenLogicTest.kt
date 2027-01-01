package dev.kueno.orcawear.ui

import dev.kueno.orcawear.model.ConfigSyncUiState
import dev.kueno.orcawear.model.SyncState
import dev.kueno.orcawear.ui.theme.OrcaColors
import org.junit.Assert.assertEquals
import org.junit.Test

class ChatScreenLogicTest {

    @Test
    fun initialBottomIndex_emptyThreadWithoutThinking_isZero() {
        assertEquals(0, initialThreadBottomIndex(messageCount = 0, showThinking = false))
    }

    @Test
    fun initialBottomIndex_emptyThreadWithThinking_targetsThinkingItem() {
        assertEquals(0, initialThreadBottomIndex(messageCount = 0, showThinking = true))
    }

    @Test
    fun initialBottomIndex_singleMessage_targetsFirstItem() {
        assertEquals(0, initialThreadBottomIndex(messageCount = 1, showThinking = false))
    }

    @Test
    fun initialBottomIndex_manyMessages_targetsLastMessage() {
        assertEquals(4, initialThreadBottomIndex(messageCount = 5, showThinking = false))
    }

    @Test
    fun initialBottomIndex_thinkingIndicatorAppendedAfterMessages() {
        assertEquals(5, initialThreadBottomIndex(messageCount = 5, showThinking = true))
    }

    @Test
    fun initialBottomIndex_neverNegative() {
        assertEquals(0, initialThreadBottomIndex(messageCount = 0, showThinking = false))
        assertEquals(0, initialThreadBottomIndex(messageCount = 1, showThinking = false))
    }

    @Test
    fun resolveLayer_noOverlayNoSheet_isChat() {
        assertEquals(SwipeLayer.CHAT, resolveSwipeLayer(null, ActiveSheet.NONE))
    }

    @Test
    fun resolveLayer_botSwitcherSheet_isBotSwitcher() {
        assertEquals(
            SwipeLayer.BOT_SWITCHER,
            resolveSwipeLayer(null, ActiveSheet.BOT_SWITCHER)
        )
    }

    @Test
    fun resolveLayer_keyboardSheet_isKeyboard() {
        assertEquals(
            SwipeLayer.KEYBOARD,
            resolveSwipeLayer(null, ActiveSheet.KEYBOARD_INPUT)
        )
    }

    @Test
    fun resolveLayer_pendingVoiceConfirm_winsOverAnySheet() {
        assertEquals(
            SwipeLayer.VOICE_CONFIRM,
            resolveSwipeLayer("halo", ActiveSheet.NONE)
        )
        assertEquals(
            SwipeLayer.VOICE_CONFIRM,
            resolveSwipeLayer("halo", ActiveSheet.BOT_SWITCHER)
        )
        assertEquals(
            SwipeLayer.VOICE_CONFIRM,
            resolveSwipeLayer("halo", ActiveSheet.KEYBOARD_INPUT)
        )
    }

    @Test
    fun resolveLayer_statusAutomationsSheet_isStatusAutomations() {
        assertEquals(
            SwipeLayer.STATUS_AUTOMATIONS,
            resolveSwipeLayer(null, ActiveSheet.STATUS_AUTOMATIONS)
        )
    }

    @Test
    fun resolveLayer_pendingVoiceConfirm_winsOverStatusAutomations() {
        assertEquals(
            SwipeLayer.VOICE_CONFIRM,
            resolveSwipeLayer("halo", ActiveSheet.STATUS_AUTOMATIONS)
        )
    }

    @Test
    fun agentStateLabel_mapsKnownStatesToIndonesianPills() {
        assertEquals("Kerja", agentStateLabel("working"))
        assertEquals("Kerja", agentStateLabel("running"))
        assertEquals("Menunggu", agentStateLabel("waiting"))
        assertEquals("Menunggu", agentStateLabel("blocked"))
        assertEquals("Menunggu", agentStateLabel("needs-attention"))
        assertEquals("Error", agentStateLabel("error"))
        assertEquals("Error", agentStateLabel("failed"))
        assertEquals("Selesai", agentStateLabel("done"))
        assertEquals("Selesai", agentStateLabel("idle"))
    }

    @Test
    fun agentStateLabel_isCaseInsensitiveAndTrims() {
        assertEquals("Kerja", agentStateLabel("  Running "))
        assertEquals("Error", agentStateLabel("FAILED"))
    }

    @Test
    fun agentStateLabel_unknownState_fallsBackToRawOrIdle() {
        assertEquals("paused", agentStateLabel("paused"))
        assertEquals("Idle", agentStateLabel(""))
        assertEquals("Idle", agentStateLabel("   "))
    }

    @Test
    fun agentStateColor_mapsKnownStates() {
        assertEquals(OrcaColors.DefaultAccent, agentStateColor("working"))
        assertEquals(OrcaColors.DefaultAccent, agentStateColor("running"))
        assertEquals(OrcaColors.LiveAmber, agentStateColor("waiting"))
        assertEquals(OrcaColors.LiveAmber, agentStateColor("blocked"))
        assertEquals(OrcaColors.LiveAmber, agentStateColor("needs-attention"))
        assertEquals(OrcaColors.ErrorRed, agentStateColor("error"))
        assertEquals(OrcaColors.ErrorRed, agentStateColor("failed"))
        assertEquals(OrcaColors.LiveGreen, agentStateColor("done"))
        assertEquals(OrcaColors.LiveGreen, agentStateColor("idle"))
        assertEquals(OrcaColors.TextMuted, agentStateColor("something-else"))
    }

    @Test
    fun automationButtonLabel_runningAutomation_showsEllipsis() {
        assertEquals(
            "…",
            automationButtonLabel("auto-1", setOf("auto-1"), null)
        )
        // Running wins even if it was also the last triggered one.
        assertEquals(
            "…",
            automationButtonLabel("auto-1", setOf("auto-1"), "auto-1")
        )
    }

    @Test
    fun automationButtonLabel_lastTriggered_showsCheckJalan() {
        assertEquals(
            "✓ Jalan",
            automationButtonLabel("auto-2", emptySet(), "auto-2")
        )
    }

    @Test
    fun automationButtonLabel_default_showsJalankan() {
        assertEquals(
            "Jalankan",
            automationButtonLabel("auto-3", setOf("auto-1"), "auto-2")
        )
        assertEquals("Jalankan", automationButtonLabel("auto-3", emptySet(), null))
    }

    @Test
    fun configSyncStatusLabel_mapsSyncStates() {
        assertEquals("Update bot tanpa ADB", configSyncStatusLabel(ConfigSyncUiState()))
        assertEquals(
            "Menyinkronkan…",
            configSyncStatusLabel(ConfigSyncUiState(syncState = SyncState.LOADING))
        )
        assertEquals(
            "Config diperbarui",
            configSyncStatusLabel(ConfigSyncUiState(syncState = SyncState.SUCCESS))
        )
        assertEquals(
            "3 bot diperbarui",
            configSyncStatusLabel(ConfigSyncUiState(syncState = SyncState.SUCCESS, message = "3 bot diperbarui"))
        )
        assertEquals(
            "Gagal sync",
            configSyncStatusLabel(ConfigSyncUiState(syncState = SyncState.ERROR))
        )
        assertEquals(
            "HTTP 401",
            configSyncStatusLabel(ConfigSyncUiState(syncState = SyncState.ERROR, message = "HTTP 401"))
        )
    }

    @Test
    fun configSyncStatusColor_mapsSyncStates() {
        assertEquals(OrcaColors.TextSecondary, configSyncStatusColor(ConfigSyncUiState()))
        assertEquals(
            OrcaColors.TextSecondary,
            configSyncStatusColor(ConfigSyncUiState(syncState = SyncState.LOADING))
        )
        assertEquals(
            OrcaColors.LiveGreen,
            configSyncStatusColor(ConfigSyncUiState(syncState = SyncState.SUCCESS))
        )
        assertEquals(
            OrcaColors.ErrorRed,
            configSyncStatusColor(ConfigSyncUiState(syncState = SyncState.ERROR))
        )
    }
}
