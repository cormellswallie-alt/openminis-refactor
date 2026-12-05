package com.openminis.app.ui.chat

import com.openminis.app.ui.theme.ExpressiveTokens
import androidx.compose.ui.draw.clip
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.background
import androidx.compose.animation.animateColorAsState
import android.content.Context
import android.graphics.Paint
import androidx.activity.result.ActivityResultLauncher
import androidx.activity.result.PickVisualMediaRequest
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.verticalDrag
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.wrapContentWidth
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import com.openminis.app.data.model.ModelGroup
import androidx.compose.runtime.Composable
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.hapticfeedback.HapticFeedback
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.positionChange
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.SoftwareKeyboardController
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.openminis.app.data.repository.ProviderRepository
import com.openminis.app.ui.chat.voice.VoiceSendGate
import com.openminis.app.ui.components.ImageGalleryItem
import com.openminis.app.ui.sandbox.FileItem
import com.openminis.app.ui.theme.ChatColors
import kotlinx.coroutines.CoroutineScope
import kotlin.math.abs

@OptIn(
    ExperimentalFoundationApi::class,
    ExperimentalMaterial3Api::class,
    ExperimentalLayoutApi::class,
    kotlinx.coroutines.FlowPreview::class,
)
@Composable
internal fun ChatScreenComposer(
    sendActions: ChatSendActions,
    scroll: ChatScrollController,
    mediaLaunchers: ChatMediaLaunchers,
    composerState: ChatComposerState,
    overlays: ChatScreenOverlayState,
    attachments: List<InputAttachment>,
    availableGroups: List<ModelGroup>,
    chatInputFontScale: Float,
    contextUsage: ContextUsage?,
    contextUsageHint: ContextUsageHint?,
    coroutineScope: CoroutineScope,
    inputText: String,
    isStreaming: Boolean,
    messages: List<ChatMessage>,
    modelId: String,
    modelName: String,
    modelPickerInteraction: MutableInteractionSource,
    onEditProviderClick: (String) -> Unit,
    onPreviewAttachment: (FileItem) -> Unit,
    pastedTexts: List<PastedText>,
    providerRepository: ProviderRepository,
    providerType: String,
    selectedGroupId: String?,
    selectedGroupName: String,
    viewModel: ChatViewModel,
    voiceScreenItems: VoiceScreenItemsHolder,
) {
    val context = androidx.compose.ui.platform.LocalContext.current
    val deferSendUntilVoiceFinished = sendActions.deferSendUntilVoiceFinished
    val keyboardController = androidx.compose.ui.platform.LocalSoftwareKeyboardController.current
    val listState = viewModel.listState
    val noteSendForInputModePref = sendActions.noteSendForInputModePref
    val performSendOrEnqueue = sendActions.performSendOrEnqueue
    val releaseComposerAfterSend = sendActions.releaseComposerAfterSend
    val tracedScrollToItem = scroll.tracedScrollToItem
    val userScrolledAwayState = scroll.userScrolledAwayState
    val cameraPermissionLauncher = mediaLaunchers.cameraPermissionLauncher
    val ensureMicPermissionFlow = mediaLaunchers.ensureMicPermissionFlow
    val filePickerLauncher = mediaLaunchers.filePickerLauncher
    val launchCamera = mediaLaunchers.launchCamera
    val mediaPickerLauncher = mediaLaunchers.mediaPickerLauncher
    val inputFieldValueState = composerState.inputFieldValueState
    val inputFocusRequester = composerState.inputFocusRequester
    val inputFocusedState = composerState.inputFocusedState
    val lastSendTimeMsState = composerState.lastSendTimeMsState
    val sendSwipeLocationState = composerState.sendSwipeLocationState
    val sendSwipeProgressState = composerState.sendSwipeProgressState
    val swipeArmFraction = composerState.swipeArmFraction
    val swipeArrowHalfPx = composerState.swipeArrowHalfPx
    val swipeHapticOffsetPx = composerState.swipeHapticOffsetPx
    val swipeHaptics = composerState.swipeHaptics
    val swipeThresholdPx = composerState.swipeThresholdPx
    val voiceUsedSinceClearState = composerState.voiceUsedSinceClearState
    val previewImageGalleryState = overlays.previewImageGalleryState
    val showAttachMenuState = overlays.showAttachMenuState
    val showMoveSheetState = overlays.showMoveSheetState
    val webAppSheetTargetState = overlays.webAppSheetTargetState
    var inputFieldValue by inputFieldValueState
    var inputFocused by inputFocusedState
    var lastSendTimeMs by lastSendTimeMsState
    var previewImageGallery by previewImageGalleryState
    var sendSwipeLocation by sendSwipeLocationState
    var sendSwipeProgress by sendSwipeProgressState
    var showAttachMenu by showAttachMenuState
    var showMoveSheet by showMoveSheetState
    var userScrolledAway by userScrolledAwayState
    var voiceUsedSinceClear by voiceUsedSinceClearState
    var webAppSheetTarget by webAppSheetTargetState

    // [T-android-slash-popup-width] Laid-out composer width shared with slash / mention popups.
    var composerWidthPx by remember { mutableStateOf(0) }

    Column(
        modifier = Modifier
            .fillMaxWidth()
            // [T-android-chat-max-content-width] Cap and center width before measuring composerWidthPx.
            .wrapContentWidth(Alignment.CenterHorizontally)
            .widthIn(max = CHAT_MAX_CONTENT_WIDTH)
            .onGloballyPositioned { composerWidthPx = it.size.width }
            .navigationBarsPadding()
            .padding(horizontal = 12.dp)
            .padding(top = 4.dp, bottom = 10.dp),
    ) {
        val showSlashMenu by viewModel.showSlashMenu.collectAsStateWithLifecycle()
        val slashFilter by viewModel.slashFilter.collectAsStateWithLifecycle()
        val memoryEnabled by viewModel.memoryEnabled.collectAsStateWithLifecycle()
        val thinkingLevel by viewModel.thinkingLevel.collectAsStateWithLifecycle()
        val steeringModeEnabled by viewModel.steeringModeEnabled.collectAsStateWithLifecycle()
        val executionMode by viewModel.executionMode.collectAsStateWithLifecycle()
        val filteredSlashCommands = remember(showSlashMenu, slashFilter, memoryEnabled, thinkingLevel, steeringModeEnabled, executionMode) {
            viewModel.filteredSlashCommands()
        }

        ChatSlashCommandPopup(
            composerWidthPx = composerWidthPx,
            filteredSlashCommands = filteredSlashCommands,
            inputFocusRequester = inputFocusRequester,
            inputText = inputText,
            keyboardController = keyboardController,
            showSlashMenu = showSlashMenu,
            viewModel = viewModel,
        )

        val showMentionMenu by viewModel.showMentionMenu.collectAsStateWithLifecycle()
        ChatComposerMentionPopup(
            showMentionMenu = showMentionMenu,
            composerWidthPx = composerWidthPx,
            viewModel = viewModel,
            inputFieldValue = inputFieldValue,
            onInputFieldValueChange = { inputFieldValue = it },
        )

        // [m3-expressive] The composer is a tonal surface: hierarchy comes from the
        // container tone + the 28dp expressive shape, not from a hand-drawn
        // nativeCanvas shadow + outline. Focus deepens the tone one step.
        val deckSurfaceColor by animateColorAsState(
            targetValue = if (inputFocused) {
                MaterialTheme.colorScheme.surfaceContainerHighest
            } else {
                MaterialTheme.colorScheme.surfaceContainerHigh
            },
            animationSpec = MaterialTheme.motionScheme.defaultEffectsSpec(),
            label = "composerDeckTone",
        )
        val deckShape = RoundedCornerShape(ExpressiveTokens.ComposerRadius)
        val showMoveCapsule by viewModel.hasInjectedShareContent.collectAsStateWithLifecycle()

        ChatComposerModelStrip(
            availableGroups = availableGroups,
            modelId = modelId,
            modelName = modelName,
            providerType = providerType,
            providerRepository = providerRepository,
            selectedGroupId = selectedGroupId,
            selectedGroupName = selectedGroupName,
            modelPickerInteraction = modelPickerInteraction,
            viewModel = viewModel,
            onOpenModelPicker = { overlays.showModelPickerState.value = true },
            onOpenThinkingSheet = { overlays.showThinkingLevelSheetState.value = true },
            modifier = Modifier.padding(start = 2.dp, end = 2.dp, bottom = 6.dp),
        )

        Box(
            modifier = Modifier
                .fillMaxWidth()
                .composerSwipeUpToSendGesture(
                    viewModel = viewModel,
                    swipeThresholdPx = swipeThresholdPx,
                    swipeArmFraction = swipeArmFraction,
                    swipeHaptics = swipeHaptics,
                    getSendSwipeProgress = { sendSwipeProgress },
                    onSendSwipeProgressChange = { sendSwipeProgress = it },
                    onSendSwipeLocationChange = { sendSwipeLocation = it },
                    isInputFocused = { inputFocused },
                    inputFocusRequester = inputFocusRequester,
                    keyboardController = keyboardController,
                    performSendOrEnqueue = performSendOrEnqueue,
                ),
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(deckShape)
                    .background(deckSurfaceColor)
                    .contextUsageGlow(
                        tier = contextUsage?.tier ?: ContextUsage.Tier.NORMAL,
                        cornerRadius = ExpressiveTokens.ComposerRadius,
                        animate = !animationsDisabled(context),
                    )
                    .padding(top = if (attachments.isNotEmpty()) 10.dp else 6.dp),
            ) {
                MoveToSessionOverlayCapsule(
                    visible = showMoveCapsule,
                    onClick = { showMoveSheet = true },
                )

                // Goal / plan-approval / steering-queue banners moved out of the
                // composer into the unified ChatStatusDeck (see ChatStatusDeck.kt).

                PastedTextChipsRow(
                    pastedTexts = pastedTexts,
                    inputFieldValue = inputFieldValue,
                    onInputFieldValueChange = { inputFieldValue = it },
                    viewModel = viewModel,
                )

                AttachmentChipsRow(
                    attachments = attachments,
                    context = context,
                    viewModel = viewModel,
                    onPreviewAttachment = onPreviewAttachment,
                    onOpenImageGallery = { items, startIdx -> previewImageGallery = items to startIdx },
                    onOpenWebAppSheet = { webAppSheetTarget = it },
                )

                ChatComposerInputArea(
                    mediaLaunchers = mediaLaunchers,
                    sendActions = sendActions,
                    scroll = scroll,
                    composerState = composerState,
                    attachments = attachments,
                    chatInputFontScale = chatInputFontScale,
                    contextUsageHint = contextUsageHint,
                    coroutineScope = coroutineScope,
                    filteredSlashCommands = filteredSlashCommands,
                    inputText = inputText,
                    messages = messages,
                    onEditProviderClick = onEditProviderClick,
                    providerRepository = providerRepository,
                    showMentionMenu = showMentionMenu,
                    showSlashMenu = showSlashMenu,
                    viewModel = viewModel,
                    voiceScreenItems = voiceScreenItems,
                )

                ChatComposerActionBar(
                    sendActions = sendActions,
                    composerState = composerState,
                    overlays = overlays,
                    mediaLaunchers = mediaLaunchers,
                    attachments = attachments,
                    inputText = inputText,
                    isStreaming = isStreaming,
                    messages = messages,
                    viewModel = viewModel,
                )
            }
        }

        SwipeToSendHint(
            progress = sendSwipeProgress,
            armFraction = swipeArmFraction,
            location = sendSwipeLocation,
            hoverAbovePx = swipeHapticOffsetPx,
            arrowHalfPx = swipeArrowHalfPx,
            isEnqueue = isStreaming,
        )
    }
}

@Composable
private fun Modifier.composerSwipeUpToSendGesture(
    viewModel: ChatViewModel,
    swipeThresholdPx: Float,
    swipeArmFraction: Float,
    swipeHaptics: HapticFeedback,
    getSendSwipeProgress: () -> Float,
    onSendSwipeProgressChange: (Float) -> Unit,
    onSendSwipeLocationChange: (Offset) -> Unit,
    isInputFocused: () -> Boolean,
    inputFocusRequester: FocusRequester,
    keyboardController: SoftwareKeyboardController?,
    performSendOrEnqueue: (String) -> Unit,
): Modifier {
    val latestGetProgress by rememberUpdatedState(getSendSwipeProgress)
    val latestOnProgressChange by rememberUpdatedState(onSendSwipeProgressChange)
    val latestOnLocationChange by rememberUpdatedState(onSendSwipeLocationChange)
    val latestIsFocused by rememberUpdatedState(isInputFocused)
    val latestKeyboardController by rememberUpdatedState(keyboardController)
    val latestPerformSend by rememberUpdatedState(performSendOrEnqueue)

    return pointerInput(viewModel, swipeThresholdPx, swipeArmFraction) {
        val slop = viewConfiguration.touchSlop
        awaitEachGesture {
            val down = awaitFirstDown(requireUnconsumed = false)
            var totalDx = 0f
            var totalDy = 0f
            var claimed = false
            var lastPos = down.position
            verticalDrag(down.id) { change ->
                val delta = change.positionChange()
                totalDx += delta.x
                totalDy += delta.y
                lastPos = change.position
                if (!claimed) {
                    if (abs(totalDy) < slop || abs(totalDy) <= abs(totalDx)) return@verticalDrag
                    claimed = true
                }
                change.consume()
                if (totalDy < 0) {
                    val hasText = viewModel.inputText.value.isNotBlank() || VoiceSendGate.owesText()
                    if (hasText) {
                        val newProgress = (-totalDy / swipeThresholdPx).coerceIn(0f, 1f)
                        if (newProgress >= swipeArmFraction && latestGetProgress() < swipeArmFraction) {
                            swipeHaptics.performHapticFeedback(HapticFeedbackType.LongPress)
                        }
                        latestOnProgressChange(newProgress)
                        latestOnLocationChange(lastPos)
                    } else if (latestGetProgress() != 0f) {
                        latestOnProgressChange(0f)
                    }
                } else if (latestGetProgress() != 0f) {
                    latestOnProgressChange(0f)
                }
            }

            val hasText = viewModel.inputText.value.isNotBlank() || VoiceSendGate.owesText()
            val swipedUp = claimed && totalDy < 0 && abs(totalDy) > abs(totalDx)
            if (swipedUp && hasText) {
                val canSendNow = hasText || viewModel.attachments.value.isNotEmpty()
                if (latestGetProgress() >= swipeArmFraction && canSendNow) {
                    latestPerformSend(viewModel.inputText.value)
                }
            } else if (swipedUp && !hasText && !latestIsFocused()) {
                inputFocusRequester.requestFocus()
                latestKeyboardController?.show()
            }
            latestOnProgressChange(0f)
        }
    }
}
