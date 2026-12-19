package com.openminis.app.ui.chat

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Box
import androidx.compose.ui.graphics.Color
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInWindow
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.platform.LocalTextToolbar
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import com.openminis.app.data.db.ChatSessionEntity
import com.openminis.app.data.repository.ChatRepository
import com.openminis.app.data.repository.MCPRepository
import com.openminis.app.data.repository.MemoryRepository
import com.openminis.app.data.repository.ProviderRepository
import com.openminis.app.data.repository.SkillRepository
import com.openminis.app.logging.AppLogger
import com.openminis.app.speech.correction.VoiceCorrection
import com.openminis.app.ui.browser.BrowserExternalSchemeHandler
import com.openminis.app.ui.chat.voice.SpeechPlayerCapsule
import com.openminis.app.ui.chat.voice.VoiceModePrefs
import com.openminis.app.ui.chat.voice.VoiceSendGate
import com.openminis.app.ui.components.ImageGalleryItem
import com.openminis.app.ui.components.rememberHasHardwareKeyboard
import com.openminis.app.ui.components.rememberReopenOnResume
import com.openminis.app.ui.preview.WebViewHolder
import com.openminis.app.ui.sandbox.FileItem
import com.openminis.app.ui.theme.ChatColors
import kotlinx.coroutines.FlowPreview
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean

@OptIn(ExperimentalMaterial3Api::class, FlowPreview::class, ExperimentalLayoutApi::class)
@Composable
fun ChatScreen(
    sessionId: String,
    chatRepository: ChatRepository,
    providerRepository: ProviderRepository,
    memoryRepository: MemoryRepository? = null,
    skillRepository: SkillRepository? = null,
    mcpRepository: MCPRepository? = null,
    onBack: () -> Unit,
    isTwoPane: Boolean = false,
    onToggleSidebar: (() -> Unit)? = null,
    sidebarCollapsed: Boolean = false,
    onNewChat: () -> Unit = {},
    onOpenTerminal: () -> Unit = {},
    onOpenTerminalWithCommand: (command: String) -> Unit = {},
    onOpenAgentTranscript: (childSessionId: String) -> Unit = {},
    onMoveToSession: (sessionId: String) -> Unit = {},
    onBrowseChatFiles: () -> Unit = {},
    onBrowseChatFolder: (String) -> Unit = {},
    onPreviewAttachment: (FileItem) -> Unit = {},
    onModelGroupsClick: () -> Unit = {},
    onEditProviderClick: (instanceId: String) -> Unit = {},
    onAddProviderClick: (() -> Unit)? = null,
    onRestoreBackupClick: (() -> Unit)? = null,
) = androidx.compose.runtime.key(sessionId) {
    // The two-pane navigator can reuse this slot for another session. Bind
    // collectors, selection, effects and lazy item state to the same owner.
    val context = LocalContext.current
    val keyboardController = LocalSoftwareKeyboardController.current
    val focusManager = LocalFocusManager.current
    val coroutineScope = rememberCoroutineScope()

    val viewModel: ChatViewModel = viewModel(
        viewModelStoreOwner = ChatViewModelStore.ownerFor(sessionId),
        factory = ChatViewModel.factory(
            sessionId = sessionId,
            chatRepository = chatRepository,
            providerRepository = providerRepository,
            appContext = context.applicationContext,
            memoryRepository = memoryRepository,
            skillRepository = skillRepository,
            mcpRepository = mcpRepository,
        ),
    )

    // ─── ViewModel state ────────────────────────────────────────────────
    val messages by viewModel.uiMessages.collectAsStateWithLifecycle()
    val revealedUsageIds by viewModel.revealedUsageIds.collectAsStateWithLifecycle()
    val hasOlderMessages by viewModel.hasOlderMessages.collectAsStateWithLifecycle()
    val isStreaming by viewModel.isStreaming.collectAsStateWithLifecycle()
    val canResume by viewModel.canResume.collectAsStateWithLifecycle()
    val contextUsage by viewModel.contextUsage.collectAsStateWithLifecycle()
    val contextUsageHint by viewModel.contextUsageHint.collectAsStateWithLifecycle()
    val compactProgress by viewModel.compactProgress.collectAsStateWithLifecycle()
    val error by viewModel.error.collectAsStateWithLifecycle()
    val modelName by viewModel.modelName.collectAsStateWithLifecycle()
    val modelId by viewModel.modelId.collectAsStateWithLifecycle()
    val attachments by viewModel.attachments.collectAsStateWithLifecycle()
    val pastedTexts by viewModel.pastedTexts.collectAsStateWithLifecycle()
    val availableGroups by viewModel.availableGroups.collectAsStateWithLifecycle()
    val selectedGroupId by viewModel.selectedGroupId.collectAsStateWithLifecycle()
    val selectedGroupName by viewModel.selectedGroupName.collectAsStateWithLifecycle()
    val providerName by viewModel.providerName.collectAsStateWithLifecycle()
    val providerType by viewModel.providerType.collectAsStateWithLifecycle()
    val providerConfig by providerRepository.config.collectAsStateWithLifecycle()
    val configLoaded by providerRepository.configLoaded.collectAsStateWithLifecycle()
    val showBrowserSheet by viewModel.showBrowserSheet.collectAsStateWithLifecycle()
    val showMemorySheet by viewModel.showMemorySheet.collectAsStateWithLifecycle()
    val memoryToolRecords by viewModel.memoryToolRecords.collectAsStateWithLifecycle()
    val pendingQuestionnaire by viewModel.pendingQuestionnaire.collectAsStateWithLifecycle()
    val inputText by viewModel.inputText.collectAsStateWithLifecycle()

    // ─── Local UI & overlay state ───────────────────────────────────────
    val snackbarHostState = remember { SnackbarHostState() }
    val listState = viewModel.listState
    val voiceScreenItems = remember(sessionId) { VoiceScreenItemsHolder() }
    // [m3e-structure] Overlay flags and composer interaction state live in two
    // stable holders (ChatScreenState.kt) that are handed to the hosts as a whole.
    val overlays = rememberChatScreenOverlayState()
    val composerState = rememberChatComposerState()
    val inputFieldValueState = composerState.inputFieldValueState
    val voiceUsedSinceClearState = composerState.voiceUsedSinceClearState
    val inputFocusRequester = composerState.inputFocusRequester
    val inputFocusedState = composerState.inputFocusedState
    val sendSwipeProgressState = composerState.sendSwipeProgressState
    val sendSwipeLocationState = composerState.sendSwipeLocationState
    val swipeThresholdPx = composerState.swipeThresholdPx
    val swipeArmFraction = composerState.swipeArmFraction
    val swipeHapticOffsetPx = composerState.swipeHapticOffsetPx
    val swipeArrowHalfPx = composerState.swipeArrowHalfPx
    val swipeHaptics = composerState.swipeHaptics

    val showModelPickerState = overlays.showModelPickerState
    val showThinkingLevelSheetState = overlays.showThinkingLevelSheetState
    val showAttachMenuState = overlays.showAttachMenuState
    val showChatMenuState = overlays.showChatMenuState
    val showSkillsSheetState = overlays.showSkillsSheetState
    val showMcpsSheetState = overlays.showMcpsSheetState
    val showTokenUsageSheetState = overlays.showTokenUsageSheetState
    val showMoveSheetState = overlays.showMoveSheetState
    val showClearChatDialogState = overlays.showClearChatDialogState
    val deleteFromHereTargetIdState = overlays.deleteFromHereTargetIdState
    val compactAboveTargetIdState = overlays.compactAboveTargetIdState
    val showEnhancedCacheDialogState = overlays.showEnhancedCacheDialogState
    val editingSessionState = overlays.editingSessionState
    val previewUrlState = overlays.previewUrlState
    val htmlPreviewHolderState = overlays.htmlPreviewHolderState
    val htmlPreviewFallbackTitleState = overlays.htmlPreviewFallbackTitleState
    val htmlPreviewFullscreenState = overlays.htmlPreviewFullscreenState
    val previewImageGalleryState = overlays.previewImageGalleryState
    val previewVideoFileState = overlays.previewVideoFileState
    val webAppSheetTargetState = overlays.webAppSheetTargetState
    val reopenModelPickerOnResume = rememberReopenOnResume { showModelPickerState.value = true }
    // [T-android-modelpicker-stuck-ripple] Replace interaction source when picker closes.
    var modelPickerInteractionGen by remember { mutableIntStateOf(0) }
    val modelPickerInteraction = remember(modelPickerInteractionGen) { MutableInteractionSource() }
    LaunchedEffect(showModelPickerState.value) {
        if (!showModelPickerState.value) modelPickerInteractionGen++
    }



    // ─── Controllers, launchers, and side effects ───────────────────────
    val appearance = rememberChatAppearanceSettings(context)
    val chatBgState = com.openminis.app.ui.settings.rememberChatBackgroundState(context)
    val mediaLaunchers = rememberChatMediaLaunchers(sessionId, context, viewModel)
    val window = remember(messages) { ChatRenderWindow(messages) }
    val scroll = rememberChatScrollController(sessionId, listState, window, isStreaming, viewModel)
    val hasHardwareKeyboard = rememberHasHardwareKeyboard()

    val appCtx = context.applicationContext
    val openHtmlPreview = remember<(File, String) -> Unit>(appCtx) {
        { file, title ->
            htmlPreviewHolderState.value = openOrReuseHtmlPreviewHolder(appCtx, htmlPreviewHolderState.value, file)
            htmlPreviewFallbackTitleState.value = title
            htmlPreviewFullscreenState.value = false
        }
    }

    val urlClickHandler = remember<(String) -> Unit>(viewModel) {
        { url ->
            when (val action = ChatLinkResolver.resolve(url, viewModel.currentSessionId, context)) {
                is ChatLinkAction.DeepLink -> ChatLinkResolver.dispatchDeepLink(context, url)
                is ChatLinkAction.SandboxFile -> when {
                    action.item.isImageFile -> {
                        previewImageGalleryState.value = listOf(
                            ImageGalleryItem(model = action.item.file, caption = action.item.name),
                        ) to 0
                    }
                    action.item.isVideoFile -> previewVideoFileState.value = action.item.file
                    action.item.isHtmlFile -> openHtmlPreview(action.item.file, action.item.name)
                    else -> onPreviewAttachment(action.item)
                }
                is ChatLinkAction.SandboxFolder -> onBrowseChatFolder(action.linuxPath)
                is ChatLinkAction.ExternalApp -> BrowserExternalSchemeHandler.handle(
                    context,
                    action.url,
                    BrowserExternalSchemeHandler.Origin.USER_INITIATED,
                )
                is ChatLinkAction.Web -> previewUrlState.value = action.url
            }
        }
    }

    val markdownImageTapHandler = remember<(String, String) -> Unit>(messages, sessionId) {
        { tappedMessageId, tappedUrl ->
            val gallery = buildMarkdownImageGallery(context, sessionId, messages, tappedMessageId, tappedUrl)
            if (gallery != null) previewImageGalleryState.value = gallery else urlClickHandler(tappedUrl)
        }
    }

    ChatScreenSessionEffects(
        sessionId = sessionId,
        context = context,
        viewModel = viewModel,
        inputText = inputText,
        inputFieldValueState = inputFieldValueState,
        inputFocusRequester = inputFocusRequester,
        hasHardwareKeyboard = hasHardwareKeyboard,
        error = error,
        snackbarHostState = snackbarHostState,
        showClearChatDialogState = showClearChatDialogState,
        urlClickHandler = urlClickHandler,
        onOpenPinnedHtmlPreview = { file, title ->
            htmlPreviewHolderState.value?.destroy()
            htmlPreviewHolderState.value = WebViewHolder(appCtx, "file://${file.absolutePath}")
            htmlPreviewFallbackTitleState.value = title
            htmlPreviewFullscreenState.value = true
        },
    )

    // ─── Send & composer release actions ────────────────────────────────
    val noteSendForInputModePref: () -> Unit = {
        ComposerInputModePrefs.save(context, voice = voiceUsedSinceClearState.value)
        voiceUsedSinceClearState.value = false
        VoiceCorrection.mineVocabularyIfNeeded(context)
    }
    val releaseComposerAfterSend: () -> Unit = {
        // End the old editing session synchronously. A new tap may paste immediately.
        composerState.inputGeneration.intValue++
        composerState.inputFieldValueState.value = androidx.compose.ui.text.input.TextFieldValue("")
        if (!hasHardwareKeyboard && composerState.inputFocusedState.value) {
            keyboardController?.hide()
            focusManager.clearFocus()
        }
    }
    val performSendOrEnqueueNow: (String) -> Unit = handler@{ rawText ->
        if (viewModel.tryExecuteInputAsSlashCommand(rawText)) {
            viewModel.setInputText("")
            releaseComposerAfterSend()
            return@handler
        }
        viewModel.endSlashSessionForSend()
        viewModel.setInputText("")
        releaseComposerAfterSend()
        viewModel.sendMessage(rawText)
        noteSendForInputModePref()
        scroll.userScrolledAwayState.value = false
        coroutineScope.launch {
            scroll.tracedScrollToItem("SEND-PATH/initial", 0, 0)
            delay(100)
            scroll.tracedScrollToItem("SEND-PATH/settle", 0, 0)
        }
    }
    val deferSendUntilVoiceFinished: () -> Boolean = {
        VoiceSendGate.deferSendIfOwed(coroutineScope, context) {
            val transcript = VoiceSendGate.transcript
            if (VoiceModePrefs.isVoiceActive && transcript.isNotEmpty() && viewModel.inputText.value != transcript) {
                viewModel.setInputText(transcript)
                viewModel.updateSlashMenuState(transcript)
            }
            val text = viewModel.inputText.value
            if (text.isNotBlank() || viewModel.attachments.value.isNotEmpty()) {
                performSendOrEnqueueNow(text)
            } else {
                AppLogger.info("VoiceSend", "[voice-send] nothing to send after recognition finished")
            }
        }
    }
    val performSendOrEnqueue: (String) -> Unit = handler@{ rawText ->
        if (deferSendUntilVoiceFinished()) return@handler
        performSendOrEnqueueNow(rawText)
    }

    val sendActions = ChatSendActions(
        performSendOrEnqueue = performSendOrEnqueue,
        deferSendUntilVoiceFinished = deferSendUntilVoiceFinished,
        noteSendForInputModePref = noteSendForInputModePref,
        releaseComposerAfterSend = releaseComposerAfterSend,
    )

    // ─── Composition locals & Scaffold ──────────────────────────────────
    CompositionLocalProvider(
        LocalBrowserTabPool provides viewModel.browserTabPool,
        LocalMarkdownFontScale provides appearance.markdownFontScale,
        LocalToolPreviewEnabled provides appearance.toolPreviewEnabled,
        LocalMarkdownUrlClickHandler provides urlClickHandler,
        LocalMarkdownImageTapHandler provides markdownImageTapHandler,
        LocalMarkdownBlankTapHandler provides remember(viewModel) {
            { msgId: String -> viewModel.toggleUsageCapsule(msgId.substringBefore('#')) }
        },
        LocalMarkdownSessionId provides sessionId,
    ) {
        Box(
            modifier = Modifier
                .fillMaxSize()
                .background(ChatColors.background),
        ) {
            if (chatBgState.hasImage) {
                com.openminis.app.ui.settings.ChatBackgroundImageLayer(
                    state = chatBgState,
                    modifier = Modifier.fillMaxSize(),
                )
            }
            Scaffold(
                containerColor = if (chatBgState.hasImage) Color.Transparent else ChatColors.background,
                contentWindowInsets = WindowInsets(0),
                topBar = {
                    ChatScreenTopBar(
                        overlays = overlays,
                        availableGroups = availableGroups,
                        coroutineScope = coroutineScope,
                        hasBackgroundImage = chatBgState.hasImage,
                    isTwoPane = isTwoPane,
                    mcpRepository = mcpRepository,
                    memoryRepository = memoryRepository,
                    modelName = modelName,
                    modelPickerInteraction = modelPickerInteraction,
                    onBack = onBack,
                    onBrowseChatFiles = onBrowseChatFiles,
                    onNewChat = onNewChat,
                    onOpenTerminal = onOpenTerminal,
                    onToggleSidebar = onToggleSidebar?.let { toggle ->
                        {
                            keyboardController?.hide()
                            focusManager.clearFocus()
                            toggle()
                        }
                    },
                    providerName = providerName,
                    providerRepository = providerRepository,
                    selectedGroupId = selectedGroupId,
                    selectedGroupName = selectedGroupName,
                    sidebarCollapsed = sidebarCollapsed,
                    skillRepository = skillRepository,
                    viewModel = viewModel,
                )
            },
            snackbarHost = { SnackbarHost(snackbarHostState) },
        ) { padding ->
            var chatPaneWidthPx by remember { mutableStateOf(0) }
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(padding)
                    .imePadding()
                    .onGloballyPositioned { chatPaneWidthPx = it.size.width },
            ) {
                Column(modifier = Modifier.fillMaxSize()) {
                    // Dismiss keyboard on manual user drags (never on programmatic auto-follow).
                    LaunchedEffect(scroll.isUserDraggingState.value) {
                        if (scroll.isUserDraggingState.value) {
                            keyboardController?.hide()
                            focusManager.clearFocus()
                        }
                    }

                    // [m3-expressive] New chat structure:
                    //   TopAppBar
                    //   ├─ transcript (weight 1f; nothing overlays it any more)
                    //   ├─ ChatStatusDeck (tools · checklist · goal · plan · steering)
                    //   └─ composer
                    val toolBlocksState = rememberLiveToolBlocks(window, viewModel)

                    ChatTranscriptRegion(
                        modifier = Modifier.weight(1f),
                        toolBlocksState = toolBlocksState,
                        sessionId = sessionId,
                        chatPaneWidthPx = chatPaneWidthPx,
                        window = window,
                        revealedUsageIds = revealedUsageIds,
                        hasOlderMessages = hasOlderMessages,
                        isStreaming = isStreaming,
                        canResume = canResume,
                        compactProgress = compactProgress,
                        error = error,
                        pendingQuestionnaire = pendingQuestionnaire,
                        listState = listState,
                        scroll = scroll,
                        voiceScreenItems = voiceScreenItems,
                        inputFocusRequester = inputFocusRequester,
                        keyboardController = keyboardController,
                        focusManager = focusManager,
                        coroutineScope = coroutineScope,
                        viewModel = viewModel,
                        deleteFromHereTargetIdState = deleteFromHereTargetIdState,
                        compactAboveTargetIdState = compactAboveTargetIdState,
                        onOpenTerminalWithCommand = onOpenTerminalWithCommand,
                        onOpenAgentTranscript = onOpenAgentTranscript,
                        onPreviewAttachment = onPreviewAttachment,
                        onEditProviderClick = onEditProviderClick,
                        hasProviders = providerConfig.instances.isNotEmpty(),
                        configLoaded = configLoaded,
                        onAddProviderClick = onAddProviderClick,
                        onRestoreBackupClick = onRestoreBackupClick,
                    )

                    ChatStatusDeck(
                        viewModel = viewModel,
                        isStreaming = isStreaming,
                        toolBlocksState = toolBlocksState,
                        onOpenTerminalWithCommand = onOpenTerminalWithCommand,
                        modifier = Modifier.padding(top = 4.dp, bottom = 4.dp),
                    )

                    ChatScreenComposer(
                        sendActions = sendActions,
                        scroll = scroll,
                        mediaLaunchers = mediaLaunchers,
                        composerState = composerState,
                        overlays = overlays,
                        attachments = attachments,
                        chatInputFontScale = appearance.chatInputFontScale,
                        contextUsage = contextUsage,
                        contextUsageHint = contextUsageHint,
                        coroutineScope = coroutineScope,
                        hasBackgroundImage = chatBgState.hasImage,
                        inputText = inputText,
                        isStreaming = isStreaming,
                        messages = messages,
                        modelId = modelId,
                        modelName = modelName,
                        onEditProviderClick = onEditProviderClick,
                        onPreviewAttachment = onPreviewAttachment,
                        pastedTexts = pastedTexts,
                        providerRepository = providerRepository,
                        providerType = providerType,
                        selectedGroupName = selectedGroupName,
                        viewModel = viewModel,
                        voiceScreenItems = voiceScreenItems,
                    )

                    ChatScreenDialogs(
                        overlays = overlays,
                        sessionId = sessionId,
                        inputText = inputText,
                        messages = messages,
                        chatRepository = chatRepository,
                        viewModel = viewModel,
                        onMoveToSession = onMoveToSession,
                    )
                }
            }
        }
        }

        ChatScreenSheetsAndOverlays(
            overlays = overlays,
            sessionId = sessionId,
            viewModel = viewModel,
            providerRepository = providerRepository,
            memoryRepository = memoryRepository,
            skillRepository = skillRepository,
            mcpRepository = mcpRepository,
            availableGroups = availableGroups,
            selectedGroupId = selectedGroupId,
            showBrowserSheet = showBrowserSheet,
            showMemorySheet = showMemorySheet,
            memoryToolRecords = memoryToolRecords,
            reopenModelPickerOnResume = reopenModelPickerOnResume,
            onModelGroupsClick = onModelGroupsClick,
            onEditProviderClick = onEditProviderClick,
        )
    }
}

/**
 * Transcript viewport region: message list, text selection hosts, floating tool bar,
 * TTS capsule, tool detail sheets, and scroll-to-turn/bottom FABs.
 */
@Composable
private fun ChatTranscriptRegion(
    modifier: Modifier,
    toolBlocksState: androidx.compose.runtime.State<List<AssistantBlock>>,
    sessionId: String,
    chatPaneWidthPx: Int,
    window: ChatRenderWindow,
    revealedUsageIds: Set<String>,
    hasOlderMessages: Boolean,
    isStreaming: Boolean,
    canResume: Boolean,
    compactProgress: ChatViewModel.CompactProgress?,
    error: String?,
    pendingQuestionnaire: PendingQuestionnaire?,
    listState: androidx.compose.foundation.lazy.LazyListState,
    scroll: ChatScrollController,
    voiceScreenItems: VoiceScreenItemsHolder,
    inputFocusRequester: FocusRequester,
    keyboardController: androidx.compose.ui.platform.SoftwareKeyboardController?,
    focusManager: androidx.compose.ui.focus.FocusManager,
    coroutineScope: kotlinx.coroutines.CoroutineScope,
    viewModel: ChatViewModel,
    deleteFromHereTargetIdState: androidx.compose.runtime.MutableState<String?>,
    compactAboveTargetIdState: androidx.compose.runtime.MutableState<String?>,
    onOpenTerminalWithCommand: (String) -> Unit,
    onOpenAgentTranscript: (String) -> Unit,
    onPreviewAttachment: (FileItem) -> Unit,
    onEditProviderClick: (String) -> Unit,
    hasProviders: Boolean,
    configLoaded: Boolean,
    onAddProviderClick: (() -> Unit)?,
    onRestoreBackupClick: (() -> Unit)?,
) {
    val context = LocalContext.current

    val messages = window.messages
    Box(modifier = modifier) {
        val callbackDetailBlockState = remember { mutableStateOf<AssistantBlock?>(null) }
        val lastColdPrewarmMsState = remember(sessionId) { mutableStateOf(-1L) }
        val coldOpenSummaryEmittedState = remember(sessionId) { mutableStateOf(false) }
        val screenMountAtMs = remember(sessionId) { System.currentTimeMillis() }

        val bottomReserve = rememberBottomReserveForFloatingTools(window, viewModel, scroll)
        val flatItems = rememberFlattenedChatItems(
            sessionId = sessionId,
            messages = messages,
            viewModel = viewModel,
            listState = listState,
            scroll = scroll,
            voiceScreenItems = voiceScreenItems,
            lastColdPrewarmMsState = lastColdPrewarmMsState,
        )
        val grayedMap = window.compacted

        val messageBounds = remember { MessageBoundsRegistry() }
        val selectionController = remember { SelectionController() }
        DisposableEffect(selectionController, scroll.flatRowIndexByKey) {
            selectionController.documentOrder = chatDocumentOrder { scroll.flatRowIndexByKey.value }
            onDispose { selectionController.documentOrder = null }
        }

        val selectionReader = remember { LazyReadAloudPlayer(context) }
        DisposableEffect(selectionReader) { onDispose { selectionReader.shutdown() } }
        LaunchedEffect(viewModel, selectionReader) {
            viewModel.stopStaleReadAloud.collect { selectionReader.stop() }
        }

        val markdownToolbar = remember(
            context,
            messageBounds,
            viewModel,
            inputFocusRequester,
            keyboardController,
            selectionController,
            selectionReader,
        ) {
            MinisMarkdownTextToolbar(
                context = context,
                registry = messageBounds,
                onAddToInput = { snippet ->
                    viewModel.appendToInputText(snippet)
                    try {
                        inputFocusRequester.requestFocus()
                    } catch (_: IllegalStateException) {
                    }
                    keyboardController?.show()
                },
                onReadAloud = { snippet -> selectionReader.speak(snippet) },
                onReadFromStart = { fullText -> selectionReader.speak(fullText) },
                isStreamingNow = { viewModel.isStreaming.value },
                selectionController = selectionController,
            )
        }
        val safeMutate: (() -> Unit) -> Unit = remember(markdownToolbar, focusManager) {
            { block ->
                markdownToolbar.hide()
                focusManager.clearFocus()
                block()
            }
        }
        val originalMessageId: (String) -> String = remember { { id -> id.substringBefore('#') } }

        val slashMenuOpen by viewModel.showSlashMenu.collectAsStateWithLifecycle()
        val mentionMenuOpenForSpy by viewModel.showMentionMenu.collectAsStateWithLifecycle()
        BackHandler(enabled = slashMenuOpen || mentionMenuOpenForSpy) {
            if (slashMenuOpen) viewModel.setInputText(viewModel.dismissSlashMenu(viewModel.inputText.value))
            if (mentionMenuOpenForSpy) viewModel.dismissMentionMenu()
        }

        CompositionLocalProvider(
            LocalMessageBoundsRegistry provides messageBounds,
            LocalTextToolbar provides markdownToolbar,
            LocalMinisSelectionController provides selectionController,
        ) {
            val listRootCoordsState = remember { mutableStateOf<LayoutCoordinates?>(null) }
            val perfFirstLayoutFired = remember(sessionId) { AtomicBoolean(false) }

            Box(modifier = Modifier.fillMaxSize()) {
                AlwaysStretchOverscrollBox { sharedEffect ->
                    val listControllers = remember(
                        context,
                        coroutineScope,
                        inputFocusRequester,
                        listState,
                        perfFirstLayoutFired,
                        screenMountAtMs,
                        selectionController,
                        selectionReader,
                        viewModel,
                        sharedEffect,
                    ) {
                        ChatMessageListControllers(
                            context = context,
                            coroutineScope = coroutineScope,
                            inputFocusRequester = inputFocusRequester,
                            listState = listState,
                            perfFirstLayoutFired = perfFirstLayoutFired,
                            screenMountAtMs = screenMountAtMs,
                            selectionController = selectionController,
                            selectionReader = selectionReader,
                            viewModel = viewModel,
                            sharedEffect = sharedEffect,
                        )
                    }
                    val listInteractions = remember(
                        callbackDetailBlockState,
                        coldOpenSummaryEmittedState,
                        compactAboveTargetIdState,
                        deleteFromHereTargetIdState,
                        lastColdPrewarmMsState,
                        listRootCoordsState,
                        scroll.userScrolledAwayState,
                        onOpenTerminalWithCommand,
                        onPreviewAttachment,
                        originalMessageId,
                        safeMutate,
                        scroll.tracedScrollToItem,
                    ) {
                        ChatMessageListInteractions(
                            callbackDetailBlockState = callbackDetailBlockState,
                            coldOpenSummaryEmittedState = coldOpenSummaryEmittedState,
                            compactAboveTargetIdState = compactAboveTargetIdState,
                            deleteFromHereTargetIdState = deleteFromHereTargetIdState,
                            lastColdPrewarmMsState = lastColdPrewarmMsState,
                            listRootCoordsState = listRootCoordsState,
                            userScrolledAwayState = scroll.userScrolledAwayState,
                            onOpenTerminalWithCommand = onOpenTerminalWithCommand,
                            onPreviewAttachment = onPreviewAttachment,
                            originalMessageId = originalMessageId,
                            safeMutate = safeMutate,
                            tracedScrollToItem = scroll.tracedScrollToItem,
                        )
                    }
                    ChatScreenMessageList(
                        state = ChatMessageListState(
                            bottomReserve = bottomReserve,
                            canResume = canResume,
                            compactProgress = compactProgress,
                            error = error,
                            flatItems = flatItems,
                            grayedMap = grayedMap,
                            hasOlderMessages = hasOlderMessages,
                            isStreaming = isStreaming,
                            mentionMenuOpenForSpy = mentionMenuOpenForSpy,
                            messages = messages,
                            pendingQuestionnaire = pendingQuestionnaire,
                            revealedUsageIds = revealedUsageIds,
                            sessionId = sessionId,
                            slashMenuOpen = slashMenuOpen,
                        ),
                        controllers = listControllers,
                        interactions = listInteractions,
                    )
                }

                // The full-size overscroll host accepts pointer input even with
                // zero rows. Place setup actions above it so both receive taps.
                if (messages.isEmpty() && !isStreaming) {
                    EmptyChatExpressiveHero(
                        hasProviders = hasProviders,
                        configLoaded = configLoaded,
                        onAddProviderClick = onAddProviderClick,
                        onRestoreBackupClick = onRestoreBackupClick,
                        modifier = Modifier
                            .align(Alignment.Center)
                            .padding(horizontal = 32.dp),
                    )
                }

                SelectionDragTracker(
                    controller = selectionController,
                    listState = listState,
                    listRootCoordinates = { listRootCoordsState.value },
                    reverseLayout = true,
                )
                MinisMarkdownTextToolbarHost(markdownToolbar)
                MinisSelectionToolbarHost(
                    controller = selectionController,
                    contentViewportBounds = {
                        val coords = listRootCoordsState.value
                        if (coords != null && coords.isAttached) {
                            val origin = coords.positionInWindow()
                            Rect(
                                left = origin.x,
                                top = origin.y,
                                right = origin.x + coords.size.width,
                                bottom = origin.y + coords.size.height,
                            )
                        } else null
                    },
                    actions = SelectionToolbarActions(
                        resolveSelectionMarkdown = { selectionController.selectionMessageMarkdown() },
                        onAddToInput = { snippet ->
                            viewModel.appendToInputText(snippet)
                            try {
                                inputFocusRequester.requestFocus()
                            } catch (_: IllegalStateException) {
                            }
                            keyboardController?.show()
                        },
                        onReadAloud = { snippet -> selectionReader.speak(snippet) },
                        onReadFromStart = if (isStreaming) null else {
                            { fullText -> selectionReader.speak(fullText) }
                        },
                    ),
                )
                MinisSelectionHandlesHost(
                    controller = selectionController,
                    listState = listState,
                    reverseLayout = true,
                )
            }
        }

        // The live tool bar now lives in ChatStatusDeck below the transcript, so the
        // only thing floating over the list is the scroll-jump stack (12dp inset).
        val upFabVisible = messages.isNotEmpty() && !scroll.isNearBottom.value
        val downFabVisible =
            scroll.userScrolledAwayState.value && scroll.contentOverflows.value && messages.isNotEmpty()
        val fabStackTopDp = when {
            upFabVisible && downFabVisible -> 12.dp + 48.dp + 8.dp + 40.dp
            downFabVisible -> 12.dp + 48.dp
            upFabVisible -> 12.dp + 40.dp
            else -> 0.dp
        }
        SpeechPlayerCapsule(
            bottomObstructionPx = 0,
            additionalObstructionDp = fabStackTopDp,
            onEditProvider = onEditProviderClick,
        )

        ChatToolDetailSheetsHost(
            toolBlocksState = toolBlocksState,
            callbackDetailBlockState = callbackDetailBlockState,
            viewModel = viewModel,
            onOpenTerminalWithCommand = onOpenTerminalWithCommand,
            onOpenAgentTranscript = onOpenAgentTranscript,
        )

        ChatScrollButtons(
            chatPaneWidthPx = chatPaneWidthPx,
            contentOverflows = scroll.contentOverflows,
            coroutineScope = coroutineScope,
            isNearBottom = scroll.isNearBottom,
            lastJumpedUserIdState = scroll.lastJumpedUserIdState,
            messages = messages,
            scrollToPreviousUserTurn = scroll.scrollToPreviousUserTurn,
            tracedScrollToItem = scroll.tracedScrollToItem,
            userScrolledAwayState = scroll.userScrolledAwayState,
        )
    }
}
