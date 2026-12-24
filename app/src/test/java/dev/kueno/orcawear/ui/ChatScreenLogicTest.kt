package dev.kueno.orcawear.ui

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
}
