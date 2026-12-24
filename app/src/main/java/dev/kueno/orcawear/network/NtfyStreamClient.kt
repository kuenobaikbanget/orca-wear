package dev.kueno.orcawear.network

import dev.kueno.orcawear.model.BotConfig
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
