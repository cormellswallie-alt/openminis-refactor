package com.openminis.app.ui.chat

import androidx.compose.animation.animateContentSize
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.wrapContentWidth
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle

/**
 * [m3-expressive] Unified status deck — the one place where every piece of
 * "what is the agent doing right now" chrome lives, stacked directly above the
 * composer as a column of tonal M3 Expressive cards:
 *
 *  1. running tools (live tool status bar with stop)
 *  2. live task checklist (`update_steps`, collapsible)
 *  3. autonomous goal (`/goal`)
 *  4. plan mode: approve & execute
 *  5. mid-loop steering queue
 *
 * Previously these were scattered over four layers (a banner above the list, an
 * overlay floating over the transcript, and three banners crammed *inside* the
 * composer). Each card keeps its own enter/exit animation; the deck animates its
 * size with the expressive spatial spring so the transcript above re-flows
 * smoothly instead of being overlapped.
 */
@Composable
internal fun ChatStatusDeck(
    viewModel: ChatViewModel,
    isStreaming: Boolean,
    toolBlocksState: androidx.compose.runtime.State<List<AssistantBlock>>,
    onOpenTerminalWithCommand: (String) -> Unit,
    modifier: Modifier = Modifier,
) {
    val activeStepChecklist by viewModel.activeStepChecklist.collectAsStateWithLifecycle()
    val stepChecklistDismissed by viewModel.stepChecklistDismissed.collectAsStateWithLifecycle()
    val activeGoal by viewModel.activeGoal.collectAsStateWithLifecycle()
    val goalHistory by viewModel.goalHistory.collectAsStateWithLifecycle()
    val executionMode by viewModel.executionMode.collectAsStateWithLifecycle()
    val steeringModeEnabled by viewModel.steeringModeEnabled.collectAsStateWithLifecycle()
    val pendingToolSteers by viewModel.pendingToolSteers.collectAsStateWithLifecycle()

    Column(
        modifier = modifier
            .fillMaxWidth()
            // [T-android-chat-max-content-width] widthIn MUST precede padding.
            .wrapContentWidth(Alignment.CenterHorizontally)
            .widthIn(max = CHAT_MAX_CONTENT_WIDTH)
            .padding(horizontal = 12.dp)
            .animateContentSize(MaterialTheme.motionScheme.defaultSpatialSpec()),
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        val lastToolBlocks by toolBlocksState
        if (lastToolBlocks.isNotEmpty()) {
            FloatingToolStatusBar(
                toolBlocks = lastToolBlocks,
                onStop = { viewModel.cancelStream() },
                onOpenTerminalWithCommand = onOpenTerminalWithCommand,
                onOpenDetail = { viewModel.openToolDetail(it) },
            )
        }
        LiveStepChecklistBanner(
            checklist = activeStepChecklist,
            dismissed = stepChecklistDismissed,
            isStreaming = isStreaming,
            onDismiss = { viewModel.dismissStepChecklist() },
        )
        ComposerGoalBanner(
            activeGoal = activeGoal,
            goalHistory = goalHistory,
            onCancelGoal = { viewModel.cancelActiveGoal() },
        )
        ComposerPlanModeBanner(
            visible = executionMode.isReadOnly,
            isStreaming = isStreaming,
            onApproveAndExecute = { viewModel.approvePlanAndExecute() },
            onExitPlanMode = { viewModel.togglePlanMode() },
        )
        ComposerSteeringTray(
            enabled = steeringModeEnabled,
            isStreaming = isStreaming,
            pendingSteers = pendingToolSteers,
            onRemoveNote = { viewModel.removePendingToolSteer(it) },
            onDisableMode = { viewModel.setSteeringModeEnabled(false) },
        )
    }
}
