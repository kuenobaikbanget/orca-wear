package dev.kueno.orcawear.network

import dev.kueno.orcawear.data.ConfigLoader
import dev.kueno.orcawear.model.AppConfig
import dev.kueno.orcawear.model.BotConfig
import dev.kueno.orcawear.model.BridgeClientConfigResponse
import dev.kueno.orcawear.model.BridgeStatusSnapshot
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.IOException

sealed class BridgeStatusResult {
    data class Success(val snapshot: BridgeStatusSnapshot) : BridgeStatusResult()
    data object DemoMode : BridgeStatusResult()
    data class Failure(val reason: String) : BridgeStatusResult()
}

sealed class BridgeAutomationResult {
    data class Queued(val automationId: String) : BridgeAutomationResult()
    data object DemoMode : BridgeAutomationResult()
    data class Failure(val reason: String) : BridgeAutomationResult()
}

sealed class BridgeConfigSyncResult {
    data class Success(
        val config: AppConfig,
        val explicitQuickReplyBotIds: Set<String>? = null,
        val explicitAccentBotIds: Set<String>? = null
    ) : BridgeConfigSyncResult()
    data object DemoMode : BridgeConfigSyncResult()
    data class Failure(val reason: String) : BridgeConfigSyncResult()
}

/**
 * OkHttp client for the Phase 2 bridge endpoints (`/status`, `/automations/run`,
 * `/client-config`). The bridge base URL is derived from the bot's webhook URL by
 * stripping a trailing `/webhook` segment, so a bot configured with
 * `https://host:10000/webhook` talks to `https://host:10000/status` etc.
 */
class BridgeClient(
    private val httpClient: OkHttpClient = WebhookClient.defaultClient()
) {
    private val json = Json {
        encodeDefaults = true
        ignoreUnknownKeys = true
        isLenient = true
    }

    suspend fun fetchStatus(bot: BotConfig): BridgeStatusResult {
        val base = deriveBridgeBaseUrl(bot.webhookUrl) ?: return BridgeStatusResult.DemoMode
        return withContext(Dispatchers.IO) {
            try {
                val request = newRequestBuilder("$base/status", bot).get().build()
                httpClient.newCall(request).execute().use { response ->
                    if (response.isSuccessful) {
                        val body = response.body?.string().orEmpty()
                        val snapshot = json.decodeFromString(BridgeStatusSnapshot.serializer(), body)
                        if (snapshot.ok) {
                            BridgeStatusResult.Success(snapshot)
                        } else {
                            BridgeStatusResult.Failure("Respons status tidak valid")
                        }
                    } else {
                        BridgeStatusResult.Failure("HTTP ${response.code}")
                    }
                }
            } catch (e: IllegalArgumentException) {
                BridgeStatusResult.Failure("URL bridge tidak valid")
            } catch (e: SerializationException) {
                BridgeStatusResult.Failure("Respons status tidak valid")
            } catch (e: IOException) {
                BridgeStatusResult.Failure(e.message ?: "Koneksi gagal")
            }
        }
    }

    suspend fun runAutomation(bot: BotConfig, automationId: String): BridgeAutomationResult {
        if (automationId.isBlank()) {
            return BridgeAutomationResult.Failure("ID automation kosong")
        }
        val base = deriveBridgeBaseUrl(bot.webhookUrl) ?: return BridgeAutomationResult.DemoMode
        return withContext(Dispatchers.IO) {
            try {
                val payloadJson = buildJsonObject {
                    put("id", automationId)
                    put("bot", bot.id)
                }.toString()
                val requestBody = payloadJson.toRequestBody(JSON_MEDIA_TYPE)
                val request = newRequestBuilder("$base/automations/run", bot)
                    .post(requestBody)
                    .header("Content-Type", "application/json")
                    .build()
                httpClient.newCall(request).execute().use { response ->
                    if (response.isSuccessful) {
                        BridgeAutomationResult.Queued(automationId)
                    } else {
                        BridgeAutomationResult.Failure("HTTP ${response.code}")
                    }
                }
            } catch (e: IllegalArgumentException) {
                BridgeAutomationResult.Failure("URL bridge tidak valid")
            } catch (e: IOException) {
                BridgeAutomationResult.Failure(e.message ?: "Koneksi gagal")
            }
        }
    }

    suspend fun fetchClientConfig(bot: BotConfig): BridgeConfigSyncResult {
        val base = deriveBridgeBaseUrl(bot.webhookUrl) ?: return BridgeConfigSyncResult.DemoMode
        return withContext(Dispatchers.IO) {
            try {
                val request = newRequestBuilder("$base/client-config", bot).get().build()
                httpClient.newCall(request).execute().use { response ->
                    if (!response.isSuccessful) {
                        return@use BridgeConfigSyncResult.Failure("HTTP ${response.code}")
                    }
                    val body = response.body?.string().orEmpty()
                    val parsed = runCatching {
                        json.decodeFromString(BridgeClientConfigResponse.serializer(), body)
                    }.getOrNull()
                    val config = parsed?.config
                    if (parsed != null && parsed.ok && config != null) {
                        val (explicitQuickIds, explicitAccentIds) = extractExplicitBotFields(body)
                        // Normalize so quickReplies/trimming stay consistent with disk-loaded config.
                        BridgeConfigSyncResult.Success(
                            config = ConfigLoader.normalizeConfig(config),
                            explicitQuickReplyBotIds = explicitQuickIds,
                            explicitAccentBotIds = explicitAccentIds
                        )
                    } else {
                        BridgeConfigSyncResult.Failure("Respons config tidak valid")
                    }
                }
            } catch (e: IllegalArgumentException) {
                BridgeConfigSyncResult.Failure("URL bridge tidak valid")
            } catch (e: IOException) {
                BridgeConfigSyncResult.Failure(e.message ?: "Koneksi gagal")
            }
        }
    }

    private fun newRequestBuilder(url: String, bot: BotConfig): Request.Builder {
        val builder = Request.Builder()
            .url(url)
            .header("User-Agent", USER_AGENT)
        if (bot.webhookToken.isNotBlank()) {
            builder.header("Authorization", "Bearer ${bot.webhookToken.trim()}")
        }
        return builder
    }

    private fun extractExplicitBotFields(rawBody: String): Pair<Set<String>?, Set<String>?> {
        return runCatching {
            val bots = json.parseToJsonElement(rawBody)
                .jsonObject["config"]
                ?.jsonObject?.get("bots")
                ?.jsonArray
                ?: return@runCatching null to null
            val quickIds = mutableSetOf<String>()
            val accentIds = mutableSetOf<String>()
            for (element in bots) {
                val obj = element.jsonObject
                val idPrim = obj["id"] as? JsonPrimitive
                val id = if (idPrim != null && idPrim.isString) {
                    idPrim.content.trim().lowercase()
                } else {
                    ""
                }
                if (id.isEmpty()) continue
                if (obj["quickReplies"] is JsonArray) {
                    quickIds.add(id)
                }
                val accentPrim = obj["accentHex"] as? JsonPrimitive
                if (accentPrim != null && accentPrim.isString && accentPrim.content.trim().isNotEmpty()) {
                    accentIds.add(id)
                }
            }
            quickIds.toSet() to accentIds.toSet()
        }.getOrDefault(null to null)
    }

    companion object {
        const val USER_AGENT = "orca-wear/1.2"
        private val JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaType()

        /**
         * Derives the bridge base URL from a bot webhook URL: trims whitespace,
         * requires an `http://`/`https://` scheme, strips one trailing `/webhook`
         * segment plus any trailing `/`, while preserving scheme, host, port and any
         * prefix path. Returns `null` for blank or non-HTTP input.
         *
         * Examples:
         * - `https://host:10000/webhook` -> `https://host:10000`
         * - `https://host/prefix/webhook/` -> `https://host/prefix`
         * - `https://host:10000/` -> `https://host:10000`
         */
        fun deriveBridgeBaseUrl(webhookUrl: String): String? {
            val trimmed = webhookUrl.trim()
            if (trimmed.isBlank()) return null
            val schemeEnd = trimmed.indexOf("://")
            if (schemeEnd <= 0) return null
            val scheme = trimmed.substring(0, schemeEnd).lowercase()
            if (scheme != "http" && scheme != "https") return null
            val authorityStart = schemeEnd + 3
            if (trimmed.length <= authorityStart) return null

            var base = trimmed.substringBefore('?').substringBefore('#')
            // Strip trailing slashes but never eat into the scheme's "//".
            while (base.length > authorityStart && base.endsWith("/")) {
                base = base.dropLast(1)
            }
            if (base.length >= authorityStart + WEBHOOK_SUFFIX.length &&
                base.substring(base.length - WEBHOOK_SUFFIX.length)
                    .equals(WEBHOOK_SUFFIX, ignoreCase = true)
            ) {
                base = base.substring(0, base.length - WEBHOOK_SUFFIX.length)
                while (base.length > authorityStart && base.endsWith("/")) {
                    base = base.dropLast(1)
                }
            }
            val authority = base.substring(authorityStart).substringBefore('/')
            if (authority.isBlank()) return null
            return base
        }

        private const val WEBHOOK_SUFFIX = "/webhook"
    }
}
