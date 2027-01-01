package dev.kueno.orcawear

import dev.kueno.orcawear.model.BackgroundNotifyMode
import dev.kueno.orcawear.model.BotConfig
import dev.kueno.orcawear.model.BridgeStatusSnapshot
import dev.kueno.orcawear.model.BridgeStatusUiState
import dev.kueno.orcawear.model.ChatMessage
import dev.kueno.orcawear.model.GroupMember
import dev.kueno.orcawear.model.MessageSender
import dev.kueno.orcawear.model.NtfyAction
import dev.kueno.orcawear.model.NtfyEvent
import dev.kueno.orcawear.model.RemoteAgentStatus
import dev.kueno.orcawear.model.SendStatus
import dev.kueno.orcawear.model.SyncState
import dev.kueno.orcawear.network.BridgeAutomationResult
import dev.kueno.orcawear.network.BridgeStatusResult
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

    @Test
    fun `applyStatusResult maps success snapshot to SUCCESS state`() {
        val snapshot = BridgeStatusSnapshot(
            host = "pc-local",
            agents = listOf(RemoteAgentStatus(id = "a1", name = "Cola", state = "running"))
        )

        val state = ChatRepository.applyStatusResult(
            result = BridgeStatusResult.Success(snapshot),
            errorMessage = ""
        )

        assertEquals(SyncState.SUCCESS, state.syncState)
        assertEquals(snapshot, state.snapshot)
        assertNull(state.errorMessage)
    }

    @Test
    fun `applyStatusResult preserves snapshot and running automations on transient error`() {
        val snapshot = BridgeStatusSnapshot(host = "pc-local")
        val existing = BridgeStatusUiState(
            syncState = SyncState.SUCCESS,
            snapshot = snapshot,
            runningAutomationIds = setOf("auto-1")
        )

        val state = ChatRepository.applyStatusResult(
            current = existing,
            result = BridgeStatusResult.Failure("timeout"),
            errorMessage = "timeout"
        )

        assertEquals(SyncState.ERROR, state.syncState)
        assertEquals("timeout", state.errorMessage)
        assertEquals(snapshot, state.snapshot)
        assertEquals(setOf("auto-1"), state.runningAutomationIds)
    }

    @Test
    fun `applyStatusResult maps demo mode and failure to ERROR with concise message`() {
        val demo = ChatRepository.applyStatusResult(
            result = BridgeStatusResult.DemoMode,
            errorMessage = "mode demo"
        )
        assertEquals(SyncState.ERROR, demo.syncState)
        assertEquals("mode demo", demo.errorMessage)
        assertNull(demo.snapshot)

        val failure = ChatRepository.applyStatusResult(
            result = BridgeStatusResult.Failure("HTTP 500"),
            errorMessage = "500"
        )
        assertEquals(SyncState.ERROR, failure.syncState)
        assertEquals("500", failure.errorMessage)
        assertNull(failure.snapshot)
    }

    @Test
    fun `applyAutomationResult marks queued automation as last triggered and keeps running set for finally`() {
        val current = BridgeStatusUiState(runningAutomationIds = setOf("deploy"))

        val next = ChatRepository.applyAutomationResult(
            current = current,
            automationId = "deploy",
            result = BridgeAutomationResult.Queued("deploy"),
            errorMessage = ""
        )

        assertEquals(SyncState.SUCCESS, next.syncState)
        assertEquals("deploy", next.lastTriggeredAutomationId)
        assertNull(next.errorMessage)
        // runningAutomationIds is cleared by the caller in finally, not by the mapper.
        assertEquals(setOf("deploy"), next.runningAutomationIds)
    }

    @Test
    fun `applyAutomationResult maps failure to ERROR and preserves previous trigger`() {
        val current = BridgeStatusUiState(
            runningAutomationIds = setOf("deploy"),
            lastTriggeredAutomationId = "old-run"
        )

        val next = ChatRepository.applyAutomationResult(
            current = current,
            automationId = "deploy",
            result = BridgeAutomationResult.Failure("HTTP 429"),
            errorMessage = "429"
        )

        assertEquals(SyncState.ERROR, next.syncState)
        assertEquals("429", next.errorMessage)
        assertEquals("old-run", next.lastTriggeredAutomationId)
        assertEquals(setOf("deploy"), next.runningAutomationIds)
    }

    @Test
    fun `conciseErrorReason extracts http status and truncates long reasons`() {
        assertEquals("502", ChatRepository.conciseErrorReason("HTTP 502"))
        assertEquals("koneksi gagal", ChatRepository.conciseErrorReason("  koneksi   gagal  "))
        assertEquals(24, ChatRepository.conciseErrorReason("a".repeat(40)).length)
    }

    @Test
    fun `buildIncomingMessage extracts senderName and strips prefix for group bots`() {
        val groupBot = BotConfig(
            id = "assembit",
            name = "Assembit",
            isGroup = true,
            members = listOf(
                GroupMember("tiko", "Tiko", "#38BDF8"),
                GroupMember("pixa", "Pixa", "#F472B6")
            ),
            defaultMember = "tiko"
        )
        val event = NtfyEvent(
            id = "grp1",
            time = 1_700_000_200L,
            event = "message",
            topic = "orca",
            title = "Assembit",
            message = "**Pixa:** Render video selesai!",
            tags = listOf("sender:Pixa")
        )

        val msg = ChatRepository.buildIncomingMessage(event, "assembit", targetBot = groupBot, nowMs = 999L)
        assertEquals("assembit", msg.botId)
        assertEquals("Pixa", msg.senderName)
        assertEquals("Render video selesai!", msg.text)
        assertEquals("Pixa: Render video selesai!", NotificationHelper.previewText(msg))

        // 1-to-1 bot leaves senderName null and keeps raw text.
        val dmBot = BotConfig(id = "cola", name = "Cola")
        val dmMsg = ChatRepository.buildIncomingMessage(event, "cola", targetBot = dmBot, nowMs = 999L)
        assertNull(dmMsg.senderName)
        assertEquals("**Pixa:** Render video selesai!", dmMsg.text)
        assertEquals("**Pixa:** Render video selesai!", NotificationHelper.previewText(dmMsg))
    }
}
