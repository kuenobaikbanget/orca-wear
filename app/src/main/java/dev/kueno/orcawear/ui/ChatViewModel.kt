package dev.kueno.orcawear.ui

import android.app.Application
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import dev.kueno.orcawear.OrcaWearApplication
import dev.kueno.orcawear.data.ConfigSource
import dev.kueno.orcawear.model.AppConfig
import dev.kueno.orcawear.model.BackgroundNotifyMode
import dev.kueno.orcawear.model.BotConfig
import dev.kueno.orcawear.model.ChatMessage
import dev.kueno.orcawear.model.VoiceLanguage
import dev.kueno.orcawear.data.ConfigLoader
import dev.kueno.orcawear.network.NtfyConnectionState
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update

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
    val unreadCountsByBot: Map<String, Int> = emptyMap(),
    val isSending: Boolean = false,
    val isAwaitingReply: Boolean = false,
    val voiceAutoSend: Boolean = true,
    val backgroundNotifyMode: BackgroundNotifyMode = BackgroundNotifyMode.SMART_WINDOW,
    val voiceLanguage: VoiceLanguage = VoiceLanguage.AUTO,
    val pendingVoiceConfirmText: String? = null,
    val activeSheet: ActiveSheet = ActiveSheet.NONE,
    val ntfyState: NtfyConnectionState = NtfyConnectionState.DISABLED,
    val avatarVersion: Int = 0
) {
    val activeBot: BotConfig
        get() = config.bots.firstOrNull { it.id == activeBotId }
            ?: config.bots.firstOrNull()
            ?: ConfigLoader.defaultFallbackConfig.bots.first()

    val hasUnreadOtherBots: Boolean
        get() = unreadCountsByBot.any { (botId, count) -> botId != activeBotId && count > 0 }
}

/**
 * Thin UI layer over the app-scoped [dev.kueno.orcawear.ChatRepository]. All chat
 * data, settings, the ntfy stream and persistence live in the repository; this
 * ViewModel only keeps sheet/overlay-local UI state and maps repository state to
 * [ChatUiState].
 */
class ChatViewModel(application: Application) : AndroidViewModel(application) {

    private val repository = (application as OrcaWearApplication).chatRepository

    private data class LocalUiState(
        val activeSheet: ActiveSheet = ActiveSheet.NONE,
        val pendingVoiceConfirmText: String? = null,
        val avatarVersion: Int = 0
    )

    private val _localState = MutableStateFlow(LocalUiState())

    val uiState: StateFlow<ChatUiState> = combine(repository.state, _localState) { repo, local ->
        ChatUiState(
            config = repo.config,
            configSource = repo.configSource,
            activeBotId = repo.activeBotId,
            messages = repo.messages,
            messageCounts = repo.messageCounts,
            unreadCountsByBot = repo.unreadCountsByBot,
            isSending = repo.isSending,
            isAwaitingReply = repo.awaitingReplyBotIds.contains(repo.activeBotId),
            voiceAutoSend = repo.settings.voiceAutoSend,
            backgroundNotifyMode = repo.settings.backgroundNotifyMode,
            voiceLanguage = repo.settings.voiceLanguage,
            pendingVoiceConfirmText = local.pendingVoiceConfirmText,
            activeSheet = local.activeSheet,
            ntfyState = repo.ntfyState,
            avatarVersion = local.avatarVersion
        )
    }.stateIn(viewModelScope, SharingStarted.Eagerly, ChatUiState())

    fun onAppForegrounded() {
        repository.setAppInForeground(true)
        reloadConfigAndAvatars()
    }

    fun onAppBackgrounded() {
        repository.setAppInForeground(false)
    }

    fun reloadConfigAndAvatars() {
        AvatarRepository.clearCache()
        repository.reloadConfig()
        _localState.update { it.copy(avatarVersion = it.avatarVersion + 1) }
    }

    fun selectBot(botId: String, closeSheet: Boolean = true) {
        repository.selectBot(botId)
        _localState.update { state ->
            state.copy(
                activeSheet = if (closeSheet) ActiveSheet.NONE else state.activeSheet,
                pendingVoiceConfirmText = null
            )
        }
    }

    fun openSheet(sheet: ActiveSheet) {
        _localState.update { it.copy(activeSheet = sheet) }
    }

    fun dismissSheet() {
        _localState.update { it.copy(activeSheet = ActiveSheet.NONE) }
    }

    fun toggleVoiceAutoSend() {
        repository.toggleVoiceAutoSend()
    }

    fun cycleBackgroundNotifyMode() {
        repository.cycleBackgroundNotifyMode()
    }

    fun cycleVoiceLanguage() {
        repository.cycleVoiceLanguage()
    }

    fun clearActiveChat() {
        repository.clearActiveBotHistory()
    }

    fun onVoiceRecognized(rawText: String) {
        val text = rawText.trim()
        if (text.isEmpty()) return

        if (uiState.value.voiceAutoSend) {
            sendMessage(text = text, via = "voice")
        } else {
            _localState.update { it.copy(pendingVoiceConfirmText = text) }
        }
    }

    fun confirmPendingVoice() {
        val text = _localState.value.pendingVoiceConfirmText?.trim().orEmpty()
        _localState.update { it.copy(pendingVoiceConfirmText = null) }
        if (text.isNotEmpty()) {
            sendMessage(text = text, via = "voice")
        }
    }

    fun cancelPendingVoice() {
        _localState.update { it.copy(pendingVoiceConfirmText = null) }
    }

    fun sendMessage(text: String, via: String) {
        if (text.trim().isEmpty()) return
        repository.sendMessage(text, via)
        _localState.update { it.copy(activeSheet = ActiveSheet.NONE) }
    }

    fun retryMessage(messageId: String) {
        repository.retryMessage(messageId)
    }
}
