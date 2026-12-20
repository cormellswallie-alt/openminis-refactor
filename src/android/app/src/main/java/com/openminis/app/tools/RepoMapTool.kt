package com.openminis.app.tools

import android.content.Context
import com.openminis.app.data.model.AgentToolDefinition
import com.openminis.app.data.model.AgentToolParam
import com.openminis.app.sandbox.PRootKernel
import org.json.JSONObject
import java.io.File
import java.nio.file.Files

/**
 * Lightweight host-side Aider-style Repo Map tool (`repo_map`).
 *
 * Scans source files under `/var/minis/workspace` (or a specified path/mount)
 * with zero PRoot shell overhead, extracts key symbols (classes, interfaces,
 * objects, structs, traits, enums, functions/methods, exports) across common
 * languages, ranks files by cross-file symbol reference centrality (PageRank-lite)
 * plus optional focus path boosting, and emits a compact, token-budgeted code map.
 */
object RepoMapTool {

    const val NAME = "repo_map"
    const val DEFAULT_PATH = "/var/minis/workspace"
    const val DEFAULT_MAX_FILES = 25
    const val MAX_FILES_HARD_CAP = 60
    const val DEFAULT_MAX_CHARS = 12_000
    const val MAX_CHARS_HARD_CAP = 24_000
    private const val MAX_SCANNED_FILES = 1_500
    private const val MAX_FILE_BYTES = 512 * 1024L
    internal const val MAX_SYMBOLS_PER_FILE = 24

    private val SKIP_DIRS = setOf(
        ".git", ".hg", ".svn", "node_modules", "__pycache__", ".venv", "venv",
        ".gradle", ".idea", "build", "dist", "target", ".next", ".nuxt", "out",
    )

    private val SUPPORTED_EXTENSIONS = setOf(
        "kt", "kts", "java", "ts", "tsx", "js", "jsx", "mjs", "cjs",
        "py", "go", "rs", "swift", "c", "h", "cc", "cpp", "hpp", "cs", "rb", "php",
    )

    data class ExtractedSymbol(
        val name: String,
        val lineNumber: Int,
        val signature: String,
        val endLine: Int = lineNumber,
    )

    data class RankedFile(
        val relativePath: String,
        val symbols: List<ExtractedSymbol>,
        val score: Double,
        val inboundRefs: Int,
        val referencedBy: String? = null,
        val references: String? = null,
    )

    fun definition(): AgentToolDefinition = AgentToolDefinition(
        name = NAME,
        description = "Generate a compact, PageRank-lite structural code map (classes, interfaces, functions, line numbers) " +
            "for a project directory directly on host with zero shell startup. Ranks the most central files first so you can " +
            "orient across a codebase in one call instead of running dozens of file_read/grep turns.",
        parameters = mapOf(
            "tool_title" to AgentToolParam(
                "string",
                "A concise 5-10 word summary shown to the user (e.g. 'Map repository symbols under workspace'). Use the same language as the user.",
            ),
            "path" to AgentToolParam(
                "string",
                "Absolute Linux directory path to map (default: /var/minis/workspace).",
            ),
            "focus_paths" to AgentToolParam(
                "array",
                "Optional relative paths or symbol names (including Chinese). Also boosts related callers and definitions. First 32 hints.",
                items = AgentToolParam("string", "Relative path or keyword to prioritize."),
            ),
            "max_files" to AgentToolParam(
                "integer",
                "Maximum ranked files to include in the map (default 25, max 60).",
            ),
            "max_chars" to AgentToolParam(
                "integer",
                "Maximum character budget for the returned map (default 12000, max 24000).",
            ),
        ),
        required = listOf("tool_title"),
        propertyOrdering = listOf("tool_title", "path", "focus_paths", "max_files", "max_chars"),
    )

    fun execute(argsJson: String, sessionId: String, context: Context): ToolExecutionResult {
        return try {
            val args = JSONObject(argsJson)
            val toolTitle = args.optString("tool_title", NAME)
            val requested = args.optString("path", DEFAULT_PATH).trim().ifEmpty { DEFAULT_PATH }
            // Resolve the normalized guest path before selecting a session mount.
            if (!requested.startsWith('/') || '\u0000' in requested) {
                return ToolExecutionResult("Error: Invalid Linux path", false, toolTitle = toolTitle)
            }
            val path = File(requested).toPath().normalize().toString()
            val maxFiles = args.optInt("max_files", DEFAULT_MAX_FILES).coerceIn(1, MAX_FILES_HARD_CAP)
            val maxChars = args.optInt("max_chars", DEFAULT_MAX_CHARS).coerceIn(1, MAX_CHARS_HARD_CAP)
            val focus = buildList {
                val arr = args.optJSONArray("focus_paths")
                if (arr != null) {
                    for (i in 0 until minOf(arr.length(), 32)) {
                        arr.optString(i, "").trim().takeIf { it.isNotEmpty() }?.let { add(it) }
                    }
                }
            }
            val root = PRootKernel.resolveSessionHostPath(sessionId, path, context)
                ?: return ToolExecutionResult("Error: Cannot resolve path: $path", false, toolTitle = toolTitle)
            if (PRootKernel.isPerSessionPath(path)) {
                val base = "/var/minis/" + path.removePrefix("/var/minis/").substringBefore('/')
                val mount = PRootKernel.resolveSessionHostPath(sessionId, base, context)
                if (mount == null || !withinMount(mount, root)) {
                    return ToolExecutionResult("Error: Cannot map linked path: $path", false, toolTitle = toolTitle)
                }
            }
            if (!root.exists()) {
                return ToolExecutionResult("Error: Path not found: $path", false, toolTitle = toolTitle)
            }
            val rendered = buildMapForDirectory(
                rootDir = root,
                displayRoot = path.trimEnd('/').ifEmpty { "/" },
                focusHints = focus,
                maxFiles = maxFiles,
                maxChars = maxChars,
            )
            ToolExecutionResult(rendered, true, toolTitle = toolTitle)
        } catch (e: java.util.concurrent.CancellationException) {
            throw e
        } catch (e: Exception) {
            checkRepoCancelled()
            ToolExecutionResult("Error generating repo map: ${e.message}", false)
        }
    }

    // stat() already rejects final links during traversal. Check explicitly requested parents too.
    internal fun withinMount(mount: File, root: File): Boolean {
        var current = root
        while (current != mount) {
            if (current.name == ".." || Files.isSymbolicLink(current.toPath())) return false
            current = current.parentFile ?: return false
        }
        return !Files.isSymbolicLink(mount.toPath())
    }

    /** Pure JVM directory repo-map builder directly unit-testable without Android Context. */
    fun buildMapForDirectory(
        rootDir: File,
        displayRoot: String = rootDir.name,
        focusHints: List<String> = emptyList(),
        maxFiles: Int = DEFAULT_MAX_FILES,
        maxChars: Int = DEFAULT_MAX_CHARS,
    ): String {
        val budget = maxChars.coerceIn(0, MAX_CHARS_HARD_CAP)
        if (budget == 0 || maxFiles <= 0) return ""
        val root = displayRoot.trimEnd('/').ifEmpty { "/" }
        val focus = focusHints.take(32).map { it.trim().removePrefix(root.trimEnd('/') + "/") }
        val result = RepoIndex.query(rootDir, focus)
        val ranked = result.files
        if (ranked.isEmpty()) {
            val message = if (result.limited) "Scan limit reached under $root. Narrow the path."
                else "No supported source files found under $root."
            return message.take(budget)
        }
        val count = minOf(ranked.size, maxFiles, MAX_FILES_HARD_CAP)
        val out = StringBuilder(minOf(budget, 8192))
        fun line(value: String): Boolean {
            if (out.length + value.length + 1 > budget) return false
            out.append(value).append('\n')
            return true
        }
        val partial = if (result.limited) ", partial index" else ""
        val heading = "Repo map for $root (${ranked.size} source file(s) indexed$partial, showing up to $count):"
        if (!line(heading)) return heading.take(budget)
        for (item in ranked.take(count)) {
            checkRepoCancelled()
            val refs = if (item.inboundRefs > 0) "  [refs:${item.inboundRefs}]" else ""
            val size = out.length
            val showRange = focus.any { it.equals(item.relativePath, ignoreCase = true) }
            fun describe(symbol: ExtractedSymbol): String {
                val span = if (showRange && symbol.endLine > symbol.lineNumber) "–L${symbol.endLine}" else ""
                return "  L${symbol.lineNumber}$span: ${symbol.signature}"
            }
            val first = item.symbols.firstOrNull()
            if (!line("\n${item.relativePath}$refs") || !line(if (first == null) "  (no top-level symbols detected)"
                    else describe(first))) {
                out.setLength(size)
                line("… [truncated]")
                break
            }
            item.referencedBy?.let { line("  $it") }
            item.references?.let { line("  $it") }
            for (symbol in item.symbols.drop(1)) {
                if (!line(describe(symbol))) {
                    line("… [truncated]")
                    return out.toString().trimEnd()
                }
            }
        }
        return out.toString().trimEnd()
    }

    internal fun rankFiles(rootDir: File, focusHints: List<String> = emptyList()): List<RankedFile> =
        RepoIndex.query(rootDir, focusHints).files

    internal fun extractSymbols(content: String): List<ExtractedSymbol> =
        RepoParser.parse(content, "").symbols.take(MAX_SYMBOLS_PER_FILE)

    /** Sorted, bounded traversal. stat rejects links, special files and missing roots. */
    internal fun walk(root: File, visit: (File, String, WorkspaceIndex.Stamp) -> Boolean): Boolean {
        val initial = WorkspaceIndex.stat(root) ?: return true
        var remaining = MAX_SCANNED_FILES
        var entries = 100_000
        fun index(file: File, info: WorkspaceIndex.Stamp): Boolean {
            if (info.size !in 1L..MAX_FILE_BYTES || file.extension.lowercase() !in SUPPORTED_EXTENSIONS) return true
            if (--remaining < 0) return false
            val relative = if (file == root) file.name else file.relativeTo(root).invariantSeparatorsPath
            return visit(file, relative, info)
        }
        if (!initial.directory) return index(root, initial)
        class Directory(val file: File, val listing: WorkspaceIndex.Directory, var next: Int = 0)
        val stack = ArrayDeque<Directory>()
        stack.addLast(Directory(root, WorkspaceIndex.directory(root, initial) ?: return true))
        while (stack.isNotEmpty()) {
            checkRepoCancelled()
            val dir = stack.last()
            if (dir.next == dir.listing.names.size) {
                stack.removeLast()
                continue
            }
            if (--entries < 0) return false
            val name = dir.listing.names[dir.next++]
            if (name.startsWith('.') || name in SKIP_DIRS) continue
            val file = File(dir.file, name)
            val info = dir.listing.version(dir.next - 1, file) ?: continue
            if (info.directory) {
                val names = WorkspaceIndex.directory(file, info) ?: continue
                stack.addLast(Directory(file, names))
            } else if (!index(file, info)) return false
        }
        return true
    }
}
