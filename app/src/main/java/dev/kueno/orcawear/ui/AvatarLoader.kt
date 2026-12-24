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

object AvatarRepository {
    private data class CachedAvatar(
        val lastModified: Long,
        val bitmap: ImageBitmap
    )

    private val cache = ConcurrentHashMap<String, CachedAvatar>()

    fun loadRuntimeOverride(context: Context, botId: String): ImageBitmap? {
        val externalDir = context.getExternalFilesDir(null) ?: return null
        val file = File(File(externalDir, "avatars"), "${botId.lowercase()}.png")
        if (!file.isFile || !file.canRead()) {
            cache.remove(file.absolutePath)
            return null
        }

        val modified = file.lastModified()
        val cached = cache[file.absolutePath]
        if (cached != null && cached.lastModified == modified) {
            return cached.bitmap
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
            cache[file.absolutePath] = CachedAvatar(modified, decoded)
        }
        return decoded
    }

    fun bundledDrawableFor(botId: String): Int? = when (botId.lowercase()) {
        "cola" -> R.drawable.avatar_cola
        else -> null
    }

    fun clearCache() {
        cache.clear()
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
    val runtimeBitmap = remember(bot.id, avatarVersion) {
        AvatarRepository.loadRuntimeOverride(context, bot.id)
    }
    val bundledDrawable = remember(bot.id) {
        AvatarRepository.bundledDrawableFor(bot.id)
    }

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
        runtimeBitmap != null -> {
            Image(
                bitmap = runtimeBitmap,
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
