package com.openminis.app.ui.chat

import androidx.lifecycle.viewModelScope
import com.openminis.app.data.AutoCompactPrefs
import com.openminis.app.data.EnhancedCachePrefs
import com.openminis.app.data.FastModePrefs
import com.openminis.app.data.model.ProviderCredential
import com.openminis.app.data.model.ProviderType
import com.openminis.app.data.model.ThinkingLevel
import com.openminis.app.logging.AppLogger
import com.openminis.app.ui.chat.ChatViewModel.Companion.TAG
import com.openminis.app.ui.chat.ChatViewModel.SessionTokenStats
import com.openminis.app.ui.chat.ChatViewModel.ThinkingInfo
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import org.json.JSONObject

/** Pure aggregator for per-session token usage stats, directly unit-testable on JVM. */
internal object SessionTokenStatsAggregator {
    fun aggregate(usages: List<String>, messages: List<ChatMessage>): SessionTokenStats {
        var input = 0L
        var output = 0L
        var cacheRead = 0L
        var cacheWrite = 0L
        var context = 0
        var streamMs = 0L
        var streamOutput = 0L
        for (json in usages) {
            try {
                val obj = JSONObject(json)
                input += obj.optLong("inputTokens", 0L)
                val turnOutput = obj.optLong("outputTokens", 0L)
                output += turnOutput
                cacheRead += obj.optLong("cacheReadTokens", 0L)
                cacheWrite += obj.optLong("cacheCreationTokens", 0L)
                val ctx = obj.optInt("latestContextTokens", 0)
                if (ctx > 0) context = ctx
                val turnMs = obj.optLong("streamMs", 0L)
                if (turnMs > 0 && turnOutput > 0) {
                    streamMs += turnMs
                    streamOutput += turnOutput
                }
            } catch (_: Exception) {
                // Skip malformed usage row.
            }
        }
        val assistantCount = messages.count { it.role == "assistant" }
        val toolCalls = messages.filter { it.role == "assistant" }
            .sumOf { msg -> msg.toolBlocks.count { it.kind != "text" && it.kind != "info" } }
        val loops = maxOf(toolCalls, assistantCount)
        return SessionTokenStats(input, output, cacheRead, cacheWrite, context, loops, streamMs, streamOutput)
    }

    /** Format a concise multi-line session diagnostics summary for `/stats`. */
    fun formatSummary(
        stats: SessionTokenStats,
        modelName: String,
        thinkingLabel: String,
        contextWindow: Int,
    ): String {
        val totalInput = stats.input + stats.cacheRead
        val cacheHitPct = if (totalInput > 0L) (stats.cacheRead * 100.0) / totalInput else 0.0
        val ctxLine = if (contextWindow > 0 && stats.context > 0) {
            val pct = (stats.context * 100.0) / contextWindow
            String.format(java.util.Locale.US, "%,d / %,d (%.1f%%)", stats.context, contextWindow, pct)
        } else {
            String.format(java.util.Locale.US, "%,d", stats.context)
        }
        val speedPart = stats.outputTokensPerSecond?.let {
            String.format(java.util.Locale.US, " · %.1f tok/s", it)
        }.orEmpty()
        val cachePart = buildString {
            append(String.format(java.util.Locale.US, "Cache hit %.1f%% (read %,d", cacheHitPct, stats.cacheRead))
            if (stats.cacheWrite > 0L) {
                append(String.format(java.util.Locale.US, ", write %,d", stats.cacheWrite))
            }
            append(')')
        }
        return buildString {
            append("Model: ").append(modelName).append(" · Thinking: ").append(thinkingLabel).append('\n')
            append("Context: ").append(ctxLine).append(" · Steps: ").append(stats.loopCount).append(speedPart).append('\n')
            append(String.format(java.util.Locale.US, "Tokens: in %,d · out %,d · ", stats.input, stats.output))
            append(cachePart)
        }
    }
}

internal fun ChatViewModel.isEnhancedCacheConfirmedImpl(): Boolean =
    EnhancedCachePrefs.isConfirmed(context)

internal fun ChatViewModel.confirmAndEnableEnhancedCacheImpl() {
    EnhancedCachePrefs.setConfirmed(context)
    overlaysStore.setEnhancedCacheEnabled(true)
}

internal fun ChatViewModel.setEnhancedCacheEnabledImpl(enabled: Boolean) {
    overlaysStore.setEnhancedCacheEnabled(enabled)
}

internal fun ChatViewModel.setFastModeEnabledImpl(enabled: Boolean) {
    FastModePrefs.setEnabled(context, enabled)
    overlaysStore.setFastModeEnabled(enabled)
}

internal fun ChatViewModel.setAutoCompactEnabledImpl(enabled: Boolean) {
    AutoCompactPrefs.setEnabled(context, enabled)
    overlaysStore.setAutoCompactEnabled(enabled)
}

internal fun ChatViewModel.thinkingInfoImpl(): ThinkingInfo? {
    val model = modelState.currentModel ?: return null
    val supported = model.supportsReasoning == true
    val level = runState.thinkingLevel.value
    val enabled = supported && level.isEnabled
    return ThinkingInfo(supported, enabled, if (enabled) level.displayName else "—")
}

internal suspend fun ChatViewModel.loadSessionTokenStatsImpl(): SessionTokenStats {
    val sid = activeSessionId
    if (sid.isEmpty()) return SessionTokenStats(0, 0, 0, 0, 0, 0)
    val usages = chatRepository.sessionTokenUsages(sid)
    return SessionTokenStatsAggregator.aggregate(usages, _messages.value)
}

internal fun ChatViewModel.executeSlashCommandImpl(cmd: SlashCommand, currentInput: String = ""): String {
    val exec = menuStore.prepareSlashCommandExecution(cmd)
    if (exec.builtInCommandId == null) {
        val kind = if (cmd.isMcp) "mcp" else "skill"
        AppLogger.info(TAG, "[Slash] tap $kind id=${cmd.id} title=${cmd.title} → composer fill only")
        exec.pendingCaret?.let { draftStore.setPendingCaret(it) }
        return exec.nextInput
    }
    AppLogger.info(
        TAG,
        "[Slash] tap id=${cmd.id} title=${cmd.title} streaming=${runState.isStreaming.value} compacting=${contextState.isCompacting.value}",
    )
    when (exec.builtInCommandId) {
        "compact" -> compactAll()
        "memory" -> toggleMemoryEnabled()
        "thinking" -> toggleThinking()
        "clear" -> overlaysStore.requestClearChatConfirm()
        "plan" -> togglePlanModeFromSlash()
        "steer" -> toggleSteeringModeFromSlash()
        "handoff" -> runSessionHandoffImpl(goal = "")
        "fork" -> runForkSessionImpl(upToMessageId = null)
        "stats" -> showSessionStats()
        else -> AppLogger.info(TAG, "[Slash] unrecognized id=${cmd.id} — no dispatch")
    }
    exec.pendingCaret?.let { draftStore.setPendingCaret(it) }
    return exec.nextInput
}

internal fun ChatViewModel.toggleSteeringModeFromSlash() {
    val enabled = runState.toggleSteeringMode()
    appendSystemInfo(
        text = context.getString(
            if (enabled) com.openminis.app.R.string.slash_steer_on
            else com.openminis.app.R.string.slash_steer_off,
        ),
        iconKind = "steer",
    )
}

internal fun ChatViewModel.togglePlanModeImpl(): com.openminis.app.agent.AgentExecutionMode =
    runState.togglePlanMode()

internal fun ChatViewModel.togglePlanModeFromSlash() {
    val mode = runState.togglePlanMode()
    appendSystemInfo(
        text = context.getString(
            if (mode.isReadOnly) com.openminis.app.R.string.slash_plan_on
            else com.openminis.app.R.string.slash_plan_off,
        ),
        iconKind = "info",
    )
}

internal fun ChatViewModel.approvePlanAndExecuteImpl() {
    runState.setExecutionMode(com.openminis.app.agent.AgentExecutionMode.CODE)
    if (!runState.isStreaming.value) {
        sendMessageImpl(context.getString(com.openminis.app.R.string.chat_plan_approve_prompt))
    }
}

internal fun ChatViewModel.runSessionHandoffImpl(goal: String) {
    viewModelScope.launch {
        val sid = realSessionId.ifEmpty { activeSessionId }
        if (sid.isEmpty()) {
            appendSystemInfo("Start a conversation before running /handoff.", iconKind = "info")
            return@launch
        }
        val checklistSummary = runState.activeStepChecklist.value?.let { cl ->
            cl.steps.joinToString("\n") { "- [${it.status.wire}] ${it.title}" }
        }
        val draft = SessionHandoffManager.buildHandoffDraft(
            sourceTitle = runState.sessionTitle.value,
            nextGoal = goal,
            messages = _messages.value,
            activeChecklistSummary = checklistSummary,
        )
        val forkMgr = com.openminis.app.data.SessionForkManager(context, chatRepository, skillRepository)
        val newId = forkMgr.createHandoffSession(
            sourceSessionId = sid,
            title = draft.sessionTitle,
            handoffPrompt = draft.promptText,
        )
        if (newId != null) {
            appendSystemInfo(
                text = "Handoff ready: \"${draft.sessionTitle}\" (${draft.referencedPaths.size} file(s)). Open it from Sessions to continue cleanly.",
                iconKind = "info",
                payload = draft.promptText,
            )
        } else {
            appendSystemInfo("Could not create handoff session.", iconKind = "info")
        }
    }
}

internal fun ChatViewModel.runForkSessionImpl(upToMessageId: String? = null) {
    viewModelScope.launch {
        val sid = realSessionId.ifEmpty { activeSessionId }
        if (sid.isEmpty()) {
            appendSystemInfo("Nothing to fork yet.", iconKind = "info")
            return@launch
        }
        val forkMgr = com.openminis.app.data.SessionForkManager(context, chatRepository, skillRepository)
        val newId = forkMgr.duplicateSessionUpTo(sid, upToMessageId = upToMessageId, titleSuffix = "(Fork)")
        if (newId != null) {
            appendSystemInfo(
                text = "Forked session into a parallel branch (${newId.take(8)}). Open it from Sessions anytime.",
                iconKind = "steer",
            )
        } else {
            appendSystemInfo("Could not fork this session.", iconKind = "info")
        }
    }
}

internal fun ChatViewModel.showSessionStats() {
    viewModelScope.launch {
        val stats = loadSessionTokenStatsImpl()
        val model = modelState.currentModel
        val modelName = model?.displayName ?: "—"
        val thinkingLabel = thinkingInfoImpl()?.level ?: "—"
        val window = model?.contextWindowTokens ?: 0
        val summary = SessionTokenStatsAggregator.formatSummary(
            stats = stats,
            modelName = modelName,
            thinkingLabel = thinkingLabel,
            contextWindow = window,
        )
        appendSystemInfo(text = summary, iconKind = "info")
    }
}

internal fun ChatViewModel.toggleMemoryEnabled() {
    val newValue = !runState.memoryEnabled.value
    runState.setMemoryEnabled(newValue)
    viewModelScope.launch {
        val sid = ensureSession()
        chatRepository.dao.updateMemoryEnabled(sid, if (newValue) 1 else 0)
    }
    appendSystemInfo(
        text = "Memory writes ${if (newValue) "enabled" else "disabled"}. Reads are unaffected.",
        iconKind = "memory",
    )
}

internal fun ChatViewModel.toggleThinking() {
    if (!currentModelSupportsReasoning) {
        appendSystemInfo(
            text = "The current model does not support deep thinking.",
            iconKind = "thinking",
        )
        return
    }
    val newLevel = if (runState.thinkingLevel.value.isEnabled) ThinkingLevel.OFF else ThinkingLevel.MEDIUM
    runState.setThinkingLevel(newLevel)
    persistThinkingOverride(newLevel)
    appendSystemInfo(
        text = "Thinking set to ${newLevel.displayName.lowercase()}.",
        iconKind = "thinking",
    )
}

internal fun ChatViewModel.setThinkingLevelImpl(level: ThinkingLevel) {
    if (!currentModelSupportsReasoning) return
    val ceiling = currentModelMaxThinkingLevel
    val clamped = if (level.rank > ceiling.rank) ceiling else level
    if (runState.thinkingLevel.value == clamped) return
    runState.setThinkingLevel(clamped)
    persistThinkingOverride(clamped)
}

internal fun ChatViewModel.persistThinkingOverride(level: ThinkingLevel) {
    val sid = realSessionId
    if (sid.isEmpty()) return
    viewModelScope.launch {
        chatRepository.dao.updateThinkingOverride(sid, level.name)
    }
}

internal fun ChatViewModel.tryExecuteInputAsSlashCommandImpl(text: String): Boolean {
    val trimmed = text.trim()
    val goalAction = com.openminis.app.agent.GoalModeEngine.parseSlashInput(trimmed)
    if (goalAction != null) {
        menuStore.endSlashSessionForSend()
        when (goalAction) {
            is com.openminis.app.agent.GoalModeEngine.SlashAction.Start -> startGoalModeImpl(goalAction.objective)
            com.openminis.app.agent.GoalModeEngine.SlashAction.Cancel -> cancelActiveGoalImpl()
            com.openminis.app.agent.GoalModeEngine.SlashAction.Status -> showGoalStatusImpl()
            com.openminis.app.agent.GoalModeEngine.SlashAction.ShowUsage -> showGoalUsageImpl()
        }
        return true
    }
    if (trimmed.startsWith("/handoff ", ignoreCase = true) || trimmed.startsWith("／handoff ", ignoreCase = true)) {
        val goal = trimmed.substringAfter(' ').trim()
        runSessionHandoffImpl(goal)
        return true
    }
    val cmd = menuStore.matchBuiltInSlashLiteral(text) ?: return false
    executeSlashCommand(cmd)
    return true
}

internal fun ChatViewModel.goalSlashSubtitleImpl(): String {
    val active = runState.activeGoal.value
    return if (active != null && active.isActive) {
        context.getString(com.openminis.app.R.string.slash_goal_active_subtitle)
    } else {
        context.getString(com.openminis.app.R.string.slash_goal_subtitle)
    }
}

internal fun ChatViewModel.startGoalModeImpl(objective: String) {
    val previous = runState.activeGoal.value
    val created = runState.startGoal(objective)
    AppLogger.info(TAG, "[GoalMode] started id=${created.id} superseded=${previous != null} chars=${objective.length}")
    if (previous != null && previous.isActive) {
        appendSystemInfo(
            text = context.getString(com.openminis.app.R.string.goal_superseded_notice),
            iconKind = "info",
        )
    }
    sendMessageImpl(objective)
}

internal fun ChatViewModel.cancelActiveGoalImpl(reason: String = "Cancelled by user.") {
    val cancelled = runState.cancelActiveGoal(reason)
    if (cancelled != null) {
        AppLogger.info(TAG, "[GoalMode] cancelled id=${cancelled.id} continuations=${cancelled.continuationCount}")
        appendSystemInfo(
            text = context.getString(com.openminis.app.R.string.goal_cancelled_notice),
            iconKind = "info",
        )
    } else {
        appendSystemInfo(
            text = context.getString(com.openminis.app.R.string.goal_none_active_notice),
            iconKind = "info",
        )
    }
}

internal fun ChatViewModel.applyGoalFinishImpl(call: com.openminis.app.tools.FinishGoalTool.ParsedCall) {
    when (call.status) {
        com.openminis.app.agent.GoalModeEngine.GoalStatus.COMPLETED -> {
            runState.completeActiveGoal(summary = call.summary, evidence = call.evidence)
            AppLogger.info(TAG, "[GoalMode] completed by agent evidenceCount=${call.evidence.size}")
        }
        com.openminis.app.agent.GoalModeEngine.GoalStatus.CANCELLED -> {
            runState.cancelActiveGoal(reason = call.summary)
            AppLogger.info(TAG, "[GoalMode] cancelled by agent reason=${call.summary.take(80)}")
        }
        com.openminis.app.agent.GoalModeEngine.GoalStatus.ACTIVE -> Unit
    }
}

internal fun ChatViewModel.showGoalStatusImpl() {
    val summary = com.openminis.app.agent.GoalModeEngine.formatStatusSummary(runState.goalHistory.value)
    appendSystemInfo(text = summary, iconKind = "info")
}

internal fun ChatViewModel.showGoalUsageImpl() {
    val active = runState.activeGoal.value
    val text = if (active != null && active.isActive) {
        com.openminis.app.agent.GoalModeEngine.formatStatusSummary(runState.goalHistory.value) +
            "\n\n" + context.getString(com.openminis.app.R.string.goal_usage_hint)
    } else {
        context.getString(com.openminis.app.R.string.goal_usage_hint)
    }
    appendSystemInfo(text = text, iconKind = "info")
}

internal fun ChatViewModel.observeFastModeAvailability(): StateFlow<Boolean> =
    combine(modelState.activeEntryId, providerRepository.config) { entryId, config ->
        val entry = entryId?.let { id -> config.modelEntries.find { it.id == id } }
        val instance = entry?.let { e -> config.instances.find { it.id == e.providerInstanceId } }
        val isCodexOAuth = instance != null &&
            instance.providerType == ProviderType.openAI &&
            instance.credentialType == ProviderCredential.oauth &&
            instance.customBaseURL.isNullOrBlank()
        val isXAI = instance?.providerType == ProviderType.xAI
        entry != null && instance != null && (
            isXAI || (
                entry.model.id.contains("gpt", ignoreCase = true) &&
                    (instance.useResponsesAPI || isCodexOAuth)
                )
            )
    }.stateIn(viewModelScope, SharingStarted.Eagerly, false)
