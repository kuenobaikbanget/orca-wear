package dev.kueno.orcawear.ui

import android.provider.Settings
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.snap
import androidx.compose.animation.core.tween
import androidx.compose.foundation.LocalIndication
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp

/** Default press-scale factor for [Modifier.wearPressScale]. */
const val WEAR_PRESSED_SCALE = 0.94f

/** Duration of the GPU-only bubble/overlay entrance animation. */
const val ENTRANCE_DURATION_MS = 220

/**
 * Remembers whether decorative animations should run, respecting Android's
 * reduced-motion setting: when `Settings.Global.ANIMATOR_DURATION_SCALE` is `0f`
 * the user asked the system to remove animations, so pulses/entrances are skipped
 * gracefully (content appears in its final state immediately).
 */
@Composable
fun rememberAnimationsEnabled(): Boolean {
    val context = LocalContext.current
    return remember {
        val durationScale = Settings.Global.getFloat(
            context.contentResolver,
            Settings.Global.ANIMATOR_DURATION_SCALE,
            1f
        )
        durationScale > 0f
    }
}

/**
 * Lightweight press-scale feedback: springs the whole layer down to [pressedScale]
 * while the shared [interactionSource] reports pressed, purely via
 * `graphicsLayer { scaleX/scaleY }` so animation frames are GPU-composited and never
 * trigger recomposition or layout. Pass the same [interactionSource] to the
 * accompanying `clickable` (see [Modifier.wearPressClickable]).
 *
 * With reduced motion enabled the scale still tracks the finger but snaps instead
 * of springing.
 */
@Composable
fun Modifier.wearPressScale(
    interactionSource: MutableInteractionSource,
    enabled: Boolean = true,
    pressedScale: Float = WEAR_PRESSED_SCALE
): Modifier {
    val animationsEnabled = rememberAnimationsEnabled()
    val isPressed by interactionSource.collectIsPressedAsState()
    val scale by animateFloatAsState(
        targetValue = if (enabled && isPressed) pressedScale else 1f,
        animationSpec = if (animationsEnabled) {
            spring(stiffness = Spring.StiffnessMediumLow)
        } else {
            snap()
        },
        label = "wearPressScale"
    )
    // The delegated state is read inside the graphicsLayer lambda (draw phase),
    // so per-frame animation values never invalidate composition.
    return graphicsLayer {
        scaleX = scale
        scaleY = scale
    }
}

/**
 * Convenience combination of [Modifier.wearPressScale] + `clickable` sharing one
 * [MutableInteractionSource], used by all tappable Wear OS controls in this app.
 */
@Composable
fun Modifier.wearPressClickable(
    onClick: () -> Unit,
    enabled: Boolean = true,
    pressedScale: Float = WEAR_PRESSED_SCALE,
    interactionSource: MutableInteractionSource = remember { MutableInteractionSource() }
): Modifier {
    return this
        .wearPressScale(
            interactionSource = interactionSource,
            enabled = enabled,
            pressedScale = pressedScale
        )
        .clickable(
            interactionSource = interactionSource,
            indication = LocalIndication.current,
            enabled = enabled,
            onClick = onClick
        )
}

/**
 * GPU-only fade + slide-up entrance for freshly arriving chat bubbles and overlays.
 * Both `alpha` and `translationY` are compositor properties applied through
 * `graphicsLayer`, so the animation never causes layout thrash during rotary scroll.
 *
 * @param animate whether this item should play its entrance (only true for messages
 * that genuinely just arrived — see the new-message tracker in ChatScreen)
 */
@Composable
fun rememberEntranceModifier(
    animate: Boolean,
    animationsEnabled: Boolean = rememberAnimationsEnabled(),
    durationMillis: Int = ENTRANCE_DURATION_MS
): Modifier {
    // Keyed on `animate` so the very first frame with animate=true starts from 0f
    // (invisible) and animates to 1f — never a 1f->1f no-op or a full-visibility flash.
    val progress = remember(animate) { Animatable(if (animate && animationsEnabled) 0f else 1f) }
    LaunchedEffect(animate, animationsEnabled) {
        if (animate && animationsEnabled) {
            progress.animateTo(
                targetValue = 1f,
                animationSpec = tween(
                    durationMillis = durationMillis,
                    easing = FastOutSlowInEasing
                )
            )
        } else {
            progress.snapTo(1f)
        }
    }
    return Modifier.graphicsLayer {
        alpha = progress.value
        translationY = (1f - progress.value) * 14.dp.toPx()
    }
}
