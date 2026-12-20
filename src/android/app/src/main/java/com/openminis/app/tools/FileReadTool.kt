package com.openminis.app.tools

import android.content.Context
import com.openminis.app.core.MinisCore
import com.openminis.app.data.model.AgentToolDefinition
import com.openminis.app.data.model.AgentToolParam
import com.openminis.app.sandbox.PRootKernel
import org.json.JSONObject
import java.io.File

object FileReadTool {
    const val NAME = "file_read"

    fun definition(): AgentToolDefinition = AgentToolDefinition(
        name = NAME,
        description = "Read a file from the Linux filesystem. Faster than shell_execute for reading files — no shell overhead. Returns file content with metadata. Rejects binary files.",
        parameters = mapOf(
            "tool_title" to AgentToolParam("string", "A concise 5-10 word summary of what this tool call does, shown to the user (e.g. 'Read Python script contents', 'Check system configuration file'). Use the same language as the user."),
            "path" to AgentToolParam("string", "Absolute Linux path to read (e.g. /var/minis/workspace/data.csv)"),
            "offset" to AgentToolParam("integer", "1-based line number to start reading from (default: 1). Ignored when direction is 'tail'. If a previous read was truncated, its header ends with next_offset=N — pass that as offset to continue from where it stopped."),
            "lines" to AgentToolParam("integer", "Maximum number of lines to return (default: all lines up to max_length)"),
            "max_length" to AgentToolParam("integer", "Maximum character length of returned content (default: 15000)"),
            "direction" to AgentToolParam("string", "Read direction: 'head' (from start, default) or 'tail' (from end of file)"),
        ),
        required = listOf("tool_title", "path"),
        propertyOrdering = listOf("tool_title", "path", "offset", "lines", "direction", "max_length"),
    )

    fun execute(argsJson: String, sessionId: String, context: Context): ToolExecutionResult {
        return try {
            val args = JSONObject(argsJson)
            val path = args.optString("path", "")
            val toolTitle = args.optString("tool_title", NAME)
            val offset = args.optInt("offset", 1).coerceAtLeast(1)
            // T-FILEREAD-CAP: hard upper bound on returned content length.
            // Pre-cap, the agent could ask for `max_length=1_000_000` and we
            // would happily inline a 400 KB base64 image into a tool_result —
            // which then renders as a single user-message bubble and locks
            // up Compose's StaticLayout / LineBreaker for tens of seconds
            // (see HangDetector report for session
            // e84882d7-2087-47f8-9300-ff2c897fe0b4: 820 KB partsJson, 43 s
            // hang in nComputeLineBreaks). Cap at 80 KB regardless of
            // requested value; the truncation tail below tells the agent the
            // full file size so it can paginate with offset/lines if needed.
            // iOS mirrors this cap in AIChatViewModel.executeFileRead.
            val MAX_LENGTH_HARD_CAP = 80_000
            val rawMaxLength = args.optInt("max_length", 15000)
            val maxLength = (if (rawMaxLength <= 0) 15000 else rawMaxLength).coerceAtMost(MAX_LENGTH_HARD_CAP)
            val direction = args.optString("direction", "head")

            if (path.isBlank()) {
                return ToolExecutionResult("Error: 'path' is required", false, toolTitle = toolTitle)
            }

            // T123: per-session resolver — see FileWriteTool for rationale.
            val file = PRootKernel.resolveSessionHostPath(sessionId, path, context)
                ?: return ToolExecutionResult("Error: Cannot resolve path: $path", false, toolTitle = toolTitle)

            val requestedLines = if (args.has("lines")) args.optInt("lines") else null

            // OpenMinis Next 2.5: in Root Sandbox mode, bridge Android host/system
            // paths or unreadable files through RootFileBridge (uid=0).
            if (com.openminis.app.sandbox.root.RootSandboxManager.isRootActive &&
                (com.openminis.app.sandbox.root.RootPathResolver.isAndroidHostPath(path) ||
                    !file.exists() || !file.canRead())
            ) {
                return com.openminis.app.sandbox.root.RootFileBridge.readFileSlice(
                    hostPath = file.absolutePath,
                    displayPath = path,
                    offset = offset,
                    requestedLines = requestedLines,
                    maxLength = maxLength,
                    direction = direction,
                    toolTitle = toolTitle,
                )
            }

            if (!file.exists()) {
                return ToolExecutionResult("Error: File not found: $path", false, toolTitle = toolTitle)
            }

            if (file.isDirectory) {
                return ToolExecutionResult("Error: Path is a directory: $path", false, toolTitle = toolTitle)
            }

            readFileSlice(
                file = file,
                displayPath = path,
                offset = offset,
                requestedLines = requestedLines,
                maxLength = maxLength,
                direction = direction,
                toolTitle = toolTitle,
            )
        } catch (e: Exception) {
            ToolExecutionResult("Error reading file: ${e.message}", false)
        }
    }

    /**
     * Stream-read the requested slice of [file] in O([maxLength]) heap memory instead of
     * loading every line into RAM. Produces byte-identical headers and truncation ranges.
     */
    internal fun readFileSlice(
        file: File,
        displayPath: String,
        offset: Int = 1,
        requestedLines: Int? = null,
        maxLength: Int = 15_000,
        direction: String = "head",
        toolTitle: String = NAME,
    ): ToolExecutionResult {
        val size = file.length()

        val tail = direction == "tail"
        val limit = requestedLines?.coerceAtLeast(0) ?: Int.MAX_VALUE
        // UTF-8 never embeds CR/LF in a multi-byte code point. Count rows in the
        // raw stream and decode only the bounded display window. Four bytes per
        // UTF-16 char plus headroom cover CRLF, split code points and truncation.
        val capacity = minOf(maxLength.toLong() * 4 + 16, Int.MAX_VALUE.toLong()).toInt()
        if (size in 65537..2147483647L && MinisCore.available) {
            val version = WorkspaceIndex.stat(file)
            val path = file.absolutePath
            val info = IntArray(2)
            val chunk = MinisCore.slice(path.toByteArray(), offset, limit, capacity, tail,
                version != null && WorkspaceIndex.reliableStamp(path, version), info) { Thread.currentThread().isInterrupted }
            if (Thread.currentThread().isInterrupted) throw java.util.concurrent.CancellationException("Read interrupted")
            if (chunk != null && version != null && version.size == size && version.same(WorkspaceIndex.stat(file))) {
                return formatSlice(displayPath, size, info[0], info[1], tail, offset, maxLength, toolTitle,
                    chunk.decodeToString(), tail)
            }
        }
        val window = ByteWindow(capacity, tail)
        var totalLines = 0
        var selectedCount = 0
        var selectedLine = false
        var pendingCr = false
        var inLine = false
        val buf = ByteArray(64 * 1024)
        val snapshot = if (size in 1..(64L * 1024)) {
            WorkspaceIndex.stat(file)?.let { WorkspaceIndex.read(file, it) }
        } else null
        (snapshot?.inputStream() ?: file.inputStream()).use { input ->
            var first = true
            while (true) {
                val n = input.read(buf)
                if (n < 0) break
                if (first) {
                    first = false
                    for (i in 0 until minOf(n, 8192, size.coerceAtMost(8192).toInt())) if (buf[i] == 0.toByte()) {
                        return ToolExecutionResult(
                            "[$displayPath | $size bytes | binary file — cannot display contents]",
                            true, toolTitle = toolTitle,
                        )
                    }
                }
                // Once the requested section ends (or for a tail read), keep
                // counting line endings without doing per-line window work.
                if (tail || (selectedCount >= limit && (!inLine || !selectedLine))) {
                    if (tail && limit > 0) window.append(buf, 0, n)
                    totalLines += countDelimiters(buf, n, pendingCr)
                    pendingCr = buf[n - 1] == 13.toByte()
                    inLine = !pendingCr && buf[n - 1] != 10.toByte()
                    if (!tail) selectedLine = false
                    continue
                }
                var from = if (inLine && selectedLine) 0 else -1
                var until = n
                for (i in 0 until n) {
                    val byte = buf[i].toInt()
                    if (pendingCr) {
                        pendingCr = false
                        if (byte == 10) continue
                    }
                    if (!inLine) {
                        inLine = true
                        selectedLine = totalLines + 1 >= offset && selectedCount < limit
                        if (selectedLine) {
                            if (from == -1) from = i
                            selectedCount++
                        }
                    }
                    if (byte == 10 || byte == 13) {
                        pendingCr = byte == 13
                        totalLines++
                        inLine = false
                        if (selectedCount == limit && until == n) until = i
                    }
                }
                if (from >= 0 && from < until) window.append(buf, from, until - from)
            }
        }
        if (inLine) totalLines++
        if (tail) selectedCount = minOf(limit, totalLines)
        val rawContent = if (selectedCount == 0) "" else window.value()
        return formatSlice(displayPath, size, totalLines, selectedCount, tail, offset, maxLength, toolTitle,
            rawContent, tail || selectedCount < limit)
    }

    private fun formatSlice(displayPath: String, size: Long, totalLines: Int, selectedCount: Int,
        tail: Boolean, offset: Int, maxLength: Int, toolTitle: String, raw: String, trimEnd: Boolean): ToolExecutionResult {
        var rawContent = raw
        if ('\r' in rawContent) rawContent = rawContent.replace("\r\n", "\n").replace('\r', '\n')
        // Remove a terminal delimiter, but keep earlier empty lines.
        if (trimEnd) rawContent = rawContent.removeSuffix("\n")
        if (tail && selectedCount in 1 until totalLines) {
            var left = selectedCount
            for (i in rawContent.lastIndex downTo 0) {
                if (rawContent[i] == '\n' && --left == 0) {
                    rawContent = rawContent.substring(i + 1)
                    break
                }
            }
        }

        val showStart = if (tail) {
            (totalLines - selectedCount) + 1
        } else {
            offset
        }
        val showEnd = showStart + selectedCount - 1

        var content = rawContent

        // [T-fileread-truncation-header] Recompute the range that actually survived
        // truncation and hand back the offset to resume from.
        var effectiveStart = showStart
        var effectiveEnd = showEnd
        var nextOffset: Int? = null
        var wasTruncated = false
        if (content.length > maxLength) {
            wasTruncated = true
            if (tail) {
                content = content.takeLast(maxLength)
                val firstNewline = content.indexOf('\n')
                if (firstNewline in 0 until content.length - 1) {
                    content = content.substring(firstNewline + 1)
                }
                effectiveStart = effectiveEnd - content.count { it == '\n' }
            } else {
                content = content.take(maxLength)
                val lastNewline = content.lastIndexOf('\n')
                if (lastNewline > 0) content = content.substring(0, lastNewline)
                effectiveEnd = showStart + content.count { it == '\n' }
                if (effectiveEnd < totalLines) nextOffset = effectiveEnd + 1
            }
        }

        var header = "[$displayPath | $size bytes | $totalLines lines | " +
            "showing $effectiveStart-$effectiveEnd of $totalLines"
        if (wasTruncated) {
            header += " | truncated at $maxLength chars"
            header += if (nextOffset != null) ", next_offset=$nextOffset"
            else ", retry with a smaller lines value"
        }
        header += "]"
        return ToolExecutionResult("$header\n$content", true, toolTitle = toolTitle)
    }

    private fun countDelimiters(bytes: ByteArray, length: Int, previousCr: Boolean): Int {
        var count = 0
        for (i in 0 until length) {
            when (bytes[i].toInt()) {
                13 -> count++
                10 -> if (if (i == 0) !previousCr else bytes[i - 1].toInt() != 13) count++
            }
        }
        return count
    }

    /** Fixed-size retention even if a file has no line terminator at all. */
    private class ByteWindow(val capacity: Int, val tail: Boolean) {
        private val bytes = ByteArray(capacity)
        private var size = 0
        private var pos = 0

        fun append(src: ByteArray, start: Int, n: Int) {
            val len = minOf(n, if (tail) capacity else capacity - size)
            if (len == 0) return
            val from = if (tail) start + n - len else start
            val first = minOf(len, capacity - pos)
            src.copyInto(bytes, pos, from, from + first)
            if (first < len) src.copyInto(bytes, 0, from + first, from + len)
            size = minOf(capacity, size + len)
            pos = (pos + len) % capacity
        }

        fun value(): String {
            if (size < capacity || pos == 0) return String(bytes, 0, size, Charsets.UTF_8)
            val ordered = ByteArray(size)
            bytes.copyInto(ordered, 0, pos, size)
            bytes.copyInto(ordered, size - pos, 0, pos)
            return String(ordered, Charsets.UTF_8)
        }
    }
}
