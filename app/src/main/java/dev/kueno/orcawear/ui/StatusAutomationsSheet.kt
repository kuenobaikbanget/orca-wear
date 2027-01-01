package dev.kueno.orcawear.ui

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.Crossfade
import androidx.compose.animation.EnterTransition
import androidx.compose.animation.ExitTransition
import androidx.compose.animation.core.snap
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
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
import androidx.wear.compose.foundation.lazy.itemsIndexed
import androidx.wear.compose.foundation.lazy.rememberScalingLazyListState
import androidx.wear.compose.foundation.rotary.RotaryScrollableDefaults
import androidx.wear.compose.foundation.rotary.rotaryScrollable
import androidx.wear.compose.material.Icon
import androidx.wear.compose.material.PositionIndicator
import androidx.wear.compose.material.Scaffold
import androidx.wear.compose.material.Text
import dev.kueno.orcawear.model.BotConfig
import dev.kueno.orcawear.model.BridgeStatusUiState
import dev.kueno.orcawear.model.RemoteAgentStatus
import dev.kueno.orcawear.model.RemoteAutomationItem
import dev.kueno.orcawear.model.SyncState
import dev.kueno.orcawear.ui.theme.OrcaColors

// Hoisted immutable shapes (previously allocated on every recomposition).
private val StatusCardShape = RoundedCornerShape(18.dp)
private val StatusPillShape = RoundedCornerShape(14.dp)
private const val STATUS_ENTRANCE_DURATION_MS = 180
private const val STATUS_LABEL_DURATION_MS = 160
private const val STATUS_ERROR_EXIT_DURATION_MS = 140

private data class AgentPillUiState(val label: String, val color: Color)

private data class AutomationPillUiState(
    val label: String,
    val background: Color,
    val textColor: Color
)

/** Maps a raw bridge agent state to its indicator dot / pill color. Pure for unit tests. */
internal fun agentStateColor(state: String): Color = when (state.trim().lowercase()) {
    "working", "running" -> OrcaColors.DefaultAccent
    "waiting", "blocked", "needs-attention" -> OrcaColors.LiveAmber
    "error", "failed" -> OrcaColors.ErrorRed
    "done", "idle" -> OrcaColors.LiveGreen
    else -> OrcaColors.TextMuted
}

/** Maps a raw bridge agent state to its short Indonesian pill label. Pure for unit tests. */
internal fun agentStateLabel(state: String): String = when (state.trim().lowercase()) {
    "working", "running" -> "Kerja"
    "waiting", "blocked", "needs-attention" -> "Menunggu"
    "error", "failed" -> "Error"
    "done", "idle" -> "Selesai"
    else -> state.trim().ifBlank { "Idle" }
}

/** Label for an automation's run pill. Pure for unit tests. */
internal fun automationButtonLabel(
    itemId: String,
    runningAutomationIds: Set<String>,
    lastTriggeredAutomationId: String?
): String = when {
    itemId in runningAutomationIds -> "…"
    itemId == lastTriggeredAutomationId -> "✓ Jalan"
    else -> "Jalankan"
}

@Composable
fun StatusAutomationsSheet(
    bot: BotConfig,
    statusState: BridgeStatusUiState,
    onRefresh: () -> Unit,
    onTriggerAutomation: (String) -> Unit,
    onDismiss: () -> Unit,
    isBackgroundPreview: Boolean = false
) {
    val listState = rememberScalingLazyListState(initialCenterItemIndex = 0)
    val focusRequester = remember { FocusRequester() }

    // Auto-fetch once per open: only when idle (never re-fire while a refresh is
    // running) and never in the non-interactive swipe-reveal preview.
    val initialSyncState = statusState.syncState
    LaunchedEffect(Unit) {
        if (!isBackgroundPreview && initialSyncState == SyncState.IDLE) {
            onRefresh()
        }
    }

    LaunchedEffect(Unit) {
        // Background previews (swipe-to-dismiss reveal) must not steal rotary focus.
        if (!isBackgroundPreview) {
            runCatching { focusRequester.requestFocus() }
        }
    }

    val snapshot = statusState.snapshot
    val errorMessage = statusState.errorMessage
    val isLoading = statusState.syncState == SyncState.LOADING
    val subtitle = snapshot?.host?.ifBlank { bot.name } ?: bot.name
    val gates = snapshot?.pendingGates.orEmpty()
    val agents = snapshot?.agents.orEmpty()
    val automations = snapshot?.automations.orEmpty()
    val animationsEnabled = rememberAnimationsEnabled() && !isBackgroundPreview
    val contentEntranceModifier = rememberEntranceModifier(
        animate = snapshot != null,
        animationsEnabled = animationsEnabled,
        durationMillis = STATUS_ENTRANCE_DURATION_MS
    )
    val gatesEntranceModifier = rememberEntranceModifier(
        animate = gates.isNotEmpty(),
        animationsEnabled = animationsEnabled,
        durationMillis = STATUS_ENTRANCE_DURATION_MS
    )
    var lastErrorMessage by remember { mutableStateOf(errorMessage) }
    LaunchedEffect(errorMessage) {
        if (errorMessage != null) {
            lastErrorMessage = errorMessage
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
                Column {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(bottom = 4.dp)
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = "Status & Otomasi",
                                color = OrcaColors.TextSecondary,
                                fontSize = 12.sp,
                                fontWeight = FontWeight.Medium,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                            Text(
                                text = subtitle,
                                color = OrcaColors.TextMuted,
                                fontSize = 10.sp,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                        }
                        Spacer(modifier = Modifier.width(8.dp))
                        Box(
                            contentAlignment = Alignment.Center,
                            modifier = Modifier
                                .clip(StatusPillShape)
                                .background(
                                    if (isLoading) OrcaColors.SecondaryButtonSurface else OrcaColors.PrimaryWhite
                                )
                                .wearPressClickable(
                                    enabled = !isBackgroundPreview && !isLoading,
                                    onClick = onRefresh
                                )
                                .padding(horizontal = 10.dp, vertical = 6.dp)
                        ) {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Icon(
                                    painter = painterResource(id = R.drawable.ic_refresh),
                                    contentDescription = "Refresh status",
                                    tint = if (isLoading) OrcaColors.TextSecondary else OrcaColors.PureBlack,
                                    modifier = Modifier.size(12.dp)
                                )
                                Spacer(modifier = Modifier.width(4.dp))
                                Crossfade(
                                    targetState = isLoading,
                                    animationSpec = if (animationsEnabled) {
                                        tween(STATUS_LABEL_DURATION_MS)
                                    } else {
                                        snap()
                                    },
                                    label = "refreshLabel"
                                ) { loading ->
                                    Text(
                                        text = if (loading) "Memuat…" else "Refresh",
                                        color = if (loading) {
                                            OrcaColors.TextSecondary
                                        } else {
                                            OrcaColors.PureBlack
                                        },
                                        fontSize = 10.sp,
                                        fontWeight = FontWeight.SemiBold,
                                        maxLines = 1
                                    )
                                }
                            }
                        }
                    }
                    AnimatedVisibility(
                        visible = errorMessage != null,
                        enter = if (animationsEnabled) {
                            fadeIn(tween(STATUS_LABEL_DURATION_MS)) +
                                slideInVertically(tween(STATUS_LABEL_DURATION_MS)) { -it / 8 }
                        } else {
                            EnterTransition.None
                        },
                        exit = if (animationsEnabled) {
                            fadeOut(tween(STATUS_ERROR_EXIT_DURATION_MS))
                        } else {
                            ExitTransition.None
                        },
                        label = "statusErrorBanner"
                    ) {
                        Column {
                            Spacer(modifier = Modifier.height(6.dp))
                            Box(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clip(StatusCardShape)
                                    .background(OrcaColors.CardSurface)
                                    .border(1.dp, OrcaColors.ErrorRed.copy(alpha = 0.5f), StatusCardShape)
                                    .padding(horizontal = 12.dp, vertical = 10.dp)
                            ) {
                                Text(
                                    text = (errorMessage ?: lastErrorMessage).orEmpty(),
                                    color = OrcaColors.ErrorRed,
                                    fontSize = 11.sp,
                                    maxLines = 3,
                                    overflow = TextOverflow.Ellipsis
                                )
                            }
                        }
                    }
                }
            }

            if (gates.isNotEmpty()) {
                item(key = "gates_label") {
                    Text(
                        text = "Butuh Keputusan (${gates.size})",
                        color = OrcaColors.LiveAmber,
                        fontSize = 11.sp,
                        fontWeight = FontWeight.Medium,
                        modifier = gatesEntranceModifier.padding(top = 8.dp, bottom = 2.dp)
                    )
                }
                itemsIndexed(
                    items = gates,
                    key = { index, gate -> "gate_${index}_${gate.id}" }
                ) { _, gate ->
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        modifier = gatesEntranceModifier
                            .fillMaxWidth()
                            .clip(StatusCardShape)
                            .background(OrcaColors.CardSurface)
                            .border(1.dp, OrcaColors.LiveAmber.copy(alpha = 0.35f), StatusCardShape)
                            .padding(horizontal = 12.dp, vertical = 10.dp)
                    ) {
                        Box(
                            modifier = Modifier
                                .size(8.dp)
                                .clip(CircleShape)
                                .background(OrcaColors.LiveAmber)
                        )
                        Spacer(modifier = Modifier.width(8.dp))
                        Text(
                            text = gate.title.ifBlank { gate.id },
                            color = OrcaColors.TextPrimary,
                            fontSize = 11.sp,
                            fontWeight = FontWeight.Medium,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                }
            }

            item(key = "agents_label") {
                Text(
                    text = "Agent Aktif",
                    color = OrcaColors.TextMuted,
                    fontSize = 11.sp,
                    fontWeight = FontWeight.Medium,
                    modifier = Modifier.padding(top = 8.dp, bottom = 2.dp)
                )
            }

            if (snapshot == null && isLoading) {
                item(key = "agents_loading") {
                    Text(
                        text = "Memuat status…",
                        color = OrcaColors.TextMuted,
                        fontSize = 11.sp
                    )
                }
            } else if (snapshot != null && agents.isEmpty()) {
                item(key = "agents_empty") {
                    Text(
                        text = "Tidak ada agent aktif",
                        color = OrcaColors.TextMuted,
                        fontSize = 11.sp
                    )
                }
            } else {
                itemsIndexed(
                    items = agents,
                    key = { index, agent -> "agent_${index}_${agent.id}" }
                ) { _, agent ->
                    AgentStatusCard(
                        agent = agent,
                        modifier = contentEntranceModifier,
                        animationsEnabled = animationsEnabled
                    )
                }
            }

            item(key = "automations_label") {
                Text(
                    text = "Otomasi",
                    color = OrcaColors.TextMuted,
                    fontSize = 11.sp,
                    fontWeight = FontWeight.Medium,
                    modifier = Modifier.padding(top = 8.dp, bottom = 2.dp)
                )
            }

            if (snapshot != null && automations.isEmpty()) {
                item(key = "automations_empty") {
                    Text(
                        text = "Belum ada otomasi",
                        color = OrcaColors.TextMuted,
                        fontSize = 11.sp
                    )
                }
            } else {
                itemsIndexed(
                    items = automations,
                    key = { index, automation -> "auto_${index}_${automation.id}" }
                ) { _, automation ->
                    AutomationCard(
                        item = automation,
                        statusState = statusState,
                        onTrigger = onTriggerAutomation,
                        interactionEnabled = !isBackgroundPreview,
                        modifier = contentEntranceModifier,
                        animationsEnabled = animationsEnabled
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
                        .wearPressClickable(
                            enabled = !isBackgroundPreview,
                            onClick = onDismiss
                        )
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
private fun AgentStatusCard(
    agent: RemoteAgentStatus,
    modifier: Modifier,
    animationsEnabled: Boolean
) {
    val stateColor = agentStateColor(agent.state)
    val stateLabel = agentStateLabel(agent.state)
    val subtitle = agent.summary.ifBlank { agent.workspace }

    Column(
        modifier = modifier
            .fillMaxWidth()
            .clip(StatusCardShape)
            .background(OrcaColors.CardSurface)
            .border(1.dp, OrcaColors.BotBorder, StatusCardShape)
            .padding(horizontal = 12.dp, vertical = 10.dp)
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Box(
                modifier = Modifier
                    .size(8.dp)
                    .clip(CircleShape)
                    .background(stateColor)
            )
            Spacer(modifier = Modifier.width(8.dp))
            Text(
                text = agent.repo.ifBlank { agent.name.ifBlank { agent.id } },
                color = OrcaColors.TextPrimary,
                fontSize = 12.sp,
                fontWeight = FontWeight.Bold,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f)
            )
            Spacer(modifier = Modifier.width(6.dp))
            Crossfade(
                targetState = AgentPillUiState(stateLabel, stateColor),
                animationSpec = if (animationsEnabled) {
                    tween(STATUS_LABEL_DURATION_MS)
                } else {
                    snap()
                },
                label = "agentStatePill"
            ) { pill ->
                Box(
                    contentAlignment = Alignment.Center,
                    modifier = Modifier
                        .clip(StatusPillShape)
                        .background(pill.color.copy(alpha = 0.16f))
                        .padding(horizontal = 7.dp, vertical = 2.dp)
                ) {
                    Text(
                        text = pill.label,
                        color = pill.color,
                        fontSize = 9.sp,
                        fontWeight = FontWeight.SemiBold,
                        maxLines = 1
                    )
                }
            }
        }
        if (subtitle.isNotBlank()) {
            Spacer(modifier = Modifier.height(3.dp))
            Text(
                text = subtitle,
                color = OrcaColors.TextSecondary,
                fontSize = 10.sp,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
        }
    }
}

@Composable
private fun AutomationCard(
    item: RemoteAutomationItem,
    statusState: BridgeStatusUiState,
    onTrigger: (String) -> Unit,
    interactionEnabled: Boolean,
    modifier: Modifier,
    animationsEnabled: Boolean
) {
    val subtitle = listOf(item.schedule, item.lastStatus)
        .filter { it.isNotBlank() }
        .joinToString(" · ")
    val isRunning = item.id in statusState.runningAutomationIds
    val isLastTriggered = item.id == statusState.lastTriggeredAutomationId
    val label = automationButtonLabel(
        itemId = item.id,
        runningAutomationIds = statusState.runningAutomationIds,
        lastTriggeredAutomationId = statusState.lastTriggeredAutomationId
    )
    val pillBackground: Color
    val pillTextColor: Color
    when {
        isRunning -> {
            pillBackground = OrcaColors.UserSurface
            pillTextColor = OrcaColors.TextSecondary
        }
        isLastTriggered -> {
            pillBackground = OrcaColors.LiveGreen.copy(alpha = 0.16f)
            pillTextColor = OrcaColors.LiveGreen
        }
        item.enabled -> {
            pillBackground = OrcaColors.PrimaryWhite
            pillTextColor = OrcaColors.PureBlack
        }
        else -> {
            pillBackground = OrcaColors.UserSurface
            pillTextColor = OrcaColors.TextMuted
        }
    }

    Row(
        verticalAlignment = Alignment.CenterVertically,
        modifier = modifier
            .fillMaxWidth()
            .clip(StatusCardShape)
            .background(OrcaColors.CardSurface)
            .border(1.dp, OrcaColors.BotBorder, StatusCardShape)
            .padding(horizontal = 12.dp, vertical = 10.dp)
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = item.name.ifBlank { item.id },
                color = OrcaColors.TextPrimary,
                fontSize = 12.sp,
                fontWeight = FontWeight.Bold,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
            if (subtitle.isNotEmpty()) {
                Text(
                    text = subtitle,
                    color = OrcaColors.TextSecondary,
                    fontSize = 10.sp,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }
        }
        Spacer(modifier = Modifier.width(6.dp))
        Box(
            contentAlignment = Alignment.Center,
            modifier = Modifier
                .clip(StatusPillShape)
                .wearPressClickable(
                    enabled = interactionEnabled && item.enabled && !isRunning,
                    onClick = { onTrigger(item.id) }
                )
        ) {
            Crossfade(
                targetState = AutomationPillUiState(label, pillBackground, pillTextColor),
                animationSpec = if (animationsEnabled) {
                    tween(STATUS_LABEL_DURATION_MS)
                } else {
                    snap()
                },
                label = "automationRunPill"
            ) { pill ->
                Box(
                    modifier = Modifier
                        .background(pill.background)
                        .padding(horizontal = 10.dp, vertical = 6.dp)
                ) {
                    Text(
                        text = pill.label,
                        color = pill.textColor,
                        fontSize = 10.sp,
                        fontWeight = FontWeight.SemiBold,
                        maxLines = 1
                    )
                }
            }
        }
    }
}
