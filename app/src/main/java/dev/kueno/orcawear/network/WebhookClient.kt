package dev.kueno.orcawear.network

import dev.kueno.orcawear.model.BotConfig
import dev.kueno.orcawear.model.WebhookPayload
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.IOException
import java.util.concurrent.TimeUnit

sealed class WebhookResult {
    data object Success : WebhookResult()
    data object DemoMode : WebhookResult()
    data class Failure(val reason: String) : WebhookResult()
}

class WebhookClient(
    private val httpClient: OkHttpClient = defaultClient()
) {
    private val json = Json {
        encodeDefaults = true
        ignoreUnknownKeys = true
    }

    fun buildPayloadJson(
        botId: String,
        via: String,
        text: String,
        actionId: String? = null
    ): String {
        val payload = WebhookPayload(
            bot = botId,
            source = "orca-wear",
            via = via,
            text = text,
            actionId = actionId
        )
        return json.encodeToString(WebhookPayload.serializer(), payload)
    }

    suspend fun sendMessage(
        bot: BotConfig,
        via: String,
        text: String,
        actionId: String? = null
    ): WebhookResult {
        val url = bot.webhookUrl.trim()
        if (url.isBlank()) {
            return WebhookResult.DemoMode
        }

        val payloadJson = buildPayloadJson(
            botId = bot.id,
            via = via,
            text = text,
            actionId = actionId
        )

        return withContext(Dispatchers.IO) {
            try {
                val requestBody = payloadJson.toRequestBody(JSON_MEDIA_TYPE)
                val requestBuilder = Request.Builder()
                    .url(url)
                    .post(requestBody)
                    .header("Content-Type", "application/json")
                    .header("User-Agent", "orca-wear/1.1")

                if (bot.webhookToken.isNotBlank()) {
                    requestBuilder.header("Authorization", "Bearer ${bot.webhookToken.trim()}")
                }

                httpClient.newCall(requestBuilder.build()).execute().use { response ->
                    if (response.isSuccessful) {
                        WebhookResult.Success
                    } else {
                        WebhookResult.Failure("HTTP ${response.code}")
                    }
                }
            } catch (e: IllegalArgumentException) {
                WebhookResult.Failure("URL webhook tidak valid")
            } catch (e: IOException) {
                WebhookResult.Failure(e.message ?: "Koneksi gagal")
            }
        }
    }

    companion object {
        private val JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaType()

        fun defaultClient(): OkHttpClient = OkHttpClient.Builder()
            .connectTimeout(12, TimeUnit.SECONDS)
            .writeTimeout(12, TimeUnit.SECONDS)
            .readTimeout(20, TimeUnit.SECONDS)
            .build()
    }
}
