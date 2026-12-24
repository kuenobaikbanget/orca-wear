package dev.kueno.orcawear

import dev.kueno.orcawear.data.ChatStore
import dev.kueno.orcawear.model.BackgroundNotifyMode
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

    @Test
    fun `persists messages and settings across store instances`() {
        val file = File(tempFolder.root, ChatStore.STORE_FILENAME)
        val store1 = ChatStore(file)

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
        val file = File(tempFolder.root, ChatStore.STORE_FILENAME)
        val store = ChatStore(file)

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
    fun `deduplicates incoming ntfy messages by externalId even across restart and clear`() {
        val file = File(tempFolder.root, ChatStore.STORE_FILENAME)
        val store1 = ChatStore(file)

        val incoming = ChatMessage(
            id = "ntfy_evt1",
            botId = "cola",
            sender = MessageSender.BOT,
            text = "Deploy selesai",
            timestampMs = 2_000L,
            externalId = "evt1"
        )

        assertTrue(store1.appendIncomingIfNew(incoming))
        assertFalse(store1.appendIncomingIfNew(incoming))
        assertEquals(1, store1.getMessages("cola").size)

        // Clear chat history — seenExternalIds remains so 24h replay doesn't re-add old replies
        store1.clearBotHistory("cola")
        assertTrue(store1.getMessages("cola").isEmpty())

        val store2 = ChatStore(file)
        assertFalse(store2.appendIncomingIfNew(incoming))
        assertTrue(store2.getMessages("cola").isEmpty())
    }

    @Test
    fun `tracks unread counts per bot and persists them`() {
        val file = File(tempFolder.root, ChatStore.STORE_FILENAME)
        val store = ChatStore(file)

        assertTrue(store.getUnreadCounts().isEmpty())
        store.incrementUnread("cola")
        store.incrementUnread("cola")
        store.incrementUnread("betmen")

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
        val file = File(tempFolder.root, ChatStore.STORE_FILENAME)
        val store = ChatStore(file)

        assertEquals(0L, store.getLastNtfyEventTimeSec())
        store.updateLastNtfyEventTimeSec(1_700_000_010L)
        store.updateLastNtfyEventTimeSec(1_700_000_005L)
        assertEquals(1_700_000_010L, store.getLastNtfyEventTimeSec())

        val reloaded = ChatStore(file)
        assertEquals(1_700_000_010L, reloaded.getLastNtfyEventTimeSec())
    }

    @Test
    fun `stores failure error reason and clears it on retry or success`() {
        val file = File(tempFolder.root, ChatStore.STORE_FILENAME)
        val store = ChatStore(file)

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
}
