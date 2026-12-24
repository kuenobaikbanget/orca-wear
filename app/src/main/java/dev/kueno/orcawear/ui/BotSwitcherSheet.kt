package dev.kueno.orcawear.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.ui.res.painterResource
import dev.kueno.orcawear.R
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.wear.compose.foundation.lazy.ScalingLazyColumn
import androidx.wear.compose.foundation.lazy.ScalingLazyListAnchorType
import androidx.wear.compose.foundation.lazy.items
import androidx.wear.compose.foundation.lazy.rememberScalingLazyListState
import androidx.wear.compose.foundation.rotary.RotaryScrollableDefaults
import androidx.wear.compose.foundation.rotary.rotaryScrollable
import androidx.wear.compose.material.Icon
import androidx.wear.compose.material.PositionIndicator
import androidx.wear.compose.material.Scaffold
import androidx.wear.compose.material.Switch
import androidx.wear.compose.material.SwitchDefaults
import androidx.wear.compose.material.Text
import androidx.wear.compose.material.ToggleChip
import androidx.wear.compose.material.ToggleChipDefaults
import dev.kueno.orcawear.model.BackgroundNotifyMode
import dev.kueno.orcawear.model.BotConfig
import dev.kueno.orcawear.model.VoiceLanguage
import dev.kueno.orcawear.ui.theme.OrcaColors
import dev.kueno.orcawear.ui.theme.parseHexColor

@Composable
fun BotSwitcherSheet(
    bots: List<BotConfig>,
    activeBot: BotConfig,
    messageCounts: Map<String, Int>,
    unreadCountsByBot: Map<String, Int>,
    voiceAutoSend: Boolean,
    backgroundNotifyMode: BackgroundNotifyMode,
    voiceLanguage: VoiceLanguage,
    avatarVersion: Int,
    onSelectBot: (String) -> Unit,
    onToggleVoiceAutoSend: () -> Unit,
    onCycleBackgroundNotifyMode: () -> Unit,
    onCycleVoiceLanguage: () -> Unit,
    onClearActiveChat: () -> Unit,
    onDismiss: () -> Unit,
    isBackgroundPreview: Boolean = false
) {
    val listState = rememberScalingLazyListState(initialCenterItemIndex = 0)
    val focusRequester = remember { FocusRequester() }
    var armedClear by remember { mutableStateOf(false) }

    LaunchedEffect(Unit) {
        // Background previews (swipe-to-dismiss reveal) must not steal rotary focus.
        if (!isBackgroundPreview) {
            runCatching { focusRequester.requestFocus() }
        }
    }

    Scaffold(
        positionIndicator = { PositionIndicator(scalingLazyListState = listState) },
        modifier = Modifier
            .fillMaxSize()
            .background(OrcaColors.PureBlack)
    ) {
        ScalingLazyColumn(
            state = listState,
            autoCentering = null,
            anchorType = ScalingLazyListAnchorType.ItemStart,
            contentPadding = PaddingValues(top = 24.dp, bottom = 36.dp, start = 14.dp, end = 14.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            modifier = Modifier
                .fillMaxSize()
                .then(
                    if (isBackgroundPreview) {
                        Modifier
                    } else {
                        Modifier.rotaryScrollable(
                            behavior = RotaryScrollableDefaults.behavior(scrollableState = listState),
                            focusRequester = focusRequester
                        )
                    }
                )
        ) {
            item(key = "header") {
                Text(
                    text = "Pilih Bot",
                    color = OrcaColors.TextSecondary,
                    fontSize = 12.sp,
                    fontWeight = FontWeight.Medium,
                    modifier = Modifier.padding(bottom = 4.dp)
                )
            }

            items(items = bots, key = { it.id }) { bot ->
                val isSelected = bot.id == activeBot.id
                val count = messageCounts[bot.id] ?: 0
                val unreadCount = unreadCountsByBot[bot.id] ?: 0
                BotPickerRow(
                    bot = bot,
                    isSelected = isSelected,
                    messageCount = count,
                    unreadCount = unreadCount,
                    avatarVersion = avatarVersion,
                    onClick = { onSelectBot(bot.id) }
                )
            }

            item(key = "settings_label") {
                Text(
                    text = "Pengaturan",
                    color = OrcaColors.TextMuted,
                    fontSize = 11.sp,
                    fontWeight = FontWeight.Medium,
                    modifier = Modifier.padding(top = 8.dp, bottom = 2.dp)
                )
            }

            item(key = "voice_auto_send") {
                ToggleChip(
                    checked = voiceAutoSend,
                    onCheckedChange = { onToggleVoiceAutoSend() },
                    label = {
                        Text(
                            text = "Voice Auto-Send",
                            fontSize = 12.sp,
                            fontWeight = FontWeight.Medium,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    },
                    secondaryLabel = {
                        Text(
                            text = if (voiceAutoSend) "Langsung kirim" else "Konfirmasi dulu",
                            fontSize = 10.sp,
                            color = OrcaColors.TextSecondary,
                            maxLines = 1
                        )
                    },
                    toggleControl = {
                        Switch(
                            checked = voiceAutoSend,
                            colors = SwitchDefaults.colors(
                                checkedThumbColor = OrcaColors.PureBlack,
                                checkedTrackColor = OrcaColors.PrimaryWhite,
                                uncheckedThumbColor = OrcaColors.TextSecondary,
                                uncheckedTrackColor = OrcaColors.UserSurface
                            )
                        )
                    },
                    colors = ToggleChipDefaults.toggleChipColors(
                        checkedStartBackgroundColor = OrcaColors.CardSurface,
                        checkedEndBackgroundColor = OrcaColors.CardSurface,
                        uncheckedStartBackgroundColor = OrcaColors.CardSurface,
                        uncheckedEndBackgroundColor = OrcaColors.CardSurface,
                        checkedContentColor = OrcaColors.TextPrimary,
                        uncheckedContentColor = OrcaColors.TextPrimary
                    ),
                    modifier = Modifier
                        .fillMaxWidth()
                        .border(1.dp, OrcaColors.BotBorder, RoundedCornerShape(24.dp))
                )
            }

            item(key = "background_notify_mode") {
                CycleSettingChip(
                    label = "Notifikasi Background",
                    valueLabel = when (backgroundNotifyMode) {
                        BackgroundNotifyMode.SMART_WINDOW -> "Smart 15m"
                        BackgroundNotifyMode.ALWAYS_ON -> "Always-On"
                        BackgroundNotifyMode.OFF -> "Mati"
                    },
                    onClick = onCycleBackgroundNotifyMode
                )
            }

            item(key = "voice_language") {
                CycleSettingChip(
                    label = "Bahasa Suara",
                    valueLabel = when (voiceLanguage) {
                        VoiceLanguage.AUTO -> "Auto"
                        VoiceLanguage.ID -> "Indonesia"
                        VoiceLanguage.EN -> "English"
                    },
                    onClick = onCycleVoiceLanguage
                )
            }

            item(key = "clear_chat") {
                val activeCount = messageCounts[activeBot.id] ?: 0
                val borderColor = if (armedClear) OrcaColors.ErrorRed.copy(alpha = 0.7f) else OrcaColors.BotBorder
                val textColor = if (armedClear) OrcaColors.ErrorRed else OrcaColors.TextPrimary
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.Center,
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(24.dp))
                        .background(OrcaColors.CardSurface)
                        .border(1.dp, borderColor, RoundedCornerShape(24.dp))
                        .clickable(enabled = activeCount > 0) {
                            if (armedClear) {
                                armedClear = false
                                onClearActiveChat()
                            } else {
                                armedClear = true
                            }
                        }
                        .padding(horizontal = 12.dp, vertical = 10.dp)
                ) {
                    Icon(
                        painter = painterResource(id = R.drawable.ic_delete),
                        contentDescription = null,
                        tint = if (activeCount > 0) textColor else OrcaColors.TextMuted,
                        modifier = Modifier.size(16.dp)
                    )
                    Spacer(modifier = Modifier.width(6.dp))
                    Text(
                        text = when {
                            activeCount == 0 -> "Chat ${activeBot.name} kosong"
                            armedClear -> "Ketuk lagi untuk hapus"
                            else -> "Hapus chat ${activeBot.name}"
                        },
                        color = if (activeCount > 0) textColor else OrcaColors.TextMuted,
                        fontSize = 12.sp,
                        fontWeight = FontWeight.Medium,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
            }

            item(key = "close") {
                Spacer(modifier = Modifier.height(2.dp))
                Box(
                    contentAlignment = Alignment.Center,
                    modifier = Modifier
                        .size(36.dp)
                        .clip(CircleShape)
                        .background(OrcaColors.SecondaryButtonSurface)
                        .border(1.dp, OrcaColors.SubtleBorder, CircleShape)
                        .clickable { onDismiss() }
                ) {
                    Icon(
                        painter = painterResource(id = R.drawable.ic_close),
                        contentDescription = "Tutup",
                        tint = OrcaColors.TextPrimary,
                        modifier = Modifier.size(18.dp)
                    )
                }
            }
        }
    }
}

@Composable
private fun CycleSettingChip(
    label: String,
    valueLabel: String,
    onClick: () -> Unit
) {
    Row(
        verticalAlignment = Alignment.CenterVertically,
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(24.dp))
            .background(OrcaColors.CardSurface)
            .border(1.dp, OrcaColors.BotBorder, RoundedCornerShape(24.dp))
            .clickable(onClick = onClick)
            .padding(horizontal = 12.dp, vertical = 10.dp)
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = label,
                color = OrcaColors.TextPrimary,
                fontSize = 12.sp,
                fontWeight = FontWeight.Medium,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
            Text(
                text = valueLabel,
                color = OrcaColors.TextSecondary,
                fontSize = 10.sp,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
        }
        Spacer(modifier = Modifier.width(6.dp))
        Icon(
            painter = painterResource(id = R.drawable.ic_refresh),
            contentDescription = "Ganti $label",
            tint = OrcaColors.TextSecondary,
            modifier = Modifier.size(14.dp)
        )
    }
}

@Composable
private fun BotPickerRow(
    bot: BotConfig,
    isSelected: Boolean,
    messageCount: Int,
    unreadCount: Int,
    avatarVersion: Int,
    onClick: () -> Unit
) {
    val accent = remember(bot.accentHex) { parseHexColor(bot.accentHex) }
    val borderColor = if (isSelected) accent.copy(alpha = 0.8f) else OrcaColors.BotBorder

    Row(
        verticalAlignment = Alignment.CenterVertically,
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(26.dp))
            .background(if (isSelected) OrcaColors.SecondaryButtonSurface else OrcaColors.CardSurface)
            .border(1.dp, borderColor, RoundedCornerShape(26.dp))
            .clickable(onClick = onClick)
            .padding(horizontal = 10.dp, vertical = 8.dp)
    ) {
        BotAvatar(
            bot = bot,
            size = 30.dp,
            avatarVersion = avatarVersion
        )

        Spacer(modifier = Modifier.width(8.dp))

        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = bot.name,
                color = OrcaColors.TextPrimary,
                fontSize = 13.sp,
                fontWeight = FontWeight.SemiBold,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
            if (bot.host.isNotBlank()) {
                Text(
                    text = bot.host,
                    color = OrcaColors.TextSecondary,
                    fontSize = 10.sp,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }
        }

        Spacer(modifier = Modifier.width(6.dp))

        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(4.dp)
        ) {
            if (unreadCount > 0) {
                Box(
                    contentAlignment = Alignment.Center,
                    modifier = Modifier
                        .clip(CircleShape)
                        .background(OrcaColors.DefaultAccent)
                        .padding(horizontal = 5.dp, vertical = 2.dp)
                ) {
                    Text(
                        text = if (unreadCount > 99) "99+" else unreadCount.toString(),
                        color = OrcaColors.PureBlack,
                        fontSize = 9.sp,
                        fontWeight = FontWeight.Bold
                    )
                }
            }
            Box(
                contentAlignment = Alignment.Center,
                modifier = Modifier
                    .clip(CircleShape)
                    .background(OrcaColors.UserSurface)
                    .padding(horizontal = 6.dp, vertical = 2.dp)
            ) {
                Text(
                    text = messageCount.toString(),
                    color = OrcaColors.TextSecondary,
                    fontSize = 10.sp,
                    fontWeight = FontWeight.Medium
                )
            }
            if (isSelected) {
                Icon(
                    painter = painterResource(id = R.drawable.ic_check),
                    contentDescription = "Aktif",
                    tint = accent,
                    modifier = Modifier.size(14.dp)
                )
            }
        }
    }
}
