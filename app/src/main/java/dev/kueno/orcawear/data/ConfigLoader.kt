package dev.kueno.orcawear.data

import android.content.Context
import dev.kueno.orcawear.model.AppConfig
import dev.kueno.orcawear.model.BotConfig
import kotlinx.serialization.json.Json
import java.io.File
import java.io.InputStream

enum class ConfigSource {
    EXTERNAL_LOCAL,
    ASSET_LOCAL,
    ASSET_EXAMPLE,
    BUILTIN_FALLBACK
}

data class LoadedConfig(
    val config: AppConfig,
    val source: ConfigSource
)

object ConfigLoader {
    const val LOCAL_CONFIG_FILENAME = "bots.local.json"
    const val EXAMPLE_CONFIG_FILENAME = "bots.example.json"
    const val MAX_QUICK_REPLIES = 6
    const val MAX_QUICK_REPLY_LENGTH = 32

    val json = Json {
        ignoreUnknownKeys = true
        isLenient = true
        encodeDefaults = true
    }

    val defaultFallbackConfig = AppConfig(
        ntfyBaseUrl = "https://ntfy.sh",
        ntfyTopic = "",
        ntfyToken = "",
        bots = listOf(
            BotConfig(
                id = "cola",
                name = "Cola",
                host = "Local PC",
                accentHex = "#38BDF8",
                webhookUrl = ""
            ),
            BotConfig(
                id = "betmen",
                name = "Betmen",
                host = "VPS Dev",
                accentHex = "#FBBF24",
                webhookUrl = ""
            ),
            BotConfig(
                id = "cimol",
                name = "Cimol",
                host = "VPS Tencent",
                accentHex = "#34D399",
                webhookUrl = ""
            )
        )
    )

    fun load(context: Context): LoadedConfig {
        val externalFile = externalConfigFile(context)
        return loadFromSources(
            externalFile = externalFile,
            openAsset = { assetName ->
                runCatching { context.assets.open(assetName) }.getOrNull()
            }
        )
    }

    fun externalConfigFile(context: Context): File? {
        val externalDir = context.getExternalFilesDir(null) ?: return null
        return File(externalDir, LOCAL_CONFIG_FILENAME)
    }

    /**
     * Cheap change-detection fingerprint for the external config file so repeated
     * reloads (e.g. every [android.app.Activity.onStart]) can skip the disk read and
     * state update entirely when nothing was pushed via ADB. Bundled assets cannot
     * change at runtime, so only the external file is fingerprinted.
     */
    fun configFingerprint(externalFile: File?): String {
        return if (externalFile != null && externalFile.isFile) {
            "${externalFile.absolutePath}:${externalFile.lastModified()}:${externalFile.length()}"
        } else {
            "none"
        }
    }

    fun loadFromSources(
        externalFile: File?,
        openAsset: (String) -> InputStream?
    ): LoadedConfig {
        // Priority 1: <externalFilesDir>/bots.local.json
        if (externalFile != null && externalFile.isFile && externalFile.canRead()) {
            val parsed = runCatching {
                parseConfig(externalFile.readText(Charsets.UTF_8))
            }.getOrNull()
            if (parsed != null && parsed.bots.isNotEmpty()) {
                return LoadedConfig(parsed, ConfigSource.EXTERNAL_LOCAL)
            }
        }

        // Priority 2: bundled asset bots.local.json
        openAsset(LOCAL_CONFIG_FILENAME)?.use { stream ->
            val parsed = runCatching {
                parseConfig(stream.bufferedReader(Charsets.UTF_8).readText())
            }.getOrNull()
            if (parsed != null && parsed.bots.isNotEmpty()) {
                return LoadedConfig(parsed, ConfigSource.ASSET_LOCAL)
            }
        }

        // Priority 3: bundled asset bots.example.json
        openAsset(EXAMPLE_CONFIG_FILENAME)?.use { stream ->
            val parsed = runCatching {
                parseConfig(stream.bufferedReader(Charsets.UTF_8).readText())
            }.getOrNull()
            if (parsed != null && parsed.bots.isNotEmpty()) {
                return LoadedConfig(parsed, ConfigSource.ASSET_EXAMPLE)
            }
        }

        // Fallback if assets are unavailable or malformed
        return LoadedConfig(defaultFallbackConfig, ConfigSource.BUILTIN_FALLBACK)
    }

    fun parseConfig(rawJson: String): AppConfig {
        val decoded = json.decodeFromString(AppConfig.serializer(), rawJson)
        return normalizeConfig(decoded)
    }

    /**
     * Normalizes a decoded [AppConfig]: trims every field, defaults a blank
     * `ntfyBaseUrl` to `https://ntfy.sh`, drops bots with blank id/name and
     * normalizes each bot (trimming + [normalizeQuickReplies]). Shared by
     * [parseConfig] (disk/asset loads) and OTA sync ([mergeSyncedConfig]) so both
     * paths produce identically-shaped configs.
     */
    fun normalizeConfig(decoded: AppConfig): AppConfig {
        val normalizedBaseUrl = decoded.ntfyBaseUrl.trim().ifBlank { "https://ntfy.sh" }
        val normalizedBots = decoded.bots
            .filter { it.id.isNotBlank() && it.name.isNotBlank() }
            .map { bot ->
                bot.copy(
                    id = bot.id.trim(),
                    name = bot.name.trim(),
                    host = bot.host.trim(),
                    accentHex = bot.accentHex.trim().ifBlank { "#38BDF8" },
                    webhookUrl = bot.webhookUrl.trim(),
                    webhookToken = bot.webhookToken.trim(),
                    quickReplies = normalizeQuickReplies(bot.quickReplies)
                )
            }
        return decoded.copy(
            ntfyBaseUrl = normalizedBaseUrl,
            ntfyTopic = decoded.ntfyTopic.trim(),
            ntfyToken = decoded.ntfyToken.trim(),
            bots = normalizedBots
        )
    }

    /**
     * Merges a bridge-pushed (`/client-config`) config into the current one.
     *
     * Secret/endpoint fields are NEVER clobbered with blanks: the bridge
     * intentionally omits `ntfyToken` unless a dedicated watch read-only token is
     * configured, and per-bot `webhookUrl`/`webhookToken` may be omitted so OTA
     * sync never breaks auth. When the synced payload provides a non-blank value
     * it wins. `quickReplies` are taken from the synced bot even when empty (an
     * explicit empty list clears them); a completely empty `synced.bots` keeps
     * the current bot list.
     */
    fun mergeSyncedConfig(current: AppConfig, synced: AppConfig): AppConfig {
        val normalized = normalizeConfig(synced)
        val mergedBots = if (normalized.bots.isEmpty()) {
            current.bots
        } else {
            normalized.bots.map { syncedBot ->
                val existing = current.bots.firstOrNull {
                    it.id.equals(syncedBot.id, ignoreCase = true)
                }
                if (existing == null) {
                    syncedBot
                } else {
                    syncedBot.copy(
                        webhookUrl = if (syncedBot.webhookUrl.isBlank()) {
                            existing.webhookUrl
                        } else {
                            syncedBot.webhookUrl
                        },
                        webhookToken = if (syncedBot.webhookToken.isBlank()) {
                            existing.webhookToken
                        } else {
                            syncedBot.webhookToken
                        }
                    )
                }
            }
        }
        return AppConfig(
            ntfyBaseUrl = if (synced.ntfyBaseUrl.trim().isBlank()) {
                current.ntfyBaseUrl
            } else {
                normalized.ntfyBaseUrl
            },
            ntfyTopic = if (synced.ntfyTopic.trim().isBlank()) {
                current.ntfyTopic
            } else {
                normalized.ntfyTopic
            },
            ntfyToken = if (synced.ntfyToken.trim().isBlank()) {
                current.ntfyToken
            } else {
                normalized.ntfyToken
            },
            bots = mergedBots
        )
    }

    /**
     * Atomically persists [config] to the external config file
     * (`<externalFilesDir>/bots.local.json`, excluded from cloud backup & D2D
     * transfer). Returns false when no external files dir is available or the write
     * failed.
     */
    fun saveExternalConfig(context: Context, config: AppConfig): Boolean {
        val target = externalConfigFile(context) ?: return false
        return saveConfigToFile(target, config)
    }

    /**
     * Writes [config] as JSON to [targetFile] atomically: encode to
     * `<file>.tmp`, then `renameTo` over the target; if the rename fails (e.g.
     * cross-filesystem), fall back to a direct write and delete the tmp file.
     * Mirrors `ChatStore.saveToDisk`.
     */
    fun saveConfigToFile(targetFile: File, config: AppConfig): Boolean {
        return runCatching {
            targetFile.parentFile?.mkdirs()
            val encoded = json.encodeToString(AppConfig.serializer(), config)
            val tmpFile = File(targetFile.parentFile, "${targetFile.name}.tmp")
            tmpFile.writeText(encoded, Charsets.UTF_8)
            if (!tmpFile.renameTo(targetFile)) {
                targetFile.writeText(encoded, Charsets.UTF_8)
                tmpFile.delete()
            }
            true
        }.getOrDefault(false)
    }

    /**
     * Normalizes a bot's quick-reply list: trims each entry, drops blanks,
     * truncates to [MAX_QUICK_REPLY_LENGTH] chars, deduplicates preserving order
     * and caps the list at [MAX_QUICK_REPLIES] items.
     */
    fun normalizeQuickReplies(raw: List<String>): List<String> {
        return raw.asSequence()
            .map { it.trim().take(MAX_QUICK_REPLY_LENGTH) }
            .filter { it.isNotEmpty() }
            .distinct()
            .take(MAX_QUICK_REPLIES)
            .toList()
    }
}
