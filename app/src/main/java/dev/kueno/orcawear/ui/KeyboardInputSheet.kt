package dev.kueno.orcawear.ui

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.EnterTransition
import androidx.compose.animation.ExitTransition
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.snap
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.background
import androidx.compose.foundation.border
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
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.TextUnit
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.kueno.orcawear.R
import androidx.wear.compose.foundation.lazy.ScalingLazyColumn
import androidx.wear.compose.foundation.lazy.ScalingLazyListAnchorType
import androidx.wear.compose.foundation.lazy.items
import androidx.wear.compose.foundation.lazy.rememberScalingLazyListState
import androidx.wear.compose.foundation.rotary.RotaryScrollableDefaults
import androidx.wear.compose.foundation.rotary.rotaryScrollable
import androidx.wear.compose.material.Icon
import androidx.wear.compose.material.PositionIndicator
import androidx.wear.compose.material.Scaffold
import androidx.wear.compose.material.Text
import dev.kueno.orcawear.model.BotConfig
import dev.kueno.orcawear.ui.theme.OrcaColors
import dev.kueno.orcawear.ui.theme.parseHexColor

/** Fallback quick replies when a bot has no `quickReplies` configured. */
val DEFAULT_QUICK_REPLIES = listOf(
    "Status?",
    "Cek PR",
    "Lanjut"
)

/** One tappable `@mention` target chip in a group chat's secondary input sheet. */
internal data class GroupMentionOption(
    val token: String,
    val label: String,
    val accentHex: String? = null
)

/**
 * Builds the 1-tap `@member` chips for a group chat (e.g. `@Tiko`, `@Pixa`, `@all`).
 * Returns empty for 1-to-1 bots. Pure for unit tests.
 */
internal fun buildGroupMentionOptions(bot: BotConfig): List<GroupMentionOption> {
    if (!bot.isGroup || bot.members.isEmpty()) return emptyList()
    val options = bot.members.map { member ->
        GroupMentionOption(
            token = "@${member.name}",
            label = "@${member.name}",
            accentHex = member.accentColor
        )
    }.toMutableList()
    if (bot.members.size > 1) {
        options.add(GroupMentionOption(token = "@all", label = "@all", accentHex = null))
    }
    return options
}

/**
 * Resolves the default `@mention` target token for a group chat (configured
 * `defaultMember` matched by id/name, else the first member). Returns `null`
 * for 1-to-1 bots or groups with no members. Pure for unit tests.
 */
internal fun resolveDefaultGroupTarget(bot: BotConfig): String? {
    if (!bot.isGroup || bot.members.isEmpty()) return null
    val configured = bot.defaultMember?.trim().orEmpty()
    val matched = if (configured.isNotEmpty()) {
        bot.members.firstOrNull { member ->
            member.id.equals(configured, ignoreCase = true) ||
                member.name.equals(configured, ignoreCase = true)
        }
    } else {
        null
    }
    val chosen = matched ?: bot.members.first()
    return "@${chosen.name}"
}

/**
 * Validates [preferredToken] against the group's available targets (`@Member`
 * or `@all`), falling back to [resolveDefaultGroupTarget] when unset or stale.
 * Always returns `null` for 1-to-1 bots. Pure for unit tests.
 */
internal fun resolveSelectedGroupTarget(bot: BotConfig, preferredToken: String?): String? {
    val options = buildGroupMentionOptions(bot)
    if (options.isEmpty()) return null
    val clean = preferredToken?.trim().orEmpty()
    if (clean.isNotEmpty()) {
        val exact = options.firstOrNull { it.token.equals(clean, ignoreCase = true) }
        if (exact != null) return exact.token
        val withoutAt = clean.removePrefix("@")
        val byMemberId = bot.members.firstOrNull { member ->
            member.id.equals(withoutAt, ignoreCase = true) ||
                member.name.equals(withoutAt, ignoreCase = true)
        }
        if (byMemberId != null) return "@${byMemberId.name}"
    }
    return resolveDefaultGroupTarget(bot)
}

/**
 * Advances to the next group target option (`@Tiko` -> `@Pixa` -> `@all` -> `@Tiko`).
 * Returns `null` for 1-to-1 bots. Pure for unit tests.
 */
internal fun cycleGroupTarget(bot: BotConfig, currentToken: String?): String? {
    val options = buildGroupMentionOptions(bot)
    if (options.isEmpty()) return null
    val current = resolveSelectedGroupTarget(bot, currentToken)
    val idx = options.indexOfFirst { it.token.equals(current, ignoreCase = true) }
    val nextIdx = if (idx < 0) 0 else (idx + 1) % options.size
    return options[nextIdx].token
}

/** Compact pill display label for a group target token (`@all` -> `@All`). Pure for unit tests. */
internal fun formatGroupTargetChipLabel(token: String?): String {
    val clean = token?.trim().orEmpty()
    if (clean.equals("@all", ignoreCase = true)) return "@All"
    return clean
}

/**
 * Extracts a leading known group mention (`@Tiko`, `@tiko`, `@pixa`, `@all`)
 * from [text] and returns its canonical option token, or `null` when [text]
 * does not begin with a known group target. Pure for unit tests.
 */
internal fun extractLeadingGroupMention(text: String, bot: BotConfig): String? {
    val trimmed = text.trim()
    if (!bot.isGroup || bot.members.isEmpty() || !trimmed.startsWith("@")) return null
    val afterAt = trimmed.substring(1)
    if (afterAt.isEmpty()) return null

    // Check multi-word member names longest-first, then single-token member id/name or @all.
    val candidates = buildList {
        bot.members.forEach { member ->
            add(member.name to "@${member.name}")
            if (!member.id.equals(member.name, ignoreCase = true)) {
                add(member.id to "@${member.name}")
            }
        }
        if (bot.members.size > 1) {
            add("all" to "@all")
        }
    }.sortedByDescending { it.first.length }

    for ((alias, canonical) in candidates) {
        if (afterAt.startsWith(alias, ignoreCase = true)) {
            val endIdx = alias.length
            if (endIdx == afterAt.length || afterAt[endIdx].isWhitespace() || afterAt[endIdx] in ",:;") {
                return canonical
            }
        }
    }
    return null
}

/**
 * Replaces any leading known group `@mention` in [text] with [targetToken], or
 * prepends [targetToken] if none is present. Pure for unit tests.
 */
internal fun replaceOrApplyGroupMention(
    targetToken: String?,
    text: String,
    bot: BotConfig
): String {
    val trimmed = text.trim()
    if (trimmed.isEmpty()) return ""
    val cleanTarget = targetToken?.trim().orEmpty()
    if (cleanTarget.isEmpty()) return trimmed

    if (bot.isGroup && bot.members.isNotEmpty() && trimmed.startsWith("@")) {
        val afterAt = trimmed.substring(1)
        val aliases = buildList {
            bot.members.forEach { member ->
                add(member.name)
                if (!member.id.equals(member.name, ignoreCase = true)) {
                    add(member.id)
                }
            }
            if (bot.members.size > 1) {
                add("all")
            }
        }.sortedByDescending { it.length }

        for (alias in aliases) {
            if (afterAt.startsWith(alias, ignoreCase = true)) {
                val endIdx = alias.length
                if (endIdx == afterAt.length) {
                    return cleanTarget
                }
                val boundary = afterAt[endIdx]
                if (boundary.isWhitespace() || boundary in ",:;") {
                    val remainder = afterAt.substring(endIdx).trimStart(' ', '\t', ',', ':', ';')
                    return if (remainder.isEmpty()) cleanTarget else "$cleanTarget $remainder"
                }
            }
        }
    }
    return applyMentionPrefix(cleanTarget, trimmed)
}

/**
 * Prepends [mentionToken] (e.g. `@Pixa` or `@all`) to [text] unless [mentionToken]
 * is blank or [text] already begins with an explicit `@` mention. Pure for unit tests.
 */
internal fun applyMentionPrefix(mentionToken: String?, text: String): String {
    val trimmedText = text.trim()
    if (trimmedText.isEmpty()) return ""
    val cleanMention = mentionToken?.trim().orEmpty()
    if (cleanMention.isEmpty() || trimmedText.startsWith("@")) {
        return trimmedText
    }
    return "$cleanMention $trimmedText"
}

// Hoisted immutable shape (previously allocated on every recomposition).
private val QuickReplyShape = RoundedCornerShape(22.dp)

private data class KeyboardTextState(
    val text: String,
    val color: Color
)

@Composable
private fun KeyboardTextCrossfade(
    state: KeyboardTextState,
    animationsEnabled: Boolean,
    fontSize: TextUnit,
    fontWeight: FontWeight,
    modifier: Modifier = Modifier,
    label: String
) {
    AnimatedContent(
        targetState = state,
        modifier = modifier,
        contentAlignment = Alignment.Center,
        transitionSpec = {
            if (animationsEnabled) {
                fadeIn(tween(160)) togetherWith fadeOut(tween(160))
            } else {
                EnterTransition.None togetherWith ExitTransition.None
            }
        },
        label = label
    ) { target ->
        Text(
            text = target.text,
            color = target.color,
            fontSize = fontSize,
            fontWeight = fontWeight,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis
        )
    }
}

@Composable
private fun KeyboardMicButton(
    mention: String,
    onClick: () -> Unit
) {
    Box(
        contentAlignment = Alignment.Center,
        modifier = Modifier
            .size(38.dp)
            .clip(CircleShape)
            .background(OrcaColors.SecondaryButtonSurface)
            .border(1.dp, OrcaColors.SubtleBorder, CircleShape)
            .wearPressClickable(onClick = onClick)
    ) {
        Icon(
            painter = painterResource(id = R.drawable.ic_mic),
            contentDescription = "Bicara ke $mention",
            tint = OrcaColors.TextPrimary,
            modifier = Modifier.size(17.dp)
        )
    }
}

@Composable
fun KeyboardInputSheet(
    bot: BotConfig,
    initialSelectedMention: String? = null,
    onSelectGroupTarget: (String) -> Unit = {},
    onQuickReply: (String) -> Unit,
    onOpenSystemKeyboard: (String?) -> Unit,
    onOpenVoiceWithMention: (String?) -> Unit = {},
    onDismiss: () -> Unit
) {
    val listState = rememberScalingLazyListState(initialCenterItemIndex = 0)
    val focusRequester = remember { FocusRequester() }
    val quickReplies = bot.quickReplies.ifEmpty { DEFAULT_QUICK_REPLIES }
    val animationsEnabled = rememberAnimationsEnabled()
    val mentionOptions = remember(bot.isGroup, bot.members) { buildGroupMentionOptions(bot) }
    var selectedMention by remember(bot.id, initialSelectedMention) {
        mutableStateOf(
            if (mentionOptions.isNotEmpty()) {
                resolveSelectedGroupTarget(bot, initialSelectedMention)
            } else {
                null
            }
        )
    }

    LaunchedEffect(Unit) {
        runCatching { focusRequester.requestFocus() }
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
            contentPadding = PaddingValues(top = 24.dp, bottom = 36.dp, start = 16.dp, end = 16.dp),
            verticalArrangement = Arrangement.spacedBy(7.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            modifier = Modifier
                .fillMaxSize()
                .rotaryScrollable(
                    behavior = RotaryScrollableDefaults.behavior(scrollableState = listState),
                    focusRequester = focusRequester
                )
        ) {
            item(key = "title") {
                val targetLabel = selectedMention ?: bot.name
                KeyboardTextCrossfade(
                    state = KeyboardTextState(
                        text = "Kirim ke $targetLabel",
                        color = OrcaColors.TextSecondary
                    ),
                    animationsEnabled = animationsEnabled,
                    fontSize = 12.sp,
                    fontWeight = FontWeight.Medium,
                    modifier = Modifier.padding(bottom = 2.dp),
                    label = "keyboardTitle"
                )
            }

            if (mentionOptions.isNotEmpty()) {
                item(key = "group_mentions") {
                    Column(
                        verticalArrangement = Arrangement.spacedBy(5.dp),
                        horizontalAlignment = Alignment.CenterHorizontally,
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        mentionOptions.chunked(3).forEach { rowOptions ->
                            Row(
                                horizontalArrangement = Arrangement.spacedBy(5.dp, Alignment.CenterHorizontally),
                                verticalAlignment = Alignment.CenterVertically,
                                modifier = Modifier.fillMaxWidth()
                            ) {
                                rowOptions.forEach { option ->
                                    val isSelected = selectedMention == option.token
                                    val chipAccent = remember(option.accentHex, option.token, bot.members) {
                                        if (option.token == "@all") {
                                            OrcaColors.PrimaryWhite
                                        } else if (!option.accentHex.isNullOrBlank()) {
                                            parseHexColor(option.accentHex)
                                        } else {
                                            resolveMemberAccentColor(bot, option.token.removePrefix("@"))
                                        }
                                    }
                                    val chipBackground by animateColorAsState(
                                        targetValue = if (isSelected) {
                                            chipAccent.copy(alpha = 0.24f)
                                        } else {
                                            OrcaColors.CardSurface
                                        },
                                        animationSpec = if (animationsEnabled) tween(160) else snap(),
                                        label = "mentionChipBackground"
                                    )
                                    val chipBorder by animateColorAsState(
                                        targetValue = if (isSelected) {
                                            chipAccent
                                        } else {
                                            OrcaColors.SubtleBorder
                                        },
                                        animationSpec = if (animationsEnabled) tween(160) else snap(),
                                        label = "mentionChipBorder"
                                    )
                                    Box(
                                        contentAlignment = Alignment.Center,
                                        modifier = Modifier
                                            .clip(CircleShape)
                                            .drawBehind {
                                                val strokeWidth = 1.dp.toPx()
                                                drawRoundRect(
                                                    color = chipBackground,
                                                    cornerRadius = CornerRadius(size.minDimension / 2f)
                                                )
                                                drawRoundRect(
                                                    color = chipBorder,
                                                    topLeft = Offset(strokeWidth / 2f, strokeWidth / 2f),
                                                    size = Size(
                                                        width = size.width - strokeWidth,
                                                        height = size.height - strokeWidth
                                                    ),
                                                    cornerRadius = CornerRadius(
                                                        (size.minDimension - strokeWidth) / 2f
                                                    ),
                                                    style = Stroke(width = strokeWidth)
                                                )
                                            }
                                            .wearPressClickable(
                                                onClick = {
                                                    selectedMention = option.token
                                                    onSelectGroupTarget(option.token)
                                                }
                                            )
                                            .padding(horizontal = 9.dp, vertical = 6.dp)
                                    ) {
                                        KeyboardTextCrossfade(
                                            state = KeyboardTextState(
                                                text = option.label,
                                                color = if (isSelected) chipAccent else OrcaColors.TextPrimary
                                            ),
                                            animationsEnabled = animationsEnabled,
                                            fontSize = 11.sp,
                                            fontWeight = FontWeight.SemiBold,
                                            label = "mentionChipLabel"
                                        )
                                    }
                                }
                            }
                        }
                    }
                }
            }

            item(key = "system_keyboard") {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.Center,
                        modifier = Modifier
                            .weight(1f)
                            .clip(CircleShape)
                            .background(OrcaColors.PrimaryWhite)
                            .wearPressClickable(onClick = { onOpenSystemKeyboard(selectedMention) })
                            .padding(horizontal = 12.dp, vertical = 10.dp)
                    ) {
                        Icon(
                            painter = painterResource(id = R.drawable.ic_keyboard),
                            contentDescription = null,
                            tint = OrcaColors.PureBlack,
                            modifier = Modifier.size(16.dp)
                        )
                        Spacer(modifier = Modifier.width(6.dp))
                        Text(
                            text = "Keyboard",
                            color = OrcaColors.PureBlack,
                            fontSize = 13.sp,
                            fontWeight = FontWeight.SemiBold,
                            maxLines = 1
                        )
                    }
                    if (mentionOptions.isNotEmpty()) {
                        Box(
                            contentAlignment = Alignment.Center,
                            modifier = Modifier.size(38.dp)
                        ) {
                            AnimatedContent(
                                targetState = selectedMention,
                                contentAlignment = Alignment.Center,
                                transitionSpec = {
                                    if (animationsEnabled) {
                                        (fadeIn(tween(160)) + scaleIn(tween(160), initialScale = 0.85f)) togetherWith
                                            (fadeOut(tween(160)) + scaleOut(tween(160), targetScale = 0.85f))
                                    } else {
                                        EnterTransition.None togetherWith ExitTransition.None
                                    }
                                },
                                label = "groupMic"
                            ) { mention ->
                                if (mention != null) {
                                    KeyboardMicButton(
                                        mention = mention,
                                        onClick = { onOpenVoiceWithMention(mention) }
                                    )
                                }
                            }
                        }
                    }
                }
            }

            items(items = quickReplies, key = { it }) { quickText ->
                val composedText = applyMentionPrefix(selectedMention, quickText)
                Box(
                    contentAlignment = Alignment.Center,
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(QuickReplyShape)
                        .background(OrcaColors.SecondaryButtonSurface)
                        .border(1.dp, OrcaColors.SubtleBorder, QuickReplyShape)
                        .wearPressClickable(onClick = { onQuickReply(composedText) })
                        .padding(horizontal = 14.dp, vertical = 9.dp)
                ) {
                    KeyboardTextCrossfade(
                        state = KeyboardTextState(
                            text = composedText,
                            color = OrcaColors.TextPrimary
                        ),
                        animationsEnabled = animationsEnabled,
                        fontSize = 13.sp,
                        fontWeight = FontWeight.Medium,
                        label = "quickReplyText"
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
                        .wearPressClickable(onClick = onDismiss)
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
