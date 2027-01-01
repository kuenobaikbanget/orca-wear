package dev.kueno.orcawear.network

import dev.kueno.orcawear.model.ActionStyle
import dev.kueno.orcawear.model.BotConfig
import dev.kueno.orcawear.model.ChatAction
import dev.kueno.orcawear.model.NtfyAttachment
import dev.kueno.orcawear.model.NtfyEvent
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.isActive
import kotlinx.serialization.json.Json
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.IOException
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlinx.coroutines.suspendCancellableCoroutine
import okhttp3.Call
import okhttp3.Callback
import okhttp3.Response

object NtfyStreamParser {
    private val json = Json {
        ignoreUnknownKeys = true
        isLenient = true
    }

    private val IMAGE_EXTENSIONS = listOf(".png", ".jpg", ".jpeg", ".webp", ".gif")

    fun buildStreamUrl(ntfyBaseUrl: String, ntfyTopic: String, since: String = "24h"): String {
        val base = ntfyBaseUrl.trim().trimEnd('/').ifBlank { "https://ntfy.sh" }
        val topic = ntfyTopic.trim().trimStart('/').trimEnd('/')
        val sinceValue = since.trim().ifBlank { "24h" }
        return "$base/$topic/json?since=$sinceValue"
    }

    fun parseLine(line: String): NtfyEvent? {
        val trimmed = line.trim()
        if (trimmed.isEmpty()) return null

        val event = runCatching {
            json.decodeFromString(NtfyEvent.serializer(), trimmed)
        }.getOrNull() ?: return null

        if (!event.event.equals("message", ignoreCase = true)) {
            return null
        }
        if (event.id.isBlank()) {
            return null
        }
        // Image-only ntfy messages carry no text — accept the event when either
        // the message or the attachment URL is present so they are not dropped.
        val hasMessage = !event.message.isNullOrBlank()
        val hasAttachmentUrl = !event.attachment?.url.isNullOrBlank()
        if (!hasMessage && !hasAttachmentUrl) {
            return null
        }
        return event
    }

    /**
     * Whether [attachment] should be rendered as an image: either its MIME type
     * starts with `image/` or its name/URL ends in a common image extension
     * (query strings and fragments on the URL are ignored for the check).
     */
    fun isImageAttachment(attachment: NtfyAttachment?): Boolean {
        if (attachment == null) return false
        if (attachment.type.startsWith("image/", ignoreCase = true)) return true
        val name = attachment.name.trim().lowercase()
        val urlPath = attachment.url.trim().lowercase()
            .substringBefore('?')
            .substringBefore('#')
        return IMAGE_EXTENSIONS.any { ext ->
            name.endsWith(ext) || urlPath.endsWith(ext)
        }
    }

    /**
     * Converts ntfy `actions` on an event into tappable [ChatAction]s for the watch.
     * Pure `view` URL actions are ignored unless they also carry an explicit
     * `extras["payload"]`; `broadcast` actions (and anything with a payload) become
     * buttons. Capped at [MAX_CHAT_ACTIONS] per message.
     */
    fun extractChatActions(event: NtfyEvent): List<ChatAction> {
        return event.actions
            .mapIndexedNotNull { index, action ->
                val label = action.label.trim()
                if (label.isEmpty()) return@mapIndexedNotNull null
                val payloadExtra = action.extras["payload"]?.trim()?.ifBlank { null }
                val isPureView = action.action.equals("view", ignoreCase = true) && payloadExtra == null
                if (isPureView) return@mapIndexedNotNull null

                val id = action.extras["action_id"]?.trim()?.ifBlank { null }
                    ?: action.id.trim().ifBlank { "act_$index" }
                val style = when (action.extras["style"]?.trim()?.lowercase()) {
                    "primary" -> ActionStyle.PRIMARY
                    "danger" -> ActionStyle.DANGER
                    else -> ActionStyle.DEFAULT
                }
                ChatAction(
                    id = id,
                    label = label.take(MAX_ACTION_LABEL_LENGTH),
                    payload = payloadExtra ?: label,
                    style = style
                )
            }
            .take(MAX_CHAT_ACTIONS)
    }

    /**
     * Whether an incoming event deserves attention: it carries action buttons,
     * was published with high ntfy priority (>= 4), or is tagged with an
     * attention/approval/action/warning tag (case-insensitive).
     */
    fun isNeedsAttention(event: NtfyEvent, actions: List<ChatAction>): Boolean {
        if (actions.isNotEmpty()) return true
        if (event.priority >= 4) return true
        return event.tags.any { tag ->
            NEEDS_ATTENTION_TAGS.any { it.equals(tag.trim(), ignoreCase = true) }
        }
    }

    fun resolveTargetBotId(
        title: String?,
        bots: List<BotConfig>,
        activeBotId: String
    ): String {
        if (bots.isEmpty()) return activeBotId
        val rawTitle = title?.trim().orEmpty()
        if (rawTitle.isEmpty()) return activeBotId

        // 1. Exact case-insensitive match against bot name or id
        bots.firstOrNull { bot ->
            bot.name.equals(rawTitle, ignoreCase = true) ||
                bot.id.equals(rawTitle, ignoreCase = true)
        }?.let { return it.id }

        // 2. Match leading token / prefix (e.g. "[Cola] Done", "Betmen: Ready", "Cimol - OK")
        val cleanedToken = rawTitle
            .trimStart('[', '(', '@', '#')
            .split(Regex("[\\s:\\-•|\\]\\)]+"), limit = 2)
            .firstOrNull()
            .orEmpty()

        if (cleanedToken.isNotEmpty()) {
            bots.firstOrNull { bot ->
                bot.name.equals(cleanedToken, ignoreCase = true) ||
                    bot.id.equals(cleanedToken, ignoreCase = true)
            }?.let { return it.id }
        }

        return activeBotId
    }

    /**
     * Result of parsing speaker attribution for a group chat ntfy message.
     */
    data class ParsedGroupMessage(
        val senderName: String?,
        val bodyText: String
    )

    /**
     * Extracts `senderName` and strips any redundant leading speaker prefix
     * (`**Name:** `, `**Name**: `, or `Name: `) when [bot] is a group chat.
     *
     * Priority:
     * 1. `sender:<Name>` tag in [event.tags] (canonicalized to a matching member's
     *    display name when present in [bot.members]).
     * 2. Leading `**Name:** ` / `**Name**: ` prefix in [rawText].
     * 3. Leading `Name: ` prefix in [rawText] (matching a configured member or a
     *    clean non-URL speaker token).
     *
     * For 1-to-1 bots (`bot?.isGroup != true`), returns `(null, rawText)` untouched.
     */
    fun extractGroupSenderAndText(
        event: NtfyEvent,
        rawText: String,
        bot: BotConfig?
    ): ParsedGroupMessage {
        if (bot == null || !bot.isGroup) {
            return ParsedGroupMessage(senderName = null, bodyText = rawText)
        }

        val tagSenderRaw = event.tags
            .asSequence()
            .map { it.trim() }
            .firstOrNull { it.startsWith(SENDER_TAG_PREFIX, ignoreCase = true) }
            ?.substring(SENDER_TAG_PREFIX.length)
            ?.trim()
            ?.ifBlank { null }

        val canonicalTagSender = tagSenderRaw?.let { canonicalizeGroupMemberName(it, bot) }

        if (canonicalTagSender != null) {
            val aliases = buildSenderAliases(canonicalTagSender, tagSenderRaw, bot)
            val stripped = stripMatchingLeadingPrefix(rawText, aliases)
            return ParsedGroupMessage(senderName = canonicalTagSender, bodyText = stripped)
        }

        // No sender tag -> inspect leading **Name:** / **Name**: prefix first.
        val boldMatch = BOLD_SPEAKER_PREFIX_REGEX.find(rawText)
        if (boldMatch != null) {
            val extracted = (boldMatch.groupValues[1].ifEmpty { boldMatch.groupValues[2] }).trim()
            if (extracted.isNotEmpty()) {
                val canonical = canonicalizeGroupMemberName(extracted, bot)
                val stripped = rawText.substring(boldMatch.range.last + 1).trimStart()
                return ParsedGroupMessage(senderName = canonical, bodyText = stripped)
            }
        }

        // Fallback: plain `Name: <body...>` prefix (never match URLs or common labels).
        val plainMatch = PLAIN_SPEAKER_PREFIX_REGEX.find(rawText)
        if (plainMatch != null) {
            val candidate = plainMatch.groupValues[1].trim()
            val matchedMember = bot.members.firstOrNull { member ->
                member.name.equals(candidate, ignoreCase = true) ||
                    member.id.equals(candidate, ignoreCase = true)
            }
            if (matchedMember != null || isPlausibleSpeakerLabel(candidate)) {
                val canonical = matchedMember?.name ?: candidate
                val stripped = rawText.substring(plainMatch.range.last + 1).trimStart()
                return ParsedGroupMessage(senderName = canonical, bodyText = stripped)
            }
        }

        return ParsedGroupMessage(senderName = null, bodyText = rawText)
    }

    private fun canonicalizeGroupMemberName(rawName: String, bot: BotConfig): String {
        val matched = bot.members.firstOrNull { member ->
            member.name.equals(rawName, ignoreCase = true) ||
                member.id.equals(rawName, ignoreCase = true)
        }
        return matched?.name ?: rawName
    }

    private fun buildSenderAliases(canonical: String, raw: String, bot: BotConfig): List<String> {
        val aliases = linkedSetOf(canonical, raw)
        bot.members.firstOrNull {
            it.name.equals(canonical, ignoreCase = true) || it.id.equals(raw, ignoreCase = true)
        }?.let { member ->
            aliases.add(member.name)
            aliases.add(member.id)
        }
        return aliases.filter { it.isNotBlank() }
    }

    private fun stripMatchingLeadingPrefix(rawText: String, aliases: List<String>): String {
        for (alias in aliases) {
            val escaped = Regex.escape(alias)
            val pattern = Regex(
                "^[ \\t]*(?:\\*\\*$escaped\\s*:\\*\\*|\\*\\*$escaped\\*\\*\\s*:|$escaped\\s*:)[ \\t]*",
                RegexOption.IGNORE_CASE
            )
            val match = pattern.find(rawText)
            if (match != null) {
                return rawText.substring(match.range.last + 1).trimStart()
            }
        }
        return rawText
    }

    private fun isPlausibleSpeakerLabel(candidate: String): Boolean {
        if (candidate.length !in 1..24) return false
        if (!candidate.first().isLetter()) return false
        return candidate.lowercase() !in NON_SPEAKER_PREFIXES
    }

    private const val MAX_CHAT_ACTIONS = 3
    private const val MAX_ACTION_LABEL_LENGTH = 24
    private const val SENDER_TAG_PREFIX = "sender:"
    private val NEEDS_ATTENTION_TAGS = setOf("needs-attention", "approval", "action", "warning")
    private val BOLD_SPEAKER_PREFIX_REGEX = Regex(
        "^[ \\t]*(?:\\*\\*([^*\r\n:]{1,40})\\s*:\\*\\*|\\*\\*([^*\r\n:]{1,40})\\*\\*\\s*:)[ \\t]*"
    )
    private val PLAIN_SPEAKER_PREFIX_REGEX = Regex(
        "^[ \\t]*([A-Za-z][A-Za-z0-9 _.-]{0,23}):[ \\t]+"
    )
    private val NON_SPEAKER_PREFIXES = setOf(
        "http", "https", "mailto", "error", "warning", "warn", "note", "info", "tip", "status", "subject"
    )
}

enum class NtfyConnectionState {
    DISABLED,
    CONNECTING,
    CONNECTED,
    RECONNECTING
}

class NtfyStreamClient(
    baseClient: OkHttpClient = WebhookClient.defaultClient()
) {
    private val streamingClient: OkHttpClient = baseClient.newBuilder()
        .readTimeout(0, TimeUnit.MILLISECONDS)
        .connectTimeout(15, TimeUnit.SECONDS)
        .retryOnConnectionFailure(true)
        .build()

    fun streamMessages(
        ntfyBaseUrl: String,
        ntfyTopic: String,
        ntfyToken: String = "",
        initialSinceSec: Long = 0L,
        onStateChange: (NtfyConnectionState) -> Unit = {}
    ): Flow<NtfyEvent> = flow {
        if (ntfyTopic.isBlank()) {
            onStateChange(NtfyConnectionState.DISABLED)
            return@flow
        }

        var lastEventTimeSec = initialSinceSec.coerceAtLeast(0L)
        var backoffMs = INITIAL_BACKOFF_MS

        while (currentCoroutineContext().isActive) {
            onStateChange(
                if (backoffMs == INITIAL_BACKOFF_MS) {
                    NtfyConnectionState.CONNECTING
                } else {
                    NtfyConnectionState.RECONNECTING
                }
            )

            val since = if (lastEventTimeSec > 0L) lastEventTimeSec.toString() else "24h"
            val url = NtfyStreamParser.buildStreamUrl(ntfyBaseUrl, ntfyTopic, since)

            val requestBuilder = Request.Builder()
                .url(url)
                .header("Accept", "application/x-ndjson")
                .header("User-Agent", "orca-wear/1.1")

            if (ntfyToken.isNotBlank()) {
                requestBuilder.header("Authorization", "Bearer ${ntfyToken.trim()}")
            }

            val call = streamingClient.newCall(requestBuilder.build())
            try {
                val response = call.awaitResponse()
                response.use { res ->
                    if (!res.isSuccessful) {
                        throw IOException("ntfy HTTP ${res.code}")
                    }
                    backoffMs = INITIAL_BACKOFF_MS
                    onStateChange(NtfyConnectionState.CONNECTED)

                    val source = res.body?.source() ?: throw IOException("Empty ntfy stream body")
                    while (currentCoroutineContext().isActive) {
                        val line = source.readUtf8Line() ?: break
                        val parsed = NtfyStreamParser.parseLine(line)
                        if (parsed != null) {
                            if (parsed.time > lastEventTimeSec) {
                                lastEventTimeSec = parsed.time
                            }
                            emit(parsed)
                        }
                    }
                }
            } catch (ce: CancellationException) {
                call.cancel()
                throw ce
            } catch (_: Exception) {
                call.cancel()
            }

            if (!currentCoroutineContext().isActive) break
            onStateChange(NtfyConnectionState.RECONNECTING)
            delay(backoffMs)
            backoffMs = (backoffMs * 2).coerceAtMost(MAX_BACKOFF_MS)
        }
    }.flowOn(Dispatchers.IO)

    private suspend fun Call.awaitResponse(): Response = suspendCancellableCoroutine { cont ->
        cont.invokeOnCancellation { cancel() }
        enqueue(object : Callback {
            override fun onFailure(call: Call, e: IOException) {
                if (cont.isActive) {
                    cont.resumeWithException(e)
                }
            }

            override fun onResponse(call: Call, response: Response) {
                if (cont.isActive) {
                    cont.resume(response)
                } else {
                    response.close()
                }
            }
        })
    }

    companion object {
        private const val INITIAL_BACKOFF_MS = 2_000L
        private const val MAX_BACKOFF_MS = 30_000L
    }
}
