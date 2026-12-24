package dev.kueno.orcawear.data

import dev.kueno.orcawear.model.AppSettings
import dev.kueno.orcawear.model.ChatMessage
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

    fun getSettings(): AppSettings = synchronized(lock) { state.settings }

    fun getMessages(botId: String): List<ChatMessage> = synchronized(lock) {
        state.messagesByBot[botId].orEmpty()
    }

    fun getAllMessagesByBot(): Map<String, List<ChatMessage>> = synchronized(lock) {
        state.messagesByBot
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

    fun appendIncomingIfNew(message: ChatMessage): Boolean = synchronized(lock) {
        val externalId = message.externalId
        if (!externalId.isNullOrBlank()) {
            if (externalId in state.seenExternalIds) {
                return false
            }
            val existingInBot = state.messagesByBot[message.botId].orEmpty()
            if (existingInBot.any { it.externalId == externalId }) {
                return false
            }
        }

        val current = state.messagesByBot[message.botId].orEmpty()
        val updatedList = (current + message).takeLast(maxMessagesPerBot)
        val updatedMap = state.messagesByBot.toMutableMap().apply {
            put(message.botId, updatedList)
        }
        val updatedSeen = if (!externalId.isNullOrBlank()) {
            (state.seenExternalIds + externalId).takeLast(maxSeenExternalIds)
        } else {
            state.seenExternalIds
        }

        state = state.copy(
            messagesByBot = updatedMap,
            seenExternalIds = updatedSeen
        )
        saveToDisk(state)
        true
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

    fun hasSeenExternalId(externalId: String): Boolean = synchronized(lock) {
        externalId in state.seenExternalIds
    }

    fun getUnreadCounts(): Map<String, Int> = synchronized(lock) {
        state.unreadCountsByBot
    }

    fun incrementUnread(botId: String): Int = synchronized(lock) {
        val updated = state.unreadCountsByBot.toMutableMap().apply {
            put(botId, (get(botId) ?: 0) + 1)
        }
        state = state.copy(unreadCountsByBot = updated)
        saveToDisk(state)
        updated[botId] ?: 0
    }

    fun clearUnread(botId: String) = synchronized(lock) {
        if (state.unreadCountsByBot.containsKey(botId)) {
            val updated = state.unreadCountsByBot.toMutableMap().apply {
                remove(botId)
            }
            state = state.copy(unreadCountsByBot = updated)
            saveToDisk(state)
        }
    }

    fun getLastNtfyEventTimeSec(): Long = synchronized(lock) {
        state.lastNtfyEventTimeSec
    }

    fun updateLastNtfyEventTimeSec(eventTimeSec: Long) = synchronized(lock) {
        if (eventTimeSec > state.lastNtfyEventTimeSec) {
            state = state.copy(lastNtfyEventTimeSec = eventTimeSec)
            saveToDisk(state)
        }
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
        }
    }

    companion object {
        const val STORE_FILENAME = "orca_wear_store.json"
        const val MAX_MESSAGES_PER_BOT = 50
        const val MAX_SEEN_EXTERNAL_IDS = 500
    }
}
