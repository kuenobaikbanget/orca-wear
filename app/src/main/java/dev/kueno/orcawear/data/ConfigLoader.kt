package dev.kueno.orcawear.data

import android.content.Context
import dev.kueno.orcawear.model.AppConfig
import dev.kueno.orcawear.model.BotConfig
import dev.kueno.orcawear.model.GroupMember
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
    private val fileWriteLock = Any()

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
                val normalizedMembers = normalizeGroupMembers(bot.members)
                val normalizedDefaultMember = bot.defaultMember?.trim()?.ifBlank { null }
                bot.copy(
                    id = bot.id.trim(),
                    name = bot.name.trim(),
                    host = bot.host.trim(),
                    accentHex = bot.accentHex.trim().ifBlank { "#38BDF8" },
                    webhookUrl = bot.webhookUrl.trim(),
                    webhookToken = bot.webhookToken.trim(),
                    quickReplies = normalizeQuickReplies(bot.quickReplies),
                    isGroup = bot.isGroup,
                    members = normalizedMembers,
                    defaultMember = normalizedDefaultMember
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
     * configured, and per-bot `webhookUrl`/`webhookToken`/`host`/`accentHex` may
     * be omitted so OTA sync never breaks auth or visual branding. When the
     * synced payload provides a non-blank value it wins.
     *
     * When [explicitQuickReplyBotIds] is provided (from raw JSON inspection in
     * [dev.kueno.orcawear.network.BridgeClient]), omitted `quickReplies` keys
     * preserve existing quick replies while an explicit `[]` clears them. When
     * `null`, every synced bot's `quickReplies` list is applied as-is.
     * Similarly, [explicitAccentBotIds] preserves existing `accentHex` when the
     * server omitted or blanked it (preventing normalization to the default cyan),
     * and [explicitNtfyBaseUrl] preserves existing `ntfyBaseUrl` when the server
     * omitted or blanked it (preventing deserialization/normalization to `ntfy.sh`).
     */
    fun mergeSyncedConfig(
        current: AppConfig,
        synced: AppConfig,
        explicitQuickReplyBotIds: Set<String>? = null,
        explicitAccentBotIds: Set<String>? = null,
        explicitNtfyBaseUrl: Boolean? = null,
        explicitGroupBotIds: Set<String>? = null
    ): AppConfig {
        val rawAccentById = synced.bots
            .filter { it.id.isNotBlank() }
            .associate { it.id.trim().lowercase() to it.accentHex.trim() }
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
                    val lowerId = syncedBot.id.lowercase()
                    val hasExplicitAccent = if (explicitAccentBotIds != null) {
                        lowerId in explicitAccentBotIds
                    } else {
                        !rawAccentById[lowerId].isNullOrBlank()
                    }
                    val hasExplicitQuickReplies = explicitQuickReplyBotIds == null ||
                        lowerId in explicitQuickReplyBotIds
                    val hasExplicitGroup = if (explicitGroupBotIds != null) {
                        lowerId in explicitGroupBotIds
                    } else {
                        syncedBot.isGroup || syncedBot.members.isNotEmpty()
                    }
                    val mergedIsGroup = if (hasExplicitGroup) syncedBot.isGroup else existing.isGroup
                    val mergedMembers = when {
                        syncedBot.members.isNotEmpty() -> syncedBot.members
                        mergedIsGroup -> existing.members
                        else -> emptyList()
                    }
                    val mergedDefaultMember = when {
                        !syncedBot.defaultMember.isNullOrBlank() -> syncedBot.defaultMember
                        mergedIsGroup -> existing.defaultMember
                        else -> null
                    }
                    syncedBot.copy(
                        host = if (syncedBot.host.isBlank()) {
                            existing.host
                        } else {
                            syncedBot.host
                        },
                        accentHex = if (hasExplicitAccent) {
                            syncedBot.accentHex
                        } else {
                            existing.accentHex
                        },
                        webhookUrl = if (syncedBot.webhookUrl.isBlank()) {
                            existing.webhookUrl
                        } else {
                            syncedBot.webhookUrl
                        },
                        webhookToken = if (syncedBot.webhookToken.isBlank()) {
                            existing.webhookToken
                        } else {
                            syncedBot.webhookToken
                        },
                        quickReplies = if (hasExplicitQuickReplies) {
                            syncedBot.quickReplies
                        } else {
                            existing.quickReplies
                        },
                        isGroup = mergedIsGroup,
                        members = mergedMembers,
                        defaultMember = mergedDefaultMember
                    )
                }
            }
        }
        val hasExplicitNtfyBaseUrl = explicitNtfyBaseUrl ?: synced.ntfyBaseUrl.trim().isNotEmpty()
        return AppConfig(
            ntfyBaseUrl = if (hasExplicitNtfyBaseUrl) {
                normalized.ntfyBaseUrl
            } else {
                current.ntfyBaseUrl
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
        return synchronized(fileWriteLock) {
            var tmpFile: File? = null
            runCatching {
                targetFile.parentFile?.mkdirs()
                val encoded = json.encodeToString(AppConfig.serializer(), config)
                val tmp = File(targetFile.parentFile, "${targetFile.name}.tmp")
                tmpFile = tmp
                tmp.writeText(encoded, Charsets.UTF_8)
                if (!tmp.renameTo(targetFile)) {
                    targetFile.writeText(encoded, Charsets.UTF_8)
                    tmp.delete()
                }
                true
            }.getOrElse {
                runCatching { tmpFile?.delete() }
                false
            }
        }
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

    /**
     * Normalizes group member definitions: trims id/name/accentColor, drops
     * blank ids, falls back blank names to id, and deduplicates by lowercase id.
     */
    fun normalizeGroupMembers(raw: List<GroupMember>): List<GroupMember> {
        val seen = mutableSetOf<String>()
        val result = mutableListOf<GroupMember>()
        for (member in raw) {
            val id = member.id.trim()
            if (id.isEmpty()) continue
            val key = id.lowercase()
            if (!seen.add(key)) continue
            val name = member.name.trim().ifBlank { id }
            val accent = member.accentColor?.trim()?.ifBlank { null }
            result.add(GroupMember(id = id, name = name, accentColor = accent))
        }
        return result
    }
}
