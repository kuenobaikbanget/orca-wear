package dev.kueno.orcawear.model

import androidx.compose.runtime.Immutable
import kotlinx.serialization.EncodeDefault
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonNames

@OptIn(ExperimentalSerializationApi::class)
@Immutable
@Serializable
data class GroupMember(
    val id: String,
    val name: String,
    @JsonNames("accentHex")
    @EncodeDefault(EncodeDefault.Mode.NEVER)
    val accentColor: String? = null
)

@OptIn(ExperimentalSerializationApi::class)
@Immutable
@Serializable
data class BotConfig(
    val id: String,
    val name: String,
    val host: String = "",
    @JsonNames("accentColor")
    val accentHex: String = "#38BDF8",
    val webhookUrl: String = "",
    val webhookToken: String = "",
    val quickReplies: List<String> = emptyList(),
    @EncodeDefault(EncodeDefault.Mode.NEVER)
    val isGroup: Boolean = false,
    @EncodeDefault(EncodeDefault.Mode.NEVER)
    val members: List<GroupMember> = emptyList(),
    @EncodeDefault(EncodeDefault.Mode.NEVER)
    val defaultMember: String? = null
)

@Immutable
@Serializable
data class AppConfig(
    val ntfyBaseUrl: String = "https://ntfy.sh",
    val ntfyTopic: String = "",
    val ntfyToken: String = "",
    val bots: List<BotConfig> = emptyList()
)

@Serializable
enum class MessageSender {
    USER,
    BOT
}

@Serializable
enum class SendStatus {
    SENDING,
    SENT,
    FAILED
}

@Serializable
enum class BackgroundNotifyMode {
    OFF,
    SMART_WINDOW,
    ALWAYS_ON
}

@Serializable
enum class VoiceLanguage {
    AUTO,
    ID,
    EN
}

@Serializable
enum class ActionStyle {
    DEFAULT,
    PRIMARY,
    DANGER
}

@Immutable
@Serializable
data class ChatAction(
    val id: String,
    val label: String,
    val payload: String,
    val style: ActionStyle = ActionStyle.DEFAULT
)

@OptIn(ExperimentalSerializationApi::class)
@Immutable
@Serializable
data class ChatMessage(
    val id: String,
    val botId: String,
    val sender: MessageSender,
    val text: String,
    val timestampMs: Long,
    val status: SendStatus = SendStatus.SENT,
    val via: String? = null,
    val externalId: String? = null,
    val errorReason: String? = null,
    val imageUrl: String? = null,
    val attachmentName: String? = null,
    val actions: List<ChatAction> = emptyList(),
    val resolvedActionId: String? = null,
    val needsAttention: Boolean = false,
    @EncodeDefault(EncodeDefault.Mode.NEVER)
    val actionId: String? = null,
    @EncodeDefault(EncodeDefault.Mode.NEVER)
    val actionPayload: String? = null,
    @EncodeDefault(EncodeDefault.Mode.NEVER)
    val senderName: String? = null
)

@Immutable
@Serializable
data class AppSettings(
    val activeBotId: String = "cola",
    val voiceAutoSend: Boolean = true,
    val backgroundNotifyMode: BackgroundNotifyMode = BackgroundNotifyMode.SMART_WINDOW,
    val voiceLanguage: VoiceLanguage = VoiceLanguage.AUTO
)

@Serializable
data class PersistedStoreData(
    val messagesByBot: Map<String, List<ChatMessage>> = emptyMap(),
    val seenExternalIds: List<String> = emptyList(),
    val settings: AppSettings = AppSettings(),
    val lastNtfyEventTimeSec: Long = 0L,
    val unreadCountsByBot: Map<String, Int> = emptyMap()
)

@OptIn(ExperimentalSerializationApi::class)
@Serializable
data class WebhookPayload(
    val bot: String,
    val source: String = "orca-wear",
    val via: String,
    val text: String,
    // NEVER: omitted from the JSON when null so plain text payloads stay clean;
    // still encoded when a real action id is present (bridge accepts both).
    @EncodeDefault(EncodeDefault.Mode.NEVER)
    val actionId: String? = null
)

@Immutable
@Serializable
data class NtfyAttachment(
    val name: String = "",
    val type: String = "",
    val url: String = "",
    val size: Long = 0L
)

@Serializable
data class NtfyAction(
    val id: String = "",
    val action: String = "",
    val label: String = "",
    val url: String = "",
    val extras: Map<String, String> = emptyMap(),
    val clear: Boolean = false
)

@Serializable
data class NtfyEvent(
    val id: String = "",
    val time: Long = 0L,
    val event: String = "",
    val topic: String = "",
    val title: String? = null,
    val message: String? = null,
    val tags: List<String> = emptyList(),
    val attachment: NtfyAttachment? = null,
    val priority: Int = 3,
    val actions: List<NtfyAction> = emptyList()
)

// --- Phase 2: bridge status, automations & OTA config sync ------------------

@Immutable
@Serializable
data class RemoteAgentStatus(
    val id: String = "",
    val name: String = "",
    val repo: String = "",
    val workspace: String = "",
    val state: String = "",
    val summary: String = ""
)

@Immutable
@Serializable
data class RemoteAutomationItem(
    val id: String = "",
    val name: String = "",
    val schedule: String = "",
    val enabled: Boolean = true,
    val lastStatus: String = ""
)

@Immutable
@Serializable
data class RemotePendingGate(
    val id: String = "",
    val title: String = "",
    val runId: String = ""
)

@Immutable
@Serializable
data class BridgeStatusSnapshot(
    val ok: Boolean = true,
    val host: String = "",
    val updatedAtMs: Long = 0L,
    val agents: List<RemoteAgentStatus> = emptyList(),
    val automations: List<RemoteAutomationItem> = emptyList(),
    val pendingGates: List<RemotePendingGate> = emptyList()
)

@Immutable
@Serializable
data class BridgeClientConfigResponse(
    val ok: Boolean = true,
    val config: AppConfig? = null
)

@Serializable
enum class SyncState {
    IDLE,
    LOADING,
    SUCCESS,
    ERROR
}

@Immutable
@Serializable
data class BridgeStatusUiState(
    val syncState: SyncState = SyncState.IDLE,
    val snapshot: BridgeStatusSnapshot? = null,
    val errorMessage: String? = null,
    val runningAutomationIds: Set<String> = emptySet(),
    val lastTriggeredAutomationId: String? = null
)

@Immutable
@Serializable
data class ConfigSyncUiState(
    val syncState: SyncState = SyncState.IDLE,
    val message: String? = null
)

@Immutable
@Serializable
data class PairWatchUiState(
    val syncState: SyncState = SyncState.IDLE,
    val message: String? = null
)
