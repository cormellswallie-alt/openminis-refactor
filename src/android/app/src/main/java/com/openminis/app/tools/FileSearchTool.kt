package com.openminis.app.tools

import com.openminis.app.core.MinisCore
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
        } catch (cancelled: java.util.concurrent.CancellationException) {
            throw cancelled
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

        val globMatcher = glob?.let(::buildGlobMatcher)
        val normalizedDisplayRoot = displayRoot.trimEnd('/').ifEmpty { "/" }
        val displayPrefix = normalizedDisplayRoot.trimEnd('/') + "/"
        val safeMaxResults = maxResults.coerceIn(1, MAX_RESULTS_HARD_CAP)
        val filter = pattern?.let { SearchFilter.create(it, literal, ignoreCase) }
        val matcher = compiledPattern?.matcher("")
        val nativeTerms = filter?.nativeTerms ?: pattern?.takeIf { term ->
            literal && !ignoreCase && term.length in 1..256 &&
                term.none { it == '\u0000' || it == '\uFFFD' || it.isSurrogate() }
        }?.toByteArray()
        val body = StringBuilder()
        var emitted = 0
        var matchedFiles = 0
        var skipped = 0
        var scanned = 0
        var truncated = false
        var scanLimit = false

        fun emitEntry(entry: String): Boolean {
            if (emitted >= safeMaxResults || body.length + entry.length + 1 > maxOutputChars) {
                truncated = true
                return false
            }
            if (emitted++ != 0) body.append('\n')
            body.append(entry)
            return true
        }

        fun visit(file: File, rel: String, info: WorkspaceIndex.Stamp): Boolean {
            if (++scanned > MAX_FILES_SCANNED) {
                scanLimit = true
                return false
            }
            if (globMatcher != null && !matchesGlob(globMatcher, file.name, rel.ifEmpty { file.name })) return true
            fun path() = if (rel.isEmpty()) normalizedDisplayRoot else displayPrefix + rel
            if (matcher == null) return emitEntry("${path()} (${formatSize(info.size)})")
            if (info.size > MAX_CONTENT_FILE_BYTES) { skipped++; return true }
            val bytes = try { WorkspaceIndex.read(file, info) } catch (_: java.io.IOException) { null }
                ?: return true
            for (i in 0 until minOf(bytes.size, 8192)) {
                if (bytes[i] == 0.toByte()) { skipped++; return true }
            }
            if (bytes.isEmpty() || filter?.maybe(bytes) == false) return true
            if (nativeTerms != null && MinisCore.available) {
                val hits = MinisCore.find(bytes, nativeTerms, ignoreCase, safeMaxResults - emitted)
                if (hits != null) {
                    checkSearchCancelled()
                    for (i in hits.indices step 3) {
                        val line = bytes.decodeToString(hits[i + 1], hits[i + 2])
                        val clipped = if (line.length > 300) line.take(300) + "…" else line
                        if (!emitEntry("${path()}:${hits[i]}: $clipped")) return false
                        if (i == 0) matchedFiles++
                        if (emitted == safeMaxResults) { truncated = true; return false }
                    }
                    return true
                }
            }
            val text = bytes.toString(Charsets.UTF_8)
            if (filter != null && !NativeSearch.available && !filter.maybe(text)) return true
            matcher.reset(text)
            var lineNo = 0
            var from = 0
            var counted = false
            while (from < text.length) {
                if (lineNo and 1023 == 0) checkSearchCancelled()
                var end = from
                while (end < text.length && text[end] != '\n' && text[end] != '\r') end++
                lineNo++
                // Slice for complex patterns. In particular \A, \z and lookbehind
                // must see exactly the same input as BufferedReader.readLine().
                val hit = if (filter?.plain == true) {
                    matcher.region(from, end).find()
                } else matcher.reset(text.substring(from, end)).find()
                if (hit) {
                    val clipped = if (end - from > 300) text.substring(from, from + 300) + "…"
                        else text.substring(from, end)
                    if (!emitEntry("${path()}:$lineNo: $clipped")) return false
                    if (!counted) { matchedFiles++; counted = true }
                    if (emitted == safeMaxResults) { truncated = true; return false }
                }
                from = end + 1
                if (from < text.length && text[end] == '\r' && text[from] == '\n') from++
            }
            return true
        }

        val initial = WorkspaceIndex.stat(root)
        if (initial?.directory == true) {
            val stack = ArrayDeque<Pair<File, String>>()
            stack.addLast(root to "")
            walk@ while (stack.isNotEmpty()) {
                checkSearchCancelled()
                val (dir, rel) = stack.removeLast()
                val info = if (dir == root) initial else WorkspaceIndex.stat(dir) ?: continue
                if (!info.directory) continue
                val names = WorkspaceIndex.children(dir, info) ?: continue
                val children = ArrayList<Pair<File, String>>()
                for (name in names) {
                    if (!includeHidden && name.startsWith('.')) continue
                    checkSearchCancelled()
                    val file = File(dir, name)
                    val child = WorkspaceIndex.stat(file) ?: continue
                    val path = if (rel.isEmpty()) name else "$rel/$name"
                    if (child.directory) {
                        if (includeHidden || name !in DEFAULT_SKIP_DIRS) children.add(file to path)
                    } else if (!visit(file, path, child)) break@walk
                }
                for (i in children.lastIndex downTo 0) stack.addLast(children[i])
            }
        } else if (initial != null) visit(root, "", initial)

        val header = buildString {
            append("[file_search | ").append(normalizedDisplayRoot)
            if (glob != null) append(" | glob=").append(glob)
            if (pattern != null) {
                append(" | pattern=").append(pattern).append(" | ").append(emitted).append(" match")
                if (emitted != 1) append("es")
                append(" across ").append(matchedFiles).append(" file")
                if (matchedFiles != 1) append('s')
                if (skipped > 0) append(" | skipped ").append(skipped).append(" binary/large")
                if (truncated || scanLimit) append(" | truncated, narrow path/glob/pattern")
            } else {
                append(" | ").append(emitted).append(" file")
                if (emitted != 1) append('s')
                if (truncated || scanLimit) append(" | truncated, refine path or glob")
            }
            append(']')
        }
        return ToolExecutionResult(if (body.isEmpty()) header else "$header\n$body", true, toolTitle = toolTitle)
    }

    private fun checkSearchCancelled() {
        if (Thread.currentThread().isInterrupted) throw java.util.concurrent.CancellationException("Search cancelled")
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

    private fun formatSize(bytes: Long): String = when {
        bytes < 1024L -> "${bytes}B"
        bytes < 1024L * 1024L -> "${bytes / 1024L}KB"
        else -> String.format(java.util.Locale.US, "%.1fMB", bytes / (1024.0 * 1024.0))
    }
}
