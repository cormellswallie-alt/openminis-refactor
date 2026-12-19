package com.openminis.app.ui.chat

import com.openminis.app.agent.Level
import com.openminis.app.agent.ToolLoopDetector
import com.openminis.app.data.model.AgentContentPart

/** Workers finish the UI independently. Only the ordered batch commit mutates loop history. */
internal class ToolBatchResult(
    private val part: AgentContentPart.ToolResult,
    private val params: Map<String, Any?>,
    private val truncationRepairTag: String? = null,
    private val blocked: Boolean = false,
) {
    fun commit(detector: ToolLoopDetector): AgentContentPart.ToolResult {
        val record = detector.record(
            toolName = part.name,
            params = params,
            result = if (part.isError) null else part.content,
            errorMessage = if (part.isError) part.content else null,
            toolCallId = part.id,
        )
        if (blocked) return part
        val warning = record.message?.takeIf { record.level == Level.WARNING }
        if (warning == null && truncationRepairTag == null) return part
        return part.copy(content = buildString {
            append(part.content)
            if (warning != null) append("\n\n").append(warning)
            if (truncationRepairTag != null) {
                append("\n\n<system-reminder>The argument stream for this call was ")
                append("truncated in transit and auto-closed by the client (repair strategy: ")
                append("$truncationRepairTag) before execution. The arguments actually used may be ")
                append("incomplete — verify the result and re-issue the call with complete ")
                append("arguments if anything is missing.</system-reminder>")
            }
        })
    }
}
