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
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.IOException

data class ParsedPairingInput(val bridgeBaseUrl: String, val code: String)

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
        val explicitAccentBotIds: Set<String>? = null,
        val explicitNtfyBaseUrl: Boolean? = null,
        val explicitGroupBotIds: Set<String>? = null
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
                    parseConfigSyncResponse(body)
                }
            } catch (e: IllegalArgumentException) {
                BridgeConfigSyncResult.Failure("URL bridge tidak valid")
            } catch (e: IOException) {
                BridgeConfigSyncResult.Failure(e.message ?: "Koneksi gagal")
            }
        }
    }

    suspend fun claimPairing(bridgeBaseUrl: String, code: String): BridgeConfigSyncResult {
        val base = deriveBridgeBaseUrl(bridgeBaseUrl)
            ?: return BridgeConfigSyncResult.Failure("URL bridge tidak valid")
        val normalizedCode = normalizePairingCode(code)
            ?: return BridgeConfigSyncResult.Failure("Kode pairing harus 6 digit")
        return withContext(Dispatchers.IO) {
            try {
                val payload = buildJsonObject {
                    put("code", normalizedCode)
                }.toString()
                val request = Request.Builder()
                    .url("$base/pair/claim")
                    .header("User-Agent", USER_AGENT)
                    .header("Content-Type", "application/json")
                    .post(payload.toRequestBody(JSON_MEDIA_TYPE))
                    .build()
                httpClient.newCall(request).execute().use { response ->
                    when (response.code) {
                        404, 401 -> return@use BridgeConfigSyncResult.Failure(
                            "Kode pairing tidak valid atau kedaluwarsa"
                        )
                        429 -> return@use BridgeConfigSyncResult.Failure(
                            "Terlalu banyak percobaan; buat kode baru"
                        )
                    }
                    if (!response.isSuccessful) {
                        return@use BridgeConfigSyncResult.Failure("HTTP ${response.code}")
                    }
                    parseConfigSyncResponse(response.body?.string().orEmpty())
                }
            } catch (e: IllegalArgumentException) {
                BridgeConfigSyncResult.Failure("URL bridge tidak valid")
            } catch (e: IOException) {
                BridgeConfigSyncResult.Failure(e.message ?: "Koneksi gagal")
            }
        }
    }

    private fun parseConfigSyncResponse(rawBody: String): BridgeConfigSyncResult {
        val parsed = runCatching {
            json.decodeFromString(BridgeClientConfigResponse.serializer(), rawBody)
        }.getOrNull()
        val config = parsed?.config
        if (parsed == null || !parsed.ok || config == null) {
            return BridgeConfigSyncResult.Failure("Respons config tidak valid")
        }
        val explicitFields = extractExplicitConfigFields(rawBody)
        return BridgeConfigSyncResult.Success(
            config = ConfigLoader.normalizeConfig(config),
            explicitQuickReplyBotIds = explicitFields.quickReplyBotIds,
            explicitAccentBotIds = explicitFields.accentBotIds,
            explicitNtfyBaseUrl = explicitFields.hasNtfyBaseUrl,
            explicitGroupBotIds = explicitFields.groupBotIds
        )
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

    private data class ExplicitConfigFields(
        val quickReplyBotIds: Set<String>?,
        val accentBotIds: Set<String>?,
        val hasNtfyBaseUrl: Boolean?,
        val groupBotIds: Set<String>?
    )

    private fun extractExplicitConfigFields(rawBody: String): ExplicitConfigFields {
        return runCatching {
            val configObj = json.parseToJsonElement(rawBody)
                .jsonObject["config"]
                ?.jsonObject
                ?: return@runCatching ExplicitConfigFields(null, null, null, null)
            val baseUrlPrim = configObj["ntfyBaseUrl"] as? JsonPrimitive
            val hasNtfyBaseUrl = baseUrlPrim != null &&
                baseUrlPrim.isString &&
                baseUrlPrim.content.trim().isNotEmpty()
            val bots = configObj["bots"] as? JsonArray
                ?: return@runCatching ExplicitConfigFields(null, null, hasNtfyBaseUrl, null)
            val quickIds = mutableSetOf<String>()
            val accentIds = mutableSetOf<String>()
            val groupIds = mutableSetOf<String>()
            for (element in bots) {
                val obj = element as? JsonObject ?: continue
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
                val accentPrim = (obj["accentHex"] as? JsonPrimitive)
                    ?: (obj["accentColor"] as? JsonPrimitive)
                if (accentPrim != null && accentPrim.isString && accentPrim.content.trim().isNotEmpty()) {
                    accentIds.add(id)
                }
                if ("isGroup" in obj) {
                    groupIds.add(id)
                }
            }
            ExplicitConfigFields(quickIds.toSet(), accentIds.toSet(), hasNtfyBaseUrl, groupIds.toSet())
        }.getOrDefault(ExplicitConfigFields(null, null, null, null))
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
        private val PAIRING_SEPARATOR_REGEX = Regex("[\\s-]+")
        private val PAIRING_CODE_REGEX = Regex("[0-9]{6}")
        private val PAIRING_WHITESPACE_REGEX = Regex("\\s+")

        private fun normalizePairingCode(rawCode: String): String? {
            val normalized = rawCode.trim().replace(PAIRING_SEPARATOR_REGEX, "")
            return normalized.takeIf { PAIRING_CODE_REGEX.matches(it) }
        }

        /** Parses `<url>#<code>`, `<url> <code>`, or a code with a known fallback URL. */
        fun parsePairingInput(
            rawInput: String,
            fallbackBridgeUrl: String? = null
        ): ParsedPairingInput? {
            val raw = rawInput.trim()
            if (raw.isEmpty()) return null

            val hashIndex = raw.indexOf('#')
            if (hashIndex >= 0) {
                if (hashIndex != raw.lastIndexOf('#')) return null
                val base = deriveBridgeBaseUrl(raw.substring(0, hashIndex)) ?: return null
                val code = normalizePairingCode(raw.substring(hashIndex + 1)) ?: return null
                return ParsedPairingInput(base, code)
            }

            val compactCode = normalizePairingCode(raw)
            if (compactCode != null) {
                val fallback = fallbackBridgeUrl?.let(::deriveBridgeBaseUrl) ?: return null
                return ParsedPairingInput(fallback, compactCode)
            }

            val parts = raw.split(PAIRING_WHITESPACE_REGEX)
            if (parts.size != 2) return null
            val base = deriveBridgeBaseUrl(parts[0]) ?: return null
            val code = normalizePairingCode(parts[1]) ?: return null
            return ParsedPairingInput(base, code)
        }
    }
}
