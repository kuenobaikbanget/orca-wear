package dev.kueno.orcawear.data

import dev.kueno.orcawear.model.AppSettings
import dev.kueno.orcawear.model.ChatMessage
import dev.kueno.orcawear.model.MessageSender
import dev.kueno.orcawear.model.PersistedStoreData
import dev.kueno.orcawear.model.SendStatus
import kotlinx.serialization.json.Json
import java.io.File

class ChatStore(
    private val storageFile: File,
    private val maxMessagesPerBot: Int = MAX_MESSAGES_PER_BOT,
    private val maxSeenExternalIds: Int = MAX_SEEN_EXTERNAL_IDS
) {
    private val lock = Any()
    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
        prettyPrint = false
    }

    private var state: PersistedStoreData = loadFromDisk()

    /** Number of full JSON disk writes performed; exposed for unit tests. */
    internal var diskWriteCount: Int = 0
        private set

    fun getSettings(): AppSettings = synchronized(lock) { state.settings }

    fun getMessages(botId: String): List<ChatMessage> = synchronized(lock) {
        state.messagesByBot[botId].orEmpty()
    }

    fun getMessageCounts(botIds: List<String>): Map<String, Int> = synchronized(lock) {
        botIds.associateWith { id -> state.messagesByBot[id]?.size ?: 0 }
    }

    fun updateSettings(transform: (AppSettings) -> AppSettings): AppSettings = synchronized(lock) {
        val updated = transform(state.settings)
        state = state.copy(settings = updated)
        saveToDisk(state)
        updated
    }

    fun appendMessage(message: ChatMessage): List<ChatMessage> = synchronized(lock) {
        val current = state.messagesByBot[message.botId].orEmpty()
        val updatedList = (current + message).takeLast(maxMessagesPerBot)
        val updatedMap = state.messagesByBot.toMutableMap().apply {
            put(message.botId, updatedList)
        }
        state = state.copy(messagesByBot = updatedMap)
        saveToDisk(state)
        updatedList
    }

    /**
     * Atomically records one incoming ntfy event: appends the message (deduplicated
     * by [ChatMessage.externalId]), updates the seen-external-id cursor, advances
     * [PersistedStoreData.lastNtfyEventTimeSec] and increments the per-bot unread
     * count — all in a **single** disk write.
     *
     * @param message the incoming bot message to append
     * @param eventTimeSec ntfy event time (seconds); advances the stream cursor when
     * greater than the persisted one, even for duplicate events
     * @param incrementUnread whether to bump the unread counter for [message.botId]
     * (only applied to newly inserted messages)
     * @return true when the message was newly inserted, false when it was a duplicate
     */
    fun recordIncomingEvent(
        message: ChatMessage,
        eventTimeSec: Long,
        incrementUnread: Boolean
    ): Boolean = synchronized(lock) {
        val externalId = message.externalId
        val isDuplicate = if (!externalId.isNullOrBlank()) {
            externalId in state.seenExternalIds ||
                state.messagesByBot[message.botId].orEmpty().any { it.externalId == externalId }
        } else {
            false
        }

        var updated = state
        var changed = false

        if (!isDuplicate) {
            val current = updated.messagesByBot[message.botId].orEmpty()
            val updatedList = (current + message).takeLast(maxMessagesPerBot)
            val updatedMap = updated.messagesByBot.toMutableMap().apply {
                put(message.botId, updatedList)
            }
            val updatedSeen = if (!externalId.isNullOrBlank()) {
                (updated.seenExternalIds + externalId).takeLast(maxSeenExternalIds)
            } else {
                updated.seenExternalIds
            }
            updated = updated.copy(
                messagesByBot = updatedMap,
                seenExternalIds = updatedSeen
            )
            changed = true

            if (incrementUnread) {
                val updatedUnread = updated.unreadCountsByBot.toMutableMap().apply {
                    put(message.botId, (get(message.botId) ?: 0) + 1)
                }
                updated = updated.copy(unreadCountsByBot = updatedUnread)
            }
        }

        if (eventTimeSec > updated.lastNtfyEventTimeSec) {
            updated = updated.copy(lastNtfyEventTimeSec = eventTimeSec)
            changed = true
        }

        if (changed) {
            state = updated
            saveToDisk(state)
        }
        !isDuplicate
    }

    fun updateMessageStatus(
        botId: String,
        messageId: String,
        status: SendStatus,
        errorReason: String? = null
    ): List<ChatMessage> =
        synchronized(lock) {
            val current = state.messagesByBot[botId].orEmpty()
            val updatedList = current.map { msg ->
                if (msg.id == messageId) {
                    msg.copy(
                        status = status,
                        errorReason = if (status == SendStatus.FAILED) errorReason else null
                    )
                } else {
                    msg
                }
            }
            val updatedMap = state.messagesByBot.toMutableMap().apply {
                put(botId, updatedList)
            }
            state = state.copy(messagesByBot = updatedMap)
            saveToDisk(state)
            updatedList
        }

    fun clearBotHistory(botId: String) = synchronized(lock) {
        val updatedMap = state.messagesByBot.toMutableMap().apply {
            remove(botId)
        }
        state = state.copy(messagesByBot = updatedMap)
        saveToDisk(state)
    }

    /**
     * Atomically checks that [messageId] exists under [botId] with
     * `resolvedActionId == null`, sets [ChatMessage.resolvedActionId] to
     * [actionId], clears [ChatMessage.needsAttention], and persists in a single
     * synchronized disk write.
     *
     * @return true when this call transitioned the message from unresolved to
     * resolved; false when the message does not exist or was already resolved
     * (leaving state untouched with zero disk writes)
     */
    fun tryMarkActionResolved(
        botId: String,
        messageId: String,
        actionId: String
    ): Boolean = synchronized(lock) {
        val current = state.messagesByBot[botId].orEmpty()
        val index = current.indexOfFirst { it.id == messageId }
        if (index < 0 || current[index].resolvedActionId != null) {
            return@synchronized false
        }
        val updatedList = current.toMutableList().apply {
            this[index] = this[index].copy(resolvedActionId = actionId, needsAttention = false)
        }
        val updatedMap = state.messagesByBot.toMutableMap().apply {
            put(botId, updatedList)
        }
        state = state.copy(messagesByBot = updatedMap)
        saveToDisk(state)
        true
    }

    /**
     * Atomically marks one action on a message as resolved: sets
     * [ChatMessage.resolvedActionId] and clears [ChatMessage.needsAttention] on
     * that message and persists in a single disk write.
     *
     * @return the updated message list for [botId] (unchanged when the message id
     * does not exist)
     */
    fun markActionResolved(
        botId: String,
        messageId: String,
        actionId: String
    ): List<ChatMessage> = synchronized(lock) {
        val current = state.messagesByBot[botId].orEmpty()
        val updatedList = current.map { msg ->
            if (msg.id == messageId) {
                msg.copy(resolvedActionId = actionId, needsAttention = false)
            } else {
                msg
            }
        }
        val updatedMap = state.messagesByBot.toMutableMap().apply {
            put(botId, updatedList)
        }
        state = state.copy(messagesByBot = updatedMap)
        saveToDisk(state)
        updatedList
    }

    /**
     * Bot ids that have at least one BOT message still needing attention: an
     * unresolved actionable message (`actions` non-empty and `resolvedActionId`
     * null) or any message flagged `needsAttention`.
     */
    fun getPendingAttentionBotIds(): Set<String> = synchronized(lock) {
        state.messagesByBot.entries
            .filter { (_, messages) ->
                messages.any { msg ->
                    msg.sender == MessageSender.BOT &&
                        ((msg.actions.isNotEmpty() && msg.resolvedActionId == null) || msg.needsAttention)
                }
            }
            .map { it.key }
            .toSet()
    }

    fun getUnreadCounts(): Map<String, Int> = synchronized(lock) {
        state.unreadCountsByBot
    }

    /**
     * Atomically clears the unread count for [botId] and clears
     * [ChatMessage.needsAttention] on non-action BOT messages (`actions.isEmpty()`)
     * of [botId] so high-priority / tagged alerts do not remain flagged forever
     * once the user opens the thread. Unresolved actionable messages
     * (`actions.isNotEmpty() && resolvedActionId == null`) keep their pending
     * attention state.
     */
    fun clearUnread(botId: String) = synchronized(lock) {
        val hadUnread = state.unreadCountsByBot.containsKey(botId)
        val currentMessages = state.messagesByBot[botId].orEmpty()
        var clearedNonActionAttention = false
        val updatedMessages = currentMessages.map { msg ->
            if (msg.sender == MessageSender.BOT && msg.actions.isEmpty() && msg.needsAttention) {
                clearedNonActionAttention = true
                msg.copy(needsAttention = false)
            } else {
                msg
            }
        }
        if (!hadUnread && !clearedNonActionAttention) return@synchronized

        val updatedUnread = if (hadUnread) {
            state.unreadCountsByBot.toMutableMap().apply { remove(botId) }
        } else {
            state.unreadCountsByBot
        }
        val updatedMessagesByBot = if (clearedNonActionAttention) {
            state.messagesByBot.toMutableMap().apply { put(botId, updatedMessages) }
        } else {
            state.messagesByBot
        }
        state = state.copy(
            unreadCountsByBot = updatedUnread,
            messagesByBot = updatedMessagesByBot
        )
        saveToDisk(state)
    }

    fun getLastNtfyEventTimeSec(): Long = synchronized(lock) {
        state.lastNtfyEventTimeSec
    }

    private fun loadFromDisk(): PersistedStoreData {
        if (!storageFile.isFile || !storageFile.canRead()) {
            return PersistedStoreData()
        }
        return runCatching {
            val raw = storageFile.readText(Charsets.UTF_8)
            val parsed = json.decodeFromString(PersistedStoreData.serializer(), raw)
            // Enforce per-bot cap on load as well
            val trimmedMap = parsed.messagesByBot.mapValues { (_, list) ->
                list.takeLast(maxMessagesPerBot)
            }
            parsed.copy(
                messagesByBot = trimmedMap,
                seenExternalIds = parsed.seenExternalIds.takeLast(maxSeenExternalIds)
            )
        }.getOrDefault(PersistedStoreData())
    }

    private fun saveToDisk(data: PersistedStoreData) {
        runCatching {
            storageFile.parentFile?.mkdirs()
            val encoded = json.encodeToString(PersistedStoreData.serializer(), data)
            val tmpFile = File(storageFile.parentFile, "${storageFile.name}.tmp")
            tmpFile.writeText(encoded, Charsets.UTF_8)
            if (!tmpFile.renameTo(storageFile)) {
                storageFile.writeText(encoded, Charsets.UTF_8)
                tmpFile.delete()
            }
            diskWriteCount++
        }
    }

    companion object {
        const val STORE_FILENAME = "orca_wear_store.json"
        const val MAX_MESSAGES_PER_BOT = 50
        const val MAX_SEEN_EXTERNAL_IDS = 500
    }
}
