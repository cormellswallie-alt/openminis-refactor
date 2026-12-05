package com.openminis.app.ui.chat

import androidx.compose.runtime.MutableState
import androidx.compose.runtime.State
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.material.icons.filled.KeyboardArrowDown
import androidx.compose.material.icons.filled.VerticalAlignTop
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.material3.FilledIconButton
import androidx.compose.material3.FilledTonalIconButton
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material3.IconButtonDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.dp


/**
 * [m3-expressive] Scroll-jump controls.
 *
 * The transcript now sits *above* the bottom dock (status deck + composer) in a
 * Column, so nothing overlays the list any more and these buttons simply hug the
 * transcript's bottom-end corner — no per-state magic offsets. Both buttons live
 * in one vertical stack with expressive enter/exit and press-morphing shapes.
 */
@Composable
internal fun BoxScope.ChatScrollButtons(
    chatPaneWidthPx: Int,
    contentOverflows: State<Boolean>,
    coroutineScope: kotlinx.coroutines.CoroutineScope,
    isNearBottom: State<Boolean>,
    lastJumpedUserIdState: MutableState<String?>,
    messages: List<ChatMessage>,
    scrollToPreviousUserTurn: suspend () -> Unit,
    tracedScrollToItem: suspend (String, Int, Int) -> Unit,
    userScrolledAwayState: MutableState<Boolean>,
) {
    var lastJumpedUserId by lastJumpedUserIdState
    var userScrolledAway by userScrolledAwayState

    // [T-android-scroll-fab-content-inset] Keep the buttons on the conversation's right edge.
    val fabEndInset = with(LocalDensity.current) {
        val leftover = chatPaneWidthPx.toDp() - CHAT_MAX_CONTENT_WIDTH
        if (leftover > 0.dp) leftover / 2 else 0.dp
    }
    val upVisible = messages.isNotEmpty() && !isNearBottom.value
    val downVisible = userScrolledAway && contentOverflows.value && messages.isNotEmpty()
    val spatial = MaterialTheme.motionScheme.fastSpatialSpec<Float>()

    Column(
        modifier = Modifier
            .align(Alignment.BottomEnd)
            .padding(end = 16.dp + fabEndInset, bottom = 12.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        AnimatedVisibility(
            visible = upVisible,
            enter = scaleIn(spatial) + fadeIn(),
            exit = scaleOut(spatial) + fadeOut(),
        ) {
            FilledTonalIconButton(
                onClick = {
                    // [T-android-updown-fab-asymmetry] Arm the same flag a finger-drag would.
                    userScrolledAway = true
                    coroutineScope.launch { scrollToPreviousUserTurn() }
                },
                shapes = IconButtonDefaults.shapes(),
                modifier = Modifier.size(40.dp),
                colors = IconButtonDefaults.filledTonalIconButtonColors(
                    containerColor = MaterialTheme.colorScheme.surfaceContainerHighest,
                    contentColor = MaterialTheme.colorScheme.onSurfaceVariant,
                ),
            ) {
                // iOS `arrow.up.to.line` — "jump to previous turn anchor".
                Icon(
                    imageVector = Icons.Default.VerticalAlignTop,
                    contentDescription = "Scroll to previous message",
                    modifier = Modifier.size(20.dp),
                )
            }
        }
        AnimatedVisibility(
            visible = downVisible,
            enter = scaleIn(spatial) + fadeIn(),
            exit = scaleOut(spatial) + fadeOut(),
        ) {
            FilledIconButton(
                onClick = {
                    // [T-android-scroll-fab-down-stuck] Clear the scrolled-away intent synchronously.
                    userScrolledAway = false
                    // [T-android-scrollbtn-turn-walk] Jumping to bottom resets the turn-walk.
                    lastJumpedUserId = null
                    coroutineScope.launch {
                        tracedScrollToItem("FAB-DOWN", 0, 0)
                        // Second pin after a frame: late-measuring items may shift the true bottom.
                        kotlinx.coroutines.delay(100)
                        tracedScrollToItem("FAB-DOWN/settle", 0, 0)
                    }
                },
                shapes = IconButtonDefaults.shapes(),
                modifier = Modifier.size(48.dp),
                colors = IconButtonDefaults.filledIconButtonColors(
                    containerColor = MaterialTheme.colorScheme.primaryContainer,
                    contentColor = MaterialTheme.colorScheme.onPrimaryContainer,
                ),
            ) {
                Icon(
                    imageVector = Icons.Default.KeyboardArrowDown,
                    contentDescription = "Scroll to bottom",
                    modifier = Modifier.size(26.dp),
                )
            }
        }
    }
}
