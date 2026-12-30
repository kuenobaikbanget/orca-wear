package dev.kueno.orcawear

import dev.kueno.orcawear.model.BackgroundNotifyMode
import dev.kueno.orcawear.model.ChatMessage
import dev.kueno.orcawear.model.MessageSender
import dev.kueno.orcawear.model.NtfyAction
import dev.kueno.orcawear.model.NtfyEvent
import dev.kueno.orcawear.model.SendStatus
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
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

    @Test
    fun `buildIncomingMessage attaches parsed actions and needsAttention flag`() {
        val event = NtfyEvent(
            id = "evt9",
            time = 1_700_000_100L,
            event = "message",
            topic = "orca",
            title = "Cola",
            message = "  Deploy PR #42?  ",
            priority = 4,
            actions = listOf(
                NtfyAction(
                    id = "a1",
                    action = "broadcast",
                    label = "Setuju",
                    extras = mapOf("payload" to "approve 42")
                )
            )
        )

        val msg = ChatRepository.buildIncomingMessage(event, "cola", nowMs = 999L)
        assertEquals("ntfy_evt9", msg.id)
        assertEquals("cola", msg.botId)
        assertEquals(MessageSender.BOT, msg.sender)
        assertEquals("Deploy PR #42?", msg.text)
        assertEquals(1_700_000_100L * 1000L, msg.timestampMs)
        assertEquals("evt9", msg.externalId)
        assertEquals(1, msg.actions.size)
        assertEquals("Setuju", msg.actions[0].label)
        assertEquals("approve 42", msg.actions[0].payload)
        assertTrue(msg.needsAttention)
        assertNull(msg.resolvedActionId)
    }

    @Test
    fun `buildIncomingMessage flags high priority and attention tags without actions`() {
        val base = NtfyEvent(id = "e1", time = 100L, event = "message", topic = "t", message = "halo")

        val plain = ChatRepository.buildIncomingMessage(base, "cola", nowMs = 999L)
        assertFalse(plain.needsAttention)
        assertTrue(plain.actions.isEmpty())

        assertTrue(
            ChatRepository.buildIncomingMessage(base.copy(priority = 5), "cola", 999L).needsAttention
        )
        assertTrue(
            ChatRepository.buildIncomingMessage(base.copy(tags = listOf("Approval")), "cola", 999L).needsAttention
        )
        assertFalse(
            ChatRepository.buildIncomingMessage(base.copy(priority = 2, tags = listOf("info")), "cola", 999L).needsAttention
        )
    }

    @Test
    fun `buildIncomingMessage falls back to nowMs when event time is zero`() {
        val event = NtfyEvent(id = "e2", time = 0L, event = "message", topic = "t", message = "hi")
        val msg = ChatRepository.buildIncomingMessage(event, "cola", nowMs = 123_456L)
        assertEquals(123_456L, msg.timestampMs)
    }

    @Test
    fun `retryDispatchArgs preserves actionPayload and actionId for failed action messages`() {
        val failedAction = ChatMessage(
            id = "u1",
            botId = "cola",
            sender = MessageSender.USER,
            text = "Setuju",
            timestampMs = 1_000L,
            status = SendStatus.FAILED,
            via = "action",
            actionId = "approve_42",
            actionPayload = "approve pr 42"
        )
        val (text, actionId) = ChatRepository.retryDispatchArgs(failedAction)
        assertEquals("approve pr 42", text)
        assertEquals("approve_42", actionId)

        val failedPlain = ChatMessage(
            id = "u2",
            botId = "cola",
            sender = MessageSender.USER,
            text = "Status deploy?",
            timestampMs = 2_000L,
            status = SendStatus.FAILED,
            via = "voice"
        )
        val (plainText, plainActionId) = ChatRepository.retryDispatchArgs(failedPlain)
        assertEquals("Status deploy?", plainText)
        assertNull(plainActionId)
    }
}
