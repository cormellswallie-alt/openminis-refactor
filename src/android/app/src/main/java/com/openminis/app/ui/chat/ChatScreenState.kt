package com.openminis.app.ui.chat

import androidx.compose.runtime.Composable
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.Stable
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.hapticfeedback.HapticFeedback
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.unit.dp
import com.openminis.app.data.db.ChatSessionEntity
import com.openminis.app.ui.components.ImageGalleryItem
import com.openminis.app.ui.preview.WebViewHolder
import java.io.File

/**
 * [m3e-structure] Every sheet / dialog / preview flag of the chat screen in one
 * stable holder.
 *
 * Before the redesign, ChatScreen owned ~21 loose `remember { mutableStateOf }`
 * flags and threaded each one separately through the top bar (30 params), the
 * composer (44), the dialogs host and the sheets host (26). Hosts now receive
 * this single object. The individual `MutableState`s are kept (not flattened to
 * plain vars) so recomposition stays scoped to the readers of each flag.
 */
@Stable
internal class ChatScreenOverlayState {
    // Sheets & menus
    val showModelPickerState: MutableState<Boolean> = mutableStateOf(false)
    val showThinkingLevelSheetState: MutableState<Boolean> = mutableStateOf(false)
    val showAttachMenuState: MutableState<Boolean> = mutableStateOf(false)
    val showChatMenuState: MutableState<Boolean> = mutableStateOf(false)
    val showSkillsSheetState: MutableState<Boolean> = mutableStateOf(false)
    val showMcpsSheetState: MutableState<Boolean> = mutableStateOf(false)
    val showTokenUsageSheetState: MutableState<Boolean> = mutableStateOf(false)
    val showMoveSheetState: MutableState<Boolean> = mutableStateOf(false)
    val showBackgroundSheetState: MutableState<Boolean> = mutableStateOf(false)

    // Confirmation dialogs
    val showClearChatDialogState: MutableState<Boolean> = mutableStateOf(false)
    val deleteFromHereTargetIdState: MutableState<String?> = mutableStateOf(null)
    val compactAboveTargetIdState: MutableState<String?> = mutableStateOf(null)
    val showNewChatStopDialogState: MutableState<Boolean> = mutableStateOf(false)
    val showEnhancedCacheDialogState: MutableState<Boolean> = mutableStateOf(false)
    val editingSessionState: MutableState<ChatSessionEntity?> = mutableStateOf(null)

    // Previews
    val previewUrlState: MutableState<String?> = mutableStateOf(null)
    val htmlPreviewHolderState: MutableState<WebViewHolder?> = mutableStateOf(null)
    val htmlPreviewFallbackTitleState: MutableState<String> = mutableStateOf("")
    val htmlPreviewFullscreenState: MutableState<Boolean> = mutableStateOf(false)
    val previewImageGalleryState: MutableState<Pair<List<ImageGalleryItem>, Int>?> = mutableStateOf(null)
    val previewVideoFileState: MutableState<File?> = mutableStateOf(null)
    val webAppSheetTargetState: MutableState<InputAttachment?> = mutableStateOf(null)
}

@Composable
internal fun rememberChatScreenOverlayState(): ChatScreenOverlayState = remember { ChatScreenOverlayState() }

/**
 * [m3e-structure] Composer-local interaction state (text field value, focus,
 * swipe-up-to-send gesture tuning) bundled for the composer subtree.
 */
@Stable
internal class ChatComposerState(
    val inputFocusRequester: FocusRequester,
    val swipeThresholdPx: Float,
    val swipeHapticOffsetPx: Float,
    val swipeArrowHalfPx: Float,
    val swipeHaptics: HapticFeedback,
) {
    val inputFieldValueState: MutableState<TextFieldValue> = mutableStateOf(TextFieldValue(""))
    val lastSendTimeMsState: MutableState<Long> = mutableStateOf(0L)
    val voiceUsedSinceClearState: MutableState<Boolean> = mutableStateOf(false)
    val inputFocusedState: MutableState<Boolean> = mutableStateOf(false)
    val sendSwipeProgressState: MutableState<Float> = mutableStateOf(0f)
    val sendSwipeLocationState: MutableState<Offset> = mutableStateOf(Offset.Zero)
    val swipeArmFraction: Float = 0.8f
}

@Composable
internal fun rememberChatComposerState(): ChatComposerState {
    val density = LocalDensity.current
    val haptics = LocalHapticFeedback.current
    // Unkeyed on purpose: re-creating the holder would drop the draft TextFieldValue.
    return remember {
        with(density) {
            ChatComposerState(
                inputFocusRequester = FocusRequester(),
                swipeThresholdPx = 120.dp.toPx(),
                swipeHapticOffsetPx = 60.dp.toPx(),
                swipeArrowHalfPx = 17.dp.toPx(),
                swipeHaptics = haptics,
            )
        }
    }
}

/**
 * [m3e-structure] The send pipeline callbacks built by ChatScreen (slash-command
 * routing, voice-send gating, input-mode bookkeeping, keyboard release), bundled
 * so the composer subtree takes one parameter instead of four.
 */
@Stable
internal class ChatSendActions(
    val performSendOrEnqueue: (String) -> Unit,
    val deferSendUntilVoiceFinished: () -> Boolean,
    val noteSendForInputModePref: () -> Unit,
    val releaseComposerAfterSend: () -> Unit,
)
