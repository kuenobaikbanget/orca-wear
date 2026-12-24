package dev.kueno.orcawear.ui

import android.app.Application
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import dev.kueno.orcawear.data.ChatStore
import dev.kueno.orcawear.data.ConfigLoader
import dev.kueno.orcawear.data.ConfigSource
import dev.kueno.orcawear.model.AppConfig
import dev.kueno.orcawear.model.BotConfig
import dev.kueno.orcawear.model.ChatMessage
import dev.kueno.orcawear.model.MessageSender
import dev.kueno.orcawear.model.SendStatus
import dev.kueno.orcawear.network.NtfyConnectionState
import dev.kueno.orcawear.network.NtfyStreamClient
import dev.kueno.orcawear.network.NtfyStreamParser
import dev.kueno.orcawear.network.WebhookClient
import dev.kueno.orcawear.network.WebhookResult
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import java.io.File
import java.util.UUID

enum class ActiveSheet {
    NONE,
    BOT_SWITCHER,
    KEYBOARD_INPUT
}

data class ChatUiState(
    val config: AppConfig = ConfigLoader.defaultFallbackConfig,
    val configSource: ConfigSource = ConfigSource.BUILTIN_FALLBACK,
    val activeBotId: String = "cola",
    val messages: List<ChatMessage> = emptyList(),
    val messageCounts: Map<String, Int> = emptyMap(),
    val isSending: Boolean = false,
    val voiceAutoSend: Boolean = true,
    val pendingVoiceConfirmText: String? = null,
    val activeSheet: ActiveSheet = ActiveSheet.NONE,
    val ntfyState: NtfyConnectionState = NtfyConnectionState.DISABLED,
    val avatarVersion: Int = 0
) {
    val activeBot: BotConfig
        get() = config.bots.firstOrNull { it.id == activeBotId }
            ?: config.bots.firstOrNull()
            ?: ConfigLoader.defaultFallbackConfig.bots.first()
}

class ChatViewModel(application: Application) : AndroidViewModel(application) {
    private val store = ChatStore(File(application.filesDir, ChatStore.STORE_FILENAME))
    private val webhookClient = WebhookClient()
    private val ntfyStreamClient = NtfyStreamClient()
    private val haptics = HapticFeedbackHelper(application)

    private var ntfyJob: Job? = null
    private var inFlightCount = 0

    private val _uiState = MutableStateFlow(loadInitialState())
    val uiState: StateFlow<ChatUiState> = _uiState.asStateFlow()

    private fun loadInitialState(): ChatUiState {
        val loaded = ConfigLoader.load(getApplication())
        val savedSettings = store.getSettings()
        val resolvedBotId = loaded.config.bots
            .firstOrNull { it.id.equals(savedSettings.activeBotId, ignoreCase = true) }
            ?.id
            ?: loaded.config.bots.firstOrNull()?.id
            ?: "cola"

        val botIds = loaded.config.bots.map { it.id }
        return ChatUiState(
            config = loaded.config,
            configSource = loaded.source,
            activeBotId = resolvedBotId,
            messages = store.getMessages(resolvedBotId),
            messageCounts = store.getMessageCounts(botIds),
            voiceAutoSend = savedSettings.voiceAutoSend,
            ntfyState = if (loaded.config.ntfyTopic.isBlank()) {
                NtfyConnectionState.DISABLED
            } else {
                NtfyConnectionState.CONNECTING
            }
        )
    }

    fun reloadConfigAndAvatars() {
        AvatarRepository.clearCache()
        val loaded = ConfigLoader.load(getApplication())
        val currentBotId = _uiState.value.activeBotId
        val resolvedBotId = loaded.config.bots
            .firstOrNull { it.id.equals(currentBotId, ignoreCase = true) }
            ?.id
            ?: loaded.config.bots.firstOrNull()?.id
            ?: "cola"

        val botIds = loaded.config.bots.map { it.id }
        val configChanged = loaded.config != _uiState.value.config
        _uiState.update { state ->
            state.copy(
                config = loaded.config,
                configSource = loaded.source,
                activeBotId = resolvedBotId,
                messages = store.getMessages(resolvedBotId),
                messageCounts = store.getMessageCounts(botIds),
                avatarVersion = state.avatarVersion + 1
            )
        }
        if (configChanged && ntfyJob?.isActive == true) {
            stopNtfyStream()
            startNtfyStream()
        }
    }

    fun startNtfyStream() {
        val cfg = _uiState.value.config
        if (cfg.ntfyTopic.isBlank()) {
            _uiState.update { it.copy(ntfyState = NtfyConnectionState.DISABLED) }
            return
        }
        if (ntfyJob?.isActive == true) return

        ntfyJob = viewModelScope.launch {
            ntfyStreamClient.streamMessages(
                ntfyBaseUrl = cfg.ntfyBaseUrl,
                ntfyTopic = cfg.ntfyTopic,
                ntfyToken = cfg.ntfyToken,
                onStateChange = { state ->
                    _uiState.update { it.copy(ntfyState = state) }
                }
            ).collect { event ->
                val currentState = _uiState.value
                val targetBotId = NtfyStreamParser.resolveTargetBotId(
                    title = event.title,
                    bots = currentState.config.bots,
                    activeBotId = currentState.activeBotId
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
                if (inserted) {
                    refreshActiveThread()
                    if (targetBotId == _uiState.value.activeBotId) {
                        haptics.play(HapticCue.RECEIVED)
                    }
                }
            }
        }
    }

    fun stopNtfyStream() {
        ntfyJob?.cancel()
        ntfyJob = null
    }

    fun selectBot(botId: String, closeSheet: Boolean = true) {
        val target = _uiState.value.config.bots
            .firstOrNull { it.id.equals(botId, ignoreCase = true) }
            ?: return

        store.updateSettings { it.copy(activeBotId = target.id) }
        val botIds = _uiState.value.config.bots.map { it.id }
        _uiState.update { state ->
            state.copy(
                activeBotId = target.id,
                messages = store.getMessages(target.id),
                messageCounts = store.getMessageCounts(botIds),
                activeSheet = if (closeSheet) ActiveSheet.NONE else state.activeSheet,
                pendingVoiceConfirmText = null
            )
        }
        haptics.play(HapticCue.TAP)
    }

    fun openSheet(sheet: ActiveSheet) {
        _uiState.update { it.copy(activeSheet = sheet) }
    }

    fun dismissSheet() {
        _uiState.update { it.copy(activeSheet = ActiveSheet.NONE) }
    }

    fun toggleVoiceAutoSend() {
        val updated = store.updateSettings { it.copy(voiceAutoSend = !it.voiceAutoSend) }
        _uiState.update { it.copy(voiceAutoSend = updated.voiceAutoSend) }
        haptics.play(HapticCue.TAP)
    }

    fun clearActiveChat() {
        val activeId = _uiState.value.activeBotId
        store.clearBotHistory(activeId)
        refreshActiveThread()
        haptics.play(HapticCue.TAP)
    }

    fun onVoiceRecognized(rawText: String) {
        val text = rawText.trim()
        if (text.isEmpty()) return

        if (_uiState.value.voiceAutoSend) {
            sendMessage(text = text, via = "voice")
        } else {
            _uiState.update { it.copy(pendingVoiceConfirmText = text) }
        }
    }

    fun confirmPendingVoice() {
        val text = _uiState.value.pendingVoiceConfirmText?.trim().orEmpty()
        _uiState.update { it.copy(pendingVoiceConfirmText = null) }
        if (text.isNotEmpty()) {
            sendMessage(text = text, via = "voice")
        }
    }

    fun cancelPendingVoice() {
        _uiState.update { it.copy(pendingVoiceConfirmText = null) }
    }

    fun sendMessage(text: String, via: String) {
        val trimmed = text.trim()
        if (trimmed.isEmpty()) return

        val bot = _uiState.value.activeBot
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
        _uiState.update { it.copy(activeSheet = ActiveSheet.NONE) }
        refreshActiveThread()

        dispatchWebhook(bot = bot, message = outgoing)
    }

    fun retryMessage(messageId: String) {
        val bot = _uiState.value.activeBot
        val target = store.getMessages(bot.id).firstOrNull { it.id == messageId } ?: return
        if (target.sender != MessageSender.USER || target.status != SendStatus.FAILED) return

        store.updateMessageStatus(bot.id, messageId, SendStatus.SENDING)
        refreshActiveThread()
        dispatchWebhook(bot = bot, message = target.copy(status = SendStatus.SENDING))
    }

    private fun dispatchWebhook(bot: BotConfig, message: ChatMessage) {
        viewModelScope.launch {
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
                    store.updateMessageStatus(bot.id, message.id, SendStatus.FAILED)
                    haptics.play(HapticCue.ERROR)
                }
            }

            refreshActiveThread()
        }
    }

    private fun setInFlight(delta: Int) {
        inFlightCount = (inFlightCount + delta).coerceAtLeast(0)
        _uiState.update { it.copy(isSending = inFlightCount > 0) }
    }

    private fun refreshActiveThread() {
        val state = _uiState.value
        val botIds = state.config.bots.map { it.id }
        _uiState.update { current ->
            current.copy(
                messages = store.getMessages(current.activeBotId),
                messageCounts = store.getMessageCounts(botIds)
            )
        }
    }

    override fun onCleared() {
        super.onCleared()
        stopNtfyStream()
    }
}
