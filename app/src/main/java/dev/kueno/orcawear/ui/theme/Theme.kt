package dev.kueno.orcawear.ui.theme

import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color
import androidx.wear.compose.material.Colors
import androidx.wear.compose.material.MaterialTheme

object OrcaColors {
    val PureBlack = Color(0xFF000000)
    val BotSurface = Color(0xFF0D0D0F)
    val BotBorder = Color(0xFF222226)
    val CardSurface = Color(0xFF141417)
    val SecondaryButtonSurface = Color(0xFF18181B)
    val UserSurface = Color(0xFF27272A)
    val SubtleBorder = Color(0xFF3F3F46)
    val PrimaryWhite = Color(0xFFFFFFFF)
    val TextPrimary = Color(0xFFFAFAFA)
    val TextSecondary = Color(0xFFA1A1AA)
    val TextMuted = Color(0xFF71717A)
    val ErrorRed = Color(0xFFF87171)
    val LiveGreen = Color(0xFF34D399)
    val LiveAmber = Color(0xFFFBBF24)
    val DefaultAccent = Color(0xFF38BDF8)
}

fun parseHexColor(hex: String, fallback: Color = OrcaColors.DefaultAccent): Color {
    val cleaned = hex.trim().removePrefix("#")
    val parsed = when (cleaned.length) {
        6 -> cleaned.toLongOrNull(16)?.let { 0xFF000000L or it }
        8 -> cleaned.toLongOrNull(16)
        else -> null
    }
    return parsed?.let { Color(it) } ?: fallback
}

private val OrcaWearColors = Colors(
    primary = OrcaColors.PrimaryWhite,
    primaryVariant = Color(0xFFE4E4E7),
    secondary = OrcaColors.DefaultAccent,
    secondaryVariant = Color(0xFF0284C7),
    background = OrcaColors.PureBlack,
    surface = OrcaColors.CardSurface,
    error = OrcaColors.ErrorRed,
    onPrimary = OrcaColors.PureBlack,
    onSecondary = OrcaColors.PureBlack,
    onBackground = OrcaColors.TextPrimary,
    onSurface = OrcaColors.TextPrimary,
    onSurfaceVariant = OrcaColors.TextSecondary,
    onError = OrcaColors.PureBlack
)

@Composable
fun OrcaWearTheme(content: @Composable () -> Unit) {
    MaterialTheme(
        colors = OrcaWearColors,
        content = content
    )
}
