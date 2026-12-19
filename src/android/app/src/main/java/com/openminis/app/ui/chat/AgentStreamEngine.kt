package com.openminis.app.ui.chat

import android.util.Log
import com.openminis.app.agent.Level
import com.openminis.app.agent.LoopCheckResult
import com.openminis.app.agent.jobs.HelperRunner
import com.openminis.app.agent.jobs.HelperWrapUpReason
import com.openminis.app.data.model.AgentContentPart
import com.openminis.app.data.model.AgentToolDefinition
import com.openminis.app.data.model.FallbackStrategy
import com.openminis.app.data.model.LLMError
import com.openminis.app.data.model.LLMMessage
import com.openminis.app.data.model.LLMStreamChunk
import com.openminis.app.data.model.ThinkingLevel
import com.openminis.app.logging.AppLogger
import com.openminis.app.provider.LLMProvider
import com.openminis.app.provider.anthropic.AnthropicProvider
import com.openminis.app.scheduled.PrefilledToolCall
import com.openminis.app.scheduled.ScriptedToolTurn
import com.openminis.app.tools.ToolExecutionResult
import com.openminis.app.ui.chat.ChatViewModel.Companion.TAG
import com.openminis.app.ui.chat.ChatViewModel.Companion.TAG_STREAM
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import com.openminis.app.tools.ToolClock
import kotlinx.coroutines.Job
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import kotlinx.coroutines.yield
import org.json.JSONObject
import java.util.Collections
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.coroutines.coroutineContext

/**
 * Multi-turn streaming agent loop engine.
 *
 * Operates exclusively against [AgentStreamHost] and pure stage helpers in [StreamTurnState.kt]
 * so the orchestration state machine can be reasoned about and unit-tested independently of
 * [ChatViewModel], Android Context, or Room.
 */
internal class AgentStreamEngine(private val host: AgentStreamHost) {

    private class RunState(
        var assistantId: String,
        var loopProvider: LLMProvider,
        var classProviderAtSend: LLMProvider?,
        var loopSystemPrompt: String?,
        var loopGroupId: String?,
        var loopFallbackStrategy: FallbackStrategy,
        val fallbackChain: ModelFallbackChain,
        val turnThinkingLevel: ThinkingLevel,
        val turnCap: Int,
        var pendingScriptedTurn: ScriptedToolTurn?,
    ) {
        val fileSession = com.openminis.app.provider.openai.GptFileSession()
        val allToolBlocks: MutableList<AssistantBlock> = Collections.synchronizedList(mutableListOf())
        val allToolInputs = mutableMapOf<String, String>()
        val fallbackReasons = mutableListOf<String>()
        private val accumulatedTextSb = StringBuilder()
        @Volatile
        private var cachedAccumulatedText: String? = ""
        val accumulatedText: String
            get() = cachedAccumulatedText ?: synchronized(accumulatedTextSb) {
                cachedAccumulatedText ?: accumulatedTextSb.toString().also { cachedAccumulatedText = it }
            }

        fun appendAccumulatedText(delta: String) {
            if (delta.isEmpty()) return
            synchronized(accumulatedTextSb) {
                accumulatedTextSb.append(delta)
                cachedAccumulatedText = null
            }
        }

        fun clearAccumulatedText() {
            synchronized(accumulatedTextSb) {
                accumulatedTextSb.setLength(0)
                cachedAccumulatedText = ""
            }
        }

        var lastContextTokens: Int = 0
        var hasAttemptedOverflowSelfHeal: Boolean = false
        var loopExitedNormally: Boolean = false
        var inLoopCompactions: Int = 0
        var didInjectEmptyToolReminder: Boolean = false
        var scheduledResumeNudgeOwed: Boolean = false
        var didStopStaleReadAloud: Boolean = false
        var helperWrapUpInjected: Boolean = false
        var helperTurnWarningInjected: Boolean = false
        var hasCachedFixedTokens: Boolean = false
        var lastFixedTokensSystemPrompt: String? = null
        var lastFixedTokensTools: List<AgentToolDefinition>? = null
    }

    private inline fun updateToolBlock(
        state: RunState,
        toolId: String,
        transform: (AssistantBlock) -> AssistantBlock?,
    ): Boolean = synchronized(state.allToolBlocks) {
        val idx = state.allToolBlocks.indexOfFirst { it.id == toolId }
        if (idx < 0) return false
        val updated = transform(state.allToolBlocks[idx]) ?: return false
        state.allToolBlocks[idx] = updated
        true
    }

    private fun snapshotToolBlocks(state: RunState): List<AssistantBlock> =
        synchronized(state.allToolBlocks) { ArrayList(state.allToolBlocks) }

    private fun toolBlockMeta(blocks: List<AssistantBlock>): Map<String, AssistantBlock> =
        blocks.filter { it.kind == "tool_use" }.associateBy { it.id }

    private suspend fun publishUi(
        state: RunState,
        content: String = state.accumulatedText,
        isStreaming: Boolean = true,
        blocks: List<AssistantBlock> = snapshotToolBlocks(state),
        isAwaitingModelResponse: Boolean? = null,
    ) {
        withContext(host.uiDispatcher) {
            host.updateAssistantMessage(state.assistantId, content, isStreaming, blocks, isAwaitingModelResponse)
        }
    }

    private enum class PreTurnOutcome { PROCEED, CONTINUE_NEXT_TURN, STOP_LOOP }
    private enum class NoToolCallsOutcome { BREAK_LOOP, CONTINUE_NEXT_TURN }

    suspend fun run(
        provider: LLMProvider,
        systemPrompt: String?,
        fallbackProviders: List<FallbackCandidate> = emptyList(),
        fallbackStrategy: FallbackStrategy = FallbackStrategy.default,
        prefill: List<PrefilledToolCall> = emptyList(),
    ) {
        AppLogger.info(TAG_STREAM, "runAgentLoop ENTER provider=${provider.javaClass.simpleName} historySize=${host.agentHistory.size}")
        logInitialContextShape()

        withContext(host.uiDispatcher) {
            host.clearPendingModelSwitchIfSame(provider)
        }

        val state = RunState(
            assistantId = "assistant_${host.nowMs()}",
            loopProvider = provider,
            classProviderAtSend = host.currentProvider,
            loopSystemPrompt = systemPrompt,
            loopGroupId = host.selectedGroupId,
            loopFallbackStrategy = fallbackStrategy,
            fallbackChain = ModelFallbackChain(host.activeEntryId, fallbackProviders),
            turnThinkingLevel = host.thinkingLevel,
            turnCap = host.helperMaxTurns ?: host.maxAgentTurns,
            pendingScriptedTurn = host.scriptedTurnFor(prefill),
        )
        host.resetInLoopCompactionNoProgress()

        withContext(host.uiDispatcher) {
            host.appendAssistantPlaceholder(state.assistantId, state.turnThinkingLevel)
        }

        try {
            runTurns(state)
        } finally {
            state.fileSession.close()
        }
    }

    private suspend fun runTurns(state: RunState) {
        var turn = -1
        while (true) {
            turn++
            if (turn >= state.turnCap && (host.isHelper || !host.hasActiveGoal())) break
            applyPendingModelSwitchIfNeeded(state, turn)
            host.sanitizeAgentHistory()
            applyHelperHooksAndSteers(state, turn)

            when (runPreTurnContextGuards(state)) {
                PreTurnOutcome.PROCEED -> {}
                PreTurnOutcome.CONTINUE_NEXT_TURN -> continue
                PreTurnOutcome.STOP_LOOP -> {
                    state.loopExitedNormally = true
                    break
                }
            }

            val acc = TurnStreamAccumulator(
                turn = turn,
                turnStartBlockIndex = state.allToolBlocks.size,
            )
            try {
                executeTurnStreamWithRecovery(state, acc)

                val turnText = acc.textSnapshot()
                state.appendAccumulatedText(turnText)

                val assistantParts = mutableListOf<AgentContentPart>()
                if (turnText.isNotEmpty()) assistantParts.add(AgentContentPart.Text(turnText))
                for ((id, name, args) in acc.toolCalls) {
                    assistantParts.add(
                        AgentContentPart.ToolUse(id, name, args, thoughtSignature = acc.toolCallSignatures[id]),
                    )
                    state.allToolInputs[id] = args.toString()
                }
                val turnReasoningContent: String? = acc.turnReasoningBlob
                    ?: acc.turnThinking.toString().takeIf { it.isNotEmpty() }

                host.agentHistory.add(
                    LLMMessage(
                        role = LLMMessage.Role.ASSISTANT,
                        content = turnText,
                        contentParts = assistantParts,
                        reasoningContent = turnReasoningContent,
                    ),
                )

                if (turnText.isEmpty() && acc.toolCalls.isEmpty()) {
                    AppLogger.warning(
                        TAG_STREAM,
                        "empty turn detected: turn=$turn finishReason=${acc.turnFinishReason} " +
                            "reasoningLen=${acc.turnThinking.length} reasoningBlobLen=${acc.turnReasoningBlob?.length ?: -1} " +
                            "model=${state.loopProvider.model.id} provider=${state.loopProvider.name}",
                    )
                }

                if (acc.toolCalls.isEmpty()) {
                    when (handleNoToolCallsCompletion(state, acc, turnReasoningContent)) {
                        NoToolCallsOutcome.BREAK_LOOP -> {
                            state.loopExitedNormally = true
                            break
                        }
                        NoToolCallsOutcome.CONTINUE_NEXT_TURN -> continue
                    }
                }

                executeToolBatchAndPersist(state, acc, turnReasoningContent)

                if (turn == 0) host.generateSessionTitleIfNeeded()

                if (handlePostToolDelegationMute(state, turn)) {
                    state.loopExitedNormally = true
                    break
                }

                tryInjectQueuedPromptBatch(state, turn)
            } finally {
                acc.cancelEarlyToolJobs()
            }
        }

        if (!state.loopExitedNormally) {
            AppLogger.warning(
                TAG_STREAM,
                "runAgentLoop EXIT — hit turn cap=${state.turnCap}${if (host.isHelper) " (helper)" else ""}, finalizing as resumable",
            )
            val snapshot = snapshotToolBlocks(state)
            withContext(host.uiDispatcher) {
                host.finalizeAtTurnLimit(state.assistantId, state.accumulatedText, snapshot)
            }
        } else {
            AppLogger.info(TAG_STREAM, "runAgentLoop EXIT (loop body ended naturally)")
        }
    }

    // ── Stage 1: Model Switch, Helper Hooks & Context Guards ────────────

    private fun logInitialContextShape() {
        runCatching {
            val s = AgentTurnBudget.summarizeContextShape(host.agentHistory)
            AppLogger.info(
                TAG_STREAM,
                "[CtxShape] historySize=${s.historySize} totalChars=${s.totalChars} " +
                    "maxMsgChars=${s.maxMsgChars} maxMsgRole=${s.maxMsgRole} toolResultParts=${s.toolResultParts} " +
                    "imageParts=${s.imageParts} imageBytes=${s.imageBytes} audioB64Chars=${s.audioB64Chars} " +
                    "approxTokens=${s.approxTokens} ${host.memorySnapshotLog()}",
            )
        }
    }

    private suspend fun applyPendingModelSwitchIfNeeded(state: RunState, turn: Int) {
        if (!host.pendingModelSwitch) return
        val switched = withContext(host.uiDispatcher) {
            host.consumePendingModelSwitch(state.loopProvider)
        } ?: return

        state.fallbackChain.rebind(switched.entryId, switched.candidates)
        state.loopGroupId = switched.groupId
        state.loopFallbackStrategy = switched.strategy
        val from = state.loopProvider.model.displayName
        state.loopProvider = switched.provider
        state.classProviderAtSend = switched.provider
        state.loopSystemPrompt = host.systemPromptFor(switched.provider, state.loopSystemPrompt)
        AppLogger.info(
            TAG_STREAM,
            "[SwitchModel] applied at next request: $from → ${switched.provider.model.displayName} turn=${turn + 1}",
        )
    }

    private suspend fun applyHelperHooksAndSteers(state: RunState, turn: Int) {
        if (!host.isHelper) return

        if (!state.helperWrapUpInjected && (host.helperWrapUpRequested || turn == state.turnCap - 1)) {
            state.helperWrapUpInjected = true
            val reason = if (host.helperWrapUpRequested) HelperWrapUpReason.BUDGET else HelperWrapUpReason.TURNS
            appendNoteToHistory(HelperRunner.wrapUpPrompt(reason))
            AppLogger.info(TAG, "[delegate_task] wrap-up turn injected reason=$reason turn=${turn + 1}/${state.turnCap}")
        }

        if (!state.helperWrapUpInjected && !state.helperTurnWarningInjected) {
            val remaining = state.turnCap - 1 - turn
            if (remaining in 1..HelperRunner.TURN_WARNING_LEAD) {
                state.helperTurnWarningInjected = true
                appendNoteToHistory(HelperRunner.turnBudgetWarning(remaining))
                AppLogger.info(TAG, "[subagent_task] turn budget warning injected remaining=$remaining turn=${turn + 1}/${state.turnCap}")
            }
        }

        val steers = host.drainPendingSteers()
        if (steers.isNotEmpty()) {
            val note = steers.joinToString("\n") { "[Course correction from the delegating agent] $it" }
            val steerRowId = host.persistSteerUserMessage(note)
            host.agentHistory.add(LLMMessage(role = LLMMessage.Role.USER, content = note, dbMessageId = steerRowId))
            val steerUi = ChatMessage(
                id = steerRowId ?: "steer_${host.nowMs()}",
                role = "user",
                content = note,
            )
            withContext(host.uiDispatcher) {
                host.insertMessageBeforeAssistant(state.assistantId, steerUi)
            }
            AppLogger.info(TAG, "[subagent_task] steer delivered count=${steers.size} turn=${turn + 1}/${state.turnCap}")
        }
    }

    private fun appendNoteToHistory(note: String) {
        val lastIdx = host.agentHistory.lastIndex
        if (lastIdx >= 0 && host.agentHistory[lastIdx].role == LLMMessage.Role.USER) {
            val last = host.agentHistory[lastIdx]
            host.agentHistory[lastIdx] = if (last.contentParts.isEmpty()) {
                last.copy(content = (last.content + "\n\n" + note).trim())
            } else {
                last.copy(contentParts = last.contentParts + AgentContentPart.Text(note))
            }
        } else {
            host.agentHistory.add(LLMMessage(role = LLMMessage.Role.USER, content = note))
        }
    }

    private suspend fun runPreTurnContextGuards(state: RunState): PreTurnOutcome {
        val activeTools = if (state.helperWrapUpInjected) emptyList() else host.agentTools
        if (!state.hasCachedFixedTokens ||
            state.lastFixedTokensSystemPrompt != state.loopSystemPrompt ||
            (state.lastFixedTokensTools !== activeTools && state.lastFixedTokensTools != activeTools)
        ) {
            host.updateFixedContextTokens(state.loopSystemPrompt, activeTools)
            state.hasCachedFixedTokens = true
            state.lastFixedTokensSystemPrompt = state.loopSystemPrompt
            state.lastFixedTokensTools = activeTools
        }
        host.effectiveContextWindowTokens()?.takeIf { it > 0 }?.let { window ->
            host.offloadContextIfNeeded(window)
        }

        return when (host.inLoopContextCheck(state.inLoopCompactions)) {
            InLoopContextAction.PROCEED -> PreTurnOutcome.PROCEED
            InLoopContextAction.COMPACTED -> {
                state.inLoopCompactions++
                val sealedId = state.assistantId
                val freshAssistantId = "assistant_${host.nowMs()}"
                val snapshot = snapshotToolBlocks(state)
                withContext(host.uiDispatcher) {
                    host.sealAndSwapInLoopCompactBubble(
                        sealedId = sealedId,
                        freshAssistantId = freshAssistantId,
                        accumulatedText = state.accumulatedText,
                        allToolBlocks = snapshot,
                        thinkingLevel = state.turnThinkingLevel,
                    )
                }
                host.clearStreamOverlay(sealedId)
                state.assistantId = freshAssistantId
                state.clearAccumulatedText()
                synchronized(state.allToolBlocks) { state.allToolBlocks.clear() }
                state.allToolInputs.clear()
                AppLogger.info(TAG, "[Compact] in-loop: sealed $sealedId, continuing in $freshAssistantId below the divider")
                PreTurnOutcome.CONTINUE_NEXT_TURN
            }
            InLoopContextAction.STOP -> {
                AppLogger.warning(TAG, "[AutoCompact] stopping turn: context exhausted and compaction cannot recover")
                val snapshot = snapshotToolBlocks(state)
                withContext(host.uiDispatcher) {
                    host.updateAssistantMessage(
                        state.assistantId, state.accumulatedText, false, snapshot,
                        isAwaitingModelResponse = false,
                    )
                    host.clearStreamOverlay(state.assistantId)
                }
                host.appendSystemInfo(
                    text = "Context is full and could not be reduced further. Tap Continue to resume, or start a new chat.",
                    iconKind = "compact",
                )
                host.markLiveInterruptionAndCanResume()
                PreTurnOutcome.STOP_LOOP
            }
        }
    }

    // ── Stage 2: Streaming Attempt + Retry / Overflow Self-Heal / Fallback ─

    private suspend fun executeTurnStreamWithRecovery(state: RunState, acc: TurnStreamAccumulator) {
        var collectDone = false
        var retryAttempt = 0

        while (!collectDone) {
            try {
                collectSingleStreamAttempt(state, acc)
                collectDone = true
                state.fallbackChain.responseSucceeded()
                host.setRetryState(0, 0)
            } catch (e: Exception) {
                if (e is CancellationException && e.cause == null) throw e
                val actual = AgentTurnBudget.unwrapFlowException(e)
                val decision = StreamFailureClassifier.classify(
                    actual = actual,
                    retryAttempt = retryAttempt,
                    retryDelaysSec = host.retryDelaysSec,
                    hasAttemptedOverflowSelfHeal = state.hasAttemptedOverflowSelfHeal,
                    isGroupSession = state.loopGroupId != null,
                    fallbackStrategy = state.loopFallbackStrategy,
                )

                when (decision) {
                    is StreamFailureDecision.RetrySameProvider -> {
                        if (!coroutineContext.isActive) {
                            throw CancellationException("stopped before retry countdown")
                        }
                        retryAttempt = decision.attemptNumber
                        runRetryCountdownAndRollback(state, acc, decision)
                    }
                    is StreamFailureDecision.AttemptOverflowSelfHeal -> {
                        host.setRetryState(0, 0)
                        withContext(host.uiDispatcher) { host.clearInlineError() }
                        state.hasAttemptedOverflowSelfHeal = true
                        host.noteContextOverflow(decision.detail)
                        if (host.offloadLargestPartForOverflow()) {
                            AppLogger.warning(
                                TAG,
                                "[OverflowSelfHeal] GH#352 context-length 400 — offloaded largest part and retrying. detail=${decision.detail.take(200)}",
                            )
                            withContext(host.uiDispatcher) {
                                host.appendSystemInfo(host.stringOverflowSelfHealNotice(), "compact")
                            }
                            discardFailedBlocks(state, acc)
                            acc.resetForRetry()
                            continue
                        }
                        AppLogger.warning(TAG, "[OverflowSelfHeal] GH#352 context-length 400 but nothing was offloadable — surfacing error.")
                        if (!decision.shouldAllowFallbackAfterFail || !tryAdvanceFallbackProvider(state, acc, decision.fallbackReason)) {
                            throwExhaustedOrActual(state, decision.actual, decision.shouldAllowFallbackAfterFail)
                        }
                    }
                    is StreamFailureDecision.TryFallback -> {
                        host.setRetryState(0, 0)
                        withContext(host.uiDispatcher) { host.clearInlineError() }
                        if (!tryAdvanceFallbackProvider(state, acc, decision.reason)) {
                            throwExhaustedOrActual(state, decision.actual, fallbackAllowed = true)
                        }
                    }
                    is StreamFailureDecision.FailTerminal -> {
                        host.setRetryState(0, 0)
                        withContext(host.uiDispatcher) { host.clearInlineError() }
                        throw decision.actual
                    }
                }
            }
        }
    }

    private suspend fun collectSingleStreamAttempt(state: RunState, acc: TurnStreamAccumulator) {
        (state.loopProvider as? AnthropicProvider)?.enhancedCache = host.enhancedCacheEnabled
        val streamStartMs = host.elapsedRealtimeMs()
        val firstChunkSeen = AtomicBoolean(false)
        val diagSid = host.activeSessionId

        val firstChunkWatchdog = host.backgroundScope.launch(host.ioDispatcher) {
            var waited = 0L
            while (!firstChunkSeen.get()) {
                delay(host.firstChunkWatchdogIntervalMs)
                if (firstChunkSeen.get()) break
                waited += host.firstChunkWatchdogIntervalMs
                println(
                    "[T-STALL-DIAG] stream NO-FIRST-CHUNK sid=$diagSid turn=${acc.turn} " +
                        "waitedMs=$waited provider=${state.loopProvider.javaClass.simpleName}",
                )
            }
        }

        try {
            val scriptedTurn = state.pendingScriptedTurn?.takeUnless { state.helperWrapUpInjected }
            state.pendingScriptedTurn = null
            acc.isScriptedTurn = scriptedTurn != null
            acc.cancelEarlyToolJobs()
            if (!acc.isScriptedTurn && !state.helperWrapUpInjected) {
                val earlyJob = SupervisorJob(coroutineContext[Job])
                acc.earlyToolJob = earlyJob
                acc.earlyToolScope = CoroutineScope(earlyJob + host.ioDispatcher)
                acc.earlyToolSemaphore = Semaphore(host.maxConcurrentTools)
            }

            val turnChunks: Flow<LLMStreamChunk> = if (scriptedTurn != null) {
                AppLogger.info(
                    TAG_STREAM,
                    "[ScheduledPrefill] turn=${acc.turn} streaming ${scriptedTurn.calls.size} prefilled tool call(s)",
                )
                flowOf(*scriptedTurn.asStreamChunks().toTypedArray())
            } else {
                // Drain at the request boundary, including the first send, retries and
                // provider switches. Keep the marker outside speculative response blocks.
                if (!host.isHelper && host.hasPendingToolSteers() && deliverCorrections(state)) {
                    acc.turnStartBlockIndex = snapshotToolBlocks(state).size
                }
                val outboundHistory = host.prepareOutboundRequestHistory(state.lastContextTokens)
                // Warm only the meter for subsequent checks; never postpone network dispatch.
                acc.earlyToolScope?.launch {
                    com.openminis.app.data.ModelTokenMeter.prepare(outboundHistory, state.loopProvider.model.id)
                }
                val dispatchInputTokens = host.recordOutboundDispatch(outboundHistory, state.loopProvider.model)
                val maxTokens = host.dynamicMaxTokens(state.loopProvider, dispatchInputTokens)
                val responseStream = state.loopProvider.streamMessage(
                    messages = outboundHistory,
                    systemPrompt = state.loopSystemPrompt,
                    maxTokens = maxTokens,
                    tools = if (state.helperWrapUpInjected) emptyList() else host.agentTools,
                    thinkingLevel = if (state.loopProvider.model.supportsReasoning == true) host.thinkingLevel else ThinkingLevel.OFF,
                )
                if (state.helperWrapUpInjected) responseStream
                else responseStream.flowOn(com.openminis.app.provider.ChatSearchScope() + state.fileSession)
            }

            turnChunks.collect { chunk ->
                if (firstChunkSeen.compareAndSet(false, true)) {
                    host.setRetryState(0, 0)
                }
                handleStreamChunk(state, acc, chunk)
            }

            // An unfinished call may be displayed, never synthesized as complete.
            val partial = flushUnfinishedPreviews(state, acc)
            if (partial && !acc.pendingText && !acc.hasUnflushedThinking) {
                publishUi(state, content = acc.withPrefix(state.accumulatedText))
            }
            if (acc.hasUnflushedThinking) {
                flushThinkingBlock(state, acc, publishUi = !acc.pendingText, markDone = true)
            } else if (acc.turnThinking.isNotEmpty()) {
                markThinkingBlockDone(state, acc)
            }
            if (acc.pendingText) {
                acc.pendingText = false
                acc.materializeActiveTextBlock(state.allToolBlocks, state.loopProvider.streamTextIsMonolithic)
                val turnSnap = acc.withPrefix(state.accumulatedText)
                val snapshot = snapshotToolBlocks(state)
                withContext(host.uiDispatcher) {
                    host.publishJitterProbe("final-flush", turnSnap.length)
                    host.updateAssistantMessage(state.assistantId, turnSnap, true, snapshot)
                }
            }
            acc.resetThrottleState()
        } finally {
            firstChunkWatchdog.cancel()
            acc.turnStreamMs += (host.elapsedRealtimeMs() - streamStartMs).coerceAtLeast(0L)
        }
    }

    private suspend fun handleStreamChunk(
        state: RunState,
        acc: TurnStreamAccumulator,
        chunk: LLMStreamChunk,
    ) {
        when (chunk) {
            is LLMStreamChunk.ThinkingDelta -> handleThinkingDelta(state, acc, chunk)
            is LLMStreamChunk.Text -> handleTextDelta(state, acc, chunk)
            is LLMStreamChunk.ToolUseStart -> handleToolUseStart(state, acc, chunk)
            is LLMStreamChunk.ToolInputDelta -> handleToolInputDelta(state, acc, chunk)
            is LLMStreamChunk.ToolCallComplete -> handleToolCallComplete(state, acc, chunk)
            is LLMStreamChunk.Usage -> handleUsageChunk(state, acc, chunk)
            is LLMStreamChunk.ReasoningContent -> acc.turnReasoningBlob = chunk.content
            is LLMStreamChunk.Finished -> acc.turnFinishReason = chunk.stopReason
            is LLMStreamChunk.Started,
            is LLMStreamChunk.MediaAttachment -> Unit
        }
    }

    private suspend fun handleThinkingDelta(
        state: RunState,
        acc: TurnStreamAccumulator,
        chunk: LLMStreamChunk.ThinkingDelta,
    ) {
        val isFirstChunk = acc.turnThinking.isEmpty() || acc.thinkingClosed
        acc.thinkingClosed = false
        acc.turnThinking.append(chunk.text)
        acc.hasUnflushedThinking = true
        if (isFirstChunk) {
            host.onThinkingPhaseChanged(true)
        }
        val nowMs = host.nowMs()
        if (StreamThrottlePolicy.shouldFlushThinking(
                totalLen = acc.turnThinking.length,
                elapsedSinceLastMs = nowMs - acc.lastThinkingUiUpdateMs,
                isFirstChunk = isFirstChunk,
            )
        ) {
            flushThinkingBlock(state, acc, nowMs = nowMs, publishUi = true)
        }
    }

    private suspend fun flushThinkingBlock(
        state: RunState,
        acc: TurnStreamAccumulator,
        nowMs: Long = host.nowMs(),
        publishUi: Boolean,
        markDone: Boolean = false,
    ) {
        if (acc.turnThinking.isEmpty()) return
        val content = acc.turnThinking.toString()
        val thinkId = "thinking_${acc.turn}"
        synchronized(state.allToolBlocks) {
            val thinkIdx = state.allToolBlocks.indexOfFirst { it.kind == "thinking" && it.id == thinkId }
            if (thinkIdx < 0) {
                state.allToolBlocks.add(
                    if (markDone) {
                        AssistantBlock(
                            id = thinkId,
                            kind = "thinking",
                            content = content,
                            toolTitle = "Thinking",
                            toolStatus = ToolBlockStatus.SUCCESS,
                        )
                    } else {
                        AssistantBlock(
                            id = thinkId,
                            kind = "thinking",
                            content = content,
                            toolTitle = "Thinking",
                        )
                    },
                )
            } else {
                val prev = state.allToolBlocks[thinkIdx]
                state.allToolBlocks[thinkIdx] = prev.copy(
                    content = content,
                    toolStatus = if (markDone) ToolBlockStatus.SUCCESS else prev.toolStatus,
                )
            }
        }
        acc.lastThinkingUiUpdateMs = nowMs
        acc.hasUnflushedThinking = false
        if (publishUi) {
            publishUi(state, content = acc.withPrefix(state.accumulatedText))
        }
    }

    private suspend fun handleTextDelta(
        state: RunState,
        acc: TurnStreamAccumulator,
        chunk: LLMStreamChunk.Text,
    ) {
        host.onThinkingPhaseChanged(false)
        if (!state.didStopStaleReadAloud) {
            state.didStopStaleReadAloud = true
            host.emitStopStaleReadAloud()
        }
        markThinkingBlockDone(state, acc)

        val start = acc.textLength
        acc.appendText(chunk.text)
        val monolithic = state.loopProvider.streamTextIsMonolithic
        synchronized(state.allToolBlocks) {
            val lastIdx = state.allToolBlocks.lastIndex
            if (monolithic && acc.turnTextBlockIdx >= 0 && acc.textBlockStart >= 0) {
                if (!acc.loggedPostToolTextMerge &&
                    state.allToolBlocks.subList(acc.turnTextBlockIdx + 1, state.allToolBlocks.size).any { it.kind == "tool_use" }
                ) {
                    acc.loggedPostToolTextMerge = true
                    AppLogger.info(
                        TAG_STREAM,
                        "[T-android-tool-splits-reply-fix] post-tool_calls content delta merged into pre-tool text block (model=${state.loopProvider.model.id})",
                    )
                }
            } else if (monolithic || lastIdx < 0 || state.allToolBlocks[lastIdx].kind != "text" || acc.textBlockStart < 0) {
                acc.textBlockStart = start
                val block = AssistantBlock(
                    id = "text_${acc.turn}_${state.allToolBlocks.size}",
                    kind = "text",
                    content = chunk.text,
                )
                if (monolithic) {
                    val firstToolIdx = (acc.turnStartBlockIndex until state.allToolBlocks.size)
                        .firstOrNull { state.allToolBlocks[it].kind == "tool_use" }
                    if (firstToolIdx != null) {
                        state.allToolBlocks.add(firstToolIdx, block)
                        acc.turnTextBlockIdx = firstToolIdx
                    } else {
                        state.allToolBlocks.add(block)
                        acc.turnTextBlockIdx = state.allToolBlocks.lastIndex
                    }
                } else {
                    state.allToolBlocks.add(block)
                }
            }
        }

        val len = acc.textLength
        val nowMs = host.nowMs()
        if (acc.lastFlushedLen == 0 || StreamThrottlePolicy.shouldFlushText(len, len - acc.lastFlushedLen, chunk.text, nowMs - acc.lastUiUpdateMs)) {
            acc.lastUiUpdateMs = nowMs
            acc.lastFlushedLen = len
            acc.pendingText = false
            acc.materializeActiveTextBlock(state.allToolBlocks, monolithic)
            val turnSnap = acc.withPrefix(state.accumulatedText)
            val snapshot = snapshotToolBlocks(state)
            withContext(host.uiDispatcher) {
                host.publishJitterProbe("publish", turnSnap.length)
                host.updateAssistantMessage(state.assistantId, turnSnap, true, snapshot)
            }
        }
    }

    private suspend fun handleToolUseStart(
        state: RunState,
        acc: TurnStreamAccumulator,
        chunk: LLMStreamChunk.ToolUseStart,
    ) {
        val toolUseId = acc.deduplicator.dedupeStart(chunk.id) { raw, count, renamed ->
            AppLogger.warning(TAG_STREAM, "[ToolDedupe] duplicate tool_call id on stream start: '$raw' #$count -> renamed '$renamed'")
        }
        markThinkingBlockDone(state, acc)

        if (acc.textLength > 0 && acc.pendingText) {
            acc.pendingText = false
            acc.lastUiUpdateMs = host.nowMs()
            acc.lastFlushedLen = acc.textLength
            acc.materializeActiveTextBlock(state.allToolBlocks, state.loopProvider.streamTextIsMonolithic)
            if (!state.loopProvider.streamTextIsMonolithic) {
                acc.textBlockStart = -1
            }
            val turnSnap = acc.withPrefix(state.accumulatedText)
            val snapshot = snapshotToolBlocks(state)
            withContext(host.uiDispatcher) {
                host.publishJitterProbe("pretool-flush", turnSnap.length)
                host.updateAssistantMessage(state.assistantId, turnSnap, true, snapshot)
            }
            yield()
        }

        acc.previews[toolUseId] = TurnStreamAccumulator.ToolPreview(StreamThrottlePolicy.toolInputGateMs(chunk.name))

        acc.clocks[toolUseId] = ToolClock(host::elapsedRealtimeMs)
        val addedSnapshot = synchronized(state.allToolBlocks) {
            if (state.allToolBlocks.none { it.id == toolUseId }) {
                state.allToolBlocks.add(
                    AssistantBlock(
                        id = toolUseId,
                        kind = "tool_use",
                        toolName = chunk.name,
                        toolStatus = ToolBlockStatus.STREAMING,
                        toolTitle = ChatPayloadCodec.friendlyToolTitle(chunk.name),
                        startTimeMs = host.nowMs(),
                    ),
                )
                ArrayList(state.allToolBlocks)
            } else {
                null
            }
        }
        if (addedSnapshot != null) {
            publishUi(state, content = acc.withPrefix(state.accumulatedText), blocks = addedSnapshot)
        }
    }

    private suspend fun handleToolInputDelta(
        state: RunState,
        acc: TurnStreamAccumulator,
        chunk: LLMStreamChunk.ToolInputDelta,
    ) {
        val id = acc.deduplicator.dedupeInput(chunk.id)
        if (host.toolInputChunkRingMax > 0) acc.rawInputs[id] = chunk
        val preview = acc.previews[id] ?: return
        val now = host.elapsedRealtimeMs()
        val last = preview.lastPublished
        if (last != null && now - last < preview.gateMs) {
            preview.pending = chunk
            return
        }
        preview.pending = null
        preview.lastPublished = now
        if (applyPreview(state, id, chunk)) publishUi(state, content = acc.withPrefix(state.accumulatedText))
    }

    private fun applyPreview(state: RunState, id: String, chunk: LLMStreamChunk.ToolInputDelta): Boolean {
        val input = chunk.accumulated
        val title = ChatPayloadCodec.extractPartialStringValue("tool_title", input)
        return updateToolBlock(state, id) { prev ->
            if (prev.toolStatus != ToolBlockStatus.STREAMING) return@updateToolBlock null
            prev.copy(toolArgs = input, toolTitle = title?.takeIf { it.isNotEmpty() } ?: prev.toolTitle, content = "")
        }
    }

    private fun flushUnfinishedPreviews(state: RunState, acc: TurnStreamAccumulator): Boolean {
        var changed = false
        for ((id, preview) in acc.previews) {
            val chunk = preview.pending ?: continue
            preview.pending = null
            if (applyPreview(state, id, chunk)) changed = true
        }
        return changed
    }

    private suspend fun handleToolCallComplete(
        state: RunState,
        acc: TurnStreamAccumulator,
        chunk: LLMStreamChunk.ToolCallComplete,
    ) {
        val toolCompleteId = acc.deduplicator.dedupeComplete(chunk.id)
        acc.previews.remove(toolCompleteId)
        // Complete, parsed arguments supersede the raw stream. Only an empty
        // object is eligible for the existing explicit truncation repair.
        if (chunk.args.length() != 0) acc.rawInputs.remove(toolCompleteId)
        acc.clocks.getOrPut(toolCompleteId) { ToolClock(host::elapsedRealtimeMs) }.received()
        acc.toolCalls.add(Triple(toolCompleteId, chunk.name, chunk.args))
        chunk.thoughtSignature?.let { acc.toolCallSignatures[toolCompleteId] = it }

        val providedTitle = chunk.args.optString("tool_title", "").takeIf { it.isNotEmpty() }
        val argsText = chunk.args.toString()
        val updated = updateToolBlock(state, toolCompleteId) { prev ->
            prev.copy(
                toolStatus = ToolBlockStatus.PENDING,
                toolTitle = providedTitle ?: ChatPayloadCodec.friendlyToolTitle(chunk.name),
                toolArgs = argsText,
                content = "",
                thoughtSignature = chunk.thoughtSignature ?: prev.thoughtSignature,
            )
        }
        if (updated) {
            publishUi(state, content = acc.withPrefix(state.accumulatedText))
        }

        maybeStartEarlyReadOnlyTool(state, acc, toolCompleteId, chunk.name, chunk.args, argsText)
    }

    /**
     * Begin executing pure read-only tools (`file_read`, `read_image`, `memory_get`)
     * as soon as their arguments finish streaming, hiding I/O behind the remaining
     * LLM stream. Only the current attempt may publish an early result. History and
     * loop detection are still committed in stream order after a successful finish.
     */
    private fun maybeStartEarlyReadOnlyTool(
        state: RunState,
        acc: TurnStreamAccumulator,
        toolId: String,
        name: String,
        args: JSONObject,
        argsText: String,
    ) {
        val earlyScope = acc.earlyToolScope ?: return
        val earlySem = acc.earlyToolSemaphore ?: return
        if (toolId in acc.earlyToolJobs || acc.toolCalls.lastOrNull()?.first != toolId) return
        if (!ToolDependencyScheduler.canStartEarly(acc.toolCalls, acc.isScriptedTurn, state.helperWrapUpInjected)) return
        val fileCommand = name == "shell_execute"
        // Defer malformed calls to batch repair. Never mutate streamed input speculatively.
        if (ToolCallPrecheck.validate(name, args, host.agentTools) != null) return
        val snapshot = JSONObject(argsText)
        val prepared = ToolCallPrecheck.prepare(name, snapshot, acc.repairTail(toolId, snapshot), host.agentTools)
        if (prepared.repairs.isNotEmpty()) return
        val paramsMap = ChatPayloadCodec.parseToolParams(argsText)
        if (!ScriptedToolTurn.isScriptedId(toolId) &&
            host.toolLoopDetector.check(name, paramsMap).level == Level.CRITICAL
        ) {
            return
        }
        val liveTextSnapshot = acc.withPrefix(state.accumulatedText)
        val clock = acc.clocks.getValue(toolId)
        clock.eligible()
        acc.earlyToolJobs[toolId] = earlyScope.async(clock) {
            val result = earlySem.withPermit {
                clock.begin()
                try {
                    if (fileCommand) Result.success(host.readHostFileEarly(snapshot))
                    else Result.success(
                        host.executeTool(
                            name = name,
                            argsJson = argsText,
                            toolId = toolId,
                            toolBlocks = state.allToolBlocks,
                            assistantId = state.assistantId,
                            currentText = liveTextSnapshot,
                        ),
                    )
                } catch (ce: CancellationException) {
                    throw ce
                } catch (t: Throwable) {
                    Result.failure(t)
                } finally { clock.end() }
            }
            val ready = result.getOrNull()
            if (ready != null && (fileCommand || name == "file_search" || name == "file_read" || name == "repo_map")) {
                withContext(host.uiDispatcher) {
                    if (acc.clocks[toolId] === clock) {
                        var preview: AssistantBlock? = null
                        updateToolBlock(state, toolId) { block ->
                            if (block.toolStatus != ToolBlockStatus.PENDING) return@updateToolBlock null
                            val t = clock.snapshot()
                            block.copy(content = ready.output, durationMs = t.runMs, timing = t,
                                toolStatus = when {
                                    ready.timedOut -> ToolBlockStatus.TIMEOUT
                                    ready.success -> ToolBlockStatus.SUCCESS
                                    else -> ToolBlockStatus.FAILED
                                }).also { preview = it }
                        }
                        preview?.let { host.publishEarlyToolBlock(state.assistantId, it) }
                    }
                }
            }
            result
        }
    }

    private suspend fun handleUsageChunk(
        state: RunState,
        acc: TurnStreamAccumulator,
        chunk: LLMStreamChunk.Usage,
    ) {
        val previous = acc.lastUsage
        acc.lastUsage = chunk.usage
        if (previous != null && previous.latestContextTokens == chunk.usage.latestContextTokens &&
            previous.inputTokens == chunk.usage.inputTokens && previous.cacheReadInputTokens == chunk.usage.cacheReadInputTokens &&
            previous.cacheCreationInputTokens == chunk.usage.cacheCreationInputTokens) return
        if (chunk.usage.latestContextTokens > 0) {
            state.lastContextTokens = chunk.usage.latestContextTokens
        } else if (chunk.usage.inputTokens > 0) {
            state.lastContextTokens = chunk.usage.inputTokens +
                (chunk.usage.cacheReadInputTokens ?: 0) +
                (chunk.usage.cacheCreationInputTokens ?: 0)
        }
        if (state.lastContextTokens > 0) {
            host.updateLastTurnContextTokens(state.lastContextTokens)
            host.calibrateContextUsage(state.lastContextTokens)
            withContext(host.uiDispatcher) {
                host.publishContextUsage(crossingOnly = true)
            }
        }
    }

    private fun markThinkingBlockDone(state: RunState, acc: TurnStreamAccumulator) {
        if (acc.turnThinking.isEmpty() || acc.thinkingClosed) return
        acc.thinkingClosed = true
        val thinkId = "thinking_${acc.turn}"
        val latestContent = if (acc.hasUnflushedThinking) acc.turnThinking.toString() else null
        synchronized(state.allToolBlocks) {
            val thinkIdx = state.allToolBlocks.indexOfFirst { it.kind == "thinking" && it.id == thinkId }
            if (thinkIdx < 0) {
                if (latestContent != null) {
                    state.allToolBlocks.add(
                        AssistantBlock(
                            id = thinkId,
                            kind = "thinking",
                            content = latestContent,
                            toolTitle = "Thinking",
                            toolStatus = ToolBlockStatus.SUCCESS,
                        ),
                    )
                }
            } else {
                val prev = state.allToolBlocks[thinkIdx]
                if (latestContent != null || prev.toolStatus != ToolBlockStatus.SUCCESS) {
                    state.allToolBlocks[thinkIdx] = prev.copy(
                        content = latestContent ?: prev.content,
                        toolStatus = ToolBlockStatus.SUCCESS,
                    )
                }
            }
        }
        acc.hasUnflushedThinking = false
    }

    private fun discardFailedBlocks(state: RunState, acc: TurnStreamAccumulator) {
        synchronized(state.allToolBlocks) {
            while (state.allToolBlocks.size > acc.turnStartBlockIndex) state.allToolBlocks.removeAt(state.allToolBlocks.lastIndex)
        }
    }

    private suspend fun runRetryCountdownAndRollback(
        state: RunState,
        acc: TurnStreamAccumulator,
        decision: StreamFailureDecision.RetrySameProvider,
    ) {
        Log.w(
            TAG,
            "🔁 Transient error on ${state.loopProvider.model.displayName}, retry ${decision.attemptNumber}/${host.retryDelaysSec.size} in ${decision.delaySec}s: ${decision.errorDescription}",
        )
        withContext(host.uiDispatcher) {
            host.setRetryState(decision.attemptNumber, decision.delaySec)
            host.setTransientInlineError("${decision.errorDescription} — retrying (${decision.attemptNumber}/${host.retryDelaysSec.size})…")
        }
        try {
            for (remaining in decision.delaySec downTo 1) {
                host.setRetryCountdown(remaining)
                delay(1_000L)
            }
        } catch (ce: CancellationException) {
            host.clearRetryAttemptOnly()
            throw ce
        } finally {
            host.setRetryCountdown(0)
        }
        withContext(host.uiDispatcher) { host.clearInlineError() }

        val rolledBackSnapshot = synchronized(state.allToolBlocks) {
            if (state.allToolBlocks.size > acc.turnStartBlockIndex) {
                while (state.allToolBlocks.size > acc.turnStartBlockIndex) {
                    state.allToolBlocks.removeAt(state.allToolBlocks.size - 1)
                }
                ArrayList(state.allToolBlocks)
            } else {
                null
            }
        }
        if (rolledBackSnapshot != null) {
            publishUi(state, content = state.accumulatedText, blocks = rolledBackSnapshot)
        }
        acc.resetForRetry()
    }

    private suspend fun tryAdvanceFallbackProvider(
        state: RunState,
        acc: TurnStreamAccumulator,
        reason: String,
    ): Boolean {
        val nextCandidate = state.fallbackChain.next { tried ->
            host.fallbackCandidates(
                primary = state.loopProvider,
                activeEntryId = state.fallbackChain.currentEntryId,
                groupId = state.loopGroupId,
                excludeEntryIds = tried,
            )
        } ?: return false

        discardFailedBlocks(state, acc)
        val next = nextCandidate.provider
        val isRealModelChange = next.model.id != state.loopProvider.model.id
        state.fallbackReasons.add("⚠️ ${state.loopProvider.model.displayName}: $reason")
        Log.i(TAG, "🔀 $reason on ${state.loopProvider.model.displayName}, switching to ${next.model.displayName} (realModelChange=$isRealModelChange)")
        state.loopProvider = next
        state.loopSystemPrompt = host.systemPromptFor(next, state.loopSystemPrompt)

        val userSwitchedMidTurn = !ChatViewModel.fallbackMayRebindSession(host.currentProvider, state.classProviderAtSend)
        if (userSwitchedMidTurn) {
            AppLogger.info(TAG_STREAM, "[SwitchModel] fallback to ${next.model.displayName} stays turn-local — user switched model mid-turn")
        } else {
            state.classProviderAtSend = next
            host.adoptFallbackBinding(nextCandidate, next, isRealModelChange)
        }

        val infoText = state.fallbackReasons.joinToString("\n") + "\n🔄 Switched to ${state.loopProvider.model.displayName}"
        val fallbackSnapshot = synchronized(state.allToolBlocks) {
            state.allToolBlocks.removeAll { it.kind == "info" }
            state.allToolBlocks.add(
                0,
                AssistantBlock(
                    id = "fallback_info_${acc.turn}",
                    kind = "info",
                    content = infoText,
                    toolTitle = "Switched model",
                    toolStatus = ToolBlockStatus.SUCCESS,
                ),
            )
            ArrayList(state.allToolBlocks)
        }
        acc.turnStartBlockIndex = fallbackSnapshot.size
        publishUi(state, content = state.accumulatedText, blocks = fallbackSnapshot)
        acc.resetForRetry()
        return true
    }

    private fun throwExhaustedOrActual(
        state: RunState,
        actual: Throwable,
        fallbackAllowed: Boolean,
    ): Nothing {
        if (fallbackAllowed) {
            val skipped = host.unavailableGroupMembers()
            if (state.fallbackReasons.isNotEmpty() || skipped.isNotEmpty()) {
                val trail = (state.fallbackReasons + skipped).joinToString("\n")
                val finalDesc = actual.message ?: actual.toString()
                throw LLMError.ProviderError("$trail\n$finalDesc")
            }
        }
        throw actual
    }

    // ── Stage 3: No-Tool-Calls Completion & Empty/Resume Recovery ───────

    private suspend fun handleNoToolCallsCompletion(
        state: RunState,
        acc: TurnStreamAccumulator,
        turnReasoningContent: String?,
    ): NoToolCallsOutcome {
        AppLogger.info(TAG_STREAM, "runAgentLoop turn=${acc.turn} no tool calls → break (finishReason=${acc.turnFinishReason})")
        val blocksSnapshot = snapshotToolBlocks(state)
        val turnParts = ChatPayloadCodec.buildTurnParts(blocksSnapshot, acc.turnStartBlockIndex, state.allToolInputs)
        val blockMeta = toolBlockMeta(blocksSnapshot)
        val assistantRowId = host.persistAssistantTurn(
            turnParts = turnParts,
            usage = acc.lastUsage,
            reasoningContent = turnReasoningContent,
            blockMeta = blockMeta,
            uiAssistantId = state.assistantId,
            streamMs = acc.turnStreamMs,
        )

        if (assistantRowId != null && host.agentHistory.lastOrNull()?.role == LLMMessage.Role.ASSISTANT) {
            val i = host.agentHistory.lastIndex
            host.agentHistory[i] = host.agentHistory[i].copy(dbMessageId = assistantRowId)
        }
        if (acc.turnFinishReason != null && acc.turn + 1 < state.turnCap &&
            acc.textSnapshot().isNotBlank() && host.hasPendingToolSteers() && deliverCorrections(state)) {
            if (acc.turn == 0) host.generateSessionTitleIfNeeded()
            state.appendAccumulatedText("\n\n")
            return NoToolCallsOutcome.CONTINUE_NEXT_TURN
        }
        publishUi(state, isStreaming = false, blocks = blocksSnapshot)

        val hasVisibleContent = state.accumulatedText.isNotBlank() ||
            blocksSnapshot.any { it.kind == "tool_use" || (it.kind == "text" && it.content.isNotBlank()) }

        if (acc.turnFinishReason == null && hasVisibleContent) {
            AppLogger.warning(
                TAG_STREAM,
                "stream closed without a finish reason after ${state.accumulatedText.length} chars — surfacing as interrupted (turn=${acc.turn})",
            )
            withContext(host.uiDispatcher) {
                host.setInlineError(host.stringStreamDroppedPartial())
            }
            host.markLiveInterruptionAndCanResume()
            return NoToolCallsOutcome.BREAK_LOOP
        }

        val isEmptyTurn = EmptyTurnRecovery.shouldClassifyAsEmptyTurn(
            hasText = hasVisibleContent,
            hasToolCall = false,
            stopReason = acc.turnFinishReason,
        )
        if (isEmptyTurn) {
            when (val plan = EmptyTurnRecovery.plan(host.agentHistory, state.didInjectEmptyToolReminder)) {
                is EmptyTurnRecovery.Plan.NudgeExistingPart -> {
                    state.didInjectEmptyToolReminder = true
                    host.agentHistory.removeAt(host.agentHistory.size - 1)
                    val tail = host.agentHistory[plan.tailIndex]
                    val newParts = tail.contentParts.toMutableList()
                    newParts[plan.partIndex] = when (val part = newParts[plan.partIndex]) {
                        is AgentContentPart.ToolResult -> part.copy(content = part.content + EmptyTurnRecovery.REMINDER)
                        is AgentContentPart.Text -> AgentContentPart.Text(part.text + EmptyTurnRecovery.REMINDER)
                        else -> part
                    }
                    host.agentHistory[plan.tailIndex] = tail.copy(contentParts = newParts)
                    return NoToolCallsOutcome.CONTINUE_NEXT_TURN
                }
                is EmptyTurnRecovery.Plan.AppendStandalone -> {
                    state.didInjectEmptyToolReminder = true
                    host.agentHistory.removeAt(host.agentHistory.size - 1)
                    host.agentHistory.add(
                        LLMMessage(
                            role = LLMMessage.Role.USER,
                            content = EmptyTurnRecovery.REMINDER,
                            contentParts = listOf(AgentContentPart.Text(EmptyTurnRecovery.REMINDER)),
                        ),
                    )
                    return NoToolCallsOutcome.CONTINUE_NEXT_TURN
                }
                is EmptyTurnRecovery.Plan.GiveUp -> Unit
            }

            val window = host.effectiveContextWindowTokens()
            val usedCtx = acc.lastUsage?.latestContextTokens ?: 0
            val contextNearFull = window != null && window > 0 && usedCtx > 0 &&
                usedCtx.toDouble() / window.toDouble() > 0.70
            val hint = when {
                state.didInjectEmptyToolReminder -> host.stringEmptyAfterTool()
                contextNearFull -> host.stringEmptyContextLarge()
                else -> host.stringEmptyGeneric()
            }
            withContext(host.uiDispatcher) { host.setInlineError(hint) }
        }

        val cleanStop = acc.turnFinishReason == "stop" || acc.turnFinishReason == "end_turn"
        val userPromptWaiting = host.promptQueue.any { it.origin == QueuedPromptOrigin.USER }
        if (state.scheduledResumeNudgeOwed && !isEmptyTurn && cleanStop && !userPromptWaiting) {
            state.scheduledResumeNudgeOwed = false
            val nudge = ChatMessage.SCHEDULED_RESUME_NUDGE_TEXT
            host.agentHistory.add(
                LLMMessage(
                    role = LLMMessage.Role.USER,
                    content = nudge,
                    contentParts = listOf(AgentContentPart.Text(nudge)),
                ),
            )
            host.persistHiddenUserNudgeAsync(nudge)
            withContext(host.uiDispatcher) {
                host.updateAssistantMessage(state.assistantId, state.accumulatedText, true, blocksSnapshot)
            }
            return NoToolCallsOutcome.CONTINUE_NEXT_TURN
        }

        // Autonomous Goal Mode (`/goal`) Stop Hook: block premature stops while a goal
        // is still active, unless the user queued a follow-up or subagents are running
        // (waits for helpers cleanly, matching Antigravity's `/goal` semantics).
        if (!host.isHelper && host.hasActiveGoal() && !isEmptyTurn && cleanStop && !userPromptWaiting && !host.hasRunningHelpers()) {
            val goalNudge = host.recordGoalStopHookContinuation()
            if (goalNudge != null) {
                AppLogger.info(TAG_STREAM, "[GoalMode] stop hook intercepted turn=${acc.turn} — prompting self-audit and continuation")
                host.agentHistory.add(
                    LLMMessage(
                        role = LLMMessage.Role.USER,
                        content = goalNudge,
                        contentParts = listOf(AgentContentPart.Text(goalNudge)),
                    ),
                )
                host.persistHiddenUserNudgeAsync(goalNudge)
                withContext(host.uiDispatcher) {
                    host.updateAssistantMessage(state.assistantId, state.accumulatedText, true, blocksSnapshot, isAwaitingModelResponse = true)
                }
                return NoToolCallsOutcome.CONTINUE_NEXT_TURN
            }
        }

        if (HelperRunner.shouldContinueForSteer(
                isHelper = host.isHelper,
                isEmptyTurn = isEmptyTurn,
                turn = acc.turn,
                turnCap = state.turnCap,
                pendingSteers = host.pendingSteerCount,
            )
        ) {
            withContext(host.uiDispatcher) {
                host.updateAssistantMessage(state.assistantId, state.accumulatedText, true, blocksSnapshot)
            }
            host.setCanResume(false)
            return NoToolCallsOutcome.CONTINUE_NEXT_TURN
        }

        if (acc.turn == 0) host.generateSessionTitleIfNeeded()
        return NoToolCallsOutcome.BREAK_LOOP
    }

    // ── Stage 4: Bounded Concurrent Tool Batch Execution & Persistence ──

    private suspend fun executeToolBatchAndPersist(
        state: RunState,
        acc: TurnStreamAccumulator,
        turnReasoningContent: String?,
    ) {
        AppLogger.info(TAG_STREAM, "runAgentLoop turn=${acc.turn} dispatching ${acc.toolCalls.size} tool call(s), continuing")

        val preDispatchSnapshot = snapshotToolBlocks(state)
        val livePreviewParts = ChatPayloadCodec.buildTurnParts(preDispatchSnapshot, acc.turnStartBlockIndex, state.allToolInputs)
        val liveMeta = toolBlockMeta(preDispatchSnapshot)

        val slots = acc.earlyToolSemaphore ?: Semaphore(host.maxConcurrentTools)
        // Resolve paths before building edges. Prepare exactly once on the live arguments so a
        // repaired truncated write still carries its refusal into the worker.
        val prepared = acc.toolCalls.map { (id, name, args) ->
            if (id !in acc.earlyToolJobs) acc.clocks.getOrPut(id) { ToolClock(host::elapsedRealtimeMs) }.eligible()
            ToolCallPrecheck.prepare(name, args, acc.repairTail(id, args), host.agentTools)
        }
        acc.rawInputs.clear()
        val accesses = acc.toolCalls.map { (_, name, args) -> ToolDependencyScheduler.access(name, args) }
        val results = coroutineScope {
            // Overlap live session preview Room write with concurrent tool execution.
            launch(host.ioDispatcher) {
                runCatching { host.updateLiveSessionPreview(livePreviewParts, liveMeta) }
            }
            ToolDependencyScheduler.execute(accesses) { index ->
                val (id, name, args) = acc.toolCalls[index]
                executeSingleToolCall(
                    state = state,
                    prepared = prepared[index],
                    id = id,
                    name = name,
                    args = args,
                    slots = slots,
                    clock = acc.clocks.getValue(id),
                    earlyResult = acc.earlyToolJobs.remove(id),
                )
            }
        }
        acc.cancelEarlyToolJobs()
        val rawResultParts = results.map { it.commit(host.toolLoopDetector) }

        // Keep the anti-spoofing guard for legacy tags. The user's
        // note is committed only after the last result has a durable history row.
        val resultParts = rawResultParts

        val postBatchSnapshot = snapshotToolBlocks(state)
        publishUi(state, isStreaming = true, blocks = postBatchSnapshot, isAwaitingModelResponse = true)

        val turnParts = ChatPayloadCodec.buildTurnParts(postBatchSnapshot, acc.turnStartBlockIndex, state.allToolInputs)
        val blockMeta = toolBlockMeta(postBatchSnapshot)
        // Prune completed turn's raw tool args so long multi-turn sessions don't retain dead JSON payloads.
        for ((id, _, _) in acc.toolCalls) {
            state.allToolInputs.remove(id)
        }
        val assistantDbId = host.persistAssistantTurn(
            turnParts = turnParts,
            usage = acc.lastUsage,
            reasoningContent = turnReasoningContent,
            blockMeta = blockMeta,
            uiAssistantId = state.assistantId,
            streamMs = acc.turnStreamMs,
        )
        if (assistantDbId != null) {
            val lastIdx = host.agentHistory.indexOfLast { it.role == LLMMessage.Role.ASSISTANT && it.dbMessageId == null }
            if (lastIdx >= 0) {
                host.agentHistory[lastIdx] = host.agentHistory[lastIdx].copy(dbMessageId = assistantDbId)
            }
        }

        val toolResultDbId = host.persistToolResultMessage(resultParts)
        host.agentHistory.add(
            LLMMessage(
                role = LLMMessage.Role.USER,
                content = "",
                contentParts = resultParts,
                dbMessageId = toolResultDbId,
            ),
        )
    }

    /** Only sample a turn's mailbox between requests. This never cancels a provider stream. */
    private suspend fun deliverCorrections(state: RunState): Boolean {
        coroutineContext.ensureActive()
        val session = host.activeSessionId
        val notes = host.drainPendingToolSteers()
        val texts = notes.map { it.text }.filter { it.isNotBlank() }
        if (texts.isEmpty()) return false
        val text = texts.joinToString("\n\n")
        // Complete the single append across cancellation. Never re-enqueue a row
        // whose database transaction may already have committed.
        val messageId = withContext(kotlinx.coroutines.NonCancellable) {
            host.persistCorrection(session, text)
        }
        if (host.activeSessionId != session) throw CancellationException("Session changed during correction delivery")
        host.agentHistory.add(LLMMessage(
            role = LLMMessage.Role.USER,
            content = text,
            contentParts = listOf(AgentContentPart.Text(text)),
            dbMessageId = messageId,
        ))
        val block = NativeCorrection.block(messageId ?: notes.firstOrNull()?.id ?: java.util.UUID.randomUUID().toString(), text)
        synchronized(state.allToolBlocks) { state.allToolBlocks.add(block) }
        publishUi(state, isStreaming = true, blocks = snapshotToolBlocks(state), isAwaitingModelResponse = true)
        return true
    }

    private suspend fun executeSingleToolCall(
        state: RunState,
        prepared: ToolCallPrecheck.Prepared,
        id: String,
        name: String,
        args: JSONObject,
        slots: Semaphore,
        clock: ToolClock,
        earlyResult: Deferred<Result<ToolExecutionResult?>>? = null,
    ): ToolBatchResult {
        host.onToolStarted()
        try {
            val dispatchToolTitle = try {
                args.optString("tool_title", "").takeIf { it.isNotBlank() }
            } catch (_: Exception) {
                null
            }
            host.onToolStatus("Running: $name", name, isRunning = true, toolTitle = dispatchToolTitle)

            val truncationRepairTag = prepared.truncationTag
            val argsStr = args.toString()
            val paramsMap = ChatPayloadCodec.parseToolParams(argsStr)
            suspend fun blocked(message: String, display: String, publish: Boolean): ToolBatchResult {
                // A dependent writer must also wait for cancellation of an in-flight read.
                earlyResult?.cancel()
                earlyResult?.join()
                failToolBlock(state, id, display, publish)
                return ToolBatchResult(
                    AgentContentPart.ToolResult(id = id, name = name, content = message, isError = true),
                    paramsMap, blocked = true,
                )
            }
            val refusal = prepared.truncatedWriteRefusal
            if (refusal != null) {
                return blocked(refusal.modelMessage, "Blocked: arguments were truncated in transit", publish = true)
            }

            val transitionedToRunning = updateToolBlock(state, id) { prev ->
                if (prev.toolStatus == ToolBlockStatus.PENDING) {
                    prev.copy(toolStatus = ToolBlockStatus.RUNNING)
                } else {
                    null
                }
            }
            if (transitionedToRunning) {
                publishUi(state)
            }

            val precheck = if (ScriptedToolTurn.isScriptedId(id)) {
                LoopCheckResult.NONE
            } else {
                host.toolLoopDetector.check(name, paramsMap)
            }
            if (precheck.level == Level.CRITICAL) {
                val blockedMsg = precheck.message ?: "[LOOP BLOCKED] tool execution blocked"
                return blocked(blockedMsg, blockedMsg, publish = false)
            }

            val preflightError = ToolCallPrecheck.validate(name, args, host.agentTools)
            if (preflightError != null) {
                return blocked(ToolCallPrecheck.validationErrorMessage(preflightError), "Blocked invalid tool call", publish = true)
            }

            val result = ToolDependencyScheduler.executeOnce(slots, earlyResult, clock::eligible) {
                withContext(clock) {
                    clock.begin()
                    try {
                        host.executeTool(name, argsStr, id, state.allToolBlocks, state.assistantId, state.accumulatedText)
                    } finally { clock.end() }
                }
            }

            val resultContent = if (name == "shell_execute") {
                ChatPayloadCodec.snapshotTail(result.output, 80)
            } else {
                result.output
            }
            val finalStatus = when {
                name == HelperRunner.TOOL_NAME && HelperRunner.isRunningPayload(result.output) -> ToolBlockStatus.RUNNING
                result.success && truncationRepairTag != null -> ToolBlockStatus.FAILED
                result.success -> ToolBlockStatus.SUCCESS
                result.timedOut -> ToolBlockStatus.TIMEOUT
                else -> ToolBlockStatus.FAILED
            }
            val updatedBlock = updateToolBlock(state, id) { prev ->
                val timing = clock.snapshot()
                val finalContent = if (prev.content.length > resultContent.length) prev.content else resultContent
                prev.copy(
                    toolStatus = finalStatus,
                    content = finalContent,
                    toolTitle = result.toolTitle.ifEmpty { prev.toolTitle },
                    durationMs = timing.runMs,
                    timing = timing,
                    browserURL = result.pageURL ?: prev.browserURL,
                    imageFilePath = result.imageFilePath ?: prev.imageFilePath,
                )
            }
            if (updatedBlock) {
                host.onToolCleared(finalStatus)
            }

            return ToolBatchResult(
                AgentContentPart.ToolResult(
                    id = id,
                    name = name,
                    content = result.output,
                    isError = !result.success,
                    imageData = result.imageData,
                    imageMimeType = result.imageMimeType,
                    imageLinuxPath = result.imageLinuxPath,
                ),
                paramsMap, truncationRepairTag,
            )
        } finally {
            host.onToolFinished()
        }
    }

    private suspend fun failToolBlock(
        state: RunState,
        toolId: String,
        content: String,
        publish: Boolean,
    ) {
        val updated = updateToolBlock(state, toolId) { prev ->
            prev.copy(
                toolStatus = ToolBlockStatus.FAILED,
                content = content,
                durationMs = host.nowMs() - prev.startTimeMs,
            )
        }
        if (updated && publish) {
            publishUi(state)
        }
    }

    // ── Stage 5: Post-Tool Delegation Mute & Queued Prompt Injection ────

    private suspend fun handlePostToolDelegationMute(state: RunState, turn: Int): Boolean {
        if (!host.isDelegationMuted()) return false
        val stale = host.promptQueue.filter {
            it.origin == QueuedPromptOrigin.PROGRAMMATIC && !it.isScheduledFire &&
                it.text.contains("<agent_callback")
        }
        AppLogger.info(
            TAG_STREAM,
            "[delegate_task] turn=$turn parent stops here — its sub agents were stopped by the user (dropped ${stale.size} queued notice(s))",
        )
        val snapshot = snapshotToolBlocks(state)
        withContext(host.uiDispatcher) {
            stale.forEach { host.removeQueuedPrompt(it.id) }
            host.updateAssistantMessage(
                state.assistantId, state.accumulatedText, false, snapshot,
                isAwaitingModelResponse = false,
            )
        }
        return true
    }

    private suspend fun tryInjectQueuedPromptBatch(state: RunState, turn: Int) {
        val insertBatch = QueuedPromptBatching.nextInsertBatch(host.promptQueue)
        if (insertBatch.isEmpty()) return

        val scheduledFire = insertBatch.singleOrNull()?.takeIf { it.isScheduledFire }
        val snapshot = snapshotToolBlocks(state)
        val handled = try {
            host.injectQueuedPromptsAsNewTurn(
                finishedAssistantId = state.assistantId,
                finishedAccumulatedText = state.accumulatedText,
                finishedAllToolBlocks = snapshot,
                batch = insertBatch,
            )
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.e(TAG, "injectQueuedPromptsAsNewTurn failed", e)
            null
        } ?: return

        state.scheduledResumeNudgeOwed = scheduledFire != null
        state.assistantId = handled.newAssistantId
        host.scriptedTurnFor(handled.prefill)?.let { state.pendingScriptedTurn = it }
        state.clearAccumulatedText()
        synchronized(state.allToolBlocks) { state.allToolBlocks.clear() }
        state.allToolInputs.clear()
        host.setCanResume(false)
    }
}
