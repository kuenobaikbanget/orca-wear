package dev.kueno.orcawear

import android.Manifest
import android.app.RemoteInput
import android.content.ActivityNotFoundException
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.speech.RecognizerIntent
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.core.content.ContextCompat
import androidx.wear.input.RemoteInputIntentHelper
import dev.kueno.orcawear.model.VoiceLanguage
import dev.kueno.orcawear.model.BackgroundNotifyMode
import dev.kueno.orcawear.ui.ActiveSheet
import dev.kueno.orcawear.ui.ChatViewModel
import dev.kueno.orcawear.ui.OrcaWearApp
import dev.kueno.orcawear.ui.applyMentionPrefix
import dev.kueno.orcawear.ui.theme.OrcaWearTheme

class MainActivity : ComponentActivity() {

    private val viewModel: ChatViewModel by viewModels()

    private var notificationPermissionRequested = false

    // Bot ids locked at launch time so recognized voice / keyboard text is always
    // dispatched to the exact bot that was active when the user tapped the button,
    // even if the active bot changes while the system input activity is open.
    private var voiceTargetBotId: String? = null
    private var keyboardTargetBotId: String? = null
    private var voiceMentionPrefix: String? = null
    private var keyboardMentionPrefix: String? = null

    private val voiceRecognizerLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        viewModel.onExternalInputFinished()
        val targetBotId = voiceTargetBotId
        val mentionPrefix = voiceMentionPrefix
        voiceTargetBotId = null
        voiceMentionPrefix = null
        if (result.resultCode == RESULT_OK) {
            val matches = result.data?.getStringArrayListExtra(RecognizerIntent.EXTRA_RESULTS)
            val spokenText = matches?.firstOrNull()?.trim().orEmpty()
            val finalText = applyMentionPrefix(mentionPrefix, spokenText)
            if (finalText.isNotEmpty()) {
                viewModel.onVoiceRecognized(finalText, targetBotId)
            }
        }
    }

    private val remoteInputLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        viewModel.onExternalInputFinished()
        val targetBotId = keyboardTargetBotId
        val mentionPrefix = keyboardMentionPrefix
        keyboardTargetBotId = null
        keyboardMentionPrefix = null
        if (result.resultCode == RESULT_OK) {
            val bundle = RemoteInput.getResultsFromIntent(result.data)
            val typedText = bundle?.getCharSequence(REMOTE_INPUT_KEY)?.toString()?.trim().orEmpty()
            val finalText = applyMentionPrefix(mentionPrefix, typedText)
            if (finalText.isNotEmpty()) {
                viewModel.sendMessage(text = finalText, via = "keyboard", targetBotId = targetBotId)
            }
        }
    }

    private val pairingRemoteInputLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        viewModel.onExternalInputFinished()
        if (result.resultCode == RESULT_OK) {
            val bundle = RemoteInput.getResultsFromIntent(result.data)
            val typedText = bundle?.getCharSequence(PAIR_REMOTE_INPUT_KEY)?.toString().orEmpty()
            viewModel.pairWithBridge(typedText)
        }
    }

    private val notificationPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        if (!granted) {
            Toast.makeText(
                this,
                "Izin notifikasi ditolak — notifikasi background tidak akan tampil",
                Toast.LENGTH_SHORT
            ).show()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        // Restore the locked target bot ids if Wear OS recreated this Activity
        // while the system voice/keyboard input was open, so the pending result
        // is still dispatched to the bot that was active when the user tapped.
        if (savedInstanceState != null) {
            voiceTargetBotId = savedInstanceState.getString(KEY_VOICE_TARGET_BOT_ID)
            keyboardTargetBotId = savedInstanceState.getString(KEY_KEYBOARD_TARGET_BOT_ID)
            voiceMentionPrefix = savedInstanceState.getString(KEY_VOICE_MENTION_PREFIX)
            keyboardMentionPrefix = savedInstanceState.getString(KEY_KEYBOARD_MENTION_PREFIX)
        }

        handleLaunchIntent(intent)

        setContent {
            val uiState by viewModel.uiState.collectAsState()
            OrcaWearTheme {
                OrcaWearApp(
                    state = uiState,
                    onLaunchVoice = ::launchVoiceRecognizer,
                    onLaunchSystemKeyboard = ::launchSystemKeyboard,
                    onOpenBotSwitcher = {
                        viewModel.clearPairFeedback()
                        viewModel.openSheet(ActiveSheet.BOT_SWITCHER)
                    },
                    onOpenKeyboardSheet = { viewModel.openSheet(ActiveSheet.KEYBOARD_INPUT) },
                    onOpenGroupTargetPicker = { viewModel.openSheet(ActiveSheet.GROUP_TARGET_PICKER) },
                    onSelectGroupTarget = { token -> viewModel.selectGroupTarget(token, closeSheet = true) },
                    onSyncGroupTarget = { token -> viewModel.selectGroupTarget(token, closeSheet = false) },
                    onCyclePendingVoiceTarget = viewModel::cyclePendingVoiceGroupTarget,
                    onOpenStatusAutomations = { viewModel.openSheet(ActiveSheet.STATUS_AUTOMATIONS) },
                    onRefreshBridgeStatus = viewModel::refreshBridgeStatus,
                    onTriggerAutomation = viewModel::triggerAutomation,
                    onSyncConfig = viewModel::syncConfigFromBridge,
                    onOpenPairWatch = { viewModel.openSheet(ActiveSheet.PAIR_WATCH) },
                    onLaunchPairingInput = ::launchPairingRemoteInput,
                    onPairInput = viewModel::pairWithBridge,
                    // Leaving any sheet also clears the transient OTA config-sync
                    // feedback so a stale SUCCESS/ERROR banner never lingers.
                    onDismissSheet = {
                        viewModel.dismissSheet()
                        viewModel.clearConfigSyncFeedback()
                        viewModel.clearPairFeedback()
                    },
                    onSelectBot = { botId -> viewModel.selectBot(botId) },
                    onQuickReply = { text -> viewModel.sendMessage(text = text, via = "keyboard") },
                    onRetryMessage = viewModel::retryMessage,
                    onTriggerAction = { messageId, action -> viewModel.onTriggerAction(messageId, action) },
                    onToggleVoiceAutoSend = viewModel::toggleVoiceAutoSend,
                    onCycleBackgroundNotifyMode = {
                        viewModel.cycleBackgroundNotifyMode()
                        maybeRequestNotificationPermission()
                    },
                    onCycleVoiceLanguage = viewModel::cycleVoiceLanguage,
                    onClearActiveChat = viewModel::clearActiveChat,
                    onConfirmPendingVoice = viewModel::confirmPendingVoice,
                    onCancelPendingVoice = viewModel::cancelPendingVoice,
                    onExitApp = ::finish
                )
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleLaunchIntent(intent)
    }

    override fun onStart() {
        super.onStart()
        viewModel.onAppForegrounded()
        maybeRequestNotificationPermission()
    }

    override fun onStop() {
        super.onStop()
        viewModel.onAppBackgrounded()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        // Persist the locked target bot ids so they survive Activity recreation
        // while an external voice/keyboard input activity is showing.
        outState.putString(KEY_VOICE_TARGET_BOT_ID, voiceTargetBotId)
        outState.putString(KEY_KEYBOARD_TARGET_BOT_ID, keyboardTargetBotId)
        outState.putString(KEY_VOICE_MENTION_PREFIX, voiceMentionPrefix)
        outState.putString(KEY_KEYBOARD_MENTION_PREFIX, keyboardMentionPrefix)
    }

    private fun maybeRequestNotificationPermission() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) return
        if (notificationPermissionRequested) return
        val uiState = viewModel.uiState.value
        if (uiState.backgroundNotifyMode == BackgroundNotifyMode.OFF) return
        if (ContextCompat.checkSelfPermission(
                this,
                Manifest.permission.POST_NOTIFICATIONS
            ) == PackageManager.PERMISSION_GRANTED
        ) {
            return
        }
        notificationPermissionRequested = true
        runCatching {
            notificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
        }
    }

    private fun handleLaunchIntent(launchIntent: Intent?) {
        if (launchIntent == null) return

        val requestedBotId = launchIntent.getStringExtra(EXTRA_BOT_ID)
        if (!requestedBotId.isNullOrBlank()) {
            viewModel.selectBot(requestedBotId, closeSheet = true)
            launchIntent.removeExtra(EXTRA_BOT_ID)
        }

        val startVoice = launchIntent.getBooleanExtra(EXTRA_START_VOICE, false)
        if (startVoice) {
            launchIntent.removeExtra(EXTRA_START_VOICE)
            window.decorView.post {
                launchVoiceRecognizer()
            }
        }
    }

    private fun launchVoiceRecognizer(mentionPrefix: String? = null) {
        val uiState = viewModel.uiState.value
        val activeBot = uiState.activeBot
        voiceTargetBotId = activeBot.id
        // In group chats, default to the currently selected member target (@Tiko / @Pixa / @all)
        // unless an explicit mention prefix was passed. 1-to-1 bots keep null.
        val effectiveMention = mentionPrefix?.trim()?.ifBlank { null }
            ?: if (activeBot.isGroup && activeBot.members.isNotEmpty()) {
                uiState.selectedGroupTarget
            } else {
                null
            }
        voiceMentionPrefix = effectiveMention
        val promptTarget = voiceMentionPrefix ?: activeBot.name
        // Flag the transient external input BEFORE launching so the imminent
        // onStop() is treated as a short transition (no FGS/socket churn).
        viewModel.onExternalInputLaunched()
        val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
            putExtra(
                RecognizerIntent.EXTRA_LANGUAGE_MODEL,
                RecognizerIntent.LANGUAGE_MODEL_FREE_FORM
            )
            putExtra(RecognizerIntent.EXTRA_PROMPT, "Bicara ke $promptTarget…")
            when (uiState.voiceLanguage) {
                VoiceLanguage.ID -> {
                    putExtra(RecognizerIntent.EXTRA_LANGUAGE, "id-ID")
                    putExtra(RecognizerIntent.EXTRA_LANGUAGE_PREFERENCE, "id-ID")
                }

                VoiceLanguage.EN -> {
                    putExtra(RecognizerIntent.EXTRA_LANGUAGE, "en-US")
                    putExtra(RecognizerIntent.EXTRA_LANGUAGE_PREFERENCE, "en-US")
                }

                VoiceLanguage.AUTO -> Unit
            }
        }
        try {
            voiceRecognizerLauncher.launch(intent)
        } catch (_: ActivityNotFoundException) {
            voiceTargetBotId = null
            voiceMentionPrefix = null
            viewModel.onExternalInputFinished()
            Toast.makeText(
                this,
                "Input suara tidak tersedia, buka keyboard",
                Toast.LENGTH_SHORT
            ).show()
            viewModel.openSheet(ActiveSheet.KEYBOARD_INPUT)
        }
    }

    private fun launchSystemKeyboard(mentionPrefix: String? = null) {
        val activeBot = viewModel.uiState.value.activeBot
        keyboardTargetBotId = activeBot.id
        keyboardMentionPrefix = mentionPrefix?.trim()?.ifBlank { null }
        val promptTarget = keyboardMentionPrefix ?: activeBot.name
        viewModel.onExternalInputLaunched()
        val remoteInputs = listOf(
            RemoteInput.Builder(REMOTE_INPUT_KEY)
                .setLabel("Pesan untuk $promptTarget")
                .build()
        )
        val intent = RemoteInputIntentHelper.createActionRemoteInputIntent()
        RemoteInputIntentHelper.putRemoteInputsExtra(intent, remoteInputs)
        try {
            remoteInputLauncher.launch(intent)
        } catch (_: ActivityNotFoundException) {
            keyboardTargetBotId = null
            keyboardMentionPrefix = null
            viewModel.onExternalInputFinished()
            Toast.makeText(
                this,
                "Keyboard sistem tidak tersedia",
                Toast.LENGTH_SHORT
            ).show()
        }
    }

    private fun launchPairingRemoteInput() {
        viewModel.onExternalInputLaunched()
        val remoteInputs = listOf(
            RemoteInput.Builder(PAIR_REMOTE_INPUT_KEY)
                .setLabel("Tempel link#kode atau 6 digit")
                .build()
        )
        val intent = RemoteInputIntentHelper.createActionRemoteInputIntent()
        RemoteInputIntentHelper.putRemoteInputsExtra(intent, remoteInputs)
        try {
            pairingRemoteInputLauncher.launch(intent)
        } catch (_: ActivityNotFoundException) {
            viewModel.onExternalInputFinished()
            Toast.makeText(
                this,
                "Input pairing tidak tersedia",
                Toast.LENGTH_SHORT
            ).show()
        }
    }

    companion object {
        const val EXTRA_BOT_ID = "extra_bot_id"
        const val EXTRA_START_VOICE = "extra_start_voice"
        private const val REMOTE_INPUT_KEY = "orca_wear_keyboard_input"
        private const val PAIR_REMOTE_INPUT_KEY = "orca_wear_pairing_input"
        private const val KEY_VOICE_TARGET_BOT_ID = "voice_target_bot_id"
        private const val KEY_KEYBOARD_TARGET_BOT_ID = "keyboard_target_bot_id"
        private const val KEY_VOICE_MENTION_PREFIX = "voice_mention_prefix"
        private const val KEY_KEYBOARD_MENTION_PREFIX = "keyboard_mention_prefix"
    }
}
