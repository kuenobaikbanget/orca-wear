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
        val externalDir = context.getExternalFilesDir(null)
        val externalFile = externalDir?.let { File(it, LOCAL_CONFIG_FILENAME) }
        return loadFromSources(
            externalFile = externalFile,
            openAsset = { assetName ->
                runCatching { context.assets.open(assetName) }.getOrNull()
            }
        )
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
                    webhookToken = bot.webhookToken.trim()
                )
            }
        return decoded.copy(
            ntfyBaseUrl = normalizedBaseUrl,
            ntfyTopic = decoded.ntfyTopic.trim(),
            ntfyToken = decoded.ntfyToken.trim(),
            bots = normalizedBots
        )
    }
}
