package dev.kueno.orcawear.tile

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.BitmapShader
import android.graphics.Canvas
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Shader
import android.graphics.Typeface
import dev.kueno.orcawear.model.BotConfig
import dev.kueno.orcawear.ui.AvatarRepository
import java.nio.ByteBuffer
import kotlin.math.max

/**
 * Renders Tile bot avatars as crisp anti-aliased circular bitmaps that are passed
 * to Wear OS via [androidx.wear.protolayout.ResourceBuilders.InlineImageResource]
 * (IMAGE_FORMAT_RGB_565). The circle clip and accent ring are baked into the
 * pixels (composited onto the pill surface color, since RGB_565 has no alpha), so
 * rendering is identical on Wear OS 3–5 and independent of renderer-side clipping.
 *
 * 64×64 px represents the 22dp avatar element (~2.9 px/dp); RGB_565 costs
 * 64×64×2 = 8 KB per bot — safe for Binder IPC.
 */
object TileAvatarRenderer {

    /** Pixel size of the rendered avatar bitmap (22dp element at ~2.9 px/dp). */
    const val AVATAR_PX = 64

    /** Avatar element size in dp — must match the Image width/height in the Tile layout. */
    const val AVATAR_DP = 22f

    /** Accent ring width in dp (~1dp border like the main app's BotAvatar). */
    private const val RING_DP = 1f

    /** Pill background color — baked into bitmap corners; keep in sync with the pill. */
    val PILL_SURFACE_ARG = 0xFF141417.toInt()

    private const val MAX_DECODE_DIM_PX = 128

    /** Resource id used in both the layout Image and the resources mapping. */
    fun avatarResourceId(botId: String): String = "avatar_${botId.lowercase()}"

    /**
     * Renders the avatar for [bot]: runtime override PNG if present, otherwise the
     * bundled drawable, otherwise a circular initial badge (accent-tinted background
     * + bold first letter, matching BotAvatar in the main app).
     */
    fun renderAvatar(context: Context, bot: BotConfig): Bitmap {
        val accent = parseAccent(bot.accentHex)
        val source = loadSourceBitmap(context, bot)
        return if (source != null) {
            renderPhotoCircle(source, accent)
        } else {
            renderInitialBadge(bot, accent)
        }
    }

    /** Converts a rendered avatar to raw RGB_565 pixels (little-endian, row-major). */
    fun toRgb565Bytes(bitmap: Bitmap): ByteArray {
        val rgb565 = if (bitmap.config == Bitmap.Config.RGB_565) {
            bitmap
        } else {
            bitmap.copy(Bitmap.Config.RGB_565, false) ?: bitmap
        }
        val buffer = ByteBuffer.allocate(rgb565.byteCount)
        rgb565.copyPixelsToBuffer(buffer)
        return buffer.array()
    }

    private fun loadSourceBitmap(context: Context, bot: BotConfig): Bitmap? {
        // 1. Runtime override PNG (same path as AvatarRepository).
        val file = AvatarRepository.avatarFile(context, bot.id)
        if (file != null && file.isFile && file.canRead()) {
            decodeSampledFile(file.absolutePath)?.let { return it }
        }
        // 2. Bundled drawable (inScaled=false: decode at raw pixel size, we scale ourselves).
        val resId = AvatarRepository.bundledDrawableFor(bot.id) ?: return null
        return runCatching {
            BitmapFactory.decodeResource(
                context.resources,
                resId,
                BitmapFactory.Options().apply { inScaled = false }
            )
        }.getOrNull()
    }

    private fun decodeSampledFile(path: String): Bitmap? = runCatching {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(path, bounds)
        val largest = max(bounds.outWidth, bounds.outHeight)
        if (largest <= 0) return@runCatching null
        val sampleSize = (largest / MAX_DECODE_DIM_PX).coerceAtLeast(1)
        BitmapFactory.decodeFile(
            path,
            BitmapFactory.Options().apply { inSampleSize = sampleSize }
        )
    }.getOrNull()

    /** Center-cropped circular photo with an accent ring, on the pill surface color. */
    private fun renderPhotoCircle(source: Bitmap, accentArgb: Int): Bitmap {
        val size = AVATAR_PX
        val out = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(out)
        canvas.drawColor(PILL_SURFACE_ARG)

        val center = size / 2f
        val ringWidth = size * RING_DP / AVATAR_DP
        val imageRadius = center - ringWidth

        // Center-crop the source to cover the full bitmap; the circle draw clips it.
        val scale = max(
            size / source.width.toFloat(),
            size / source.height.toFloat()
        )
        val matrix = Matrix().apply {
            setScale(scale, scale)
            postTranslate(
                (size - source.width * scale) / 2f,
                (size - source.height * scale) / 2f
            )
        }
        val shader = BitmapShader(source, Shader.TileMode.CLAMP, Shader.TileMode.CLAMP)
            .apply { setLocalMatrix(matrix) }
        val imagePaint = Paint(
            Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG or Paint.DITHER_FLAG
        ).apply { this.shader = shader }
        canvas.drawCircle(center, center, imageRadius, imagePaint)

        drawAccentRing(canvas, center, ringWidth, accentArgb)
        return out
    }

    /** Circular initial badge: accent-tinted fill + bold first letter + accent ring. */
    private fun renderInitialBadge(bot: BotConfig, accentArgb: Int): Bitmap {
        val size = AVATAR_PX
        val out = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(out)
        canvas.drawColor(PILL_SURFACE_ARG)

        val center = size / 2f
        val ringWidth = size * RING_DP / AVATAR_DP
        val imageRadius = center - ringWidth

        // Accent-tinted background (22% like BotAvatar's fallback) over the surface.
        val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = withAlpha(accentArgb, 0.22f)
        }
        canvas.drawCircle(center, center, imageRadius, fillPaint)

        val letter = bot.name.trim().firstOrNull()?.uppercaseChar()?.toString() ?: "?"
        val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = accentArgb
            textSize = size * 0.46f
            typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
            textAlign = Paint.Align.CENTER
        }
        val baselineY = center - (textPaint.ascent() + textPaint.descent()) / 2f
        canvas.drawText(letter, center, baselineY, textPaint)

        drawAccentRing(canvas, center, ringWidth, accentArgb)
        return out
    }

    private fun drawAccentRing(canvas: Canvas, center: Float, ringWidth: Float, accentArgb: Int) {
        val ringPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = ringWidth
            color = withAlpha(accentArgb, 0.60f)
        }
        canvas.drawCircle(center, center, center - ringWidth / 2f, ringPaint)
    }

    private fun withAlpha(colorArgb: Int, alpha: Float): Int {
        val a = (alpha * 255f).toInt().coerceIn(0, 255)
        return (colorArgb and 0x00FFFFFF) or (a shl 24)
    }

    private fun parseAccent(accentHex: String): Int {
        return runCatching {
            android.graphics.Color.parseColor(accentHex.trim())
        }.getOrDefault(0xFF38BDF8.toInt())
    }
}
