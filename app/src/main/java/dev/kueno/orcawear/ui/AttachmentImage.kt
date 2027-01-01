package dev.kueno.orcawear.ui

import android.graphics.BitmapFactory
import android.util.LruCache
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.wear.compose.foundation.SwipeToDismissValue
import androidx.wear.compose.foundation.rememberSwipeToDismissBoxState
import androidx.wear.compose.material.SwipeToDismissBox
import androidx.wear.compose.material.Text
import dev.kueno.orcawear.network.WebhookClient
import dev.kueno.orcawear.ui.theme.OrcaColors
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.Request
import okhttp3.ResponseBody
import java.io.ByteArrayOutputStream

/**
 * Memory-safe remote image loader for ntfy attachments.
 *
 * - Downloads run on [Dispatchers.IO] through a shared OkHttpClient and are
 *   capped at [MAX_RESPONSE_BYTES] (rejected via Content-Length up front and
 *   enforced again while streaming) so a huge response never floods watch memory.
 * - Decoding uses a power-of-two [BitmapFactory.Options.inSampleSize] so the
 *   largest bitmap dimension never exceeds [MAX_IMAGE_DIMENSION_PX].
 * - Decoded bitmaps live in a bounded [LruCache] of [MAX_CACHE_ENTRIES] entries.
 * - The ntfy bearer token is attached ONLY when the image URL shares its host
 *   with the configured ntfy base URL, so credentials never leak to third-party
 *   domains.
 */
object AttachmentImageRepository {

    const val MAX_RESPONSE_BYTES = 5 * 1024 * 1024
    const val MAX_IMAGE_DIMENSION_PX = 320
    const val MAX_CACHE_ENTRIES = 12

    private val cache = LruCache<String, ImageBitmap>(MAX_CACHE_ENTRIES)
    private val httpClient = WebhookClient.defaultClient()

    /** Pure in-memory cache peek — performs no I/O, safe during composition. */
    fun peekCached(imageUrl: String): ImageBitmap? = cache.get(imageUrl)

    suspend fun load(
        imageUrl: String,
        ntfyBaseUrl: String,
        ntfyToken: String
    ): ImageBitmap? = withContext(Dispatchers.IO) {
        cache.get(imageUrl)?.let { return@withContext it }
        val decoded = runCatching {
            fetchAndDecode(imageUrl, ntfyBaseUrl, ntfyToken)
        }.getOrNull()
        if (decoded != null) {
            cache.put(imageUrl, decoded)
        }
        decoded
    }

    private fun fetchAndDecode(
        imageUrl: String,
        ntfyBaseUrl: String,
        ntfyToken: String
    ): ImageBitmap? {
        val requestBuilder = Request.Builder()
            .url(imageUrl)
            .header("User-Agent", "orca-wear/1.1")
        if (shouldAttachToken(imageUrl, ntfyBaseUrl, ntfyToken)) {
            requestBuilder.header("Authorization", "Bearer ${ntfyToken.trim()}")
        }
        httpClient.newCall(requestBuilder.build()).execute().use { response ->
            if (!response.isSuccessful) return null
            val body = response.body ?: return null
            if (body.contentLength() > MAX_RESPONSE_BYTES) return null
            val bytes = readCapped(body) ?: return null
            return decodeDownsampled(bytes)
        }
    }

    /** Reads the whole body but bails out (null) as soon as the cap is exceeded. */
    private fun readCapped(body: ResponseBody): ByteArray? {
        val out = ByteArrayOutputStream()
        body.byteStream().use { input ->
            val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
            while (true) {
                val read = input.read(buffer)
                if (read < 0) break
                if (out.size() + read > MAX_RESPONSE_BYTES) return null
                out.write(buffer, 0, read)
            }
        }
        return out.toByteArray()
    }

    private fun decodeDownsampled(bytes: ByteArray): ImageBitmap? {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
        val maxDim = maxOf(bounds.outWidth, bounds.outHeight)
        if (maxDim <= 0) return null
        // Decoders round inSampleSize down to a power of two, so pick one that
        // guarantees the decoded largest dimension stays within the cap.
        var sampleSize = 1
        while (maxDim / sampleSize > MAX_IMAGE_DIMENSION_PX) {
            sampleSize *= 2
        }
        val options = BitmapFactory.Options().apply { inSampleSize = sampleSize }
        return BitmapFactory.decodeByteArray(bytes, 0, bytes.size, options)?.asImageBitmap()
    }

    /** True only when both URLs parse and share the same host (token safety). */
    internal fun shouldAttachToken(
        imageUrl: String,
        ntfyBaseUrl: String,
        ntfyToken: String
    ): Boolean {
        if (ntfyToken.isBlank()) return false
        val imageHost = imageUrl.toHttpUrlOrNull()?.host ?: return false
        val baseHost = ntfyBaseUrl.toHttpUrlOrNull()?.host ?: return false
        return imageHost.equals(baseHost, ignoreCase = true)
    }
}

private sealed interface AttachmentImageState {
    data object Loading : AttachmentImageState
    data class Ready(val bitmap: ImageBitmap) : AttachmentImageState
    data object Failed : AttachmentImageState
}

/**
 * Drives one image load for [imageUrl]. The initial value is a pure in-memory
 * cache peek, so composition never blocks on network or decoding; the actual
 * fetch runs on [Dispatchers.IO] inside [AttachmentImageRepository.load].
 */
@Composable
private fun rememberAttachmentImageState(
    imageUrl: String,
    ntfyBaseUrl: String,
    ntfyToken: String
): AttachmentImageState {
    var state by remember(imageUrl) {
        mutableStateOf<AttachmentImageState>(
            AttachmentImageRepository.peekCached(imageUrl)
                ?.let { AttachmentImageState.Ready(it) }
                ?: AttachmentImageState.Loading
        )
    }
    LaunchedEffect(imageUrl, ntfyBaseUrl, ntfyToken) {
        val cached = AttachmentImageRepository.peekCached(imageUrl)
        state = if (cached != null) {
            AttachmentImageState.Ready(cached)
        } else {
            val loaded = AttachmentImageRepository.load(imageUrl, ntfyBaseUrl, ntfyToken)
            if (loaded != null) {
                AttachmentImageState.Ready(loaded)
            } else {
                AttachmentImageState.Failed
            }
        }
    }
    return state
}

private const val IMAGE_MOTION_DURATION_MS = 180
private const val FULLSCREEN_ENTRANCE_START_SCALE = 0.96f

@Composable
private fun rememberThumbnailFadeModifier(
    imageUrl: String,
    imageState: AttachmentImageState,
    animationsEnabled: Boolean
): Modifier {
    val reveal = remember(imageUrl) {
        Animatable(if (imageState is AttachmentImageState.Loading) 0f else 1f)
    }
    LaunchedEffect(imageUrl, imageState, animationsEnabled) {
        if (imageState is AttachmentImageState.Loading) {
            reveal.snapTo(0f)
        } else if (animationsEnabled) {
            reveal.animateTo(
                targetValue = 1f,
                animationSpec = tween(
                    durationMillis = IMAGE_MOTION_DURATION_MS,
                    easing = FastOutSlowInEasing
                )
            )
        } else {
            reveal.snapTo(1f)
        }
    }
    return Modifier.graphicsLayer {
        alpha = if (imageState is AttachmentImageState.Loading) 1f else reveal.value
    }
}

@Composable
private fun rememberFullscreenEntranceModifier(
    imageUrl: String,
    imageState: AttachmentImageState,
    animationsEnabled: Boolean
): Modifier {
    val entrance = remember(imageUrl, imageState) {
        Animatable(if (animationsEnabled) 0f else 1f)
    }
    LaunchedEffect(imageUrl, imageState, animationsEnabled) {
        if (animationsEnabled) {
            entrance.animateTo(
                targetValue = 1f,
                animationSpec = tween(
                    durationMillis = IMAGE_MOTION_DURATION_MS,
                    easing = FastOutSlowInEasing
                )
            )
        } else {
            entrance.snapTo(1f)
        }
    }
    return Modifier.graphicsLayer {
        alpha = entrance.value
        val scale = FULLSCREEN_ENTRANCE_START_SCALE +
            (1f - FULLSCREEN_ENTRANCE_START_SCALE) * entrance.value
        scaleX = scale
        scaleY = scale
    }
}

private val AttachmentPreviewShape = RoundedCornerShape(12.dp)

/**
 * Bubble thumbnail for an image attachment: full bubble width, capped height,
 * rounded 12.dp corners, cropped. Shows a quiet placeholder while loading and a
 * small error chip when the fetch/decode fails. Tapping fires [onClick].
 */
@Composable
fun AttachmentImagePreview(
    imageUrl: String,
    attachmentName: String?,
    ntfyBaseUrl: String,
    ntfyToken: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier
) {
    val imageState = rememberAttachmentImageState(imageUrl, ntfyBaseUrl, ntfyToken)
    val animationsEnabled = rememberAnimationsEnabled()
    val fadeModifier = rememberThumbnailFadeModifier(imageUrl, imageState, animationsEnabled)
    when (imageState) {
        is AttachmentImageState.Ready -> {
            Image(
                bitmap = imageState.bitmap,
                contentDescription = attachmentName ?: "Lampiran gambar",
                contentScale = ContentScale.Crop,
                modifier = modifier
                    .then(fadeModifier)
                    .fillMaxWidth()
                    .heightIn(max = 120.dp)
                    .clip(AttachmentPreviewShape)
                    .wearPressClickable(onClick = onClick)
            )
        }

        AttachmentImageState.Failed -> {
            Box(
                contentAlignment = Alignment.Center,
                modifier = modifier
                    .then(fadeModifier)
                    .fillMaxWidth()
                    .clip(AttachmentPreviewShape)
                    .background(OrcaColors.CardSurface)
                    .border(1.dp, OrcaColors.ErrorRed.copy(alpha = 0.5f), AttachmentPreviewShape)
                    .padding(horizontal = 10.dp, vertical = 14.dp)
            ) {
                Text(
                    text = "Gagal muat gambar",
                    color = OrcaColors.ErrorRed,
                    fontSize = 10.sp,
                    maxLines = 1
                )
            }
        }

        AttachmentImageState.Loading -> {
            Box(
                contentAlignment = Alignment.Center,
                modifier = modifier
                    .then(fadeModifier)
                    .fillMaxWidth()
                    .height(96.dp)
                    .clip(AttachmentPreviewShape)
                    .background(OrcaColors.CardSurface)
            ) {
                Text(
                    text = "Memuat gambar…",
                    color = OrcaColors.TextMuted,
                    fontSize = 10.sp,
                    maxLines = 1
                )
            }
        }
    }
}

/**
 * Fullscreen pure-black viewer for an attachment image. Dismissible by tapping
 * the image, by the Back button (wired by the caller), or by swipe-back via its
 * own [SwipeToDismissBox] layered on top of the chat's one. During swipe-back
 * the background slot stays transparent so the chat screen underneath shows
 * through (dimmed only by the standard scrim) instead of an opaque black void.
 */
@Composable
fun FullscreenImageViewer(
    imageUrl: String,
    attachmentName: String?,
    ntfyBaseUrl: String,
    ntfyToken: String,
    onDismiss: () -> Unit
) {
    val imageState = rememberAttachmentImageState(imageUrl, ntfyBaseUrl, ntfyToken)
    val animationsEnabled = rememberAnimationsEnabled()
    val contentEntranceModifier = rememberFullscreenEntranceModifier(
        imageUrl = imageUrl,
        imageState = imageState,
        animationsEnabled = animationsEnabled
    )
    val swipeState = rememberSwipeToDismissBoxState()
    val currentOnDismiss by rememberUpdatedState(onDismiss)

    // State-driven dismissal, same as the chat's box: the onDismissed overload
    // snapTo(Default)s before invoking the callback, which flashed this viewer
    // back full-screen for 1-2 frames. Staying at Dismissed keeps the foreground
    // off-screen and the (transparent) background steady until the caller removes
    // the viewer from composition. Fires at most once per completed swipe.
    LaunchedEffect(swipeState.currentValue) {
        if (swipeState.currentValue == SwipeToDismissValue.Dismissed) {
            currentOnDismiss()
        }
    }

    SwipeToDismissBox(
        state = swipeState,
        modifier = Modifier.fillMaxSize(),
        hasBackground = true
    ) { isBackground ->
        if (!isBackground) {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .background(OrcaColors.PureBlack)
            ) {
                Box(
                    contentAlignment = Alignment.Center,
                    modifier = Modifier
                        .fillMaxSize()
                        .clickable(
                            interactionSource = remember { MutableInteractionSource() },
                            indication = null,
                            onClick = onDismiss
                        )
                ) {
                    when (imageState) {
                        is AttachmentImageState.Ready -> Image(
                            bitmap = imageState.bitmap,
                            contentDescription = attachmentName ?: "Gambar",
                            contentScale = ContentScale.Fit,
                            modifier = Modifier
                                .fillMaxSize()
                                .then(contentEntranceModifier)
                        )

                        AttachmentImageState.Failed -> Text(
                            text = "Gagal muat gambar",
                            color = OrcaColors.ErrorRed,
                            fontSize = 12.sp,
                            maxLines = 1,
                            modifier = contentEntranceModifier
                        )

                        AttachmentImageState.Loading -> Text(
                            text = "Memuat gambar…",
                            color = OrcaColors.TextMuted,
                            fontSize = 12.sp,
                            maxLines = 1,
                            modifier = contentEntranceModifier
                        )
                    }
                }
            }
        }
        // isBackground: intentionally paints nothing — the chat foreground of the
        // outer SwipeToDismissBox sits directly beneath this viewer in the same
        // parent Box, so it shows through during the swipe.
    }
}
