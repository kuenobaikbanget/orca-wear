package dev.kueno.orcawear.ui

import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.EnterTransition
import androidx.compose.animation.ExitTransition
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.AnimationVector1D
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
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
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.ui.res.painterResource
import dev.kueno.orcawear.R
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.wear.compose.foundation.SwipeToDismissValue
import androidx.wear.compose.foundation.lazy.ScalingLazyColumn
import androidx.wear.compose.foundation.lazy.ScalingLazyListAnchorType
import androidx.wear.compose.foundation.lazy.items
import androidx.wear.compose.foundation.lazy.rememberScalingLazyListState
import androidx.wear.compose.foundation.rememberSwipeToDismissBoxState
import androidx.wear.compose.foundation.rotary.RotaryScrollableDefaults
import androidx.wear.compose.foundation.rotary.rotaryScrollable
import androidx.wear.compose.material.Icon
import androidx.wear.compose.material.PositionIndicator
import androidx.wear.compose.material.Scaffold
import androidx.wear.compose.material.SwipeToDismissBox
import androidx.wear.compose.material.Text
import androidx.wear.compose.material.TimeText
import androidx.wear.compose.material.TimeTextDefaults
import dev.kueno.orcawear.model.ActionStyle
import dev.kueno.orcawear.model.BotConfig
import dev.kueno.orcawear.model.ChatAction
import dev.kueno.orcawear.model.ChatMessage
import dev.kueno.orcawear.model.MessageSender
import dev.kueno.orcawear.model.SendStatus
import dev.kueno.orcawear.network.NtfyConnectionState
import dev.kueno.orcawear.ui.theme.OrcaColors
import dev.kueno.orcawear.ui.theme.parseHexColor

internal enum class SwipeLayer {
    CHAT,
    VOICE_CONFIRM,
    KEYBOARD,
    GROUP_TARGET_PICKER,
    STATUS_AUTOMATIONS,
    BOT_SWITCHER
}

/**
 * Pure layer resolution for [OrcaWearApp], extracted so the priority order
 * (voice confirm > keyboard > group target picker > status/automations >
 * bot switcher > chat) is unit-testable.
 */
internal fun resolveSwipeLayer(
    pendingVoiceConfirmText: String?,
    activeSheet: ActiveSheet
): SwipeLayer = when {
    pendingVoiceConfirmText != null -> SwipeLayer.VOICE_CONFIRM
    activeSheet == ActiveSheet.KEYBOARD_INPUT -> SwipeLayer.KEYBOARD
    activeSheet == ActiveSheet.GROUP_TARGET_PICKER -> SwipeLayer.GROUP_TARGET_PICKER
    activeSheet == ActiveSheet.STATUS_AUTOMATIONS -> SwipeLayer.STATUS_AUTOMATIONS
    activeSheet == ActiveSheet.BOT_SWITCHER -> SwipeLayer.BOT_SWITCHER
    else -> SwipeLayer.CHAT
}

/**
 * Index of the newest item in the chat thread list: the last message, or the
 * thinking indicator when it is showing. Used as the initial
 * ScalingLazyListState position so a remounted thread opens already parked at
 * the bottom instead of flashing the top before auto-scrolling down. Pure for
 * unit tests.
 */
internal fun initialThreadBottomIndex(messageCount: Int, showThinking: Boolean): Int =
    (messageCount + (if (showThinking) 1 else 0) - 1).coerceAtLeast(0)

/**
 * High-contrast AMOLED fallback accents for group members when no explicit
 * `accentColor` is provided in config.
 */
private val GROUP_MEMBER_FALLBACK_COLORS = listOf(
    Color(0xFF38BDF8), // Sky
    Color(0xFFF472B6), // Pink
    Color(0xFF34D399), // Emerald
    Color(0xFFFBBF24), // Amber
    Color(0xFFA78BFA), // Violet
    Color(0xFFFB923C)  // Orange
)

/**
 * Resolves a distinct, deterministic accent color for a group speaker:
 * uses the member's configured `accentColor` when present, otherwise picks
 * deterministically from [GROUP_MEMBER_FALLBACK_COLORS] based on the speaker name.
 * Pure for unit tests.
 */
internal fun resolveMemberAccentColor(bot: BotConfig, senderName: String): Color {
    val clean = senderName.trim()
    val matched = bot.members.firstOrNull { member ->
        member.name.equals(clean, ignoreCase = true) ||
            member.id.equals(clean, ignoreCase = true)
    }
    val configuredHex = matched?.accentColor?.trim()
    if (!configuredHex.isNullOrEmpty()) {
        return parseHexColor(configuredHex)
    }
    val index = Math.floorMod(clean.lowercase().hashCode(), GROUP_MEMBER_FALLBACK_COLORS.size)
    return GROUP_MEMBER_FALLBACK_COLORS[index]
}

/** Compact member summary for group headers/empty states (e.g. `Tiko · Pixa`). */
internal fun groupMembersSubtitle(bot: BotConfig): String {
    if (!bot.isGroup || bot.members.isEmpty()) return ""
    return bot.members.joinToString(" · ") { it.name }
}

// Hoisted immutable drawing objects: allocating these per recomposition would churn
// the compiler/runtime for no benefit.
private val UserBubbleShape = RoundedCornerShape(
    topStart = 16.dp,
    topEnd = 16.dp,
    bottomStart = 16.dp,
    bottomEnd = 4.dp
)

private val BotBubbleShape = RoundedCornerShape(
    topStart = 16.dp,
    topEnd = 16.dp,
    bottomStart = 4.dp,
    bottomEnd = 16.dp
)

private val VoiceConfirmCardShape = RoundedCornerShape(16.dp)

private val ActionPillShape = RoundedCornerShape(14.dp)

private val GroupTargetRowShape = RoundedCornerShape(22.dp)

private val TopFadeBrush = Brush.verticalGradient(
    colors = listOf(
        OrcaColors.PureBlack,
        OrcaColors.PureBlack.copy(alpha = 0.88f),
        Color.Transparent
    )
)

private val BottomFadeBrush = Brush.verticalGradient(
    colors = listOf(
        Color.Transparent,
        OrcaColors.PureBlack.copy(alpha = 0.90f),
        OrcaColors.PureBlack
    )
)

@Composable
fun OrcaWearApp(
    state: ChatUiState,
    onLaunchVoice: (String?) -> Unit,
    onLaunchSystemKeyboard: (String?) -> Unit,
    onOpenBotSwitcher: () -> Unit,
    onOpenKeyboardSheet: () -> Unit,
    onOpenGroupTargetPicker: () -> Unit = {},
    onSelectGroupTarget: (String) -> Unit = {},
    onSyncGroupTarget: (String) -> Unit = {},
    onCyclePendingVoiceTarget: () -> Unit = {},
    onOpenStatusAutomations: () -> Unit,
    onRefreshBridgeStatus: () -> Unit,
    onTriggerAutomation: (String) -> Unit,
    onSyncConfig: () -> Unit,
    onDismissSheet: () -> Unit,
    onSelectBot: (String) -> Unit,
    onQuickReply: (String) -> Unit,
    onRetryMessage: (String) -> Unit,
    onTriggerAction: (String, ChatAction) -> Unit,
    onToggleVoiceAutoSend: () -> Unit,
    onCycleBackgroundNotifyMode: () -> Unit,
    onCycleVoiceLanguage: () -> Unit,
    onClearActiveChat: () -> Unit,
    onConfirmPendingVoice: () -> Unit,
    onCancelPendingVoice: () -> Unit,
    onExitApp: () -> Unit
) {
    val layer = resolveSwipeLayer(state.pendingVoiceConfirmText, state.activeSheet)

    // Fullscreen attachment image viewer, hoisted here so the Back button and
    // swipe-back dismiss the viewer before any per-layer navigation happens.
    var viewerImageUrl by remember { mutableStateOf<String?>(null) }
    var viewerImageName by remember { mutableStateOf<String?>(null) }
    val dismissViewer: () -> Unit = {
        viewerImageUrl = null
        viewerImageName = null
    }
    val onOpenImage: (String, String?) -> Unit = { url, name ->
        viewerImageUrl = url
        viewerImageName = name
    }

    // Swipe-back and the physical Back button share the same per-layer action:
    // viewer -> dismiss, chat -> bot picker, overlays -> dismiss, bot picker -> exit.
    val onNavigateBack: () -> Unit = {
        if (viewerImageUrl != null) {
            dismissViewer()
        } else {
            when (layer) {
                SwipeLayer.CHAT -> onOpenBotSwitcher()
                SwipeLayer.VOICE_CONFIRM -> onCancelPendingVoice()
                SwipeLayer.KEYBOARD -> onDismissSheet()
                SwipeLayer.GROUP_TARGET_PICKER -> onDismissSheet()
                SwipeLayer.STATUS_AUTOMATIONS -> onOpenBotSwitcher()
                SwipeLayer.BOT_SWITCHER -> onExitApp()
            }
        }
    }

    BackHandler(onBack = onNavigateBack)

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(OrcaColors.PureBlack)
    ) {
        // Keyed by the active layer so every transition gets a fresh
        // SwipeToDismissBoxState that starts cleanly at Default.
        key(layer) {
            val swipeState = rememberSwipeToDismissBoxState()
            val currentOnNavigateBack by rememberUpdatedState(onNavigateBack)

            // State-driven dismissal instead of the SwipeToDismissBox(onDismissed = ...)
            // overload: that overload snapTo(Default)s BEFORE invoking the callback,
            // flashing the dismissed screen full-screen for 1-2 frames while the layer
            // update is still flowing through the ViewModel. Here the state simply
            // stays at Dismissed — foreground parked off-screen, revealed background
            // steady — until key(layer) remounts the next layer with a fresh state
            // already at Default. The effect fires once per currentValue change, so
            // the callback runs at most once per completed swipe.
            LaunchedEffect(swipeState.currentValue) {
                if (swipeState.currentValue == SwipeToDismissValue.Dismissed) {
                    currentOnNavigateBack()
                }
            }

            SwipeToDismissBox(
                state = swipeState,
                modifier = Modifier.fillMaxSize(),
                hasBackground = true
            ) { isBackground ->
                when (layer) {
                    SwipeLayer.CHAT -> {
                        if (isBackground) {
                            // Non-interactive preview revealed while dragging;
                            // a completed swipe opens the real Bot Picker.
                            BotSwitcherSheet(
                                bots = state.config.bots,
                                activeBot = state.activeBot,
                                messageCounts = state.messageCounts,
                                unreadCountsByBot = state.unreadCountsByBot,
                                voiceAutoSend = state.voiceAutoSend,
                                backgroundNotifyMode = state.backgroundNotifyMode,
                                voiceLanguage = state.voiceLanguage,
                                avatarVersion = state.avatarVersion,
                                configSync = state.configSync,
                                onSelectBot = {},
                                onToggleVoiceAutoSend = {},
                                onCycleBackgroundNotifyMode = {},
                                onCycleVoiceLanguage = {},
                                onClearActiveChat = {},
                                onDismiss = {},
                                isBackgroundPreview = true
                            )
                        } else {
                            ChatThreadScreen(
                                state = state,
                                onLaunchVoice = { onLaunchVoice(state.selectedGroupTarget) },
                                onOpenBotSwitcher = onOpenBotSwitcher,
                                onOpenKeyboardSheet = onOpenKeyboardSheet,
                                onOpenGroupTargetPicker = onOpenGroupTargetPicker,
                                onRetryMessage = onRetryMessage,
                                onTriggerAction = onTriggerAction,
                                onOpenImage = onOpenImage
                            )
                        }
                    }

                    SwipeLayer.VOICE_CONFIRM -> {
                        if (isBackground) {
                            ChatThreadScreen(
                                state = state,
                                onLaunchVoice = { onLaunchVoice(state.selectedGroupTarget) },
                                onOpenBotSwitcher = onOpenBotSwitcher,
                                onOpenKeyboardSheet = onOpenKeyboardSheet,
                                onOpenGroupTargetPicker = onOpenGroupTargetPicker,
                                onRetryMessage = onRetryMessage,
                                onTriggerAction = onTriggerAction,
                                onOpenImage = onOpenImage
                            )
                        } else {
                            val pendingText = state.pendingVoiceConfirmText.orEmpty()
                            val activeConfirmTarget = extractLeadingGroupMention(pendingText, state.activeBot)
                                ?: state.selectedGroupTarget
                            VoiceConfirmOverlay(
                                bot = state.activeBot,
                                recognizedText = pendingText,
                                selectedGroupTarget = activeConfirmTarget,
                                onCycleGroupTarget = onCyclePendingVoiceTarget,
                                onConfirm = onConfirmPendingVoice,
                                onCancel = onCancelPendingVoice
                            )
                        }
                    }

                    SwipeLayer.KEYBOARD -> {
                        if (isBackground) {
                            ChatThreadScreen(
                                state = state,
                                onLaunchVoice = { onLaunchVoice(state.selectedGroupTarget) },
                                onOpenBotSwitcher = onOpenBotSwitcher,
                                onOpenKeyboardSheet = onOpenKeyboardSheet,
                                onOpenGroupTargetPicker = onOpenGroupTargetPicker,
                                onRetryMessage = onRetryMessage,
                                onTriggerAction = onTriggerAction,
                                onOpenImage = onOpenImage
                            )
                        } else {
                            KeyboardInputSheet(
                                bot = state.activeBot,
                                initialSelectedMention = state.selectedGroupTarget,
                                onSelectGroupTarget = onSyncGroupTarget,
                                onQuickReply = onQuickReply,
                                onOpenSystemKeyboard = onLaunchSystemKeyboard,
                                onOpenVoiceWithMention = onLaunchVoice,
                                onDismiss = onDismissSheet
                            )
                        }
                    }

                    SwipeLayer.GROUP_TARGET_PICKER -> {
                        if (isBackground) {
                            ChatThreadScreen(
                                state = state,
                                onLaunchVoice = { onLaunchVoice(state.selectedGroupTarget) },
                                onOpenBotSwitcher = onOpenBotSwitcher,
                                onOpenKeyboardSheet = onOpenKeyboardSheet,
                                onOpenGroupTargetPicker = onOpenGroupTargetPicker,
                                onRetryMessage = onRetryMessage,
                                onTriggerAction = onTriggerAction,
                                onOpenImage = onOpenImage
                            )
                        } else {
                            GroupMemberPickerSheet(
                                bot = state.activeBot,
                                selectedTarget = state.selectedGroupTarget,
                                onSelectTarget = onSelectGroupTarget,
                                onDismiss = onDismissSheet
                            )
                        }
                    }

                    SwipeLayer.BOT_SWITCHER -> {
                        if (isBackground) {
                            Box(
                                modifier = Modifier
                                    .fillMaxSize()
                                    .background(OrcaColors.PureBlack)
                            )
                        } else {
                            BotSwitcherSheet(
                                bots = state.config.bots,
                                activeBot = state.activeBot,
                                messageCounts = state.messageCounts,
                                unreadCountsByBot = state.unreadCountsByBot,
                                voiceAutoSend = state.voiceAutoSend,
                                backgroundNotifyMode = state.backgroundNotifyMode,
                                voiceLanguage = state.voiceLanguage,
                                avatarVersion = state.avatarVersion,
                                configSync = state.configSync,
                                onSelectBot = onSelectBot,
                                onToggleVoiceAutoSend = onToggleVoiceAutoSend,
                                onCycleBackgroundNotifyMode = onCycleBackgroundNotifyMode,
                                onCycleVoiceLanguage = onCycleVoiceLanguage,
                                onClearActiveChat = onClearActiveChat,
                                onDismiss = onDismissSheet,
                                onOpenStatusAutomations = onOpenStatusAutomations,
                                onSyncConfig = onSyncConfig
                            )
                        }
                    }

                    SwipeLayer.STATUS_AUTOMATIONS -> {
                        if (isBackground) {
                            // Swipe-back from this sheet lands on the bot switcher,
                            // so reveal exactly that screen as the background.
                            BotSwitcherSheet(
                                bots = state.config.bots,
                                activeBot = state.activeBot,
                                messageCounts = state.messageCounts,
                                unreadCountsByBot = state.unreadCountsByBot,
                                voiceAutoSend = state.voiceAutoSend,
                                backgroundNotifyMode = state.backgroundNotifyMode,
                                voiceLanguage = state.voiceLanguage,
                                avatarVersion = state.avatarVersion,
                                configSync = state.configSync,
                                onSelectBot = {},
                                onToggleVoiceAutoSend = {},
                                onCycleBackgroundNotifyMode = {},
                                onCycleVoiceLanguage = {},
                                onClearActiveChat = {},
                                onDismiss = {},
                                isBackgroundPreview = true
                            )
                        } else {
                            StatusAutomationsSheet(
                                bot = state.activeBot,
                                statusState = state.bridgeStatus,
                                onRefresh = onRefreshBridgeStatus,
                                onTriggerAutomation = onTriggerAutomation,
                                onDismiss = onDismissSheet
                            )
                        }
                    }
                }
            }
        }

        // Fullscreen attachment viewer overlays every layer; its own
        // SwipeToDismissBox consumes swipe-back while it is showing.
        val openViewerUrl = viewerImageUrl
        if (openViewerUrl != null) {
            FullscreenImageViewer(
                imageUrl = openViewerUrl,
                attachmentName = viewerImageName,
                ntfyBaseUrl = state.config.ntfyBaseUrl,
                ntfyToken = state.config.ntfyToken,
                onDismiss = dismissViewer
            )
        }
    }
}

@Composable
private fun ChatThreadScreen(
    state: ChatUiState,
    onLaunchVoice: () -> Unit,
    onOpenBotSwitcher: () -> Unit,
    onOpenKeyboardSheet: () -> Unit,
    onOpenGroupTargetPicker: () -> Unit,
    onRetryMessage: (String) -> Unit,
    onTriggerAction: (String, ChatAction) -> Unit,
    onOpenImage: (String, String?) -> Unit
) {
    val showThinking = state.isSending || state.isAwaitingReply
    val showGroupTargetChip = state.activeBot.isGroup && state.selectedGroupTarget != null

    // Park the list on the newest item from the very first frame: remounting the
    // thread (returning from the bot switcher / keyboard / voice-confirm layers)
    // used to start at index 0 and visibly animate down to the bottom.
    val listState = rememberScalingLazyListState(
        initialCenterItemIndex = initialThreadBottomIndex(
            messageCount = state.messages.size,
            showThinking = showThinking
        )
    )
    val focusRequester = remember { FocusRequester() }
    val animationsEnabled = rememberAnimationsEnabled()

    // Ids of messages already seen in this bot thread. Initialized synchronously
    // with the current history on first composition for the bot, so existing
    // messages never animate while an empty thread starts with an empty set (its
    // first message DOES animate). Updated after each composition — a plain
    // MutableSet, so these writes never trigger recomposition.
    val knownMessageIds = remember(state.activeBotId) {
        state.messages.mapTo(mutableSetOf()) { it.id }
    }
    LaunchedEffect(state.activeBotId, state.messages) {
        knownMessageIds.addAll(state.messages.map { it.id })
    }

    val hasOverlay = state.activeSheet != ActiveSheet.NONE || state.pendingVoiceConfirmText != null
    val showFeed = state.messages.isNotEmpty() || showThinking

    // Lag the thinking-indicator removal so its exit animation can play; the single
    // Animatable drives both entrance (0->1) and exit (1->0) via graphicsLayer.
    var thinkingVisible by remember { mutableStateOf(showThinking) }
    val thinkingAnimation = remember { Animatable(if (showThinking) 0f else 1f) }
    LaunchedEffect(showThinking, animationsEnabled) {
        if (showThinking) {
            if (animationsEnabled) {
                thinkingAnimation.snapTo(0f)
                thinkingVisible = true
                thinkingAnimation.animateTo(1f, tween(durationMillis = 180))
            } else {
                thinkingAnimation.snapTo(1f)
                thinkingVisible = true
            }
        } else if (thinkingVisible) {
            if (animationsEnabled) {
                thinkingAnimation.animateTo(0f, tween(durationMillis = 140))
            } else {
                thinkingAnimation.snapTo(0f)
            }
            thinkingVisible = false
        }
    }

    LaunchedEffect(hasOverlay, showFeed) {
        if (!hasOverlay && showFeed) {
            runCatching { focusRequester.requestFocus() }
        }
    }

    // Auto-scroll only when the thread actually changes after mount (new message,
    // thinking indicator toggles, bot switch). The first pass is skipped because
    // the list state already starts at the bottom index above — running it would
    // animate from the top on every remount.
    var isInitialScrollPass by remember { mutableStateOf(true) }
    LaunchedEffect(state.activeBotId, state.messages.size, showThinking) {
        val totalItems = state.messages.size + (if (showThinking) 1 else 0)
        if (isInitialScrollPass) {
            isInitialScrollPass = false
        } else if (totalItems > 0) {
            listState.animateScrollToItem(index = totalItems - 1)
        }
    }

    Scaffold(
        timeText = {
            TimeText(
                timeTextStyle = TimeTextDefaults.timeTextStyle(
                    color = OrcaColors.TextSecondary,
                    fontSize = 11.sp
                )
            )
        },
        positionIndicator = {
            if (state.messages.isNotEmpty()) {
                PositionIndicator(scalingLazyListState = listState)
            }
        },
        modifier = Modifier
            .fillMaxSize()
            .background(OrcaColors.PureBlack)
    ) {
        Box(modifier = Modifier.fillMaxSize()) {
            if (state.messages.isEmpty() && !showThinking) {
                EmptyBotThreadState(
                    bot = state.activeBot,
                    avatarVersion = state.avatarVersion,
                    modifier = Modifier
                        .fillMaxSize()
                        .padding(
                            top = 48.dp,
                            bottom = if (showGroupTargetChip) 84.dp else 58.dp,
                            start = 20.dp,
                            end = 20.dp
                        )
                )
            } else {
                ScalingLazyColumn(
                    state = listState,
                    autoCentering = null,
                    anchorType = ScalingLazyListAnchorType.ItemStart,
                    contentPadding = PaddingValues(
                        top = 66.dp,
                        bottom = if (showGroupTargetChip) 106.dp else 78.dp,
                        start = 16.dp,
                        end = 16.dp
                    ),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                    modifier = Modifier
                        .fillMaxSize()
                        .rotaryScrollable(
                            behavior = RotaryScrollableDefaults.behavior(scrollableState = listState),
                            focusRequester = focusRequester
                        )
                ) {
                    items(items = state.messages, key = { it.id }) { message ->
                        // Wear Compose Foundation's ScalingLazyListItemScope has no
                        // Modifier.animateItem(); use the GPU-only fade+slide entrance
                        // for genuinely new messages instead (no layout thrash).
                        // Captured on the item's very first frame: a new message is
                        // not yet in knownMessageIds (only updated after composition
                        // via LaunchedEffect), so it animates from 0f immediately —
                        // including message #1 in an empty thread. Recycled items are
                        // already known, so scrolling never replays the entrance.
                        val animateEntrance = remember(message.id) { message.id !in knownMessageIds }
                        if (message.sender == MessageSender.USER) {
                            UserBubble(
                                message = message,
                                animateEntrance = animateEntrance,
                                onRetryMessage = onRetryMessage
                            )
                        } else {
                            BotBubble(
                                bot = state.activeBot,
                                message = message,
                                avatarVersion = state.avatarVersion,
                                animateEntrance = animateEntrance,
                                ntfyBaseUrl = state.config.ntfyBaseUrl,
                                ntfyToken = state.config.ntfyToken,
                                onOpenImage = onOpenImage,
                                onTriggerAction = onTriggerAction
                            )
                        }
                    }

                    if (thinkingVisible) {
                        item(key = "thinking_indicator") {
                            ThinkingIndicatorBubble(
                                bot = state.activeBot,
                                avatarVersion = state.avatarVersion,
                                // Infinite pulse only while the app is truly in the
                                // foreground and reduced motion is off.
                                pulseEnabled = animationsEnabled && state.isAppInForeground,
                                entranceAnimation = thinkingAnimation
                            )
                        }
                    }
                }
            }

            // Top gradient fade + clickable Bot Switcher Pill
            Box(
                contentAlignment = Alignment.TopCenter,
                modifier = Modifier
                    .fillMaxWidth()
                    .align(Alignment.TopCenter)
                    .background(TopFadeBrush)
                    .padding(top = 22.dp, bottom = 10.dp)
            ) {
                BotSwitcherPill(
                    bot = state.activeBot,
                    avatarVersion = state.avatarVersion,
                    ntfyState = state.ntfyState,
                    hasUnreadOthers = state.hasUnreadOtherBots,
                    isAppInForeground = state.isAppInForeground,
                    onClick = onOpenBotSwitcher
                )
            }

            // Bottom gradient fade + Voice-First Action Dock
            Box(
                contentAlignment = Alignment.BottomCenter,
                modifier = Modifier
                    .fillMaxWidth()
                    .align(Alignment.BottomCenter)
                    .background(BottomFadeBrush)
                    .padding(
                        top = 12.dp,
                        bottom = if (showGroupTargetChip) 16.dp else 20.dp,
                        start = 20.dp,
                        end = 20.dp
                    )
            ) {
                BottomVoiceActionDock(
                    activeBot = state.activeBot,
                    selectedGroupTarget = if (showGroupTargetChip) state.selectedGroupTarget else null,
                    onOpenGroupTargetPicker = onOpenGroupTargetPicker,
                    onLaunchVoice = onLaunchVoice,
                    onOpenKeyboardSheet = onOpenKeyboardSheet
                )
            }
        }
    }
}

@Composable
private fun BotSwitcherPill(
    bot: BotConfig,
    avatarVersion: Int,
    ntfyState: NtfyConnectionState,
    hasUnreadOthers: Boolean,
    isAppInForeground: Boolean,
    onClick: () -> Unit
) {
    val animationsEnabled = rememberAnimationsEnabled()
    Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp),
        modifier = Modifier
            .clip(CircleShape)
            .background(OrcaColors.CardSurface)
            .border(1.dp, OrcaColors.UserSurface, CircleShape)
            .wearPressClickable(onClick = onClick)
            .padding(start = 5.dp, end = 9.dp, top = 4.dp, bottom = 4.dp)
    ) {
        // Fast crossfade when the active bot changes.
        AnimatedContent(
            targetState = bot,
            transitionSpec = {
                if (animationsEnabled) {
                    fadeIn(tween(160)) togetherWith fadeOut(tween(160))
                } else {
                    EnterTransition.None togetherWith ExitTransition.None
                }
            },
            label = "botSwitcherPill"
        ) { targetBot ->
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                BotAvatar(
                    bot = targetBot,
                    size = 20.dp,
                    avatarVersion = avatarVersion
                )
                Text(
                    text = targetBot.name,
                    color = OrcaColors.TextPrimary,
                    fontSize = 12.sp,
                    fontWeight = FontWeight.SemiBold,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.widthIn(max = if (targetBot.isGroup) 76.dp else 88.dp)
                )
                if (targetBot.isGroup && targetBot.members.isNotEmpty()) {
                    Box(
                        contentAlignment = Alignment.Center,
                        modifier = Modifier
                            .clip(CircleShape)
                            .background(OrcaColors.UserSurface)
                            .padding(horizontal = 4.dp, vertical = 1.dp)
                    ) {
                        Text(
                            text = targetBot.members.size.toString(),
                            color = OrcaColors.TextSecondary,
                            fontSize = 9.sp,
                            fontWeight = FontWeight.SemiBold,
                            maxLines = 1
                        )
                    }
                }
            }
        }
        NtfyStatusDot(
            ntfyState = ntfyState,
            pulseEnabled = animationsEnabled && isAppInForeground
        )
        AnimatedVisibility(
            visible = hasUnreadOthers,
            enter = fadeIn(tween(160)) + scaleIn(tween(160)),
            exit = fadeOut(tween(120)) + scaleOut(tween(120)),
            label = "unreadDot"
        ) {
            Box(
                modifier = Modifier
                    .size(6.dp)
                    .clip(CircleShape)
                    .background(OrcaColors.DefaultAccent)
            )
        }
        Icon(
            painter = painterResource(id = R.drawable.ic_chevron_down),
            contentDescription = "Ganti bot",
            tint = OrcaColors.TextSecondary,
            modifier = Modifier.size(14.dp)
        )
    }
}

/**
 * Live ntfy connection indicator:
 * - CONNECTED -> crisp steady emerald dot
 * - CONNECTING / RECONNECTING -> subtle amber pulse (graphicsLayer alpha only, and
 *   only while the app is in the foreground with reduced motion off)
 * - DISABLED -> hidden smoothly via AnimatedVisibility
 */
@Composable
private fun NtfyStatusDot(
    ntfyState: NtfyConnectionState,
    pulseEnabled: Boolean
) {
    AnimatedVisibility(
        visible = ntfyState != NtfyConnectionState.DISABLED,
        enter = fadeIn(tween(160)),
        exit = fadeOut(tween(160)),
        label = "ntfyStatusDot"
    ) {
        val color = when (ntfyState) {
            NtfyConnectionState.CONNECTED -> OrcaColors.LiveGreen
            NtfyConnectionState.CONNECTING,
            NtfyConnectionState.RECONNECTING -> OrcaColors.LiveAmber
            NtfyConnectionState.DISABLED -> OrcaColors.TextMuted
        }
        if (pulseEnabled && ntfyState != NtfyConnectionState.CONNECTED) {
            val transition = rememberInfiniteTransition(label = "ntfyStatusPulse")
            val pulse = transition.animateFloat(
                initialValue = 0.35f,
                targetValue = 1f,
                animationSpec = infiniteRepeatable(
                    animation = tween(durationMillis = 900),
                    repeatMode = RepeatMode.Reverse
                ),
                label = "ntfyStatusPulse"
            )
            Box(
                modifier = Modifier
                    .size(5.dp)
                    .graphicsLayer { alpha = pulse.value }
                    .clip(CircleShape)
                    .background(color)
            )
        } else {
            Box(
                modifier = Modifier
                    .size(5.dp)
                    .clip(CircleShape)
                    .background(color)
            )
        }
    }
}

@Composable
private fun EmptyBotThreadState(
    bot: BotConfig,
    avatarVersion: Int,
    modifier: Modifier = Modifier
) {
    Column(
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center,
        modifier = modifier
    ) {
        BotAvatar(
            bot = bot,
            size = 40.dp,
            avatarVersion = avatarVersion
        )
        Spacer(modifier = Modifier.height(8.dp))
        Text(
            text = bot.name,
            color = OrcaColors.TextPrimary,
            fontSize = 14.sp,
            fontWeight = FontWeight.SemiBold,
            maxLines = 1
        )
        val subtitle = if (bot.isGroup) {
            groupMembersSubtitle(bot).ifBlank { bot.host }
        } else {
            bot.host
        }
        if (subtitle.isNotBlank()) {
            Text(
                text = subtitle,
                color = OrcaColors.TextMuted,
                fontSize = 10.sp,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
        }
        Spacer(modifier = Modifier.height(6.dp))
        Text(
            text = "Ketuk Bicara untuk mulai",
            color = OrcaColors.TextSecondary,
            fontSize = 11.sp,
            textAlign = TextAlign.Center
        )
    }
}

@Composable
private fun UserBubble(
    message: ChatMessage,
    animateEntrance: Boolean,
    onRetryMessage: (String) -> Unit
) {
    val entranceModifier = rememberEntranceModifier(animateEntrance)
    val isFailed = message.status == SendStatus.FAILED
    val borderColor = if (isFailed) OrcaColors.ErrorRed.copy(alpha = 0.75f) else OrcaColors.SubtleBorder

    Box(
        contentAlignment = Alignment.CenterEnd,
        modifier = Modifier
            .fillMaxWidth()
            .then(entranceModifier)
    ) {
        Column(
            horizontalAlignment = Alignment.End,
            modifier = Modifier
                .widthIn(max = 168.dp)
                .clip(UserBubbleShape)
                .background(OrcaColors.UserSurface)
                .border(1.dp, borderColor, UserBubbleShape)
                .wearPressClickable(
                    onClick = { onRetryMessage(message.id) },
                    enabled = isFailed
                )
                .padding(horizontal = 11.dp, vertical = 8.dp)
        ) {
            Text(
                text = message.text,
                color = OrcaColors.TextPrimary,
                fontSize = 12.5.sp,
                lineHeight = 16.sp
            )

            when (message.status) {
                SendStatus.SENDING -> {
                    Spacer(modifier = Modifier.height(3.dp))
                    Text(
                        text = "Mengirim…",
                        color = OrcaColors.TextSecondary,
                        fontSize = 9.sp
                    )
                }

                SendStatus.FAILED -> {
                    Spacer(modifier = Modifier.height(4.dp))
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(3.dp)
                    ) {
                        Icon(
                            painter = painterResource(id = R.drawable.ic_refresh),
                            contentDescription = "Coba lagi",
                            tint = OrcaColors.ErrorRed,
                            modifier = Modifier.size(11.dp)
                        )
                        Text(
                            text = if (message.errorReason != null) {
                                "Gagal (${message.errorReason}) • Ketuk coba lagi"
                            } else {
                                "Gagal • Ketuk coba lagi"
                            },
                            color = OrcaColors.ErrorRed,
                            fontSize = 9.sp,
                            fontWeight = FontWeight.Medium
                        )
                    }
                }

                SendStatus.SENT -> Unit
            }
        }
    }
}

@Composable
private fun BotBubble(
    bot: BotConfig,
    message: ChatMessage,
    avatarVersion: Int,
    animateEntrance: Boolean,
    ntfyBaseUrl: String,
    ntfyToken: String,
    onOpenImage: (String, String?) -> Unit,
    onTriggerAction: (String, ChatAction) -> Unit
) {
    val entranceModifier = rememberEntranceModifier(animateEntrance)
    val groupSpeaker = if (bot.isGroup) message.senderName?.trim()?.ifBlank { null } else null
    val accent = remember(bot.accentHex, bot.members, groupSpeaker) {
        if (groupSpeaker != null) {
            resolveMemberAccentColor(bot, groupSpeaker)
        } else {
            parseHexColor(bot.accentHex)
        }
    }
    val bubbleBorderColor = if (groupSpeaker != null) {
        accent.copy(alpha = 0.30f)
    } else {
        OrcaColors.BotBorder
    }
    val imageUrl = message.imageUrl
    val hasText = message.text.isNotBlank()
    // Parsed once per message text and remembered across recompositions, so
    // scrolling never re-runs the markdown parser.
    val parsedText = remember(message.text) { parseWatchMarkdown(message.text) }

    Box(
        contentAlignment = Alignment.CenterStart,
        modifier = Modifier
            .fillMaxWidth()
            .then(entranceModifier)
    ) {
        Column(
            modifier = Modifier
                .widthIn(max = 176.dp)
                .clip(BotBubbleShape)
                .background(OrcaColors.BotSurface)
                .border(1.dp, bubbleBorderColor, BotBubbleShape)
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(5.dp),
                modifier = Modifier.padding(start = 11.dp, end = 11.dp, top = 8.dp)
            ) {
                if (groupSpeaker != null) {
                    Box(
                        contentAlignment = Alignment.Center,
                        modifier = Modifier
                            .size(15.dp)
                            .clip(CircleShape)
                            .background(accent.copy(alpha = 0.22f))
                            .border(0.8.dp, accent.copy(alpha = 0.55f), CircleShape)
                    ) {
                        Text(
                            text = groupSpeaker.first().uppercaseChar().toString(),
                            color = accent,
                            fontSize = 8.5.sp,
                            fontWeight = FontWeight.Bold
                        )
                    }
                    Text(
                        text = groupSpeaker,
                        color = accent,
                        fontSize = 10.5.sp,
                        fontWeight = FontWeight.SemiBold,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f)
                    )
                } else {
                    BotAvatar(
                        bot = bot,
                        size = 15.dp,
                        avatarVersion = avatarVersion,
                        showBorder = false
                    )
                    Text(
                        text = bot.name,
                        color = OrcaColors.TextSecondary,
                        fontSize = 10.sp,
                        fontWeight = FontWeight.Medium,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f)
                    )
                }
                Box(
                    modifier = Modifier
                        .size(4.dp)
                        .clip(CircleShape)
                        .background(accent.copy(alpha = 0.85f))
                )
            }

            if (imageUrl != null) {
                Spacer(modifier = Modifier.height(6.dp))
                // Full bubble-width thumbnail; tapping opens the fullscreen viewer.
                AttachmentImagePreview(
                    imageUrl = imageUrl,
                    attachmentName = message.attachmentName,
                    ntfyBaseUrl = ntfyBaseUrl,
                    ntfyToken = ntfyToken,
                    onClick = { onOpenImage(imageUrl, message.attachmentName) },
                    modifier = Modifier.fillMaxWidth()
                )
            }

            if (hasText) {
                Text(
                    text = parsedText,
                    color = OrcaColors.TextPrimary,
                    fontSize = 12.5.sp,
                    lineHeight = 16.5.sp,
                    modifier = Modifier.padding(
                        start = 11.dp,
                        end = 11.dp,
                        top = if (imageUrl != null) 6.dp else 4.dp,
                        bottom = 8.dp
                    )
                )
            } else if (imageUrl != null) {
                Spacer(modifier = Modifier.height(8.dp))
            }

            if (message.actions.isNotEmpty()) {
                Spacer(modifier = Modifier.height(6.dp))
                if (message.resolvedActionId == null) {
                    // Unresolved: tappable pure-black AMOLED pills, stacked so they
                    // always fit the bubble width (bubble caps at 176.dp, padding
                    // keeps the pills under 168.dp).
                    Column(
                        verticalArrangement = Arrangement.spacedBy(5.dp),
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(start = 11.dp, end = 11.dp, bottom = 9.dp)
                    ) {
                        message.actions.forEach { action ->
                            MessageActionPill(
                                action = action,
                                onClick = { onTriggerAction(message.id, action) }
                            )
                        }
                    }
                } else {
                    // Resolved: crisp non-interactive confirmation of the chosen action.
                    val resolvedLabel = message.actions
                        .firstOrNull { it.id == message.resolvedActionId }
                        ?.label
                        ?: message.resolvedActionId.orEmpty()
                    Box(
                        contentAlignment = Alignment.Center,
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(start = 11.dp, end = 11.dp, bottom = 9.dp)
                            .clip(ActionPillShape)
                            .background(OrcaColors.CardSurface)
                            .border(1.dp, OrcaColors.SubtleBorder, ActionPillShape)
                            .padding(horizontal = 10.dp, vertical = 6.dp)
                    ) {
                        Text(
                            text = "✓ $resolvedLabel",
                            color = OrcaColors.TextMuted,
                            fontSize = 11.sp,
                            fontWeight = FontWeight.Medium,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                }
            }
        }
    }
}

/**
 * Compact action pill inside a bot bubble. PRIMARY inverts to white-on-black,
 * DANGER gets an error-red border/text on a dark surface, DEFAULT is a subtle
 * dark pill with white text.
 */
@Composable
private fun MessageActionPill(
    action: ChatAction,
    onClick: () -> Unit
) {
    val background: Color
    val border: Color
    val textColor: Color
    when (action.style) {
        ActionStyle.PRIMARY -> {
            background = OrcaColors.PrimaryWhite
            border = OrcaColors.PrimaryWhite
            textColor = OrcaColors.PureBlack
        }

        ActionStyle.DANGER -> {
            background = OrcaColors.CardSurface
            border = OrcaColors.ErrorRed
            textColor = OrcaColors.ErrorRed
        }

        ActionStyle.DEFAULT -> {
            background = OrcaColors.SecondaryButtonSurface
            border = OrcaColors.SubtleBorder
            textColor = OrcaColors.TextPrimary
        }
    }
    Box(
        contentAlignment = Alignment.Center,
        modifier = Modifier
            .fillMaxWidth()
            .clip(ActionPillShape)
            .background(background)
            .border(1.dp, border, ActionPillShape)
            .wearPressClickable(onClick = onClick)
            .padding(horizontal = 10.dp, vertical = 6.dp)
    ) {
        Text(
            text = action.label,
            color = textColor,
            fontSize = 11.sp,
            fontWeight = FontWeight.SemiBold,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis
        )
    }
}

@Composable
private fun ThinkingIndicatorBubble(
    bot: BotConfig,
    avatarVersion: Int,
    pulseEnabled: Boolean,
    entranceAnimation: Animatable<Float, AnimationVector1D>
) {
    Box(
        contentAlignment = Alignment.CenterStart,
        modifier = Modifier
            .fillMaxWidth()
            .graphicsLayer {
                // Read in the draw phase: entrance frames never recompose the bubble.
                alpha = entranceAnimation.value
                translationY = (1f - entranceAnimation.value) * 14.dp.toPx()
            }
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp),
            modifier = Modifier
                .clip(CircleShape)
                .background(OrcaColors.BotSurface)
                .border(1.dp, OrcaColors.BotBorder, CircleShape)
                .padding(horizontal = 10.dp, vertical = 7.dp)
        ) {
            BotAvatar(
                bot = bot,
                size = 15.dp,
                avatarVersion = avatarVersion,
                showBorder = false
            )
            ThinkingDots(pulseEnabled = pulseEnabled)
        }
    }
}

@Composable
private fun ThinkingDots(pulseEnabled: Boolean) {
    if (pulseEnabled) {
        val infiniteTransition = rememberInfiniteTransition(label = "thinking")
        val dot1 = infiniteTransition.animateFloat(
            initialValue = 0.25f,
            targetValue = 1f,
            animationSpec = infiniteRepeatable(
                animation = tween(durationMillis = 500, delayMillis = 0),
                repeatMode = RepeatMode.Reverse
            ),
            label = "dot1"
        )
        val dot2 = infiniteTransition.animateFloat(
            initialValue = 0.25f,
            targetValue = 1f,
            animationSpec = infiniteRepeatable(
                animation = tween(durationMillis = 500, delayMillis = 150),
                repeatMode = RepeatMode.Reverse
            ),
            label = "dot2"
        )
        val dot3 = infiniteTransition.animateFloat(
            initialValue = 0.25f,
            targetValue = 1f,
            animationSpec = infiniteRepeatable(
                animation = tween(durationMillis = 500, delayMillis = 300),
                repeatMode = RepeatMode.Reverse
            ),
            label = "dot3"
        )
        Row(horizontalArrangement = Arrangement.spacedBy(3.dp)) {
            PulsingThinkingDot(dot1)
            PulsingThinkingDot(dot2)
            PulsingThinkingDot(dot3)
        }
    } else {
        // Reduced motion or app backgrounded: static dots, no infinite transition.
        Row(horizontalArrangement = Arrangement.spacedBy(3.dp)) {
            repeat(3) {
                Box(
                    modifier = Modifier
                        .size(5.dp)
                        .clip(CircleShape)
                        .background(OrcaColors.TextPrimary.copy(alpha = 0.85f))
                )
            }
        }
    }
}

@Composable
private fun PulsingThinkingDot(alphaState: State<Float>) {
    Box(
        modifier = Modifier
            .size(5.dp)
            // graphicsLayer alpha is a compositor property and the state is read in
            // the draw phase — the bubble layout never recomposes on animation frames.
            .graphicsLayer { alpha = alphaState.value }
            .clip(CircleShape)
            .background(OrcaColors.TextPrimary)
    )
}

@Composable
private fun GroupTargetChip(
    bot: BotConfig,
    targetToken: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier
) {
    val isAll = targetToken.equals("@all", ignoreCase = true)
    val accent = remember(bot.members, targetToken, isAll) {
        if (isAll) {
            OrcaColors.PrimaryWhite
        } else {
            resolveMemberAccentColor(bot, targetToken.removePrefix("@"))
        }
    }
    val label = remember(targetToken) { formatGroupTargetChipLabel(targetToken) }
    Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(5.dp),
        modifier = modifier
            .clip(CircleShape)
            .background(OrcaColors.CardSurface)
            .border(1.dp, accent.copy(alpha = 0.55f), CircleShape)
            .wearPressClickable(onClick = onClick)
            .padding(start = 8.dp, end = 7.dp, top = 3.dp, bottom = 3.dp)
    ) {
        Box(
            modifier = Modifier
                .size(5.dp)
                .clip(CircleShape)
                .background(accent)
        )
        Text(
            text = label,
            color = if (isAll) OrcaColors.TextPrimary else accent,
            fontSize = 10.5.sp,
            fontWeight = FontWeight.SemiBold,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.widthIn(max = 96.dp)
        )
        Icon(
            painter = painterResource(id = R.drawable.ic_chevron_down),
            contentDescription = "Pilih target grup",
            tint = OrcaColors.TextSecondary,
            modifier = Modifier.size(11.dp)
        )
    }
}

@Composable
private fun GroupMemberPickerSheet(
    bot: BotConfig,
    selectedTarget: String?,
    onSelectTarget: (String) -> Unit,
    onDismiss: () -> Unit
) {
    val listState = rememberScalingLazyListState(initialCenterItemIndex = 0)
    val focusRequester = remember { FocusRequester() }
    val options = remember(bot.isGroup, bot.members) { buildGroupMentionOptions(bot) }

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
            item(key = "header") {
                Column(
                    horizontalAlignment = Alignment.CenterHorizontally,
                    modifier = Modifier.padding(bottom = 2.dp)
                ) {
                    Text(
                        text = "Kirim ke siapa?",
                        color = OrcaColors.TextPrimary,
                        fontSize = 13.sp,
                        fontWeight = FontWeight.SemiBold,
                        maxLines = 1
                    )
                    Text(
                        text = bot.name,
                        color = OrcaColors.TextMuted,
                        fontSize = 10.sp,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
            }

            items(items = options, key = { it.token }) { option ->
                val isAll = option.token.equals("@all", ignoreCase = true)
                val isSelected = selectedTarget.equals(option.token, ignoreCase = true)
                val displayName = if (isAll) "Semua" else option.token.removePrefix("@")
                val subtitle = if (isAll) "@all · semua anggota" else option.token
                val accent = remember(option.accentHex, option.token, bot.members, isAll) {
                    if (isAll) {
                        OrcaColors.PrimaryWhite
                    } else if (!option.accentHex.isNullOrBlank()) {
                        parseHexColor(option.accentHex)
                    } else {
                        resolveMemberAccentColor(bot, option.token.removePrefix("@"))
                    }
                }
                val bgColor = if (isSelected) {
                    OrcaColors.SecondaryButtonSurface
                } else {
                    OrcaColors.CardSurface
                }
                val borderColor = if (isSelected) {
                    accent.copy(alpha = 0.85f)
                } else {
                    OrcaColors.BotBorder
                }

                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(GroupTargetRowShape)
                        .background(bgColor)
                        .border(1.dp, borderColor, GroupTargetRowShape)
                        .wearPressClickable(onClick = { onSelectTarget(option.token) })
                        .padding(horizontal = 10.dp, vertical = 9.dp)
                ) {
                    Box(
                        contentAlignment = Alignment.Center,
                        modifier = Modifier
                            .size(26.dp)
                            .clip(CircleShape)
                            .background(accent.copy(alpha = if (isAll) 0.16f else 0.22f))
                            .border(1.dp, accent.copy(alpha = 0.6f), CircleShape)
                    ) {
                        Text(
                            text = if (isAll) "@" else displayName.first().uppercaseChar().toString(),
                            color = accent,
                            fontSize = 11.sp,
                            fontWeight = FontWeight.Bold
                        )
                    }
                    Spacer(modifier = Modifier.width(8.dp))
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = displayName,
                            color = OrcaColors.TextPrimary,
                            fontSize = 13.sp,
                            fontWeight = FontWeight.SemiBold,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                        Text(
                            text = subtitle,
                            color = OrcaColors.TextSecondary,
                            fontSize = 10.sp,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                    if (isSelected) {
                        Spacer(modifier = Modifier.width(6.dp))
                        Icon(
                            painter = painterResource(id = R.drawable.ic_check),
                            contentDescription = "Terpilih",
                            tint = accent,
                            modifier = Modifier.size(16.dp)
                        )
                    }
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

@Composable
private fun BottomVoiceActionDock(
    activeBot: BotConfig,
    selectedGroupTarget: String?,
    onOpenGroupTargetPicker: () -> Unit,
    onLaunchVoice: () -> Unit,
    onOpenKeyboardSheet: () -> Unit
) {
    Column(
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(5.dp)
    ) {
        if (selectedGroupTarget != null) {
            GroupTargetChip(
                bot = activeBot,
                targetToken = selectedGroupTarget,
                onClick = onOpenGroupTargetPicker
            )
        }
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            // Primary dominant white voice pill
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.Center,
                modifier = Modifier
                    .height(38.dp)
                    .clip(CircleShape)
                    .background(OrcaColors.PrimaryWhite)
                    .wearPressClickable(onClick = onLaunchVoice)
                    .padding(horizontal = 16.dp)
            ) {
                Icon(
                    painter = painterResource(id = R.drawable.ic_mic),
                    contentDescription = "Bicara",
                    tint = OrcaColors.PureBlack,
                    modifier = Modifier.size(17.dp)
                )
                Spacer(modifier = Modifier.width(5.dp))
                Text(
                    text = "Bicara",
                    color = OrcaColors.PureBlack,
                    fontSize = 13.sp,
                    fontWeight = FontWeight.Bold,
                    maxLines = 1
                )
            }

            // Secondary compact dark circular keyboard button
            Box(
                contentAlignment = Alignment.Center,
                modifier = Modifier
                    .size(38.dp)
                    .clip(CircleShape)
                    .background(OrcaColors.SecondaryButtonSurface)
                    .border(1.dp, OrcaColors.SubtleBorder, CircleShape)
                    .wearPressClickable(onClick = onOpenKeyboardSheet)
            ) {
                Icon(
                    painter = painterResource(id = R.drawable.ic_keyboard),
                    contentDescription = "Keyboard & balasan cepat",
                    tint = OrcaColors.TextPrimary,
                    modifier = Modifier.size(18.dp)
                )
            }
        }
    }
}

@Composable
private fun VoiceConfirmOverlay(
    bot: BotConfig,
    recognizedText: String,
    selectedGroupTarget: String?,
    onCycleGroupTarget: () -> Unit,
    onConfirm: () -> Unit,
    onCancel: () -> Unit
) {
    val animationsEnabled = rememberAnimationsEnabled()
    val entrance = remember { Animatable(if (animationsEnabled) 0f else 1f) }
    LaunchedEffect(animationsEnabled) {
        if (animationsEnabled) {
            entrance.animateTo(1f, tween(durationMillis = 180))
        } else {
            entrance.snapTo(1f)
        }
    }

    // The dim background stays static (outside the graphicsLayer) so the 0.94->1
    // scale entrance never reveals screen edges; SwipeToDismissBox is untouched.
    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(OrcaColors.PureBlack.copy(alpha = 0.97f))
    ) {
        Column(
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.Center,
            modifier = Modifier
                .fillMaxSize()
                .graphicsLayer {
                    alpha = entrance.value
                    val scale = 0.94f + 0.06f * entrance.value
                    scaleX = scale
                    scaleY = scale
                }
                .padding(horizontal = 22.dp, vertical = 20.dp)
        ) {
            Text(
                text = "Kirim ke ${bot.name}?",
                color = OrcaColors.TextSecondary,
                fontSize = 11.sp,
                fontWeight = FontWeight.Medium
            )
            if (bot.isGroup && selectedGroupTarget != null) {
                Spacer(modifier = Modifier.height(5.dp))
                GroupTargetChip(
                    bot = bot,
                    targetToken = selectedGroupTarget,
                    onClick = onCycleGroupTarget
                )
            }
            Spacer(modifier = Modifier.height(8.dp))
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(VoiceConfirmCardShape)
                    .background(OrcaColors.CardSurface)
                    .border(1.dp, OrcaColors.SubtleBorder, VoiceConfirmCardShape)
                    .padding(horizontal = 12.dp, vertical = 10.dp)
            ) {
                Text(
                    text = recognizedText,
                    color = OrcaColors.TextPrimary,
                    fontSize = 13.sp,
                    lineHeight = 17.sp,
                    maxLines = 4,
                    overflow = TextOverflow.Ellipsis,
                    textAlign = TextAlign.Center,
                    modifier = Modifier.fillMaxWidth()
                )
            }
            Spacer(modifier = Modifier.height(14.dp))
            Row(
                horizontalArrangement = Arrangement.spacedBy(12.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Box(
                    contentAlignment = Alignment.Center,
                    modifier = Modifier
                        .size(40.dp)
                        .clip(CircleShape)
                        .background(OrcaColors.SecondaryButtonSurface)
                        .border(1.dp, OrcaColors.SubtleBorder, CircleShape)
                        .wearPressClickable(onClick = onCancel)
                ) {
                    Icon(
                        painter = painterResource(id = R.drawable.ic_close),
                        contentDescription = "Batal",
                        tint = OrcaColors.TextPrimary,
                        modifier = Modifier.size(18.dp)
                    )
                }
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.Center,
                    modifier = Modifier
                        .height(40.dp)
                        .clip(CircleShape)
                        .background(OrcaColors.PrimaryWhite)
                        .wearPressClickable(onClick = onConfirm)
                        .padding(horizontal = 16.dp)
                ) {
                    Icon(
                        painter = painterResource(id = R.drawable.ic_check),
                        contentDescription = "Kirim",
                        tint = OrcaColors.PureBlack,
                        modifier = Modifier.size(16.dp)
                    )
                    Spacer(modifier = Modifier.width(4.dp))
                    Text(
                        text = "Kirim",
                        color = OrcaColors.PureBlack,
                        fontSize = 13.sp,
                        fontWeight = FontWeight.Bold
                    )
                }
            }
        }
    }
}
