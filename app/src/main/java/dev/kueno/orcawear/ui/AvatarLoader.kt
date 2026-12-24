package dev.kueno.orcawear.ui

import android.content.Context
import android.graphics.BitmapFactory
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.sp
import androidx.wear.compose.material.Text
import dev.kueno.orcawear.R
import dev.kueno.orcawear.model.BotConfig
import dev.kueno.orcawear.ui.theme.parseHexColor
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

object AvatarRepository {
    private data class CachedAvatar(
        val lastModified: Long,
        val length: Long,
        val bitmap: ImageBitmap
    )

    // Keyed by bot id; validated against the file's lastModified/length on every
    // asynchronous load, so stale bitmaps are never served for long.
    private val cache = ConcurrentHashMap<String, CachedAvatar>()

    /** Directory holding runtime avatar override PNGs (shared with the Tile renderer). */
    internal fun avatarsDir(context: Context): File? {
        val externalDir = context.getExternalFilesDir(null) ?: return null
        return File(externalDir, "avatars")
    }

    internal fun avatarFile(context: Context, botId: String): File? {
        return avatarsDir(context)?.let { File(it, "${botId.lowercase()}.png") }
    }

    /**
     * Pure in-memory cache peek for Compose initial values — performs no disk I/O,
     * so it is safe to call during composition on the main thread. May return a
     * stale bitmap for one frame; [loadRuntimeOverride] revalidates asynchronously.
     */
    fun peekCached(botId: String): ImageBitmap? = cache[botId.lowercase()]?.bitmap

    /**
     * Loads the runtime avatar override for [botId] on [Dispatchers.IO]. Composition
     * never performs disk I/O or bitmap decoding on the main thread. The in-memory
     * cache is validated with the file's lastModified/length, so re-pushed avatars
     * are picked up without any explicit cache clearing.
     */
    suspend fun loadRuntimeOverride(context: Context, botId: String): ImageBitmap? =
        withContext(Dispatchers.IO) {
            val key = botId.lowercase()
            val file = avatarFile(context, botId)
            if (file == null || !file.isFile || !file.canRead()) {
                cache.remove(key)
                return@withContext null
            }

            val modified = file.lastModified()
            val length = file.length()
            val cached = cache[key]
            if (cached != null && cached.lastModified == modified && cached.length == length) {
                return@withContext cached.bitmap
            }

            val decoded = runCatching {
                val options = BitmapFactory.Options().apply {
                    inJustDecodeBounds = true
                }
                BitmapFactory.decodeFile(file.absolutePath, options)
                val maxDim = maxOf(options.outWidth, options.outHeight)
                val sampleSize = if (maxDim > 256) maxDim / 128 else 1
                val decodeOptions = BitmapFactory.Options().apply {
                    inSampleSize = sampleSize.coerceAtLeast(1)
                }
                BitmapFactory.decodeFile(file.absolutePath, decodeOptions)?.asImageBitmap()
            }.getOrNull()

            if (decoded != null) {
                cache[key] = CachedAvatar(modified, length, decoded)
            } else {
                cache.remove(key)
            }
            decoded
        }

    fun bundledDrawableFor(botId: String): Int? = when (botId.lowercase()) {
        "cola" -> R.drawable.avatar_cola
        else -> null
    }
}

@Composable
fun BotAvatar(
    bot: BotConfig,
    size: Dp,
    avatarVersion: Int = 0,
    showBorder: Boolean = true,
    modifier: Modifier = Modifier
) {
    val context = LocalContext.current
    val accent = remember(bot.accentHex) { parseHexColor(bot.accentHex) }
    // Async load on Dispatchers.IO; the initial value is a pure in-memory cache
    // peek, so composition never blocks on disk I/O or bitmap decoding.
    val runtimeBitmap by produceState<ImageBitmap?>(
        initialValue = AvatarRepository.peekCached(bot.id),
        key1 = bot.id,
        key2 = avatarVersion
    ) {
        value = AvatarRepository.loadRuntimeOverride(context, bot.id)
    }
    val bundledDrawable = remember(bot.id) {
        AvatarRepository.bundledDrawableFor(bot.id)
    }
    // Local val so the nullable delegated state can be smart-cast below.
    val bitmap = runtimeBitmap

    val containerModifier = modifier
        .size(size)
        .clip(CircleShape)
        .then(
            if (showBorder) {
                Modifier.border(width = borderWidthFor(size), color = accent.copy(alpha = 0.55f), shape = CircleShape)
            } else {
                Modifier
            }
        )

    when {
        bitmap != null -> {
            Image(
                bitmap = bitmap,
                contentDescription = bot.name,
                contentScale = ContentScale.Crop,
                modifier = containerModifier
            )
        }
        bundledDrawable != null -> {
            Image(
                painter = painterResource(id = bundledDrawable),
                contentDescription = bot.name,
                contentScale = ContentScale.Crop,
                modifier = containerModifier
            )
        }
        else -> {
            val initial = bot.name.trim().firstOrNull()?.uppercase() ?: "?"
            Box(
                contentAlignment = Alignment.Center,
                modifier = containerModifier.background(accent.copy(alpha = 0.22f))
            ) {
                Text(
                    text = initial,
                    color = accent,
                    fontSize = (size.value * 0.46f).sp,
                    fontWeight = FontWeight.Bold,
                    maxLines = 1
                )
            }
        }
    }
}

private fun borderWidthFor(size: Dp): Dp = if (size.value <= 18f) Dp(0.75f) else Dp(1f)
