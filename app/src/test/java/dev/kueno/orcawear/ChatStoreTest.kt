package dev.kueno.orcawear

import dev.kueno.orcawear.data.ChatStore
import dev.kueno.orcawear.model.BackgroundNotifyMode
import dev.kueno.orcawear.model.ChatAction
import dev.kueno.orcawear.model.ChatMessage
import dev.kueno.orcawear.model.MessageSender
import dev.kueno.orcawear.model.SendStatus
import dev.kueno.orcawear.model.VoiceLanguage
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class ChatStoreTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private fun newStore(): Pair<File, ChatStore> {
        val file = File(tempFolder.root, ChatStore.STORE_FILENAME)
        return file to ChatStore(file)
    }

    private fun incomingMessage(
        id: String = "ntfy_evt1",
        botId: String = "cola",
        externalId: String? = "evt1",
        text: String = "Deploy selesai"
    ) = ChatMessage(
        id = id,
        botId = botId,
        sender = MessageSender.BOT,
        text = text,
        timestampMs = 2_000L,
        externalId = externalId
    )

    @Test
    fun `persists messages and settings across store instances`() {
        val (file, store1) = newStore()

        store1.updateSettings { it.copy(activeBotId = "betmen", voiceAutoSend = false) }
        store1.appendMessage(
            ChatMessage(
                id = "u1",
                botId = "betmen",
                sender = MessageSender.USER,
                text = "Status?",
                timestampMs = 1_000L,
                status = SendStatus.SENDING,
                via = "voice"
            )
        )
        store1.updateMessageStatus("betmen", "u1", SendStatus.SENT)

        // Reload fresh store from same file
        val store2 = ChatStore(file)
        assertEquals("betmen", store2.getSettings().activeBotId)
        assertFalse(store2.getSettings().voiceAutoSend)

        val messages = store2.getMessages("betmen")
        assertEquals(1, messages.size)
        assertEquals("Status?", messages.single().text)
        assertEquals(SendStatus.SENT, messages.single().status)
    }

    @Test
    fun `caps per-bot history at 50 messages`() {
        val (file, store) = newStore()

        repeat(65) { idx ->
            store.appendMessage(
                ChatMessage(
                    id = "m$idx",
                    botId = "cola",
                    sender = MessageSender.USER,
                    text = "Msg $idx",
                    timestampMs = idx.toLong()
                )
            )
        }

        val reloaded = ChatStore(file)
        val messages = reloaded.getMessages("cola")
        assertEquals(50, messages.size)
        assertEquals("m15", messages.first().id)
        assertEquals("m64", messages.last().id)
    }

    @Test
    fun `recordIncomingEvent persists message, seen id, cursor and unread in a single disk write`() {
        val (file, store) = newStore()
        val writesBefore = store.diskWriteCount

        val inserted = store.recordIncomingEvent(
            message = incomingMessage(),
            eventTimeSec = 1_700_000_010L,
            incrementUnread = true
        )

        assertTrue(inserted)
        assertEquals("exactly one disk write per incoming event", 1, store.diskWriteCount - writesBefore)

        // Everything must be visible in-memory immediately…
        assertEquals(1, store.getMessages("cola").size)
        assertEquals(1_700_000_010L, store.getLastNtfyEventTimeSec())
        assertEquals(1, store.getUnreadCounts()["cola"] ?: 0)

        // …and persisted after a reload from disk.
        val reloaded = ChatStore(file)
        assertEquals(1, reloaded.getMessages("cola").size)
        assertEquals("Deploy selesai", reloaded.getMessages("cola").single().text)
        assertEquals(1_700_000_010L, reloaded.getLastNtfyEventTimeSec())
        assertEquals(1, reloaded.getUnreadCounts()["cola"] ?: 0)

        // The seen-external-id cursor must also survive the reload (dedupe after restart).
        assertFalse(
            reloaded.recordIncomingEvent(
                message = incomingMessage(),
                eventTimeSec = 1_700_000_010L,
                incrementUnread = true
            )
        )
        assertEquals(1, reloaded.getMessages("cola").size)
        assertEquals(1, reloaded.getUnreadCounts()["cola"] ?: 0)
    }

    @Test
    fun `recordIncomingEvent duplicate advances cursor with one write and no-ops when nothing changed`() {
        val (_, store) = newStore()
        store.recordIncomingEvent(
            message = incomingMessage(),
            eventTimeSec = 1_700_000_010L,
            incrementUnread = true
        )

        // Duplicate with a NEWER event time: cursor still advances (single write),
        // but no message and no unread increment.
        var writesBefore = store.diskWriteCount
        val insertedDuplicate = store.recordIncomingEvent(
            message = incomingMessage(),
            eventTimeSec = 1_700_000_020L,
            incrementUnread = true
        )
        assertFalse(insertedDuplicate)
        assertEquals(1, store.diskWriteCount - writesBefore)
        assertEquals(1_700_000_020L, store.getLastNtfyEventTimeSec())
        assertEquals(1, store.getMessages("cola").size)
        assertEquals(1, store.getUnreadCounts()["cola"] ?: 0)

        // Exact same duplicate again: nothing changed -> zero disk writes.
        writesBefore = store.diskWriteCount
        assertFalse(
            store.recordIncomingEvent(
                message = incomingMessage(),
                eventTimeSec = 1_700_000_020L,
                incrementUnread = true
            )
        )
        assertEquals(0, store.diskWriteCount - writesBefore)
    }

    @Test
    fun `recordIncomingEvent skips unread increment when message is visible in foreground`() {
        val (_, store) = newStore()

        store.recordIncomingEvent(
            message = incomingMessage(),
            eventTimeSec = 1_700_000_010L,
            incrementUnread = false
        )

        assertEquals(1, store.getMessages("cola").size)
        assertTrue(store.getUnreadCounts().isEmpty())
    }

    @Test
    fun `recordIncomingEvent deduplicates incoming ntfy messages by externalId even across restart and clear`() {
        val (file, store1) = newStore()

        val incoming = incomingMessage()

        assertTrue(store1.recordIncomingEvent(incoming, eventTimeSec = 2L, incrementUnread = false))
        assertFalse(store1.recordIncomingEvent(incoming, eventTimeSec = 2L, incrementUnread = false))
        assertEquals(1, store1.getMessages("cola").size)

        // Clear chat history — seenExternalIds remains so 24h replay doesn't re-add old replies
        store1.clearBotHistory("cola")
        assertTrue(store1.getMessages("cola").isEmpty())

        val store2 = ChatStore(file)
        assertFalse(store2.recordIncomingEvent(incoming, eventTimeSec = 2L, incrementUnread = false))
        assertTrue(store2.getMessages("cola").isEmpty())
    }

    @Test
    fun `tracks unread counts per bot and persists them`() {
        val (file, store) = newStore()

        assertTrue(store.getUnreadCounts().isEmpty())
        store.recordIncomingEvent(incomingMessage(id = "n1", externalId = "e1"), eventTimeSec = 1L, incrementUnread = true)
        store.recordIncomingEvent(incomingMessage(id = "n2", externalId = "e2"), eventTimeSec = 2L, incrementUnread = true)
        store.recordIncomingEvent(
            incomingMessage(id = "n3", botId = "betmen", externalId = "e3"),
            eventTimeSec = 3L,
            incrementUnread = true
        )

        assertEquals(2, store.getUnreadCounts()["cola"] ?: 0)
        assertEquals(1, store.getUnreadCounts()["betmen"] ?: 0)

        store.clearUnread("cola")
        assertEquals(0, store.getUnreadCounts()["cola"] ?: 0)

        val reloaded = ChatStore(file)
        assertEquals(0, reloaded.getUnreadCounts()["cola"] ?: 0)
        assertEquals(1, reloaded.getUnreadCounts()["betmen"] ?: 0)
    }

    @Test
    fun `persists last ntfy event time sec monotonically`() {
        val (file, store) = newStore()

        assertEquals(0L, store.getLastNtfyEventTimeSec())
        store.recordIncomingEvent(
            incomingMessage(id = "n1", externalId = "e1"),
            eventTimeSec = 1_700_000_010L,
            incrementUnread = false
        )
        // Older event time must not move the cursor backwards.
        store.recordIncomingEvent(
            incomingMessage(id = "n2", externalId = "e2"),
            eventTimeSec = 1_700_000_005L,
            incrementUnread = false
        )
        assertEquals(1_700_000_010L, store.getLastNtfyEventTimeSec())

        val reloaded = ChatStore(file)
        assertEquals(1_700_000_010L, reloaded.getLastNtfyEventTimeSec())
    }

    @Test
    fun `stores failure error reason and clears it on retry or success`() {
        val (_, store) = newStore()

        store.appendMessage(
            ChatMessage(
                id = "u1",
                botId = "cola",
                sender = MessageSender.USER,
                text = "Status?",
                timestampMs = 1_000L,
                status = SendStatus.SENDING
            )
        )
        store.updateMessageStatus("cola", "u1", SendStatus.FAILED, errorReason = "401")
        assertEquals("401", store.getMessages("cola").single().errorReason)
        assertEquals(SendStatus.FAILED, store.getMessages("cola").single().status)

        store.updateMessageStatus("cola", "u1", SendStatus.SENDING)
        assertNull(store.getMessages("cola").single().errorReason)

        store.updateMessageStatus("cola", "u1", SendStatus.FAILED, errorReason = "502")
        store.updateMessageStatus("cola", "u1", SendStatus.SENT)
        assertNull(store.getMessages("cola").single().errorReason)
    }

    @Test
    fun `persists chat message image url and attachment name across reloads`() {
        val (file, store) = newStore()

        store.appendMessage(
            ChatMessage(
                id = "ntfy_img1",
                botId = "cola",
                sender = MessageSender.BOT,
                text = "",
                timestampMs = 3_000L,
                externalId = "img1",
                imageUrl = "https://ntfy.sh/file/photo.png",
                attachmentName = "photo.png"
            )
        )
        store.appendMessage(
            ChatMessage(
                id = "ntfy_file1",
                botId = "cola",
                sender = MessageSender.BOT,
                text = "📎 report.pdf",
                timestampMs = 4_000L,
                externalId = "file1",
                attachmentName = "report.pdf"
            )
        )

        val reloaded = ChatStore(file)
        val messages = reloaded.getMessages("cola")
        assertEquals(2, messages.size)

        val imageMessage = messages[0]
        assertEquals("https://ntfy.sh/file/photo.png", imageMessage.imageUrl)
        assertEquals("photo.png", imageMessage.attachmentName)
        assertEquals("", imageMessage.text)

        val fileMessage = messages[1]
        assertNull(fileMessage.imageUrl)
        assertEquals("report.pdf", fileMessage.attachmentName)
        assertEquals("📎 report.pdf", fileMessage.text)
    }

    @Test
    fun `loads legacy chat message json without attachment fields using null defaults`() {
        val file = File(tempFolder.root, ChatStore.STORE_FILENAME)
        file.writeText(
            """{"messagesByBot":{"cola":[{"id":"m1","botId":"cola","sender":"BOT","text":"Halo lama","timestampMs":1000,"status":"SENT","via":null,"externalId":"evt1","errorReason":null}]},"seenExternalIds":["evt1"],"settings":{}}"""
        )

        val store = ChatStore(file)
        val message = store.getMessages("cola").single()
        assertEquals("Halo lama", message.text)
        assertEquals("evt1", message.externalId)
        assertNull(message.imageUrl)
        assertNull(message.attachmentName)
    }

    @Test
    fun `loads legacy store json without new fields using backwards-compatible defaults`() {
        val file = File(tempFolder.root, ChatStore.STORE_FILENAME)
        file.writeText(
            """{"messagesByBot":{},"seenExternalIds":[],"settings":{"activeBotId":"betmen","voiceAutoSend":false}}"""
        )

        val store = ChatStore(file)
        assertEquals(0L, store.getLastNtfyEventTimeSec())
        assertTrue(store.getUnreadCounts().isEmpty())
        assertEquals("betmen", store.getSettings().activeBotId)
        assertFalse(store.getSettings().voiceAutoSend)
        assertEquals(BackgroundNotifyMode.SMART_WINDOW, store.getSettings().backgroundNotifyMode)
        assertEquals(VoiceLanguage.AUTO, store.getSettings().voiceLanguage)
    }

    @Test
    fun `loads legacy message json without action fields using empty defaults`() {
        val file = File(tempFolder.root, ChatStore.STORE_FILENAME)
        file.writeText(
            """{"messagesByBot":{"cola":[{"id":"m1","botId":"cola","sender":"BOT","text":"Halo lama","timestampMs":1000,"status":"SENT"}]},"seenExternalIds":[],"settings":{}}"""
        )

        val store = ChatStore(file)
        val message = store.getMessages("cola").single()
        assertTrue(message.actions.isEmpty())
        assertNull(message.resolvedActionId)
        assertFalse(message.needsAttention)
        assertTrue(store.getPendingAttentionBotIds().isEmpty())
    }

    @Test
    fun `markActionResolved sets resolvedActionId clears needsAttention and persists`() {
        val (file, store) = newStore()
        store.appendMessage(
            incomingMessage().copy(
                actions = listOf(ChatAction(id = "approve", label = "Setuju", payload = "approve 1")),
                needsAttention = true
            )
        )

        val writesBefore = store.diskWriteCount
        val updated = store.markActionResolved("cola", "ntfy_evt1", "approve")
        assertEquals("exactly one disk write for the resolve", 1, store.diskWriteCount - writesBefore)
        val msg = updated.single()
        assertEquals("approve", msg.resolvedActionId)
        assertFalse(msg.needsAttention)
        assertEquals(1, msg.actions.size)

        val reloaded = ChatStore(file)
        val persisted = reloaded.getMessages("cola").single()
        assertEquals("approve", persisted.resolvedActionId)
        assertFalse(persisted.needsAttention)
    }

    @Test
    fun `getPendingAttentionBotIds returns bots with unresolved actions or attention flags`() {
        val (file, store) = newStore()
        store.appendMessage(
            incomingMessage(id = "m1", botId = "cola", externalId = "e1").copy(
                actions = listOf(ChatAction("a1", "OK", "ok")),
                needsAttention = true
            )
        )
        store.appendMessage(
            incomingMessage(id = "m2", botId = "betmen", externalId = "e2").copy(needsAttention = true)
        )
        // USER messages never count as pending attention, even with actions set.
        store.appendMessage(
            ChatMessage(
                id = "u1",
                botId = "cimol",
                sender = MessageSender.USER,
                text = "halo",
                timestampMs = 1L
            ).copy(actions = listOf(ChatAction("a", "x", "y")), needsAttention = true)
        )
        // Plain bot message without actions/attention does not count.
        store.appendMessage(incomingMessage(id = "m3", botId = "cimol", externalId = "e3"))

        assertEquals(setOf("cola", "betmen"), store.getPendingAttentionBotIds())

        store.markActionResolved("cola", "m1", "a1")
        // cola resolved, but betmen is still flagged via needsAttention.
        assertEquals(setOf("betmen"), store.getPendingAttentionBotIds())

        val reloaded = ChatStore(file)
        assertEquals(setOf("betmen"), reloaded.getPendingAttentionBotIds())
    }

    @Test
    fun `getPendingAttentionBotIds is empty once the actionable message is resolved`() {
        val (_, store) = newStore()
        store.appendMessage(
            incomingMessage().copy(actions = listOf(ChatAction("a1", "OK", "ok")))
        )
        assertEquals(setOf("cola"), store.getPendingAttentionBotIds())

        store.markActionResolved("cola", "ntfy_evt1", "a1")
        assertTrue(store.getPendingAttentionBotIds().isEmpty())
    }

    @Test
    fun `clearUnread clears non-action needsAttention while preserving unresolved actions`() {
        val (file, store) = newStore()
        // Bot "cola" has a non-action high-priority message AND unread count = 1.
        store.recordIncomingEvent(
            message = incomingMessage(id = "alert1", botId = "cola", externalId = "a1")
                .copy(needsAttention = true),
            eventTimeSec = 10L,
            incrementUnread = true
        )
        // Bot "betmen" has both a non-action alert and an unresolved actionable message.
        store.recordIncomingEvent(
            message = incomingMessage(id = "alert2", botId = "betmen", externalId = "a2")
                .copy(needsAttention = true),
            eventTimeSec = 11L,
            incrementUnread = true
        )
        store.recordIncomingEvent(
            message = incomingMessage(id = "act1", botId = "betmen", externalId = "a3").copy(
                actions = listOf(ChatAction("approve", "Setuju", "approve pr 7")),
                needsAttention = true
            ),
            eventTimeSec = 12L,
            incrementUnread = true
        )

        assertEquals(setOf("cola", "betmen"), store.getPendingAttentionBotIds())

        // Opening "cola" clears unread AND clears non-action attention in a single write.
        val writesBefore = store.diskWriteCount
        store.clearUnread("cola")
        assertEquals(1, store.diskWriteCount - writesBefore)
        assertEquals(0, store.getUnreadCounts()["cola"] ?: 0)
        assertFalse(store.getMessages("cola").single().needsAttention)
        assertEquals(setOf("betmen"), store.getPendingAttentionBotIds())

        // Calling clearUnread again when nothing is pending must be a zero-write no-op.
        val writesAfterCola = store.diskWriteCount
        store.clearUnread("cola")
        assertEquals(0, store.diskWriteCount - writesAfterCola)

        // Opening "betmen" clears unread and non-action alert2, but keeps act1 pending.
        store.clearUnread("betmen")
        assertEquals(0, store.getUnreadCounts()["betmen"] ?: 0)
        val betmenMsgs = store.getMessages("betmen").associateBy { it.id }
        assertFalse(betmenMsgs.getValue("alert2").needsAttention)
        assertTrue(betmenMsgs.getValue("act1").needsAttention)
        assertNull(betmenMsgs.getValue("act1").resolvedActionId)
        assertEquals(setOf("betmen"), store.getPendingAttentionBotIds())

        // Verify persisted state across reload.
        val reloaded = ChatStore(file)
        assertEquals(setOf("betmen"), reloaded.getPendingAttentionBotIds())
        assertFalse(reloaded.getMessages("cola").single().needsAttention)
    }

    @Test
    fun `clearUnread clears non-action needsAttention even when unread count is already zero`() {
        val (file, store) = newStore()
        store.appendMessage(
            incomingMessage(id = "alert1", botId = "cola", externalId = "a1")
                .copy(needsAttention = true)
        )
        assertTrue(store.getUnreadCounts().isEmpty())
        assertEquals(setOf("cola"), store.getPendingAttentionBotIds())

        store.clearUnread("cola")
        assertTrue(store.getPendingAttentionBotIds().isEmpty())
        assertFalse(ChatStore(file).getMessages("cola").single().needsAttention)
    }

    @Test
    fun `tryMarkActionResolved resolves atomically once and rejects duplicate attempts`() {
        val (file, store) = newStore()
        store.appendMessage(
            incomingMessage(id = "m1", botId = "cola", externalId = "e1").copy(
                actions = listOf(
                    ChatAction("allow", "Setuju", "allow 1"),
                    ChatAction("deny", "Tolak", "deny 1")
                ),
                needsAttention = true
            )
        )

        // Missing message returns false with zero disk writes.
        var writesBefore = store.diskWriteCount
        assertFalse(store.tryMarkActionResolved("cola", "nonexistent", "allow"))
        assertEquals(0, store.diskWriteCount - writesBefore)

        // First attempt succeeds and persists in a single write.
        writesBefore = store.diskWriteCount
        assertTrue(store.tryMarkActionResolved("cola", "m1", "allow"))
        assertEquals(1, store.diskWriteCount - writesBefore)
        assertEquals("allow", store.getMessages("cola").single().resolvedActionId)
        assertFalse(store.getMessages("cola").single().needsAttention)

        // Second attempt returns false, does not overwrite resolvedActionId, and writes nothing.
        writesBefore = store.diskWriteCount
        assertFalse(store.tryMarkActionResolved("cola", "m1", "deny"))
        assertEquals(0, store.diskWriteCount - writesBefore)
        assertEquals("allow", store.getMessages("cola").single().resolvedActionId)

        val reloaded = ChatStore(file)
        assertEquals("allow", reloaded.getMessages("cola").single().resolvedActionId)
        assertFalse(reloaded.getMessages("cola").single().needsAttention)
    }

    @Test
    fun `persists outgoing actionId and actionPayload and omits them when null`() {
        val (file, store) = newStore()
        store.appendMessage(
            ChatMessage(
                id = "u-action",
                botId = "cola",
                sender = MessageSender.USER,
                text = "Setuju",
                timestampMs = 5_000L,
                status = SendStatus.FAILED,
                via = "action",
                errorReason = "502",
                actionId = "approve_42",
                actionPayload = "approve pr 42"
            )
        )
        store.appendMessage(
            ChatMessage(
                id = "u-plain",
                botId = "cola",
                sender = MessageSender.USER,
                text = "Halo",
                timestampMs = 6_000L,
                status = SendStatus.SENT,
                via = "voice"
            )
        )

        val reloaded = ChatStore(file)
        val messages = reloaded.getMessages("cola").associateBy { it.id }

        val actionMsg = messages.getValue("u-action")
        assertEquals("Setuju", actionMsg.text)
        assertEquals("approve_42", actionMsg.actionId)
        assertEquals("approve pr 42", actionMsg.actionPayload)

        val plainMsg = messages.getValue("u-plain")
        assertNull(plainMsg.actionId)
        assertNull(plainMsg.actionPayload)

        // Plain messages should not emit null actionId/actionPayload keys in JSON.
        val rawJson = file.readText()
        assertTrue(rawJson.contains(""""actionId":"approve_42""""))
        assertTrue(rawJson.contains(""""actionPayload":"approve pr 42""""))
        assertFalse(rawJson.contains(""""actionId":null"""))
        assertFalse(rawJson.contains(""""actionPayload":null"""))
    }

    @Test
    fun `persists senderName for group messages and omits it when null`() {
        val (file, store) = newStore()
        store.appendMessage(
            ChatMessage(
                id = "g1",
                botId = "assembit",
                sender = MessageSender.BOT,
                text = "Render selesai",
                timestampMs = 7_000L,
                externalId = "ext_g1",
                senderName = "Pixa"
            )
        )
        store.appendMessage(
            ChatMessage(
                id = "dm1",
                botId = "cola",
                sender = MessageSender.BOT,
                text = "Halo",
                timestampMs = 8_000L,
                externalId = "ext_dm1"
            )
        )

        val reloaded = ChatStore(file)
        assertEquals("Pixa", reloaded.getMessages("assembit").single().senderName)
        assertNull(reloaded.getMessages("cola").single().senderName)

        val rawJson = file.readText()
        assertTrue(rawJson.contains(""""senderName":"Pixa""""))
        assertFalse(rawJson.contains(""""senderName":null"""))
    }
}
