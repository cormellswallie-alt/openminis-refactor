package com.openminis.app.tools

import android.content.Context
import com.openminis.app.core.MinisCore
import com.openminis.app.data.ContextOffload
import com.openminis.app.data.model.AgentToolDefinition
import com.openminis.app.data.model.AgentToolParam
import com.openminis.app.logging.AppLogger
import com.openminis.app.sandbox.PRootKernel
import org.json.JSONObject

object FileEditTool {
    const val NAME = "file_edit"

    fun definition(): AgentToolDefinition = AgentToolDefinition(
        name = NAME,
        description = "Make targeted edits to an existing file using exact string replacement. ALWAYS use file_read first to see the current file contents before editing. Prefer file_edit over file_write when modifying existing files — only the changed part needs to be specified. The old_string must match exactly one location in the file (including whitespace/indentation), unless replace_all is true.",
        parameters = mapOf(
            "tool_title" to AgentToolParam("string", "A concise 5-10 word summary of what this tool call does, shown to the user (e.g. 'Fix typo in Python script', 'Update config value'). Use the same language as the user."),
            "path" to AgentToolParam("string", "Absolute Linux path to the file to edit (e.g. /root/script.py)"),
            "old_string" to AgentToolParam("string", "The exact text to find in the file. Must match precisely including whitespace and indentation. Must be unique in the file unless replace_all is true."),
            "new_string" to AgentToolParam("string", "The replacement text. Use empty string to delete old_string."),
            "replace_all" to AgentToolParam("boolean", "If true, replace ALL occurrences of old_string (default: false)"),
        ),
        required = listOf("tool_title", "path", "old_string", "new_string"),
        propertyOrdering = listOf("tool_title", "path", "old_string", "new_string", "replace_all"),
    )

    fun execute(argsJson: String, sessionId: String, context: Context): ToolExecutionResult {
        return try {
            val args = JSONObject(argsJson)
            val path = args.optString("path", "")
            val oldString = args.optString("old_string", "")
            val newString = args.optString("new_string", "")
            val replaceAll = args.optBoolean("replace_all", false)
            val toolTitle = args.optString("tool_title", NAME)

            if (path.isBlank()) {
                return ToolExecutionResult("Error: 'path' is required", false, toolTitle = toolTitle)
            }
            if (oldString.isEmpty()) {
                return ToolExecutionResult("Error: 'old_string' is required and cannot be empty", false, toolTitle = toolTitle)
            }

            // [T-offload-placeholder-write-guard] (GH#374) See FileWriteTool.
            // Only the REPLACEMENT text is checked: a placeholder in
            // `old_string` is just a search that will not match, which the
            // "old_string not found" path below already reports clearly.
            if (ContextOffload.isOffloadPlaceholder(newString)) {
                AppLogger.warning(
                    "FileEdit",
                    "REFUSED offload-placeholder edit path=$path bytes=${newString.length}",
                )
                return ToolExecutionResult(
                    ContextOffload.placeholderWriteRefusal("new_string", path),
                    false, toolTitle = toolTitle,
                )
            }

            // T219: read-only mount guard — see FileWriteTool for rationale.
            if (PRootKernel.isLinuxPathUnderReadOnlyMount(path)) {
                return ToolExecutionResult(
                    "Error: $path is inside a read-only mounted folder and cannot be modified. " +
                        "Toggle writability in Settings → Mount External Folders if this is a mistake.",
                    false, toolTitle = toolTitle,
                )
            }

            // T123: per-session resolver — see FileWriteTool for rationale.
            val file = PRootKernel.resolveSessionHostPath(sessionId, path, context)
                ?: return ToolExecutionResult("Error: Cannot resolve path: $path", false, toolTitle = toolTitle)

            val useRootBridge = com.openminis.app.sandbox.root.RootSandboxManager.isRootActive && (
                com.openminis.app.sandbox.root.RootPathResolver.isAndroidHostPath(path) ||
                    !file.exists() || !file.canRead() || !file.canWrite()
            )

            if (!useRootBridge && MinisCore.available && path.startsWith("/var/minis/workspace/") &&
                sessionId.isNotBlank() && '/' !in sessionId && file.isFile && file.canWrite() &&
                file.length() in 65537..2147483647L && oldString.length <= 262144 && newString.length <= 1048576 &&
                file.absoluteFile == file.canonicalFile && oldString.toByteArray().decodeToString() == oldString &&
                newString.toByteArray().decodeToString() == newString) {
                val relative = "minis-sessions/$sessionId/workspace/" + path.removePrefix("/var/minis/workspace/")
                if (java.io.File(context.filesDir, relative) == file && relative.toByteArray().decodeToString() == relative) {
                    val response = MinisCore.replaceFile(context.filesDir.absolutePath.toByteArray(), relative.toByteArray(),
                        oldString.toByteArray(), newString.toByteArray(), replaceAll) { Thread.currentThread().isInterrupted }
                    // Never replay an edit after an uncertain JNI result.
                    WorkspaceIndex.invalidate(file)
                    return editResult(path, response?.decodeToString().orEmpty(), toolTitle)
                }
            }

            val content = if (useRootBridge) {
                com.openminis.app.sandbox.root.RootFileBridge.readFullText(file.absolutePath).getOrElse { err ->
                    return ToolExecutionResult("Error reading file (root): ${err.message}", false, toolTitle = toolTitle)
                }
            } else {
                if (!file.exists()) {
                    return ToolExecutionResult("Error: File not found: $path", false, toolTitle = toolTitle)
                }
                file.readText()
            }

            // Count occurrences
            var count = 0
            var searchFrom = 0
            while (true) {
                val idx = content.indexOf(oldString, searchFrom)
                if (idx < 0) break
                count++
                searchFrom = idx + oldString.length
            }

            if (count == 0) {
                return ToolExecutionResult("Error: old_string not found in $path", false, toolTitle = toolTitle)
            }

            if (count > 1 && !replaceAll) {
                return ToolExecutionResult(
                    "Error: old_string found $count times in $path. Use replace_all=true to replace all occurrences, " +
                        "or provide a more specific old_string that matches exactly once.",
                    false, toolTitle = toolTitle
                )
            }

            val newContent = if (replaceAll) {
                content.replace(oldString, newString)
            } else {
                content.replaceFirst(oldString, newString)
            }

            if (useRootBridge) {
                com.openminis.app.sandbox.root.RootFileBridge.writeText(
                    hostPath = file.absolutePath,
                    content = newContent,
                    append = false,
                    createDirs = false,
                ).getOrElse { err ->
                    return ToolExecutionResult("Error editing file (root): ${err.message}", false, toolTitle = toolTitle)
                }
            } else {
                file.writeText(newContent)
            }
            WorkspaceIndex.invalidate(file)
            val replacements = if (replaceAll) count else 1
            val diff = UnifiedDiffGenerator.generate(path = path, before = content, after = newContent)
            val diffBlock = if (diff.unifiedText.isNotEmpty()) "\n\n${diff.unifiedText}" else ""
            ToolExecutionResult(
                "Edited $path ($replacements replacement(s), ${diff.statsSummary}, ${newContent.toByteArray().size} bytes)$diffBlock",
                true, toolTitle = toolTitle
            )
        } catch (e: Exception) {
            ToolExecutionResult("Error editing file: ${e.message}", false)
        }
    }

    internal fun editResult(path: String, response: String, title: String): ToolExecutionResult {
        val rows = response.split('\n', limit = 6)
        fun message(text: String, ok: Boolean = false) = ToolExecutionResult(text, ok, toolTitle = title)
        return when (rows.first()) {
            "ok" -> {
                val diff = if (rows[3] == "preview") rows[4] + "\n" + rows.getOrElse(5) { "" }
                    else "+${rows[3]}/-${rows[4]}" + if (rows.getOrNull(5).isNullOrEmpty()) "" else
                        "\n--- $path\n+++ $path\n${rows[5].trimEnd()}"
                message("Edited $path (${rows[1]} replacement(s), ${rows[2]} bytes)\n$diff", true)
            }
            "miss" -> if (rows[1] == "0") message("Error: old_string not found in $path") else
                message("Error: old_string found ${rows[1]} times in $path. Use replace_all=true to replace all occurrences, or provide a more specific old_string that matches exactly once.")
            else -> message("Error editing $path: " + rows.getOrElse(1) { "Check file state before retrying." })
        }
    }
}
