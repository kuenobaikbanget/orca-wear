package dev.kueno.orcawear.ui

import android.provider.Settings
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.ContentTransform
import androidx.compose.animation.EnterTransition
import androidx.compose.animation.ExitTransition
import androidx.compose.animation.SizeTransform
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.snap
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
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

/** Short, quiet entrance for a foreground sheet or overlay. */
const val OVERLAY_ENTRANCE_DURATION_MS = 200

/** Short fade for small state labels and confirmation content. */
const val FADE_ENTRANCE_DURATION_MS = 160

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
    val scale = animateFloatAsState(
        targetValue = if (enabled && isPressed) pressedScale else 1f,
        animationSpec = if (animationsEnabled) {
            spring(stiffness = Spring.StiffnessMediumLow)
        } else {
            snap()
        },
        label = "wearPressScale"
    )
    // Keep the State object and read .value only in the draw phase. Delegating
    // with `by` here would read it during composition on every animation frame.
    return graphicsLayer {
        scaleX = scale.value
        scaleY = scale.value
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

/**
 * Quiet GPU-only entrance for a foreground overlay or sheet. The key lets a
 * remounted layer start a fresh entrance without restarting when unrelated
 * state changes recompose its parent. Reduced motion and background previews
 * snap directly to the final state.
 */
@Composable
fun rememberOverlayEntranceModifier(
    animate: Boolean,
    entranceKey: Any? = null,
    animationsEnabled: Boolean = rememberAnimationsEnabled(),
    durationMillis: Int = OVERLAY_ENTRANCE_DURATION_MS
): Modifier {
    val progress = remember(entranceKey, animate) {
        Animatable(if (animate && animationsEnabled) 0f else 1f)
    }
    LaunchedEffect(entranceKey, animate, animationsEnabled, durationMillis) {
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
        translationY = (1f - progress.value) * 8.dp.toPx()
    }
}

/** A one-shot, keyed alpha fade whose animation state is read only in draw. */
@Composable
fun rememberFadeEntranceModifier(
    key: Any?,
    animate: Boolean = true,
    animationsEnabled: Boolean = rememberAnimationsEnabled(),
    durationMillis: Int = FADE_ENTRANCE_DURATION_MS
): Modifier {
    val progress = remember(key, animate) {
        Animatable(if (animate && animationsEnabled) 0f else 1f)
    }
    LaunchedEffect(key, animate, animationsEnabled, durationMillis) {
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
    return Modifier.graphicsLayer { alpha = progress.value }
}

/**
 * GPU-only scale/fade visibility for a small icon that keeps its layout space.
 * Unlike an entrance-only helper, this also animates back to zero on deselect.
 */
@Composable
fun rememberScaleFadeVisibilityModifier(
    visible: Boolean,
    visibilityKey: Any? = null,
    animationsEnabled: Boolean = rememberAnimationsEnabled(),
    durationMillis: Int = FADE_ENTRANCE_DURATION_MS
): Modifier {
    val progress = remember(visibilityKey) {
        Animatable(if (visible && !animationsEnabled) 1f else 0f)
    }
    LaunchedEffect(visibilityKey, visible, animationsEnabled, durationMillis) {
        val target = if (visible) 1f else 0f
        if (animationsEnabled) {
            progress.animateTo(
                targetValue = target,
                animationSpec = tween(
                    durationMillis = durationMillis,
                    easing = FastOutSlowInEasing
                )
            )
        } else {
            progress.snapTo(target)
        }
    }
    return Modifier.graphicsLayer {
        alpha = progress.value
        val scale = 0.8f + 0.2f * progress.value
        scaleX = scale
        scaleY = scale
    }
}

/**
 * Fade/crossfade between small pieces of state without animating layout size.
 * The size transform snaps immediately; only the compositor alpha transitions.
 */
@Composable
fun <T> GpuStateCrossfade(
    targetState: T,
    modifier: Modifier = Modifier,
    animationsEnabled: Boolean = rememberAnimationsEnabled(),
    label: String,
    content: @Composable (T) -> Unit
) {
    AnimatedContent(
        targetState = targetState,
        modifier = modifier,
        transitionSpec = {
            ContentTransform(
                targetContentEnter = if (animationsEnabled) {
                    fadeIn(tween(durationMillis = FADE_ENTRANCE_DURATION_MS))
                } else {
                    EnterTransition.None
                },
                initialContentExit = if (animationsEnabled) {
                    fadeOut(tween(durationMillis = 120))
                } else {
                    ExitTransition.None
                },
                sizeTransform = SizeTransform(clip = false) { _, _ -> snap() }
            )
        },
        label = label,
        content = { state -> content(state) }
    )
}
