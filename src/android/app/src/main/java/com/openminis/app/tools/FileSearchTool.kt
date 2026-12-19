package com.openminis.app.tools

import android.content.Context
import com.openminis.app.data.model.AgentToolDefinition
import com.openminis.app.data.model.AgentToolParam
import com.openminis.app.sandbox.PRootKernel
import org.json.JSONObject
import java.io.File
import java.nio.file.FileSystems
import java.nio.file.PathMatcher
import java.nio.file.Paths
import java.util.regex.Pattern
import java.util.regex.PatternSyntaxException

/**
 * Native host-side recursive file finder and text/regex search tool.
 *
 * Executes directly on the Android JVM against resolved session paths under
 * `/var/minis/` with zero PRoot shell cold-start overhead, automatic binary
 * file skipping, default noise-directory exclusion, and strict output caps.
 */
object FileSearchTool {
    const val NAME = "file_search"
    const val DEFAULT_PATH = "/var/minis/workspace"
    const val DEFAULT_MAX_RESULTS = 50
    const val MAX_RESULTS_HARD_CAP = 200
    const val MAX_OUTPUT_CHARS = 24_000
    const val MAX_FILES_SCANNED = 10_000
    const val MAX_CONTENT_FILE_BYTES = 2L * 1024L * 1024L

    private val DEFAULT_SKIP_DIRS = setOf(
        ".git",
        ".hg",
        ".svn",
        "node_modules",
        "__pycache__",
        ".venv",
        "venv",
        ".gradle",
        ".idea",
        "build",
        "dist",
        "target",
    )

    fun definition(): AgentToolDefinition = AgentToolDefinition(
        name = NAME,
        description = "Fast native host-side file finder and text/regex search (zero PRoot shell overhead). " +
            "Omit `pattern` to list files (optionally filtered by `glob`); provide `pattern` to search " +
            "file contents with line numbers. Skips binary files and common build/VCS directories by default.",
        parameters = mapOf(
            "tool_title" to AgentToolParam(
                "string",
                "A concise 5-10 word summary shown to the user (e.g. 'Find Python files in workspace', 'Search config files for timeout'). Use the same language as the user.",
            ),
            "path" to AgentToolParam(
                "string",
                "Absolute Linux directory or file path to search (default: /var/minis/workspace).",
            ),
            "glob" to AgentToolParam(
                "string",
                "Optional filename or relative path glob filter (e.g. '*.py', '*.yaml', 'src/**/*.kt').",
            ),
            "pattern" to AgentToolParam(
                "string",
                "Optional regex (or literal when literal=true) pattern to search inside file contents. Omit to list matching file paths only.",
            ),
            "ignore_case" to AgentToolParam(
                "boolean",
                "Case-insensitive content search (default: false).",
            ),
            "literal" to AgentToolParam(
                "boolean",
                "Treat `pattern` as a literal substring instead of regex (default: false).",
            ),
            "include_hidden" to AgentToolParam(
                "boolean",
                "Include dotfiles and normally skipped build/VCS directories (default: false).",
            ),
            "max_results" to AgentToolParam(
                "integer",
                "Maximum matching files or content lines to return (default: 50, max: 200).",
            ),
        ),
        required = listOf("tool_title"),
        propertyOrdering = listOf(
            "tool_title",
            "path",
            "glob",
            "pattern",
            "ignore_case",
            "literal",
            "include_hidden",
            "max_results",
        ),
    )

    fun execute(argsJson: String, sessionId: String, context: Context): ToolExecutionResult {
        return try {
            val args = JSONObject(argsJson)
            val toolTitle = args.optString("tool_title", NAME)
            val rawPath = args.optString("path", "").trim().ifEmpty { DEFAULT_PATH }
            val glob = args.optString("glob", "").trim().ifEmpty { null }
            val pattern = args.optString("pattern", "").ifEmpty { null }
            val ignoreCase = args.optBoolean("ignore_case", false)
            val literal = args.optBoolean("literal", false)
            val includeHidden = args.optBoolean("include_hidden", false)
            val rawMax = args.optInt("max_results", DEFAULT_MAX_RESULTS)
            val maxResults = (if (rawMax <= 0) DEFAULT_MAX_RESULTS else rawMax)
                .coerceIn(1, MAX_RESULTS_HARD_CAP)

            val root = PRootKernel.resolveSessionHostPath(sessionId, rawPath, context)
                ?: return ToolExecutionResult("Error: Cannot resolve path: $rawPath", false, toolTitle = toolTitle)

            if (com.openminis.app.sandbox.root.RootSandboxManager.isRootActive &&
                (com.openminis.app.sandbox.root.RootPathResolver.isAndroidHostPath(rawPath) ||
                    !root.exists() || !root.canRead())
            ) {
                return com.openminis.app.sandbox.root.RootFileBridge.searchFiles(
                    hostPath = root.absolutePath,
                    displayRoot = rawPath,
                    glob = glob,
                    pattern = pattern,
                    ignoreCase = ignoreCase,
                    literal = literal,
                    includeHidden = includeHidden,
                    maxResults = maxResults,
                    toolTitle = toolTitle,
                )
            }

            searchOnDisk(
                root = root,
                displayRoot = rawPath,
                glob = glob,
                pattern = pattern,
                ignoreCase = ignoreCase,
                literal = literal,
                includeHidden = includeHidden,
                maxResults = maxResults,
                toolTitle = toolTitle,
            )
        } catch (e: Exception) {
            ToolExecutionResult("Error searching files: ${e.message}", false)
        }
    }

    /**
     * Pure JVM-testable filesystem search implementation.
     */
    internal fun searchOnDisk(
        root: File,
        displayRoot: String,
        glob: String? = null,
        pattern: String? = null,
        ignoreCase: Boolean = false,
        literal: Boolean = false,
        includeHidden: Boolean = false,
        maxResults: Int = DEFAULT_MAX_RESULTS,
        maxOutputChars: Int = MAX_OUTPUT_CHARS,
        toolTitle: String = NAME,
    ): ToolExecutionResult {
        if (!root.exists()) {
            return ToolExecutionResult("Error: Path not found: $displayRoot", false, toolTitle = toolTitle)
        }

        val compiledPattern: Pattern? = if (pattern != null) {
            val flags = if (ignoreCase) Pattern.CASE_INSENSITIVE or Pattern.UNICODE_CASE else 0
            val regexSource = if (literal) Pattern.quote(pattern) else pattern
            try {
                Pattern.compile(regexSource, flags)
            } catch (e: PatternSyntaxException) {
                return ToolExecutionResult(
                    "Error: Invalid regex pattern '$pattern': ${e.description}",
                    false,
                    toolTitle = toolTitle,
                )
            }
        } else {
            null
        }

        val globMatcher: PathMatcher? = glob?.let { buildGlobMatcher(it) }
        val normalizedDisplayRoot = displayRoot.trimEnd('/').ifEmpty { "/" }
        val safeMaxResults = maxResults.coerceIn(1, MAX_RESULTS_HARD_CAP)

        val candidateFiles = mutableListOf<Pair<File, String>>()
        var scannedCount = 0
        var hitScanLimit = false

        if (root.isFile) {
            val name = root.name
            if (globMatcher == null || matchesGlob(globMatcher, name, name)) {
                candidateFiles.add(root to normalizedDisplayRoot)
            }
            scannedCount = 1
        } else {
            val stack = ArrayDeque<Pair<File, String>>()
            stack.addLast(root to "")
            while (stack.isNotEmpty()) {
                val (dir, relDir) = stack.removeLast()
                val children = dir.list() ?: continue
                children.sort()
                // Push directories in reverse so LIFO traversal yields sorted order.
                val subDirs = mutableListOf<Pair<File, String>>()
                for (name in children) {
                    if (!includeHidden && name.startsWith(".")) continue
                    val child = File(dir, name)
                    val relPath = if (relDir.isEmpty()) name else "$relDir/$name"
                    if (child.isDirectory) {
                        if (!includeHidden && name in DEFAULT_SKIP_DIRS) continue
                        // Avoid symlink loops across mounted directories.
                        if (isSymlink(child)) continue
                        subDirs.add(child to relPath)
                    } else if (child.isFile) {
                        scannedCount++
                        if (scannedCount > MAX_FILES_SCANNED) {
                            hitScanLimit = true
                            break
                        }
                        if (globMatcher == null || matchesGlob(globMatcher, name, relPath)) {
                            val display = if (normalizedDisplayRoot == "/") {
                                "/$relPath"
                            } else {
                                "$normalizedDisplayRoot/$relPath"
                            }
                            candidateFiles.add(child to display)
                            // In file-listing mode, stop early once we have enough + 1 to detect truncation.
                            if (compiledPattern == null && candidateFiles.size > safeMaxResults) {
                                break
                            }
                        }
                    }
                }
                if (hitScanLimit || (compiledPattern == null && candidateFiles.size > safeMaxResults)) {
                    break
                }
                for (i in subDirs.lastIndex downTo 0) {
                    stack.addLast(subDirs[i])
                }
            }
        }

        // Mode 1: File discovery (no content pattern)
        if (compiledPattern == null) {
            val truncatedByCount = candidateFiles.size > safeMaxResults
            val visible = if (truncatedByCount) candidateFiles.take(safeMaxResults) else candidateFiles
            val body = StringBuilder()
            var truncatedByChars = false
            var emitted = 0
            for ((file, displayPath) in visible) {
                val line = "$displayPath (${formatSize(file.length())})"
                if (body.length + line.length + 1 > maxOutputChars) {
                    truncatedByChars = true
                    break
                }
                if (emitted > 0) body.append('\n')
                body.append(line)
                emitted++
            }
            val header = buildString {
                append("[file_search | ").append(normalizedDisplayRoot)
                if (glob != null) append(" | glob=").append(glob)
                append(" | ").append(emitted).append(" file")
                if (emitted != 1) append('s')
                if (truncatedByCount || truncatedByChars || hitScanLimit) {
                    append(" | truncated, refine path or glob")
                }
                append(']')
            }
            val output = if (body.isEmpty()) header else "$header\n$body"
            return ToolExecutionResult(output, true, toolTitle = toolTitle)
        }

        // Mode 2: Content search (regex or literal)
        val body = StringBuilder()
        var matchCount = 0
        var matchedFileCount = 0
        var skippedLargeOrBinary = 0
        var truncated = false

        val matcher = compiledPattern.matcher("")
        val required = requiredSubstring(pattern.orEmpty(), literal, ignoreCase)
        val probe = ByteArray(8192)
        // Reuse a small read buffer. Large files still take the streaming path.
        val small = ByteArray(64 * 1024)
        for ((file, displayPath) in candidateFiles) {
            if (truncated) break
            val size = file.length()
            if (size > MAX_CONTENT_FILE_BYTES) {
                skippedLargeOrBinary++
                continue
            }
            var fileHadMatch = false
            var probed = size <= 0
            fun hit(number: Int, text: String, start: Int, end: Int) {
                if (matchCount >= safeMaxResults) { truncated = true; return }
                val clipped = if (end - start > 300) text.substring(start, start + 300) + "…"
                    else text.substring(start, end)
                val entry = "$displayPath:$number: $clipped"
                if (body.length + entry.length + 1 > maxOutputChars) { truncated = true; return }
                if (matchCount > 0) body.append('\n')
                body.append(entry)
                matchCount++
                if (!fileHadMatch) { matchedFileCount++; fileHadMatch = true }
            }
            try {
                file.inputStream().use { input ->
                    if (size in 1L until small.size.toLong()) {
                        // An extra read distinguishes a short regular file from a growing stream.
                        var count = 0
                        while (count < small.size) {
                            val n = input.read(small, count, small.size - count)
                            if (n <= 0) break
                            count += n
                        }
                        if (count < small.size) {
                            for (i in 0 until minOf(count, 8192)) if (small[i] == 0.toByte()) {
                                skippedLargeOrBinary++
                                return@use
                            }
                            probed = true
                            val text = String(small, 0, count, Charsets.UTF_8)
                            if (required != null && !text.contains(required)) return@use
                            matcher.reset(text)
                            var start = 0
                            var number = 0
                            var nextCr = text.indexOf('\r')
                            var nextLf = text.indexOf('\n')
                            while (start < text.length && !truncated) {
                                val end = minOf(if (nextCr < 0) text.length else nextCr,
                                    if (nextLf < 0) text.length else nextLf)
                                number++
                                if (matcher.region(start, end).find()) hit(number, text, start, end)
                                start = end + 1
                                if (end == nextCr) {
                                    if (nextLf == start) start++
                                    nextCr = text.indexOf('\r', start)
                                }
                                if (nextLf >= 0 && nextLf < start) nextLf = text.indexOf('\n', start)
                            }
                            return@use
                        }
                        input.channel.position(0)
                    }
                    val stream = input.buffered()
                    if (size > 0) {
                        stream.mark(probe.size)
                        val count = stream.read(probe, 0, minOf(size, probe.size.toLong()).toInt())
                        for (i in 0 until count) if (probe[i] == 0.toByte()) {
                            skippedLargeOrBinary++
                            return@use
                        }
                        stream.reset()
                        probed = true
                    }
                    val reader = stream.bufferedReader(Charsets.UTF_8)
                    var lineNum = 0
                    while (!truncated) {
                        val line = reader.readLine() ?: break
                        lineNum++
                        if (matcher.reset(line).find()) hit(lineNum, line, 0, line.length)
                    }
                }
            } catch (_: Exception) {
                if (!probed) skippedLargeOrBinary++
                // Skip unreadable files without aborting the rest of the search.
            }
            if (truncated) break
        }

        val header = buildString {
            append("[file_search | ").append(normalizedDisplayRoot)
            if (glob != null) append(" | glob=").append(glob)
            append(" | pattern=").append(pattern)
            append(" | ").append(matchCount).append(" match")
            if (matchCount != 1) append("es")
            append(" across ").append(matchedFileCount).append(" file")
            if (matchedFileCount != 1) append('s')
            if (skippedLargeOrBinary > 0) {
                append(" | skipped ").append(skippedLargeOrBinary).append(" binary/large")
            }
            if (truncated || hitScanLimit) {
                append(" | truncated, narrow path/glob/pattern")
            }
            append(']')
        }
        val output = if (body.isEmpty()) header else "$header\n$body"
        return ToolExecutionResult(output, true, toolTitle = toolTitle)
    }

    private fun buildGlobMatcher(glob: String): PathMatcher? = runCatching {
        FileSystems.getDefault().getPathMatcher("glob:$glob")
    }.getOrNull()

    /** Necessary condition only. A hit always goes through the original regex.
     * Exclude alternatives and inline modes. A quantifier can make the last
     * literal optional, so leave that character out of the prefilter. */
    internal fun requiredSubstring(pattern: String, literal: Boolean, ignoreCase: Boolean): String? {
        if (ignoreCase) return null
        if (literal) return pattern.takeIf { it.isNotEmpty() }
        if ('|' in pattern || "(?" in pattern) return null
        var n = 0
        while (n < pattern.length) {
            val c = pattern[n]
            if (c !in 'a'..'z' && c !in 'A'..'Z' && c !in '0'..'9' && c != '_') break
            n++
        }
        if (n == 0) return null
        if (n < pattern.length && pattern[n] in "?*{") n--
        return if (n >= 3) pattern.substring(0, n) else null
    }

    private fun matchesGlob(matcher: PathMatcher, fileName: String, relPath: String): Boolean {
        return runCatching {
            matcher.matches(Paths.get(fileName)) || matcher.matches(Paths.get(relPath))
        }.getOrDefault(false)
    }

    private fun isSymlink(file: File): Boolean = runCatching {
        java.nio.file.Files.isSymbolicLink(file.toPath())
    }.getOrDefault(false)

    private fun formatSize(bytes: Long): String = when {
        bytes < 1024L -> "${bytes}B"
        bytes < 1024L * 1024L -> "${bytes / 1024L}KB"
        else -> String.format(java.util.Locale.US, "%.1fMB", bytes / (1024.0 * 1024.0))
    }
}
