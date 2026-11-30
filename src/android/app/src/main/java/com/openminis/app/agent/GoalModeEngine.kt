package com.openminis.app.agent

import java.util.UUID

/**
 * Autonomous Goal Mode (`/goal`) state machine and prompt/stop-hook builders,
 * modeled after Antigravity's `/goal` command.
 *
 * Pure JVM (no Android Context or UI dependencies) so lifecycle transitions,
 * slash parsing, stop-hook formatting, and prompt fragments can be exhaustively
 * unit-tested.
 */
object GoalModeEngine {

    /**
     * Unique prefix placed inside hidden `<system-reminder>` stop-hook nudges so
     * both Android and iOS can reliably recognize and hide them across reloads.
     */
    const val STOP_HOOK_MARKER = "[GOAL_STOP_HOOK]"

    enum class GoalStatus(val wire: String) {
        ACTIVE("active"),
        COMPLETED("completed"),
        CANCELLED("cancelled");

        val isTerminal: Boolean get() = this != ACTIVE
    }

    data class GoalRecord(
        val id: String,
        val objective: String,
        val status: GoalStatus = GoalStatus.ACTIVE,
        val startedAtMs: Long,
        val endedAtMs: Long? = null,
        val continuationCount: Int = 0,
        val summary: String? = null,
        val evidence: List<String> = emptyList(),
    ) {
        val isActive: Boolean get() = status == GoalStatus.ACTIVE

        fun elapsedMs(nowMs: Long): Long {
            val end = endedAtMs ?: nowMs
            return (end - startedAtMs).coerceAtLeast(0L)
        }
    }

    sealed class SlashAction {
        /** Start a new autonomous goal with [objective] (cancelling any prior active goal). */
        data class Start(val objective: String) : SlashAction()

        /** Cancel the currently active goal (if any). */
        data object Cancel : SlashAction()

        /** Inspect active goal & conversation goal history. */
        data object Status : SlashAction()

        /** Bare `/goal` with no arguments: show usage & current status. */
        data object ShowUsage : SlashAction()
    }

    /**
     * Parse raw composer text for `/goal` commands. Returns `null` if [rawText]
     * is not a `/goal` command (supports both ASCII `/` and full-width `／`).
     */
    fun parseSlashInput(rawText: String): SlashAction? {
        val trimmed = rawText.trim()
        if (!trimmed.startsWith("/") && !trimmed.startsWith("／")) return null
        val body = trimmed.drop(1)
        val firstWs = body.indexOfFirst { it.isWhitespace() }
        val command = if (firstWs < 0) body else body.substring(0, firstWs)
        if (!command.equals("goal", ignoreCase = true)) return null
        val rest = if (firstWs < 0) "" else body.substring(firstWs + 1).trim()
        if (rest.isEmpty()) return SlashAction.ShowUsage
        return when (rest.lowercase()) {
            "cancel", "stop", "abort", "off", "clear" -> SlashAction.Cancel
            "status", "info", "list", "history" -> SlashAction.Status
            else -> SlashAction.Start(rest)
        }
    }

    /** Create a new active [GoalRecord] for [objective]. */
    fun createGoal(objective: String, nowMs: Long = System.currentTimeMillis()): GoalRecord =
        GoalRecord(
            id = "goal_${nowMs}_${UUID.randomUUID().toString().take(6)}",
            objective = objective.trim(),
            status = GoalStatus.ACTIVE,
            startedAtMs = nowMs,
        )

    /**
     * Start [newGoal] inside [history], automatically marking any previously
     * active goal as [GoalStatus.CANCELLED] (Antigravity single-active-goal rule).
     */
    fun activateInHistory(
        history: List<GoalRecord>,
        newGoal: GoalRecord,
        nowMs: Long = newGoal.startedAtMs,
    ): List<GoalRecord> {
        val updated = history.map { existing ->
            if (existing.isActive) {
                existing.copy(
                    status = GoalStatus.CANCELLED,
                    endedAtMs = nowMs,
                    summary = existing.summary ?: "Superseded by a new /goal request.",
                )
            } else {
                existing
            }
        }
        return updated + newGoal
    }

    /**
     * Transition the active goal in [history] to [GoalStatus.COMPLETED] with
     * verified [evidence] and [summary].
     */
    fun completeActiveInHistory(
        history: List<GoalRecord>,
        summary: String,
        evidence: List<String>,
        nowMs: Long = System.currentTimeMillis(),
    ): Pair<GoalRecord?, List<GoalRecord>> {
        val idx = history.indexOfLast { it.isActive }
        if (idx < 0) return null to history
        val completed = history[idx].copy(
            status = GoalStatus.COMPLETED,
            endedAtMs = nowMs,
            summary = summary.trim(),
            evidence = evidence.map { it.trim() }.filter { it.isNotEmpty() },
        )
        val next = history.toMutableList().apply { this[idx] = completed }
        return completed to next
    }

    /**
     * Transition the active goal in [history] to [GoalStatus.CANCELLED].
     */
    fun cancelActiveInHistory(
        history: List<GoalRecord>,
        reason: String,
        nowMs: Long = System.currentTimeMillis(),
    ): Pair<GoalRecord?, List<GoalRecord>> {
        val idx = history.indexOfLast { it.isActive }
        if (idx < 0) return null to history
        val cancelled = history[idx].copy(
            status = GoalStatus.CANCELLED,
            endedAtMs = nowMs,
            summary = reason.trim().ifEmpty { "Cancelled by user." },
        )
        val next = history.toMutableList().apply { this[idx] = cancelled }
        return cancelled to next
    }

    /** Increment the continuation counter on the active goal when the stop hook fires. */
    fun incrementContinuationInHistory(
        history: List<GoalRecord>,
    ): Pair<GoalRecord?, List<GoalRecord>> {
        val idx = history.indexOfLast { it.isActive }
        if (idx < 0) return null to history
        val incremented = history[idx].copy(continuationCount = history[idx].continuationCount + 1)
        val next = history.toMutableList().apply { this[idx] = incremented }
        return incremented to next
    }

    /**
     * Authoritative system-prompt block appended while an autonomous goal is active.
     */
    fun buildSystemPromptFragment(goal: GoalRecord, nowMs: Long = System.currentTimeMillis()): String {
        val elapsed = formatDuration(goal.elapsedMs(nowMs))
        return buildString {
            append("\n\n<goal_mode>\n")
            append("AUTONOMOUS GOAL MODE IS ACTIVE (started via /goal).\n")
            append("- Objective: ").append(goal.objective).append('\n')
            append("- Elapsed: ").append(elapsed)
            append(" · Continuations: ").append(goal.continuationCount).append('\n')
            append("\nOperating rules:\n")
            append("1. Long-horizon autonomy: This task is intended to run thoroughly until the objective is completely fulfilled without pausing to ask \"should I continue?\" after intermediate steps.\n")
            append("2. No premature stops: If you attempt to end your turn without finishing the goal, the host stop hook will intercept the stop and prompt you to audit your work and continue.\n")
            append("3. Evidence-based completion: Before finishing, re-read the original objective and map EVERY deliverable and acceptance criterion to concrete, verifiable evidence (actual file contents, executed test results, build exit codes, or command outputs — never assume effort equals completion).\n")
            append("4. Subagents: If you delegate work to background subagents, you may pause while they run; Goal Mode remains active and waits for helpers to finish normally.\n")
            append("5. Ending the goal: Once every deliverable is verified with concrete evidence, call `finish_goal` with `status=\"completed\"`, a concise `summary`, and the `evidence` list, then deliver your final response. If the user explicitly asks you to stop or cancel the goal, call `finish_goal` with `status=\"cancelled\"`.\n")
            append("6. Permissions unchanged: Goal Mode changes only your stopping behavior — all normal tool permissions, read-only guards, and user approval rules still apply.\n")
            append("</goal_mode>")
        }
    }

    /**
     * Hidden `<system-reminder>` injected by the Goal Stop Hook whenever the model
     * attempts to end its turn while a goal is still [GoalStatus.ACTIVE].
     */
    fun buildStopHookReminder(goal: GoalRecord, nowMs: Long = System.currentTimeMillis()): String {
        val elapsed = formatDuration(goal.elapsedMs(nowMs))
        return "<system-reminder>$STOP_HOOK_MARKER Autonomous Goal Mode is still ACTIVE — premature stop intercepted.\n" +
            "- Continuation: #${goal.continuationCount}\n" +
            "- Time spent so far: $elapsed\n" +
            "- Original objective: ${goal.objective}\n\n" +
            "Audit your work before finishing:\n" +
            "1. Re-read the original objective above and build a checklist of every requested deliverable and acceptance criterion.\n" +
            "2. Confirm each deliverable against concrete, observed output (real file contents, passing tests, successful build logs) rather than assuming effort equals completion.\n" +
            "3. If anything is missing, unverified, or failing, continue working and fix it now.\n" +
            "4. Only when every deliverable is verified with concrete evidence, call `finish_goal` with `status=\"completed\"`, `summary`, and `evidence`. If the user explicitly asked to stop, call `finish_goal` with `status=\"cancelled\"`.</system-reminder>"
    }

    /** True when [text] is a hidden Goal Stop Hook reminder message. */
    fun isStopHookReminderText(text: String): Boolean {
        val trimmed = text.trim()
        return trimmed.startsWith("<system-reminder>$STOP_HOOK_MARKER") &&
            trimmed.endsWith("</system-reminder>")
    }

    /** Compact human-readable elapsed duration (`0s`, `45s`, `3m 12s`, `1h 05m`). */
    fun formatDuration(elapsedMs: Long): String {
        val totalSec = (elapsedMs / 1000L).coerceAtLeast(0L)
        val hours = totalSec / 3600L
        val minutes = (totalSec % 3600L) / 60L
        val seconds = totalSec % 60L
        return when {
            hours > 0L -> String.format(java.util.Locale.US, "%dh %02dm", hours, minutes)
            minutes > 0L -> String.format(java.util.Locale.US, "%dm %02ds", minutes, seconds)
            else -> "${seconds}s"
        }
    }

    /** Format a concise human-readable status summary for `/goal status`. */
    fun formatStatusSummary(history: List<GoalRecord>, nowMs: Long = System.currentTimeMillis()): String {
        if (history.isEmpty()) {
            return "No goals in this conversation yet. Use `/goal <objective>` to start an autonomous goal."
        }
        val active = history.lastOrNull { it.isActive }
        return buildString {
            if (active != null) {
                append("Active Goal: ").append(active.objective).append('\n')
                append("Elapsed: ").append(formatDuration(active.elapsedMs(nowMs)))
                append(" · Continuations: ").append(active.continuationCount).append('\n')
            } else {
                append("No active goal.\n")
            }
            val recent = history.takeLast(5).reversed()
            append("Conversation goals (").append(history.size).append("):")
            for (g in recent) {
                val badge = when (g.status) {
                    GoalStatus.ACTIVE -> "ACTIVE"
                    GoalStatus.COMPLETED -> "COMPLETED"
                    GoalStatus.CANCELLED -> "CANCELLED"
                }
                val snippet = g.objective.replace(Regex("\\s+"), " ").let {
                    if (it.length > 64) it.take(63) + "…" else it
                }
                append("\n• [").append(badge).append("] ").append(snippet)
                append(" (").append(formatDuration(g.elapsedMs(nowMs)))
                if (g.continuationCount > 0) append(", #").append(g.continuationCount)
                append(')')
            }
        }
    }
}
