package dev.kueno.orcawear

import android.app.Application
import androidx.wear.tiles.TileService
import dev.kueno.orcawear.complication.ComplicationUpdater
import dev.kueno.orcawear.data.ChatStore
import dev.kueno.orcawear.data.ConfigLoader
import dev.kueno.orcawear.data.ConfigSource
import dev.kueno.orcawear.model.AppConfig
import dev.kueno.orcawear.model.AppSettings
import dev.kueno.orcawear.model.BackgroundNotifyMode
import dev.kueno.orcawear.model.BotConfig
import dev.kueno.orcawear.model.BridgeStatusUiState
import dev.kueno.orcawear.model.ChatAction
import dev.kueno.orcawear.model.ChatMessage
import dev.kueno.orcawear.model.ConfigSyncUiState
import dev.kueno.orcawear.model.MessageSender
import dev.kueno.orcawear.model.NtfyEvent
import dev.kueno.orcawear.model.PairWatchUiState
import dev.kueno.orcawear.model.SendStatus
import dev.kueno.orcawear.model.SyncState
import dev.kueno.orcawear.model.VoiceLanguage
import dev.kueno.orcawear.network.BridgeAutomationResult
import dev.kueno.orcawear.network.BridgeClient
import dev.kueno.orcawear.network.BridgeConfigSyncResult
import dev.kueno.orcawear.network.BridgeStatusResult
import dev.kueno.orcawear.network.NtfyConnectionState
import dev.kueno.orcawear.network.NtfyStreamClient
import dev.kueno.orcawear.network.NtfyStreamParser
import dev.kueno.orcawear.network.WebhookClient
import dev.kueno.orcawear.network.WebhookResult
import dev.kueno.orcawear.tile.OrcaWearTileService
import dev.kueno.orcawear.tile.TileResourcesVersion
import dev.kueno.orcawear.ui.AvatarRepository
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
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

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
    val pendingAttentionBotIds: Set<String> = emptySet(),
    val lastOutgoingAtMs: Long = 0L,
    val bridgeStatus: BridgeStatusUiState = BridgeStatusUiState(),
    val configSync: ConfigSyncUiState = ConfigSyncUiState(),
    val pairWatch: PairWatchUiState = PairWatchUiState()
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
    val bridgeClient = BridgeClient()
    val ntfyStreamClient = NtfyStreamClient()
    val haptics = HapticFeedbackHelper(application)

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    // Fingerprint of the external config file as last loaded, so onStart reloads
    // skip the disk read + state update when nothing changed. Declared before
    // _state because loadInitialState() assigns it during _state initialization.
    private var configFingerprint: String = ConfigLoader.configFingerprint(null)
    private var avatarDirFingerprint: String = TileResourcesVersion.avatarDirFingerprint(null)

    private val _state = MutableStateFlow(loadInitialState())
    val state: StateFlow<ChatRepositoryState> = _state.asStateFlow()

    private enum class StreamOwner { NONE, FOREGROUND, SERVICE }

    private val streamLock = Any()
    private val flightLock = Any()
    private var ntfyJob: Job? = null
    private var streamOwner = StreamOwner.NONE
    private var inFlightCount = 0
    private val awaitingReplyTimeoutJobs = ConcurrentHashMap<String, Job>()
    private val statusRequestSeq = AtomicInteger(0)
    private val configSyncInFlight = AtomicBoolean(false)
    private val pairingInFlight = AtomicBoolean(false)

    // Transient external input (system voice recognizer / RemoteInput keyboard)
    // tracking: while set, a backgrounded MainActivity is treated as a short
    // transition instead of a genuine leave, so the foreground-owned ntfy stream
    // keeps running and no foreground service is started.
    @Volatile
    private var externalInputActive = false
    private var pendingBackgroundJob: Job? = null

    private fun loadInitialState(): ChatRepositoryState {
        val loaded = ConfigLoader.load(application)
        configFingerprint = ConfigLoader.configFingerprint(ConfigLoader.externalConfigFile(application))
        avatarDirFingerprint = TileResourcesVersion.avatarDirFingerprint(AvatarRepository.avatarsDir(application))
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
            },
            pendingAttentionBotIds = store.getPendingAttentionBotIds()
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

    private fun resolveBot(botId: String?): BotConfig? {
        val current = _state.value
        if (botId != null) {
            current.config.bots.firstOrNull { it.id.equals(botId, ignoreCase = true) }?.let { return it }
        }
        return activeBot()
    }

    // --- Configuration -------------------------------------------------------

    fun reloadConfig() {
        scope.launch {
            val configFp = ConfigLoader.configFingerprint(ConfigLoader.externalConfigFile(application))
            val avatarFp = TileResourcesVersion.avatarDirFingerprint(AvatarRepository.avatarsDir(application))
            val configFileChanged = configFp != configFingerprint
            val avatarsChanged = avatarFp != avatarDirFingerprint
            if (!configFileChanged && !avatarsChanged) {
                // Nothing pushed since the last load — skip disk read + state update.
                return@launch
            }
            configFingerprint = configFp
            avatarDirFingerprint = avatarFp
            if (configFileChanged) {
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
                    ComplicationUpdater.requestUpdate(application)
                    restartStreamIfActive()
                }
            }
            if (avatarsChanged) {
                // push-config.sh pushed new/updated avatar PNGs (independent of
                // bots.local.json) — ask Wear OS to refresh the Tile so its
                // fingerprinted resourcesVersion picks up the new avatars. The
                // running app UI picks them up via avatarVersion revalidation.
                runCatching {
                    TileService.getUpdater(application).requestUpdate(OrcaWearTileService::class.java)
                }
            }
        }
    }

    // --- Bridge status, automations & OTA config sync (Phase 2) --------------

    fun refreshBridgeStatus(botId: String? = null) {
        val requestId = statusRequestSeq.incrementAndGet()
        scope.launch {
            val bot = resolveBot(botId)
            if (bot == null) {
                if (statusRequestSeq.get() != requestId) return@launch
                _state.update {
                    it.copy(
                        bridgeStatus = it.bridgeStatus.copy(
                            syncState = SyncState.ERROR,
                            errorMessage = "Bot tidak ditemukan"
                        )
                    )
                }
                haptics.play(HapticCue.ERROR)
                return@launch
            }
            _state.update {
                it.copy(
                    bridgeStatus = it.bridgeStatus.copy(syncState = SyncState.LOADING, errorMessage = null)
                )
            }
            val result = bridgeClient.fetchStatus(bot)
            if (statusRequestSeq.get() != requestId) return@launch
            val errorMessage = when (result) {
                is BridgeStatusResult.DemoMode -> DEMO_MODE_BRIDGE_MESSAGE
                is BridgeStatusResult.Failure -> conciseErrorReason(result.reason)
                is BridgeStatusResult.Success -> ""
            }
            _state.update {
                it.copy(bridgeStatus = applyStatusResult(it.bridgeStatus, result, errorMessage))
            }
            if (result !is BridgeStatusResult.Success) {
                haptics.play(HapticCue.ERROR)
            }
        }
    }

    fun triggerAutomation(automationId: String, botId: String? = null) {
        if (automationId.isBlank()) return
        scope.launch {
            val bot = resolveBot(botId) ?: return@launch
            var acquired = false
            _state.update { state ->
                if (automationId in state.bridgeStatus.runningAutomationIds) {
                    acquired = false
                    state
                } else {
                    acquired = true
                    state.copy(
                        bridgeStatus = state.bridgeStatus.copy(
                            runningAutomationIds = state.bridgeStatus.runningAutomationIds + automationId
                        )
                    )
                }
            }
            if (!acquired) return@launch
            try {
                val result = bridgeClient.runAutomation(bot, automationId)
                val errorMessage = when (result) {
                    is BridgeAutomationResult.DemoMode -> DEMO_MODE_BRIDGE_MESSAGE
                    is BridgeAutomationResult.Failure -> conciseErrorReason(result.reason)
                    is BridgeAutomationResult.Queued -> ""
                }
                _state.update {
                    it.copy(bridgeStatus = applyAutomationResult(it.bridgeStatus, automationId, result, errorMessage))
                }
                when (result) {
                    is BridgeAutomationResult.Queued -> {
                        // Refresh the Smart Window so the background service keeps
                        // the ntfy stream alive while the automation runs.
                        markOutgoingNow()
                        haptics.play(HapticCue.SENT)
                    }
                    is BridgeAutomationResult.DemoMode, is BridgeAutomationResult.Failure -> {
                        haptics.play(HapticCue.ERROR)
                    }
                }
            } finally {
                _state.update {
                    it.copy(
                        bridgeStatus = it.bridgeStatus.copy(
                            runningAutomationIds = it.bridgeStatus.runningAutomationIds - automationId
                        )
                    )
                }
            }
        }
    }

    /**
     * Pulls `/client-config` from the bridge, merges it into the current config
     * (never clobbering blank secrets — see [ConfigLoader.mergeSyncedConfig]),
     * persists atomically to the external config file and applies the new config
     * in-memory, restarting the ntfy stream when its endpoint/credentials changed.
     */
    fun syncConfigFromBridge(botId: String? = null) {
        if (!configSyncInFlight.compareAndSet(false, true)) return
        scope.launch {
            try {
                val initial = _state.value
                val bot = if (botId != null) {
                    resolveBot(botId)
                } else {
                    initial.config.bots.firstOrNull { it.webhookUrl.isNotBlank() } ?: resolveBot(null)
                }
                if (bot == null) {
                    _state.update {
                        it.copy(configSync = ConfigSyncUiState(SyncState.ERROR, "Bot tidak ditemukan"))
                    }
                    haptics.play(HapticCue.ERROR)
                    return@launch
                }
                _state.update { it.copy(configSync = ConfigSyncUiState(SyncState.LOADING, "Menyinkronkan…")) }
                when (val result = bridgeClient.fetchClientConfig(bot)) {
                    is BridgeConfigSyncResult.Success -> {
                        // Re-read the latest state after the network call so we never
                        // merge against a stale config snapshot or snap back activeBotId.
                        val latest = _state.value
                        val merged = ConfigLoader.mergeSyncedConfig(
                            current = latest.config,
                            synced = result.config,
                            explicitQuickReplyBotIds = result.explicitQuickReplyBotIds,
                            explicitAccentBotIds = result.explicitAccentBotIds,
                            explicitNtfyBaseUrl = result.explicitNtfyBaseUrl,
                            explicitGroupBotIds = result.explicitGroupBotIds
                        )
                        val saved = ConfigLoader.saveExternalConfig(application, merged)
                        if (!saved) {
                            _state.update {
                                it.copy(configSync = ConfigSyncUiState(SyncState.ERROR, "Gagal menyimpan config"))
                            }
                            haptics.play(HapticCue.ERROR)
                            return@launch
                        }
                        configFingerprint = ConfigLoader.configFingerprint(
                            ConfigLoader.externalConfigFile(application)
                        )
                        val resolvedBotId = resolveBotId(merged, latest.activeBotId)
                        val messages = store.getMessages(resolvedBotId)
                        val messageCounts = store.getMessageCounts(merged.bots.map { it.id })
                        val unreadCounts = store.getUnreadCounts()
                        val pendingAttention = store.getPendingAttentionBotIds()
                        _state.update { state ->
                            state.copy(
                                config = merged,
                                configSource = ConfigSource.EXTERNAL_LOCAL,
                                activeBotId = resolvedBotId,
                                messages = messages,
                                messageCounts = messageCounts,
                                unreadCountsByBot = unreadCounts,
                                pendingAttentionBotIds = pendingAttention,
                                configSync = ConfigSyncUiState(SyncState.SUCCESS, "Config diperbarui")
                            )
                        }
                        if (merged.ntfyBaseUrl != latest.config.ntfyBaseUrl ||
                            merged.ntfyTopic != latest.config.ntfyTopic ||
                            merged.ntfyToken != latest.config.ntfyToken
                        ) {
                            restartStreamIfActive()
                        }
                        runCatching {
                            TileService.getUpdater(application).requestUpdate(OrcaWearTileService::class.java)
                        }
                        ComplicationUpdater.requestUpdate(application)
                        haptics.play(HapticCue.SENT)
                    }
                    is BridgeConfigSyncResult.DemoMode -> {
                        _state.update {
                            it.copy(configSync = ConfigSyncUiState(SyncState.ERROR, DEMO_MODE_BRIDGE_MESSAGE))
                        }
                        haptics.play(HapticCue.ERROR)
                    }
                    is BridgeConfigSyncResult.Failure -> {
                        _state.update {
                            it.copy(
                                configSync = ConfigSyncUiState(
                                    SyncState.ERROR,
                                    conciseErrorReason(result.reason)
                                )
                            )
                        }
                        haptics.play(HapticCue.ERROR)
                    }
                }
            } finally {
                configSyncInFlight.set(false)
            }
        }
    }

    /** Resets the transient config-sync banner (e.g. when the sheet closes). */
    fun clearConfigSyncFeedback() {
        _state.update {
            if (it.configSync.syncState == SyncState.LOADING) {
                it
            } else {
                it.copy(configSync = ConfigSyncUiState())
            }
        }
    }

    /** Claims a one-time code and applies the returned config without ADB. */
    fun pairWithBridge(rawInput: String) {
        if (!pairingInFlight.compareAndSet(false, true)) return
        scope.launch {
            try {
                val fallback = pairingFallbackBridgeUrl(_state.value.config)
                val parsed = BridgeClient.parsePairingInput(rawInput, fallback)
                if (parsed == null) {
                    _state.update {
                        it.copy(
                            pairWatch = PairWatchUiState(
                                SyncState.ERROR,
                                "Format tidak valid. Tempel link#kode atau 6 digit kode."
                            )
                        )
                    }
                    haptics.play(HapticCue.ERROR)
                    return@launch
                }
                _state.update {
                    it.copy(pairWatch = PairWatchUiState(SyncState.LOADING, "Menghubungkan…"))
                }
                when (val result = bridgeClient.claimPairing(parsed.bridgeBaseUrl, parsed.code)) {
                    is BridgeConfigSyncResult.Success -> {
                        val latest = _state.value
                        val merged = ConfigLoader.mergeSyncedConfig(
                            current = latest.config,
                            synced = result.config,
                            explicitQuickReplyBotIds = result.explicitQuickReplyBotIds,
                            explicitAccentBotIds = result.explicitAccentBotIds,
                            explicitNtfyBaseUrl = result.explicitNtfyBaseUrl,
                            explicitGroupBotIds = result.explicitGroupBotIds
                        )
                        if (!ConfigLoader.saveExternalConfig(application, merged)) {
                            _state.update {
                                it.copy(
                                    pairWatch = PairWatchUiState(
                                        SyncState.ERROR,
                                        "Gagal menyimpan config"
                                    )
                                )
                            }
                            haptics.play(HapticCue.ERROR)
                            return@launch
                        }
                        configFingerprint = ConfigLoader.configFingerprint(
                            ConfigLoader.externalConfigFile(application)
                        )
                        val resolvedBotId = resolveBotId(merged, latest.activeBotId)
                        val updatedSettings = store.updateSettings {
                            it.copy(activeBotId = resolvedBotId)
                        }
                        val messages = store.getMessages(resolvedBotId)
                        val messageCounts = store.getMessageCounts(merged.bots.map { bot -> bot.id })
                        _state.update { state ->
                            state.copy(
                                config = merged,
                                configSource = ConfigSource.EXTERNAL_LOCAL,
                                settings = updatedSettings,
                                activeBotId = resolvedBotId,
                                messages = messages,
                                messageCounts = messageCounts,
                                unreadCountsByBot = store.getUnreadCounts(),
                                pendingAttentionBotIds = store.getPendingAttentionBotIds(),
                                pairWatch = PairWatchUiState(
                                    SyncState.SUCCESS,
                                    "Terhubung (${merged.bots.size} bot)"
                                )
                            )
                        }
                        restartStreamIfActive()
                        if (_state.value.isAppInForeground) {
                            startForegroundStream()
                        }
                        runCatching {
                            TileService.getUpdater(application).requestUpdate(OrcaWearTileService::class.java)
                        }
                        ComplicationUpdater.requestUpdate(application)
                        haptics.play(HapticCue.SENT)
                    }
                    is BridgeConfigSyncResult.DemoMode -> {
                        _state.update {
                            it.copy(
                                pairWatch = PairWatchUiState(
                                    SyncState.ERROR,
                                    DEMO_MODE_BRIDGE_MESSAGE
                                )
                            )
                        }
                        haptics.play(HapticCue.ERROR)
                    }
                    is BridgeConfigSyncResult.Failure -> {
                        _state.update {
                            it.copy(
                                pairWatch = PairWatchUiState(SyncState.ERROR, result.reason)
                            )
                        }
                        haptics.play(HapticCue.ERROR)
                    }
                }
            } finally {
                pairingInFlight.set(false)
            }
        }
    }

    /** Resets transient pairing feedback without cancelling an active claim. */
    fun clearPairFeedback() {
        _state.update {
            if (it.pairWatch.syncState == SyncState.LOADING) {
                it
            } else {
                it.copy(pairWatch = PairWatchUiState())
            }
        }
    }

    // --- Foreground / background lifecycle -----------------------------------

    /** Called when the user taps a button that opens a system voice/keyboard activity. */
    fun notifyExternalInputLaunched() {
        externalInputActive = true
        pendingBackgroundJob?.cancel()
        pendingBackgroundJob = null
    }

    /**
     * Called when the external voice/keyboard activity returns a result. In the normal
     * case MainActivity has already been re-started (onStart ran first) so this is a
     * no-op; if the input closed while we are still backgrounded (e.g. the screen was
     * turned off mid-input), run the genuine background transition immediately.
     */
    fun notifyExternalInputFinished() {
        if (!externalInputActive) return
        externalInputActive = false
        if (!_state.value.isAppInForeground) {
            performBackgroundTransition()
        }
    }

    fun setAppInForeground(foreground: Boolean) {
        if (foreground) {
            externalInputActive = false
            pendingBackgroundJob?.cancel()
            pendingBackgroundJob = null
            // Adopt a service-owned stream before stopping the service so the single
            // ntfy socket survives the foreground/background transition (no reconnect).
            startForegroundStream()
            _state.update { it.copy(isAppInForeground = true) }
            NtfyListenerService.stop(application)
            scope.launch {
                store.clearUnread(_state.value.activeBotId)
                refreshStateFromStore()
            }
        } else {
            _state.update { it.copy(isAppInForeground = false) }
            if (externalInputActive) {
                // Transient backgrounding: a system voice/keyboard activity is showing.
                // Keep the foreground-owned stream alive (no socket churn, no FGS
                // start) and arm a safety net in case the user never returns.
                pendingBackgroundJob?.cancel()
                pendingBackgroundJob = scope.launch {
                    delay(EXTERNAL_INPUT_SAFETY_MS)
                    if (externalInputActive && !_state.value.isAppInForeground) {
                        externalInputActive = false
                        performBackgroundTransition()
                    }
                }
            } else {
                performBackgroundTransition()
            }
        }
    }

    private fun performBackgroundTransition() {
        pendingBackgroundJob?.cancel()
        pendingBackgroundJob = null
        if (!isBackgroundServiceRequired()) {
            // No service will take over the stream in the background — tear it down.
            stopActiveStream()
        }
        handleAppBackgrounded()
    }

    private fun handleAppBackgrounded() {
        if (isBackgroundServiceRequired()) {
            NtfyListenerService.start(application)
        } else {
            NtfyListenerService.stop(application)
        }
    }

    private fun isBackgroundServiceRequired(): Boolean {
        val current = _state.value
        return backgroundServiceRequired(
            ntfyTopicBlank = current.config.ntfyTopic.isBlank(),
            mode = current.settings.backgroundNotifyMode,
            smartWindowRemainingMs = smartWindowRemainingMs()
        )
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
        if (wasInBackground && !externalInputActive) {
            // e.g. Direct Reply from a notification refreshes the Smart Window.
            // During a transient external input the armed safety job handles it.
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
            if (ntfyJob?.isActive == true) {
                // Adopt the running stream (possibly service-owned): relabeling the
                // owner keeps the single socket open across lifecycle transitions.
                streamOwner = StreamOwner.FOREGROUND
                return
            }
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
            if (ntfyJob?.isActive == true) {
                // Adopt the foreground-owned stream instead of reconnecting.
                streamOwner = StreamOwner.SERVICE
                return
            }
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
        val targetBot = current.config.bots.firstOrNull { it.id == targetBotId }
        val incomingMessage = buildIncomingMessage(event, targetBotId, targetBot = targetBot)

        val visibleInForeground = current.isAppInForeground && targetBotId == current.activeBotId
        // If a non-action high-priority/tagged message arrives while the user is
        // already viewing this bot's thread, mark it read immediately so it never
        // leaves a stale attention flag once the user leaves the app.
        val messageToStore = if (visibleInForeground && incomingMessage.actions.isEmpty()) {
            incomingMessage.copy(needsAttention = false)
        } else {
            incomingMessage
        }
        // Single atomic store mutation: message + seen-id + stream cursor + unread
        // counter are persisted in one disk write instead of up to three.
        val inserted = store.recordIncomingEvent(
            message = messageToStore,
            eventTimeSec = event.time,
            incrementUnread = !visibleInForeground
        )
        if (!inserted) return

        clearAwaitingReply(targetBotId)

        if (!current.isAppInForeground) {
            val bot = current.config.bots.firstOrNull { it.id == targetBotId }
            if (bot != null) {
                NotificationHelper.postReplyNotification(application, bot, incomingMessage)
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
            val previous = _state.value
            val target = previous.config.bots
                .firstOrNull { it.id.equals(botId, ignoreCase = true) }
                ?: return@launch
            store.updateSettings { it.copy(activeBotId = target.id) }
            store.clearUnread(target.id)
            val botIds = previous.config.bots.map { it.id }
            _state.update { state ->
                state.copy(
                    settings = store.getSettings(),
                    activeBotId = target.id,
                    messages = store.getMessages(target.id),
                    messageCounts = store.getMessageCounts(botIds),
                    unreadCountsByBot = store.getUnreadCounts(),
                    pendingAttentionBotIds = store.getPendingAttentionBotIds()
                )
            }
            requestSurfacesUpdateIfRelevant(previous, _state.value)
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

    /**
     * Sends a chat message. [targetBotId] locks the destination bot to the one that
     * was active when the input was launched (voice/keyboard), so a bot switch while
     * the system input activity was open cannot misdeliver the text.
     */
    fun sendMessage(text: String, via: String, targetBotId: String? = null) {
        val trimmed = text.trim()
        if (trimmed.isEmpty()) return
        scope.launch {
            val bot = resolveBot(targetBotId) ?: return@launch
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
        scope.launch { sendDirectReplyAndAwait(botId, text) }
    }

    /**
     * Suspends until the direct reply has been persisted and its webhook dispatched.
     * Used by [NotificationReplyReceiver] together with [android.content.BroadcastReceiver.goAsync]
     * so the broadcast process stays alive until the HTTP POST completes.
     */
    suspend fun sendDirectReplyAndAwait(botId: String, text: String) {
        val trimmed = text.trim()
        if (trimmed.isEmpty()) return
        val bot = _state.value.config.bots
            .firstOrNull { it.id.equals(botId, ignoreCase = true) }
            ?: return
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
            val (retryText, retryActionId) = retryDispatchArgs(target)
            dispatchWebhook(
                bot = bot,
                message = target.copy(status = SendStatus.SENDING),
                actionId = retryActionId,
                text = retryText
            )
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

    private suspend fun dispatchWebhook(
        bot: BotConfig,
        message: ChatMessage,
        actionId: String? = null,
        text: String = message.text
    ) {
        setInFlight(+1)
        val result = webhookClient.sendMessage(
            bot = bot,
            via = message.via ?: "voice",
            text = text,
            actionId = actionId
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
        val previous = _state.value
        _state.update { it.copy(awaitingReplyBotIds = it.awaitingReplyBotIds + botId) }
        requestSurfacesUpdateIfRelevant(previous, _state.value)
        awaitingReplyTimeoutJobs[botId] = scope.launch {
            delay(AWAITING_REPLY_TIMEOUT_MS)
            clearAwaitingReply(botId)
        }
    }

    private fun clearAwaitingReply(botId: String) {
        awaitingReplyTimeoutJobs.remove(botId)?.cancel()
        val previous = _state.value
        _state.update { it.copy(awaitingReplyBotIds = it.awaitingReplyBotIds - botId) }
        requestSurfacesUpdateIfRelevant(previous, _state.value)
    }

    // --- Message actions (Allow / Deny / choices) -----------------------------

    /** UI entry point: fire-and-forget action trigger on the repository scope. */
    fun triggerMessageAction(botId: String, messageId: String, action: ChatAction) {
        scope.launch {
            triggerMessageActionAndAwait(
                botId = botId,
                messageId = messageId,
                actionId = action.id,
                label = action.label,
                payload = action.payload
            )
        }
    }

    /**
     * Resolves one action on a bot message and dispatches its payload to the
     * webhook. Guards against double-triggering when the message already has a
     * [ChatMessage.resolvedActionId]. Suspends until the webhook POST completes —
     * used by [NotificationReplyReceiver] inside `goAsync()`.
     */
    suspend fun triggerMessageActionAndAwait(
        botId: String,
        messageId: String,
        actionId: String,
        label: String,
        payload: String
    ) {
        val bot = _state.value.config.bots
            .firstOrNull { it.id.equals(botId, ignoreCase = true) }
            ?: return
        // Atomic check-and-mark inside ChatStore so rapid double-taps or concurrent
        // UI + notification triggers can never both pass the unresolved guard.
        if (!store.tryMarkActionResolved(bot.id, messageId, actionId)) return
        // Dismiss any stale reply notification for this bot (covers in-app action taps too).
        NotificationHelper.cancelReplyNotification(application, bot.id)
        store.clearUnread(bot.id)
        val outgoing = ChatMessage(
            id = UUID.randomUUID().toString(),
            botId = bot.id,
            sender = MessageSender.USER,
            text = label,
            timestampMs = System.currentTimeMillis(),
            status = SendStatus.SENDING,
            via = "action",
            actionId = actionId,
            actionPayload = payload
        )
        store.appendMessage(outgoing)
        markOutgoingNow()
        refreshStateFromStore()
        dispatchWebhook(bot, outgoing, actionId = actionId, text = payload)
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
        val unreadCounts = store.getUnreadCounts()
        val pendingAttention = store.getPendingAttentionBotIds()
        _state.update { state ->
            state.copy(
                messages = store.getMessages(state.activeBotId),
                messageCounts = store.getMessageCounts(botIds),
                unreadCountsByBot = unreadCounts,
                pendingAttentionBotIds = pendingAttention
            )
        }
        requestSurfacesUpdateIfRelevant(current, _state.value)
    }

    /**
     * Asks Wear OS to re-render the Tile and Watch Face Complication whenever
     * unread counts, pending-attention bots or awaiting-reply bots changed.
     * Wrapped in runCatching so surface-update failures never break chat flow.
     */
    private fun requestSurfacesUpdateIfRelevant(
        previous: ChatRepositoryState,
        current: ChatRepositoryState
    ) {
        val attentionChanged =
            previous.unreadCountsByBot != current.unreadCountsByBot ||
                previous.pendingAttentionBotIds != current.pendingAttentionBotIds
        val awaitingChanged = previous.awaitingReplyBotIds != current.awaitingReplyBotIds
        if (attentionChanged || awaitingChanged) {
            runCatching {
                TileService.getUpdater(application).requestUpdate(OrcaWearTileService::class.java)
            }
        }
        if (attentionChanged) {
            ComplicationUpdater.requestUpdate(application)
        }
    }

    companion object {
        const val SMART_WINDOW_MS = 15 * 60 * 1000L
        const val AWAITING_REPLY_TIMEOUT_MS = 90_000L

        /**
         * Upper bound for how long a transient external voice/keyboard input may keep
         * the app in the "short transition" state before the genuine background
         * transition (foreground service + stream handover) runs anyway. Covers the
         * case where the user opens voice input and then turns the screen off.
         */
        const val EXTERNAL_INPUT_SAFETY_MS = 30_000L

        private const val NTFY_CURSOR_BOUNDS_SEC = 24 * 60 * 60L
        private const val MAX_ERROR_REASON_CHARS = 24
        private val HTTP_STATUS_REGEX = Regex("^HTTP (\\d{3})$")
        private val WHITESPACE_REGEX = Regex("\\s+")

        const val DEMO_MODE_BRIDGE_MESSAGE = "Mode demo — webhook belum diisi"

        /** First valid bot webhook transformed into its bridge base URL. */
        internal fun pairingFallbackBridgeUrl(config: AppConfig): String? {
            return config.bots.asSequence()
                .mapNotNull { bot -> BridgeClient.deriveBridgeBaseUrl(bot.webhookUrl) }
                .firstOrNull()
        }

        /**
         * Pure helper (unit-tested): shortens a raw bridge/webhook error reason to
         * a concise user-presentable string ("HTTP 502" -> "502").
         */
        internal fun conciseErrorReason(reason: String): String {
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

        /**
         * Pure helper (unit-tested): maps a [BridgeStatusResult] onto the current
         * [BridgeStatusUiState], preserving in-flight [runningAutomationIds] and
         * keeping any previously loaded [snapshot] visible on transient refresh errors.
         */
        internal fun applyStatusResult(
            current: BridgeStatusUiState = BridgeStatusUiState(),
            result: BridgeStatusResult,
            errorMessage: String
        ): BridgeStatusUiState = when (result) {
            is BridgeStatusResult.Success -> current.copy(
                syncState = SyncState.SUCCESS,
                snapshot = result.snapshot,
                errorMessage = null
            )
            is BridgeStatusResult.DemoMode -> current.copy(
                syncState = SyncState.ERROR,
                errorMessage = errorMessage
            )
            is BridgeStatusResult.Failure -> current.copy(
                syncState = SyncState.ERROR,
                errorMessage = errorMessage
            )
        }

        /**
         * Pure helper (unit-tested): maps a [BridgeAutomationResult] onto the
         * current [BridgeStatusUiState] (leaving `runningAutomationIds` untouched —
         * the caller clears it in `finally`). [errorMessage] is the pre-computed
         * concise reason for DemoMode/Failure.
         */
        internal fun applyAutomationResult(
            current: BridgeStatusUiState,
            automationId: String,
            result: BridgeAutomationResult,
            errorMessage: String
        ): BridgeStatusUiState = when (result) {
            is BridgeAutomationResult.Queued -> current.copy(
                syncState = SyncState.SUCCESS,
                errorMessage = null,
                lastTriggeredAutomationId = automationId
            )
            is BridgeAutomationResult.DemoMode -> current.copy(
                syncState = SyncState.ERROR,
                errorMessage = errorMessage
            )
            is BridgeAutomationResult.Failure -> current.copy(
                syncState = SyncState.ERROR,
                errorMessage = errorMessage
            )
        }

        /**
         * Pure helper (unit-tested): builds the persisted [ChatMessage] for one
         * incoming ntfy event, including parsed action buttons and the
         * needs-attention flag.
         */
        internal fun buildIncomingMessage(
            event: NtfyEvent,
            targetBotId: String,
            nowMs: Long = System.currentTimeMillis(),
            targetBot: BotConfig? = null
        ): ChatMessage {
            val attachment = event.attachment
            val imageUrl = if (NtfyStreamParser.isImageAttachment(attachment)) {
                attachment?.url?.trim()?.ifBlank { null }
            } else {
                null
            }
            val attachmentName = attachment?.name?.trim()?.ifBlank { null }
            val rawText = event.message.orEmpty().trim()
            val parsedGroup = NtfyStreamParser.extractGroupSenderAndText(
                event = event,
                rawText = rawText,
                bot = targetBot
            )
            // Image-only messages keep an empty text (the bubble renders the image);
            // other file attachments get a friendly paper-clip fallback label.
            val text = when {
                parsedGroup.bodyText.isNotEmpty() -> parsedGroup.bodyText
                imageUrl != null -> ""
                attachment != null -> "📎 ${attachmentName ?: "Lampiran"}"
                else -> ""
            }
            val actions = NtfyStreamParser.extractChatActions(event)
            return ChatMessage(
                id = "ntfy_${event.id}",
                botId = targetBotId,
                sender = MessageSender.BOT,
                text = text,
                timestampMs = if (event.time > 0L) event.time * 1000L else nowMs,
                status = SendStatus.SENT,
                externalId = event.id,
                imageUrl = imageUrl,
                attachmentName = attachmentName,
                actions = actions,
                needsAttention = NtfyStreamParser.isNeedsAttention(event, actions),
                senderName = parsedGroup.senderName
            )
        }

        /**
         * Pure helper (unit-tested): resolves the `(text, actionId)` arguments
         * passed to [dispatchWebhook] when retrying a failed outgoing message.
         * Action messages resend their persisted [ChatMessage.actionPayload]
         * (falling back to [ChatMessage.text]) and [ChatMessage.actionId].
         */
        internal fun retryDispatchArgs(message: ChatMessage): Pair<String, String?> =
            (message.actionPayload ?: message.text) to message.actionId

        /**
         * Pure decision helper (unit-tested): whether the background
         * [NtfyListenerService] must run for the given state.
         */
        internal fun backgroundServiceRequired(
            ntfyTopicBlank: Boolean,
            mode: BackgroundNotifyMode,
            smartWindowRemainingMs: Long
        ): Boolean {
            if (ntfyTopicBlank) return false
            return when (mode) {
                BackgroundNotifyMode.OFF -> false
                BackgroundNotifyMode.ALWAYS_ON -> true
                BackgroundNotifyMode.SMART_WINDOW -> smartWindowRemainingMs > 0L
            }
        }
    }
}
