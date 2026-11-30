package com.openminis.app.tools

import com.openminis.app.agent.GoalModeEngine
import com.openminis.app.data.model.AgentToolDefinition
import com.openminis.app.data.model.AgentToolParam
import org.json.JSONArray
import org.json.JSONObject

/**
 * Built-in Goal completion / cancellation tool (`finish_goal`), exposed ONLY
 * while Autonomous Goal Mode (`/goal`) is active in the primary conversation.
 *
 * Enforces Antigravity's evidence-based completion contract: marking a goal
 * `completed` requires concrete, verifiable evidence items mapped to the
 * original objective's deliverables.
 */
object FinishGoalTool {

    const val NAME = "finish_goal"

    data class ParsedCall(
        val status: GoalModeEngine.GoalStatus,
        val summary: String,
        val evidence: List<String>,
    )

    val definition: AgentToolDefinition = AgentToolDefinition(
        name = NAME,
        description = "Conclude the active Autonomous Goal (`/goal`) once every requested deliverable is verified with concrete evidence, or cancel it if the user explicitly asked to stop.\n\n" +
            "Rules:\n" +
            "- For `status=\"completed\"`, you MUST supply concrete, verifiable `evidence` items mapping each deliverable in the original objective to real observed outputs (modified files, executed test pass counts, build exit codes, command logs).\n" +
            "- Do NOT call `finish_goal` with `completed` if any deliverable is partial, unverified, or failing — keep working instead.\n" +
            "- Use `status=\"cancelled\"` only when the user explicitly asked to stop or cancel the current goal.",
        parameters = mapOf(
            "status" to AgentToolParam(
                type = "string",
                description = "Final outcome for the active goal: 'completed' when all deliverables are verified, or 'cancelled' if the user asked to stop.",
                enumValues = listOf("completed", "cancelled"),
            ),
            "summary" to AgentToolParam(
                type = "string",
                description = "Concise summary of what was accomplished (or why the goal was cancelled).",
            ),
            "evidence" to AgentToolParam(
                type = "array",
                description = "Concrete, verifiable evidence items mapping each deliverable to real observed outputs (required when status is 'completed').",
                items = AgentToolParam(
                    type = "string",
                    description = "One concrete piece of evidence (e.g. 'Updated AuthService.kt:42-98 and gradle :app:testDebugUnitTest passed 12/12').",
                ),
            ),
        ),
        required = listOf("status", "summary"),
        propertyOrdering = listOf("status", "summary", "evidence"),
    )

    /** Parse `finish_goal` JSON arguments, tolerating stringified JSON arrays for `evidence`. */
    fun parseCall(argsJson: String): ParsedCall? {
        if (argsJson.isBlank()) return null
        val root = runCatching { JSONObject(argsJson) }.getOrNull() ?: return null
        val rawStatus = root.optString("status", "").trim().lowercase()
        val status = when (rawStatus) {
            "completed", "complete", "done", "succeeded", "success" -> GoalModeEngine.GoalStatus.COMPLETED
            "cancelled", "canceled", "cancel", "stopped", "stop", "aborted" -> GoalModeEngine.GoalStatus.CANCELLED
            else -> return null
        }
        val summary = root.optString("summary", "").trim()
        val evidence = extractEvidenceList(root)
        return ParsedCall(status = status, summary = summary, evidence = evidence)
    }

    private fun extractEvidenceList(root: JSONObject): List<String> {
        val directArr = root.optJSONArray("evidence")
        val arr = directArr ?: run {
            val rawStr = root.optString("evidence", "").trim()
            if (rawStr.startsWith("[")) {
                runCatching { JSONArray(rawStr) }.getOrNull()
            } else if (rawStr.isNotEmpty()) {
                return listOf(rawStr)
            } else {
                null
            }
        }
        if (arr == null) return emptyList()
        val out = ArrayList<String>(arr.length())
        for (i in 0 until arr.length()) {
            val item = arr.optString(i, "").replace(Regex("\\s+"), " ").trim()
            if (item.isNotEmpty()) out.add(item)
        }
        return out
    }

    /**
     * Validate and evaluate a `finish_goal` call against [activeGoal].
     * Returns `(validatedCallOrNull, ToolExecutionResult)`. Only when the first
     * element is non-null should the caller transition the session's active goal.
     */
    fun evaluate(
        argsJson: String,
        activeGoal: GoalModeEngine.GoalRecord?,
    ): Pair<ParsedCall?, ToolExecutionResult> {
        if (activeGoal == null || !activeGoal.isActive) {
            return null to ToolExecutionResult(
                output = "No active goal is currently running in this conversation.",
                success = false,
                toolTitle = "Finish Goal",
            )
        }
        val parsed = parseCall(argsJson)
            ?: return null to ToolExecutionResult(
                output = "Invalid finish_goal arguments: provide 'status' ('completed' or 'cancelled') and 'summary'.",
                success = false,
                toolTitle = "Finish Goal",
            )
        if (parsed.summary.isBlank()) {
            return null to ToolExecutionResult(
                output = "finish_goal requires a non-empty 'summary' explaining the verified outcome or cancellation reason.",
                success = false,
                toolTitle = "Finish Goal",
            )
        }
        if (parsed.status == GoalModeEngine.GoalStatus.COMPLETED && parsed.evidence.isEmpty()) {
            return null to ToolExecutionResult(
                output = "Evidence required before completing a goal: provide a non-empty 'evidence' array mapping every deliverable in the original objective to concrete observed outputs (file paths, test results, build logs, or command output). Re-verify and call finish_goal again.",
                success = false,
                toolTitle = "Goal audit needed",
            )
        }
        return if (parsed.status == GoalModeEngine.GoalStatus.COMPLETED) {
            parsed to ToolExecutionResult(
                output = "Goal marked COMPLETED with ${parsed.evidence.size} verified evidence item(s). You may now deliver your final summary and stop.",
                success = true,
                toolTitle = "Goal completed · ${parsed.evidence.size} evidence",
            )
        } else {
            parsed to ToolExecutionResult(
                output = "Goal marked CANCELLED. You may now confirm cancellation and stop.",
                success = true,
                toolTitle = "Goal cancelled",
            )
        }
    }
}
