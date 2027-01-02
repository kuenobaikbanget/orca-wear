package dev.kueno.orcawear.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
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
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.wear.compose.foundation.lazy.ScalingLazyColumn
import androidx.wear.compose.foundation.lazy.ScalingLazyListAnchorType
import androidx.wear.compose.foundation.lazy.items
import androidx.wear.compose.foundation.lazy.rememberScalingLazyListState
import androidx.wear.compose.foundation.rotary.RotaryScrollableDefaults
import androidx.wear.compose.foundation.rotary.rotaryScrollable
import androidx.wear.compose.material.PositionIndicator
import androidx.wear.compose.material.Scaffold
import androidx.wear.compose.material.Text
import dev.kueno.orcawear.model.PairWatchUiState
import dev.kueno.orcawear.model.SyncState
import dev.kueno.orcawear.ui.theme.OrcaColors

private val PairPrimaryShape = RoundedCornerShape(24.dp)
private val PairingKeys =
    listOf(
        listOf("1", "2", "3"),
        listOf("4", "5", "6"),
        listOf("7", "8", "9"),
        listOf("C", "0", "⌫"),
    )

internal fun formatPairingCodeDisplay(rawCode: String): String {
    val digits = rawCode.filter { it in '0'..'9' }.take(6).padEnd(6, '_')
    return digits.substring(0, 3) + "-" + digits.substring(3)
}

internal fun appendPairingDigit(
    current: String,
    digit: Char,
): String {
    if (digit !in '0'..'9' || current.length >= 6) return current
    return current + digit
}

internal fun pairWatchStatusLabel(state: PairWatchUiState): String =
    when (state.syncState) {
        SyncState.IDLE -> "Siap dipasangkan"
        SyncState.LOADING -> state.message ?: "Menghubungkan…"
        SyncState.SUCCESS -> state.message ?: "Terhubung"
        SyncState.ERROR -> state.message ?: "Pairing gagal"
    }

internal fun pairWatchStatusColor(state: PairWatchUiState): Color =
    when (state.syncState) {
        SyncState.IDLE -> OrcaColors.TextSecondary
        SyncState.LOADING -> OrcaColors.LiveAmber
        SyncState.SUCCESS -> OrcaColors.LiveGreen
        SyncState.ERROR -> OrcaColors.ErrorRed
    }

@Composable
fun PairWatchSheet(
    state: PairWatchUiState,
    fallbackBridgeUrl: String?,
    onLaunchRemoteInput: () -> Unit,
    onPairInput: (String) -> Unit,
    onDismiss: () -> Unit,
    isBackgroundPreview: Boolean = false,
) {
    val listState = rememberScalingLazyListState(initialCenterItemIndex = 0)
    val focusRequester = remember { FocusRequester() }
    var code by remember { mutableStateOf("") }
    val currentOnPairInput by rememberUpdatedState(onPairInput)
    val isLoading = state.syncState == SyncState.LOADING
    val inputEnabled = !isLoading && !isBackgroundPreview
    val showNumpad = !fallbackBridgeUrl.isNullOrBlank()

    LaunchedEffect(Unit) {
        if (!isBackgroundPreview) {
            runCatching { focusRequester.requestFocus() }
        }
    }
    LaunchedEffect(code) {
        if (code.length == 6 && !isBackgroundPreview) {
            currentOnPairInput(code)
        }
    }

    Scaffold(
        positionIndicator = { PositionIndicator(scalingLazyListState = listState) },
        modifier =
            Modifier
                .fillMaxSize()
                .background(OrcaColors.PureBlack),
    ) {
        ScalingLazyColumn(
            state = listState,
            autoCentering = null,
            anchorType = ScalingLazyListAnchorType.ItemStart,
            contentPadding = PaddingValues(top = 24.dp, bottom = 36.dp, start = 14.dp, end = 14.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            modifier =
                Modifier
                    .fillMaxSize()
                    .then(
                        if (isBackgroundPreview) {
                            Modifier
                        } else {
                            Modifier.rotaryScrollable(
                                behavior = RotaryScrollableDefaults.behavior(scrollableState = listState),
                                focusRequester = focusRequester,
                            )
                        },
                    ),
        ) {
            item(key = "header") {
                Text(
                    text = "Hubungkan Jam",
                    color = OrcaColors.TextPrimary,
                    fontSize = 16.sp,
                    fontWeight = FontWeight.SemiBold,
                )
            }
            item(key = "helper") {
                Text(
                    text = "Tempel link#kode dari ponsel, atau masukkan 6 digit kode sekali pakai.",
                    color = OrcaColors.TextSecondary,
                    fontSize = 11.sp,
                    textAlign = TextAlign.Center,
                    modifier =
                        Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 10.dp),
                )
            }
            item(key = "remote_input") {
                Box(
                    contentAlignment = Alignment.Center,
                    modifier =
                        Modifier
                            .fillMaxWidth()
                            .clip(PairPrimaryShape)
                            .background(
                                if (inputEnabled) OrcaColors.PrimaryWhite else OrcaColors.SecondaryButtonSurface,
                            ).wearPressClickable(
                                enabled = inputEnabled,
                                onClick = onLaunchRemoteInput,
                            ).padding(vertical = 12.dp, horizontal = 10.dp),
                ) {
                    Text(
                        text = "Tempel Link / Kode",
                        color = if (inputEnabled) OrcaColors.PureBlack else OrcaColors.TextSecondary,
                        fontSize = 13.sp,
                        fontWeight = FontWeight.SemiBold,
                        textAlign = TextAlign.Center,
                    )
                }
            }
            item(key = "status") {
                Text(
                    text = "${state.syncState.name} · ${pairWatchStatusLabel(state)}",
                    color = pairWatchStatusColor(state),
                    fontSize = 11.sp,
                    fontWeight = FontWeight.Medium,
                    textAlign = TextAlign.Center,
                    modifier =
                        Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 8.dp),
                )
            }

            if (showNumpad) {
                item(key = "code_display") {
                    Text(
                        text = formatPairingCodeDisplay(code),
                        color = OrcaColors.TextPrimary,
                        fontSize = 27.sp,
                        fontWeight = FontWeight.Bold,
                        letterSpacing = 2.sp,
                        textAlign = TextAlign.Center,
                        modifier = Modifier.padding(top = 4.dp),
                    )
                }
                item(key = "numpad_helper") {
                    Text(
                        text = "Kirim otomatis saat 6 digit terisi",
                        color = OrcaColors.TextMuted,
                        fontSize = 10.sp,
                        textAlign = TextAlign.Center,
                    )
                }
                items(count = PairingKeys.size, key = { index -> "numpad_$index" }) { index ->
                    Row(
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        PairingKeys[index].forEach { key ->
                            PairingKeyButton(
                                label = key,
                                enabled = inputEnabled,
                                onClick = {
                                    code =
                                        when (key) {
                                            "C" -> ""
                                            "⌫" -> code.dropLast(1)
                                            else -> appendPairingDigit(code, key.single())
                                        }
                                },
                            )
                        }
                    }
                }
            } else {
                item(key = "fallback_helper") {
                    Text(
                        text = "Kode saja tersedia setelah jam memiliki URL bridge tersimpan.",
                        color = OrcaColors.TextMuted,
                        fontSize = 10.sp,
                        textAlign = TextAlign.Center,
                        modifier =
                            Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 12.dp),
                    )
                }
            }

            item(key = "dismiss") {
                Box(
                    contentAlignment = Alignment.Center,
                    modifier =
                        Modifier
                            .clip(CircleShape)
                            .background(OrcaColors.SecondaryButtonSurface)
                            .border(1.dp, OrcaColors.BotBorder, CircleShape)
                            .wearPressClickable(enabled = !isBackgroundPreview, onClick = onDismiss)
                            .padding(horizontal = 18.dp, vertical = 8.dp),
                ) {
                    Text(text = "Tutup", color = OrcaColors.TextSecondary, fontSize = 11.sp)
                }
            }
        }
    }
}

@Composable
private fun PairingKeyButton(
    label: String,
    enabled: Boolean,
    onClick: () -> Unit,
) {
    Box(
        contentAlignment = Alignment.Center,
        modifier =
            Modifier
                .size(52.dp)
                .clip(CircleShape)
                .background(OrcaColors.CardSurface)
                .border(1.dp, OrcaColors.BotBorder, CircleShape)
                .wearPressClickable(enabled = enabled, onClick = onClick),
    ) {
        Text(
            text = label,
            color = if (enabled) OrcaColors.TextPrimary else OrcaColors.TextMuted,
            fontSize = 18.sp,
            fontWeight = FontWeight.Medium,
        )
    }
}
