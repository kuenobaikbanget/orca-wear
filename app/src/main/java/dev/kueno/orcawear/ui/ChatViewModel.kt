package dev.kueno.orcawear.ui

import android.app.Application
import androidx.compose.runtime.Immutable
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import dev.kueno.orcawear.OrcaWearApplication
import dev.kueno.orcawear.data.ConfigSource
import dev.kueno.orcawear.model.AppConfig
import dev.kueno.orcawear.model.BackgroundNotifyMode
import dev.kueno.orcawear.model.BotConfig
import dev.kueno.orcawear.model.BridgeStatusUiState
import dev.kueno.orcawear.model.ChatAction
import dev.kueno.orcawear.model.ChatMessage
import dev.kueno.orcawear.model.ConfigSyncUiState
import dev.kueno.orcawear.model.PairWatchUiState
import dev.kueno.orcawear.model.VoiceLanguage
import dev.kueno.orcawear.data.ConfigLoader
import dev.kueno.orcawear.network.NtfyConnectionState
import dev.kueno.orcawear.tile.TileResourcesVersion
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

enum class ActiveSheet {
    NONE,
    BOT_SWITCHER,
    KEYBOARD_INPUT,
    GROUP_TARGET_PICKER,
    STATUS_AUTOMATIONS,
    PAIR_WATCH
}

@Immutable
data class ChatUiState(
    val config: AppConfig = ConfigLoader.defaultFallbackConfig,
    val configSource: ConfigSource = ConfigSource.BUILTIN_FALLBACK,
    val activeBotId: String = "cola",
    val messages: List<ChatMessage> = emptyList(),
    val messageCounts: Map<String, Int> = emptyMap(),
    val unreadCountsByBot: Map<String, Int> = emptyMap(),
    val isSending: Boolean = false,
    val isAwaitingReply: Boolean = false,
    val pendingAttentionBotIds: Set<String> = emptySet(),
    val isAppInForeground: Boolean = false,
    val voiceAutoSend: Boolean = true,
    val backgroundNotifyMode: BackgroundNotifyMode = BackgroundNotifyMode.SMART_WINDOW,
    val voiceLanguage: VoiceLanguage = VoiceLanguage.AUTO,
    val pendingVoiceConfirmText: String? = null,
    val selectedGroupTarget: String? = null,
    val activeSheet: ActiveSheet = ActiveSheet.NONE,
    val ntfyState: NtfyConnectionState = NtfyConnectionState.DISABLED,
    val avatarVersion: Int = 0,
    val bridgeStatus: BridgeStatusUiState = BridgeStatusUiState(),
    val configSync: ConfigSyncUiState = ConfigSyncUiState(),
    val pairWatch: PairWatchUiState = PairWatchUiState()
) {
    val activeBot: BotConfig
        get() = config.bots.firstOrNull { it.id == activeBotId }
            ?: config.bots.firstOrNull()
            ?: ConfigLoader.defaultFallbackConfig.bots.first()

    val hasUnreadOtherBots: Boolean
        get() = unreadCountsByBot.any { (botId, count) -> botId != activeBotId && count > 0 }

    val hasPendingAttention: Boolean
        get() = pendingAttentionBotIds.isNotEmpty()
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
        val pendingVoiceConfirmBotId: String? = null,
        val selectedGroupTargetByBot: Map<String, String> = emptyMap(),
        val avatarVersion: Int = 0
    )

    private val _localState = MutableStateFlow(LocalUiState())
    private val avatarFingerprintMutex = Mutex()
    private var avatarDirFingerprint: String? = null

    val uiState: StateFlow<ChatUiState> = combine(repository.state, _localState) { repo, local ->
        val activeBot = repo.config.bots.firstOrNull { it.id == repo.activeBotId }
            ?: repo.config.bots.firstOrNull()
            ?: ConfigLoader.defaultFallbackConfig.bots.first()
        val resolvedGroupTarget = resolveSelectedGroupTarget(
            bot = activeBot,
            preferredToken = local.selectedGroupTargetByBot[activeBot.id]
        )
        ChatUiState(
            config = repo.config,
            configSource = repo.configSource,
            activeBotId = repo.activeBotId,
            messages = repo.messages,
            messageCounts = repo.messageCounts,
            unreadCountsByBot = repo.unreadCountsByBot,
            isSending = repo.isSending,
            isAwaitingReply = repo.awaitingReplyBotIds.contains(repo.activeBotId),
            pendingAttentionBotIds = repo.pendingAttentionBotIds,
            isAppInForeground = repo.isAppInForeground,
            voiceAutoSend = repo.settings.voiceAutoSend,
            backgroundNotifyMode = repo.settings.backgroundNotifyMode,
            voiceLanguage = repo.settings.voiceLanguage,
            pendingVoiceConfirmText = local.pendingVoiceConfirmText,
            selectedGroupTarget = resolvedGroupTarget,
            activeSheet = local.activeSheet,
            ntfyState = repo.ntfyState,
            avatarVersion = local.avatarVersion,
            bridgeStatus = repo.bridgeStatus,
            configSync = repo.configSync,
            pairWatch = repo.pairWatch
        )
    }.stateIn(viewModelScope, SharingStarted.Eagerly, ChatUiState())

    fun onAppForegrounded() {
        repository.setAppInForeground(true)
        reloadConfigAndAvatars()
    }

    fun onAppBackgrounded() {
        repository.setAppInForeground(false)
    }

    /** Marks that a system voice/keyboard activity is about to open (transient background). */
    fun onExternalInputLaunched() {
        repository.notifyExternalInputLaunched()
    }

    /** Marks that the system voice/keyboard activity returned (result or cancel). */
    fun onExternalInputFinished() {
        repository.notifyExternalInputFinished()
    }

    fun reloadConfigAndAvatars() {
        // No AvatarRepository.clearCache(): cached bitmaps are validated against
        // file lastModified on Dispatchers.IO, so clearing here only forced
        // redundant re-decodes on every onStart.
        repository.reloadConfig()
        viewModelScope.launch {
            // Serialize foreground reloads so an older directory scan cannot
            // overwrite a newer fingerprint or bump the version out of order.
            avatarFingerprintMutex.withLock {
                val fingerprint = withContext(Dispatchers.IO) {
                    TileResourcesVersion.avatarDirFingerprint(
                        AvatarRepository.avatarsDir(getApplication<Application>())
                    )
                }
                val previous = avatarDirFingerprint
                avatarDirFingerprint = fingerprint
                // The first scan establishes the baseline; BotAvatar's initial
                // IO load already sees those files. Later scans bump only when
                // a name, mtime, or length actually changed.
                if (previous != null && previous != fingerprint) {
                    _localState.update { it.copy(avatarVersion = it.avatarVersion + 1) }
                }
            }
        }
    }

    fun selectBot(botId: String, closeSheet: Boolean = true) {
        repository.selectBot(botId)
        _localState.update { state ->
            state.copy(
                activeSheet = if (closeSheet) ActiveSheet.NONE else state.activeSheet,
                pendingVoiceConfirmText = null,
                pendingVoiceConfirmBotId = null
            )
        }
    }

    fun openSheet(sheet: ActiveSheet) {
        _localState.update { it.copy(activeSheet = sheet) }
    }

    fun dismissSheet() {
        _localState.update { it.copy(activeSheet = ActiveSheet.NONE) }
    }

    /** Updates the active group's selected target (`@Tiko`, `@Pixa`, `@all`). */
    fun selectGroupTarget(targetToken: String, closeSheet: Boolean = true) {
        val activeBot = uiState.value.activeBot
        val resolved = resolveSelectedGroupTarget(activeBot, targetToken) ?: return
        _localState.update { state ->
            state.copy(
                selectedGroupTargetByBot = state.selectedGroupTargetByBot + (activeBot.id to resolved),
                activeSheet = if (closeSheet && state.activeSheet == ActiveSheet.GROUP_TARGET_PICKER) {
                    ActiveSheet.NONE
                } else {
                    state.activeSheet
                }
            )
        }
    }

    /** Cycles the target on the Voice Confirm overlay (`@Tiko` -> `@Pixa` -> `@all`). */
    fun cyclePendingVoiceGroupTarget() {
        val currentUi = uiState.value
        val local = _localState.value
        val pendingText = local.pendingVoiceConfirmText ?: return
        val targetBotId = local.pendingVoiceConfirmBotId ?: currentUi.activeBotId
        val targetBot = currentUi.config.bots.firstOrNull { it.id == targetBotId }
            ?: currentUi.activeBot
        if (!targetBot.isGroup || targetBot.members.isEmpty()) return

        val currentTarget = extractLeadingGroupMention(pendingText, targetBot)
            ?: resolveSelectedGroupTarget(targetBot, local.selectedGroupTargetByBot[targetBot.id])
        val nextTarget = cycleGroupTarget(targetBot, currentTarget) ?: return
        val updatedText = replaceOrApplyGroupMention(nextTarget, pendingText, targetBot)
        _localState.update { state ->
            state.copy(
                pendingVoiceConfirmText = updatedText,
                selectedGroupTargetByBot = state.selectedGroupTargetByBot + (targetBot.id to nextTarget)
            )
        }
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

    fun onVoiceRecognized(rawText: String, targetBotId: String? = null) {
        val text = rawText.trim()
        if (text.isEmpty()) return

        if (uiState.value.voiceAutoSend) {
            sendMessage(text = text, via = "voice", targetBotId = targetBotId)
        } else {
            _localState.update {
                it.copy(
                    pendingVoiceConfirmText = text,
                    pendingVoiceConfirmBotId = targetBotId
                )
            }
        }
    }

    fun confirmPendingVoice() {
        val local = _localState.value
        val text = local.pendingVoiceConfirmText?.trim().orEmpty()
        val targetBotId = local.pendingVoiceConfirmBotId
        _localState.update {
            it.copy(pendingVoiceConfirmText = null, pendingVoiceConfirmBotId = null)
        }
        if (text.isNotEmpty()) {
            sendMessage(text = text, via = "voice", targetBotId = targetBotId)
        }
    }

    fun cancelPendingVoice() {
        _localState.update {
            it.copy(pendingVoiceConfirmText = null, pendingVoiceConfirmBotId = null)
        }
    }

    fun sendMessage(text: String, via: String, targetBotId: String? = null) {
        if (text.trim().isEmpty()) return
        repository.sendMessage(text, via, targetBotId)
        _localState.update { it.copy(activeSheet = ActiveSheet.NONE) }
    }

    fun retryMessage(messageId: String) {
        repository.retryMessage(messageId)
    }

    /** Fires one action button on a bot message (Allow / Deny / choice). */
    fun onTriggerAction(messageId: String, action: ChatAction) {
        repository.triggerMessageAction(uiState.value.activeBotId, messageId, action)
    }

    // --- Phase 2: bridge status, automations & OTA config sync ---------------

    /** Refreshes the bridge status snapshot (agents / automations / gates). */
    fun refreshBridgeStatus() {
        repository.refreshBridgeStatus()
    }

    /** Triggers one bridge automation for the active bot. */
    fun triggerAutomation(automationId: String) {
        repository.triggerAutomation(automationId)
    }

    /** Pulls the latest config from the bridge and applies it (OTA sync). */
    fun syncConfigFromBridge() {
        repository.syncConfigFromBridge()
    }

    /** Clears the transient config-sync banner (e.g. when the sheet closes). */
    fun clearConfigSyncFeedback() {
        repository.clearConfigSyncFeedback()
    }

    /** Claims a one-time pairing code and applies the returned watch config. */
    fun pairWithBridge(rawInput: String) {
        repository.pairWithBridge(rawInput)
    }

    /** Clears transient pairing feedback without interrupting an active claim. */
    fun clearPairFeedback() {
        repository.clearPairFeedback()
    }
}
