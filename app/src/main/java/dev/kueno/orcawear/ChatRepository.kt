package dev.kueno.orcawear

import android.app.Application
import androidx.wear.tiles.TileService
import dev.kueno.orcawear.data.ChatStore
import dev.kueno.orcawear.data.ConfigLoader
import dev.kueno.orcawear.data.ConfigSource
import dev.kueno.orcawear.model.AppConfig
import dev.kueno.orcawear.model.AppSettings
import dev.kueno.orcawear.model.BackgroundNotifyMode
import dev.kueno.orcawear.model.BotConfig
import dev.kueno.orcawear.model.ChatMessage
import dev.kueno.orcawear.model.MessageSender
import dev.kueno.orcawear.model.NtfyEvent
import dev.kueno.orcawear.model.SendStatus
import dev.kueno.orcawear.model.VoiceLanguage
import dev.kueno.orcawear.network.NtfyConnectionState
import dev.kueno.orcawear.network.NtfyStreamClient
import dev.kueno.orcawear.network.NtfyStreamParser
import dev.kueno.orcawear.network.WebhookClient
import dev.kueno.orcawear.network.WebhookResult
import dev.kueno.orcawear.tile.OrcaWearTileService
import dev.kueno.orcawear.ui.HapticCue
import dev.kueno.orcawear.ui.HapticFeedbackHelper
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import java.io.File
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

data class ChatRepositoryState(
    val config: AppConfig = ConfigLoader.defaultFallbackConfig,
    val configSource: ConfigSource = ConfigSource.BUILTIN_FALLBACK,
    val settings: AppSettings = AppSettings(),
    val activeBotId: String = "cola",
    val messages: List<ChatMessage> = emptyList(),
    val messageCounts: Map<String, Int> = emptyMap(),
    val unreadCountsByBot: Map<String, Int> = emptyMap(),
    val ntfyState: NtfyConnectionState = NtfyConnectionState.DISABLED,
    val isAppInForeground: Boolean = false,
    val isSending: Boolean = false,
    val awaitingReplyBotIds: Set<String> = emptySet(),
    val lastOutgoingAtMs: Long = 0L
)

/**
 * Singleton coordinator for the single ChatStore, WebhookClient, NtfyStreamClient,
 * ConfigLoader and HapticFeedbackHelper. Both the UI (ChatViewModel) and the
 * background NtfyListenerService go through this repository so there is only ever
 * one ntfy connection and one writer of orca_wear_store.json. All disk mutations
 * run on Dispatchers.IO; ChatStore itself stays synchronous for unit tests.
 */
class ChatRepository(private val application: Application) {

    val store = ChatStore(File(application.filesDir, ChatStore.STORE_FILENAME))
    val webhookClient = WebhookClient()
    val ntfyStreamClient = NtfyStreamClient()
    val haptics = HapticFeedbackHelper(application)

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private val _state = MutableStateFlow(loadInitialState())
    val state: StateFlow<ChatRepositoryState> = _state.asStateFlow()

    private enum class StreamOwner { NONE, FOREGROUND, SERVICE }

    private val streamLock = Any()
    private val flightLock = Any()
    private var ntfyJob: Job? = null
    private var streamOwner = StreamOwner.NONE
    private var inFlightCount = 0
    private val awaitingReplyTimeoutJobs = ConcurrentHashMap<String, Job>()

    private fun loadInitialState(): ChatRepositoryState {
        val loaded = ConfigLoader.load(application)
        val settings = store.getSettings()
        val resolvedBotId = resolveBotId(loaded.config, settings.activeBotId)
        return ChatRepositoryState(
            config = loaded.config,
            configSource = loaded.source,
            settings = settings,
            activeBotId = resolvedBotId,
            messages = store.getMessages(resolvedBotId),
            messageCounts = store.getMessageCounts(loaded.config.bots.map { it.id }),
            unreadCountsByBot = store.getUnreadCounts(),
            ntfyState = if (loaded.config.ntfyTopic.isBlank()) {
                NtfyConnectionState.DISABLED
            } else {
                NtfyConnectionState.CONNECTING
            }
        )
    }

    private fun resolveBotId(config: AppConfig, requestedId: String): String {
        return config.bots
            .firstOrNull { it.id.equals(requestedId, ignoreCase = true) }
            ?.id
            ?: config.bots.firstOrNull()?.id
            ?: "cola"
    }

    private fun activeBot(): BotConfig? {
        val current = _state.value
        return current.config.bots.firstOrNull { it.id == current.activeBotId }
            ?: current.config.bots.firstOrNull()
    }

    // --- Configuration -------------------------------------------------------

    fun reloadConfig() {
        scope.launch {
            val loaded = ConfigLoader.load(application)
            val current = _state.value
            val resolvedBotId = resolveBotId(loaded.config, current.activeBotId)
            val configChanged = loaded.config != current.config
            _state.update { state ->
                state.copy(
                    config = loaded.config,
                    configSource = loaded.source,
                    activeBotId = resolvedBotId,
                    messages = store.getMessages(resolvedBotId),
                    messageCounts = store.getMessageCounts(loaded.config.bots.map { it.id })
                )
            }
            if (configChanged) {
                runCatching {
                    TileService.getUpdater(application).requestUpdate(OrcaWearTileService::class.java)
                }
                restartStreamIfActive()
            }
        }
    }

    // --- Foreground / background lifecycle -----------------------------------

    fun setAppInForeground(foreground: Boolean) {
        _state.update { it.copy(isAppInForeground = foreground) }
        if (foreground) {
            NtfyListenerService.stop(application)
            startForegroundStream()
            scope.launch {
                store.clearUnread(_state.value.activeBotId)
                refreshStateFromStore()
            }
        } else {
            stopActiveStream()
            handleAppBackgrounded()
        }
    }

    private fun handleAppBackgrounded() {
        val current = _state.value
        val mode = current.settings.backgroundNotifyMode
        if (current.config.ntfyTopic.isBlank() || mode == BackgroundNotifyMode.OFF) {
            NtfyListenerService.stop(application)
            return
        }
        when (mode) {
            BackgroundNotifyMode.ALWAYS_ON -> NtfyListenerService.start(application)
            BackgroundNotifyMode.SMART_WINDOW -> {
                if (smartWindowRemainingMs() > 0L) {
                    NtfyListenerService.start(application)
                } else {
                    NtfyListenerService.stop(application)
                }
            }
            BackgroundNotifyMode.OFF -> Unit
        }
    }

    fun smartWindowRemainingMs(): Long {
        val lastOutgoing = _state.value.lastOutgoingAtMs
        if (lastOutgoing <= 0L) return 0L
        val elapsed = System.currentTimeMillis() - lastOutgoing
        return (SMART_WINDOW_MS - elapsed).coerceAtLeast(0L)
    }

    private fun markOutgoingNow() {
        val wasInBackground = !_state.value.isAppInForeground
        _state.update { it.copy(lastOutgoingAtMs = System.currentTimeMillis()) }
        if (wasInBackground) {
            // e.g. Direct Reply from a notification refreshes the Smart Window
            handleAppBackgrounded()
        }
    }

    // --- ntfy stream (single connection, owned here) --------------------------

    fun startForegroundStream() {
        val cfg = _state.value.config
        if (cfg.ntfyTopic.isBlank()) {
            _state.update { it.copy(ntfyState = NtfyConnectionState.DISABLED) }
            return
        }
        synchronized(streamLock) {
            if (ntfyJob?.isActive == true && streamOwner == StreamOwner.FOREGROUND) return
            ntfyJob?.cancel()
            streamOwner = StreamOwner.FOREGROUND
            ntfyJob = scope.launch { collectNtfyStream(cfg) }
        }
    }

    fun startServiceStream() {
        if (_state.value.isAppInForeground) return
        val cfg = _state.value.config
        if (cfg.ntfyTopic.isBlank()) {
            _state.update { it.copy(ntfyState = NtfyConnectionState.DISABLED) }
            return
        }
        synchronized(streamLock) {
            if (ntfyJob?.isActive == true && streamOwner == StreamOwner.SERVICE) return
            ntfyJob?.cancel()
            streamOwner = StreamOwner.SERVICE
            ntfyJob = scope.launch { collectNtfyStream(cfg) }
        }
    }

    fun onListenerServiceDestroyed() {
        synchronized(streamLock) {
            if (streamOwner == StreamOwner.SERVICE) {
                ntfyJob?.cancel()
                ntfyJob = null
                streamOwner = StreamOwner.NONE
            }
        }
    }

    private fun stopActiveStream() {
        synchronized(streamLock) {
            ntfyJob?.cancel()
            ntfyJob = null
            streamOwner = StreamOwner.NONE
        }
    }

    private fun restartStreamIfActive() {
        synchronized(streamLock) {
            if (ntfyJob?.isActive != true) return
            val owner = streamOwner
            ntfyJob?.cancel()
            ntfyJob = null
            streamOwner = StreamOwner.NONE
            when (owner) {
                StreamOwner.FOREGROUND -> startForegroundStream()
                StreamOwner.SERVICE -> startServiceStream()
                StreamOwner.NONE -> Unit
            }
        }
    }

    private suspend fun collectNtfyStream(cfg: AppConfig) {
        ntfyStreamClient.streamMessages(
            ntfyBaseUrl = cfg.ntfyBaseUrl,
            ntfyTopic = cfg.ntfyTopic,
            ntfyToken = cfg.ntfyToken,
            initialSinceSec = seedSinceSec(),
            onStateChange = { connectionState ->
                _state.update { it.copy(ntfyState = connectionState) }
            }
        ).collect { event ->
            handleIncomingEvent(event)
        }
    }

    private fun seedSinceSec(): Long {
        val persisted = store.getLastNtfyEventTimeSec()
        if (persisted <= 0L) return 0L
        val nowSec = System.currentTimeMillis() / 1000L
        // Bound the cursor to the last 24h; older cursors fall back to since=24h
        return if (persisted >= nowSec - NTFY_CURSOR_BOUNDS_SEC) persisted else 0L
    }

    private fun handleIncomingEvent(event: NtfyEvent) {
        val current = _state.value
        val targetBotId = NtfyStreamParser.resolveTargetBotId(
            title = event.title,
            bots = current.config.bots,
            activeBotId = current.activeBotId
        )
        val timestampMs = if (event.time > 0L) event.time * 1000L else System.currentTimeMillis()
        val incomingMessage = ChatMessage(
            id = "ntfy_${event.id}",
            botId = targetBotId,
            sender = MessageSender.BOT,
            text = event.message.orEmpty().trim(),
            timestampMs = timestampMs,
            status = SendStatus.SENT,
            externalId = event.id
        )

        val inserted = store.appendIncomingIfNew(incomingMessage)
        if (event.time > 0L) {
            store.updateLastNtfyEventTimeSec(event.time)
        }
        if (!inserted) return

        clearAwaitingReply(targetBotId)

        val visibleInForeground = current.isAppInForeground && targetBotId == current.activeBotId
        if (!visibleInForeground) {
            store.incrementUnread(targetBotId)
        }
        if (!current.isAppInForeground) {
            val bot = current.config.bots.firstOrNull { it.id == targetBotId }
            if (bot != null) {
                NotificationHelper.postReplyNotification(application, bot, incomingMessage.text)
            }
        }
        if (visibleInForeground) {
            haptics.play(HapticCue.RECEIVED)
        }

        refreshStateFromStore()
    }

    // --- Bot selection & settings ---------------------------------------------

    fun selectBot(botId: String) {
        scope.launch {
            val target = _state.value.config.bots
                .firstOrNull { it.id.equals(botId, ignoreCase = true) }
                ?: return@launch
            store.updateSettings { it.copy(activeBotId = target.id) }
            store.clearUnread(target.id)
            val botIds = _state.value.config.bots.map { it.id }
            _state.update { state ->
                state.copy(
                    settings = store.getSettings(),
                    activeBotId = target.id,
                    messages = store.getMessages(target.id),
                    messageCounts = store.getMessageCounts(botIds),
                    unreadCountsByBot = store.getUnreadCounts()
                )
            }
            haptics.play(HapticCue.TAP)
        }
    }

    fun toggleVoiceAutoSend() {
        scope.launch {
            val updated = store.updateSettings { it.copy(voiceAutoSend = !it.voiceAutoSend) }
            _state.update { it.copy(settings = updated) }
            haptics.play(HapticCue.TAP)
        }
    }

    fun cycleBackgroundNotifyMode() {
        scope.launch {
            val updated = store.updateSettings { settings ->
                val next = when (settings.backgroundNotifyMode) {
                    BackgroundNotifyMode.SMART_WINDOW -> BackgroundNotifyMode.ALWAYS_ON
                    BackgroundNotifyMode.ALWAYS_ON -> BackgroundNotifyMode.OFF
                    BackgroundNotifyMode.OFF -> BackgroundNotifyMode.SMART_WINDOW
                }
                settings.copy(backgroundNotifyMode = next)
            }
            _state.update { it.copy(settings = updated) }
            haptics.play(HapticCue.TAP)
        }
    }

    fun cycleVoiceLanguage() {
        scope.launch {
            val updated = store.updateSettings { settings ->
                val next = when (settings.voiceLanguage) {
                    VoiceLanguage.AUTO -> VoiceLanguage.ID
                    VoiceLanguage.ID -> VoiceLanguage.EN
                    VoiceLanguage.EN -> VoiceLanguage.AUTO
                }
                settings.copy(voiceLanguage = next)
            }
            _state.update { it.copy(settings = updated) }
            haptics.play(HapticCue.TAP)
        }
    }

    // --- Messaging ------------------------------------------------------------

    fun sendMessage(text: String, via: String) {
        val trimmed = text.trim()
        if (trimmed.isEmpty()) return
        scope.launch {
            val bot = activeBot() ?: return@launch
            val outgoing = ChatMessage(
                id = UUID.randomUUID().toString(),
                botId = bot.id,
                sender = MessageSender.USER,
                text = trimmed,
                timestampMs = System.currentTimeMillis(),
                status = SendStatus.SENDING,
                via = via
            )
            store.appendMessage(outgoing)
            markOutgoingNow()
            refreshStateFromStore()
            dispatchWebhook(bot, outgoing)
        }
    }

    fun sendDirectReply(botId: String, text: String) {
        val trimmed = text.trim()
        if (trimmed.isEmpty()) return
        scope.launch {
            val bot = _state.value.config.bots
                .firstOrNull { it.id.equals(botId, ignoreCase = true) }
                ?: return@launch
            val outgoing = ChatMessage(
                id = UUID.randomUUID().toString(),
                botId = bot.id,
                sender = MessageSender.USER,
                text = trimmed,
                timestampMs = System.currentTimeMillis(),
                status = SendStatus.SENDING,
                via = "notification"
            )
            store.appendMessage(outgoing)
            markOutgoingNow()
            refreshStateFromStore()
            dispatchWebhook(bot, outgoing)
        }
    }

    fun retryMessage(messageId: String) {
        scope.launch {
            val bot = activeBot() ?: return@launch
            val target = store.getMessages(bot.id).firstOrNull { it.id == messageId }
                ?: return@launch
            if (target.sender != MessageSender.USER || target.status != SendStatus.FAILED) {
                return@launch
            }
            store.updateMessageStatus(bot.id, messageId, SendStatus.SENDING)
            markOutgoingNow()
            refreshStateFromStore()
            dispatchWebhook(bot, target.copy(status = SendStatus.SENDING))
        }
    }

    fun clearActiveBotHistory() {
        clearBotHistory(_state.value.activeBotId)
    }

    fun clearBotHistory(botId: String) {
        scope.launch {
            store.clearBotHistory(botId)
            store.clearUnread(botId)
            clearAwaitingReply(botId)
            refreshStateFromStore()
            haptics.play(HapticCue.TAP)
        }
    }

    private suspend fun dispatchWebhook(bot: BotConfig, message: ChatMessage) {
        setInFlight(+1)
        val result = webhookClient.sendMessage(
            bot = bot,
            via = message.via ?: "voice",
            text = message.text
        )
        setInFlight(-1)

        when (result) {
            is WebhookResult.Success -> {
                store.updateMessageStatus(bot.id, message.id, SendStatus.SENT)
                if (_state.value.config.ntfyTopic.isNotBlank()) {
                    markAwaitingReply(bot.id)
                }
                haptics.play(HapticCue.SENT)
            }

            is WebhookResult.DemoMode -> {
                store.updateMessageStatus(bot.id, message.id, SendStatus.SENT)
                val demoReply = ChatMessage(
                    id = UUID.randomUUID().toString(),
                    botId = bot.id,
                    sender = MessageSender.BOT,
                    text = "Mode demo aktif — webhook ${bot.name} belum diisi. Salin bots.example.json ke bots.local.json lalu jalankan ./scripts/push-config.sh via ADB.",
                    timestampMs = System.currentTimeMillis(),
                    status = SendStatus.SENT
                )
                store.appendMessage(demoReply)
                haptics.play(HapticCue.SENT)
            }

            is WebhookResult.Failure -> {
                store.updateMessageStatus(
                    bot.id,
                    message.id,
                    SendStatus.FAILED,
                    errorReason = conciseErrorReason(result.reason)
                )
                haptics.play(HapticCue.ERROR)
            }
        }

        refreshStateFromStore()
    }

    // --- Awaiting-reply ("bot lagi mikir") ------------------------------------

    private fun markAwaitingReply(botId: String) {
        awaitingReplyTimeoutJobs[botId]?.cancel()
        _state.update { it.copy(awaitingReplyBotIds = it.awaitingReplyBotIds + botId) }
        awaitingReplyTimeoutJobs[botId] = scope.launch {
            delay(AWAITING_REPLY_TIMEOUT_MS)
            clearAwaitingReply(botId)
        }
    }

    private fun clearAwaitingReply(botId: String) {
        awaitingReplyTimeoutJobs.remove(botId)?.cancel()
        _state.update { it.copy(awaitingReplyBotIds = it.awaitingReplyBotIds - botId) }
    }

    // --- Helpers ---------------------------------------------------------------

    private fun setInFlight(delta: Int) {
        val sending = synchronized(flightLock) {
            inFlightCount = (inFlightCount + delta).coerceAtLeast(0)
            inFlightCount > 0
        }
        _state.update { it.copy(isSending = sending) }
    }

    private fun refreshStateFromStore() {
        val current = _state.value
        val botIds = current.config.bots.map { it.id }
        _state.update { state ->
            state.copy(
                messages = store.getMessages(state.activeBotId),
                messageCounts = store.getMessageCounts(botIds),
                unreadCountsByBot = store.getUnreadCounts()
            )
        }
    }

    private fun conciseErrorReason(reason: String): String {
        val trimmed = reason.trim()
        val httpMatch = HTTP_STATUS_REGEX.find(trimmed)
        if (httpMatch != null) {
            return httpMatch.groupValues[1]
        }
        val cleaned = trimmed.replace(WHITESPACE_REGEX, " ")
        return if (cleaned.length <= MAX_ERROR_REASON_CHARS) {
            cleaned
        } else {
            cleaned.take(MAX_ERROR_REASON_CHARS)
        }
    }

    companion object {
        const val SMART_WINDOW_MS = 15 * 60 * 1000L
        const val AWAITING_REPLY_TIMEOUT_MS = 90_000L
        private const val NTFY_CURSOR_BOUNDS_SEC = 24 * 60 * 60L
        private const val MAX_ERROR_REASON_CHARS = 24
        private val HTTP_STATUS_REGEX = Regex("^HTTP (\\d{3})$")
        private val WHITESPACE_REGEX = Regex("\\s+")
    }
}
