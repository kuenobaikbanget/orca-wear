package dev.kueno.orcawear

import dev.kueno.orcawear.model.BackgroundNotifyMode
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Unit tests for the pure background-service decision helper that drives
 * NtfyListenerService start/stop on genuine background transitions.
 */
class ChatRepositoryTest {

    @Test
    fun `background service never required when ntfy topic is blank`() {
        BackgroundNotifyMode.entries.forEach { mode ->
            assertFalse(
                "mode=$mode with blank topic must not start the service",
                ChatRepository.backgroundServiceRequired(
                    ntfyTopicBlank = true,
                    mode = mode,
                    smartWindowRemainingMs = 60_000L
                )
            )
        }
    }

    @Test
    fun `background service not required in OFF mode`() {
        assertFalse(
            ChatRepository.backgroundServiceRequired(
                ntfyTopicBlank = false,
                mode = BackgroundNotifyMode.OFF,
                smartWindowRemainingMs = 60_000L
            )
        )
    }

    @Test
    fun `background service required in ALWAYS_ON mode`() {
        assertTrue(
            ChatRepository.backgroundServiceRequired(
                ntfyTopicBlank = false,
                mode = BackgroundNotifyMode.ALWAYS_ON,
                smartWindowRemainingMs = 0L
            )
        )
    }

    @Test
    fun `background service required in SMART_WINDOW only while window remains`() {
        assertTrue(
            ChatRepository.backgroundServiceRequired(
                ntfyTopicBlank = false,
                mode = BackgroundNotifyMode.SMART_WINDOW,
                smartWindowRemainingMs = 1L
            )
        )
        assertFalse(
            ChatRepository.backgroundServiceRequired(
                ntfyTopicBlank = false,
                mode = BackgroundNotifyMode.SMART_WINDOW,
                smartWindowRemainingMs = 0L
            )
        )
    }
}
