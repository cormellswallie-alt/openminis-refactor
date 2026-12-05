package com.openminis.app.ui.chat

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Flag
import androidx.compose.material.icons.filled.History
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.openminis.app.R
import com.openminis.app.agent.GoalModeEngine
import com.openminis.app.agent.GoalModeEngine.GoalRecord
import com.openminis.app.agent.GoalModeEngine.GoalStatus
import kotlinx.coroutines.delay

/**
 * Antigravity-inspired Active Goal indicator rendered above the chat composer
 * whenever an autonomous `/goal` is running (plus a compact dismissible summary
 * chip for the latest completed/cancelled goal, with full Goal History sheet).
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun ComposerGoalBanner(
    activeGoal: GoalRecord?,
    goalHistory: List<GoalRecord>,
    onCancelGoal: () -> Unit,
) {
    var showHistorySheet by remember { mutableStateOf(false) }
    var dismissedGoalId by remember { mutableStateOf<String?>(null) }
    var nowMs by remember { mutableLongStateOf(System.currentTimeMillis()) }

    LaunchedEffect(activeGoal?.id) {
        if (activeGoal != null && activeGoal.isActive) {
            dismissedGoalId = null
            while (true) {
                nowMs = System.currentTimeMillis()
                delay(1_000L)
            }
        }
    }

    val latestRecord = activeGoal ?: goalHistory.lastOrNull()
    val visible = latestRecord != null && (latestRecord.isActive || dismissedGoalId != latestRecord.id)

    AnimatedVisibility(
        visible = visible,
        enter = expandVertically() + fadeIn(),
        exit = shrinkVertically() + fadeOut(),
    ) {
        val record = latestRecord ?: return@AnimatedVisibility
        val isActive = record.isActive
        val containerColor = when (record.status) {
            GoalStatus.ACTIVE -> MaterialTheme.colorScheme.secondaryContainer
            GoalStatus.COMPLETED -> MaterialTheme.colorScheme.primaryContainer
            GoalStatus.CANCELLED -> MaterialTheme.colorScheme.surfaceContainerHighest
        }
        val contentColor = when (record.status) {
            GoalStatus.ACTIVE -> MaterialTheme.colorScheme.onSecondaryContainer
            GoalStatus.COMPLETED -> MaterialTheme.colorScheme.onPrimaryContainer
            GoalStatus.CANCELLED -> MaterialTheme.colorScheme.onSurfaceVariant
        }

        Column(
            modifier = Modifier
                .fillMaxWidth()
                // [m3-expressive] Standalone tonal card inside the unified ChatStatusDeck.
                .clip(MaterialTheme.shapes.large)
                .background(containerColor)
                .clickable { showHistorySheet = true }
                .padding(horizontal = 14.dp, vertical = 10.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Icon(
                    imageVector = if (record.status == GoalStatus.COMPLETED) Icons.Default.CheckCircle else Icons.Default.Flag,
                    contentDescription = null,
                    tint = if (isActive) MaterialTheme.colorScheme.primary else contentColor,
                    modifier = Modifier.size(15.dp),
                )
                Spacer(modifier = Modifier.width(6.dp))
                val statusLabel = when (record.status) {
                    GoalStatus.ACTIVE -> stringResource(R.string.chat_goal_banner_active)
                    GoalStatus.COMPLETED -> stringResource(R.string.chat_goal_banner_completed)
                    GoalStatus.CANCELLED -> stringResource(R.string.chat_goal_banner_cancelled)
                }
                val durationStr = GoalModeEngine.formatDuration(record.elapsedMs(nowMs))
                val metaSuffix = buildString {
                    append(" · ").append(durationStr)
                    if (record.continuationCount > 0) {
                        append(" · #").append(record.continuationCount)
                    }
                }
                Text(
                    text = statusLabel + metaSuffix,
                    style = MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.SemiBold),
                    color = contentColor,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f),
                )

                if (goalHistory.isNotEmpty()) {
                    Box(
                        modifier = Modifier
                            .size(22.dp)
                            .clip(CircleShape)
                            .clickable { showHistorySheet = true },
                        contentAlignment = Alignment.Center,
                    ) {
                        Icon(
                            imageVector = Icons.Default.History,
                            contentDescription = stringResource(R.string.chat_goal_history_cd),
                            tint = contentColor.copy(alpha = 0.8f),
                            modifier = Modifier.size(14.dp),
                        )
                    }
                    Spacer(modifier = Modifier.width(2.dp))
                }

                Box(
                    modifier = Modifier
                        .size(22.dp)
                        .clip(CircleShape)
                        .clickable {
                            if (isActive) onCancelGoal() else dismissedGoalId = record.id
                        },
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(
                        imageVector = Icons.Default.Close,
                        contentDescription = stringResource(
                            if (isActive) R.string.chat_goal_cancel_cd else R.string.chat_goal_dismiss_cd,
                        ),
                        tint = contentColor.copy(alpha = 0.8f),
                        modifier = Modifier.size(14.dp),
                    )
                }
            }

            Spacer(modifier = Modifier.height(2.dp))
            Text(
                text = record.objective,
                style = MaterialTheme.typography.bodySmall.copy(fontSize = 12.sp),
                color = contentColor.copy(alpha = 0.92f),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }

    if (showHistorySheet) {
        GoalHistorySheet(
            goals = goalHistory,
            nowMs = nowMs,
            onCancelActive = onCancelGoal,
            onDismiss = { showHistorySheet = false },
        )
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun GoalHistorySheet(
    goals: List<GoalRecord>,
    nowMs: Long,
    onCancelActive: () -> Unit,
    onDismiss: () -> Unit,
) {
    ModalBottomSheet(onDismissRequest = onDismiss) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .navigationBarsPadding()
                .padding(horizontal = 16.dp, vertical = 8.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Icon(
                    imageVector = Icons.Default.Flag,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.size(20.dp),
                )
                Spacer(modifier = Modifier.width(8.dp))
                Text(
                    text = stringResource(R.string.chat_goal_history_title),
                    style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.SemiBold),
                    modifier = Modifier.weight(1f),
                )
                if (goals.any { it.isActive }) {
                    TextButton(shapes = androidx.compose.material3.ButtonDefaults.shapes(), onClick = onCancelActive) {
                        Text(
                            text = stringResource(R.string.chat_goal_cancel_button),
                            color = MaterialTheme.colorScheme.error,
                        )
                    }
                }
            }
            Spacer(modifier = Modifier.height(8.dp))
            HorizontalDivider()
            Spacer(modifier = Modifier.height(8.dp))

            if (goals.isEmpty()) {
                Text(
                    text = stringResource(R.string.goal_usage_hint),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(vertical = 12.dp),
                )
            } else {
                LazyColumn(
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(bottom = 16.dp),
                ) {
                    items(goals.asReversed(), key = { it.id }) { goal ->
                        GoalHistoryCard(goal = goal, nowMs = nowMs)
                    }
                }
            }
        }
    }
}

@Composable
private fun GoalHistoryCard(goal: GoalRecord, nowMs: Long) {
    val badgeBg = when (goal.status) {
        GoalStatus.ACTIVE -> MaterialTheme.colorScheme.primaryContainer
        GoalStatus.COMPLETED -> MaterialTheme.colorScheme.secondaryContainer
        GoalStatus.CANCELLED -> MaterialTheme.colorScheme.errorContainer.copy(alpha = 0.7f)
    }
    val badgeFg = when (goal.status) {
        GoalStatus.ACTIVE -> MaterialTheme.colorScheme.onPrimaryContainer
        GoalStatus.COMPLETED -> MaterialTheme.colorScheme.onSecondaryContainer
        GoalStatus.CANCELLED -> MaterialTheme.colorScheme.onErrorContainer
    }
    val statusText = when (goal.status) {
        GoalStatus.ACTIVE -> stringResource(R.string.chat_goal_status_active)
        GoalStatus.COMPLETED -> stringResource(R.string.chat_goal_status_completed)
        GoalStatus.CANCELLED -> stringResource(R.string.chat_goal_status_cancelled)
    }

    Surface(
        shape = RoundedCornerShape(14.dp),
        color = MaterialTheme.colorScheme.surfaceContainerLow,
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(modifier = Modifier.padding(12.dp)) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                modifier = Modifier.fillMaxWidth(),
            ) {
                Surface(shape = CircleShape, color = badgeBg) {
                    Text(
                        text = statusText,
                        style = MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.SemiBold),
                        color = badgeFg,
                        modifier = Modifier.padding(horizontal = 8.dp, vertical = 2.dp),
                    )
                }
                Spacer(modifier = Modifier.width(8.dp))
                Text(
                    text = buildString {
                        append(GoalModeEngine.formatDuration(goal.elapsedMs(nowMs)))
                        if (goal.continuationCount > 0) {
                            append(" · ").append(goal.continuationCount).append(" audit(s)")
                        }
                    },
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            Spacer(modifier = Modifier.height(6.dp))
            Text(
                text = goal.objective,
                style = MaterialTheme.typography.bodyMedium.copy(fontWeight = FontWeight.Medium),
                color = MaterialTheme.colorScheme.onSurface,
            )
            if (!goal.summary.isNullOrBlank()) {
                Spacer(modifier = Modifier.height(4.dp))
                Text(
                    text = goal.summary,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            if (goal.evidence.isNotEmpty()) {
                Spacer(modifier = Modifier.height(6.dp))
                for (item in goal.evidence) {
                    Text(
                        text = "✓ $item",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.padding(vertical = 1.dp),
                    )
                }
            }
        }
    }
}
