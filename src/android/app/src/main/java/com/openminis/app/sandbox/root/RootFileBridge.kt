package com.openminis.app.sandbox.root

import com.openminis.app.tools.ToolExecutionResult
import java.io.File
import java.util.Base64
import java.util.Locale

/**
 * Root-privileged filesystem bridge used by `FileReadTool`, `FileWriteTool`,
 * `FileEditTool`, and `FileSearchTool` when [RootSandboxManager.isRootActive]
 * and the target is an Android host path or fails JVM permission checks.
 */
object RootFileBridge {
    private const val FULL_READ_THRESHOLD_BYTES = 2L * 1024L * 1024L
    private const val BINARY_PROBE_BYTES = 8192
    private const val MAX_SEARCH_OUTPUT_CHARS = 24_000
    private const val MAX_SEARCH_LINE_CHARS = 300
    private const val MAX_RESULTS_HARD_CAP = 200

    private val DEFAULT_SKIP_DIRS = listOf(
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

    /**
     * Read a line slice of [hostPath] as root (`uid=0`), matching the exact
     * header and truncation metadata format produced by `FileReadTool`.
     */
    fun readFileSlice(
        hostPath: String,
        displayPath: String,
        offset: Int,
        requestedLines: Int?,
        maxLength: Int,
        direction: String,
        toolTitle: String,
    ): ToolExecutionResult {
        val safeOffset = offset.coerceAtLeast(1)
        val safeMax = maxLength.coerceAtLeast(0)
        val quotedPath = RootChrootEngine.shellQuote(hostPath)

        // Step 1: check existence, type, size, and binary header probe in a single root call.
        val probeScript = """
            p=$quotedPath
            if [ ! -e "${'$'}p" ]; then echo "MINIS_ERR:NOT_FOUND"; exit 0; fi
            if [ -d "${'$'}p" ]; then echo "MINIS_ERR:IS_DIR"; exit 0; fi
            sz=${'$'}(stat -c %s "${'$'}p" 2>/dev/null || wc -c < "${'$'}p" 2>/dev/null || echo 0)
            printf 'MINIS_SIZE:%s\n' "${'$'}sz"
            dd if="${'$'}p" bs=$BINARY_PROBE_BYTES count=1 2>/dev/null | base64
        """.trimIndent()

        val probeRes = RootSandboxManager.execRoot(probeScript, timeoutMs = 15_000L)
        if (!probeRes.ok && probeRes.stdout.isBlank()) {
            return ToolExecutionResult(
                "Error reading file as root: ${probeRes.combinedOutput.trim().ifEmpty { "exitCode=${probeRes.exitCode}" }}",
                false,
                toolTitle = toolTitle,
            )
        }

        val firstLine = probeRes.stdout.lineSequence().firstOrNull().orEmpty().trim()
        when (firstLine) {
            "MINIS_ERR:NOT_FOUND" ->
                return ToolExecutionResult("Error: File not found: $displayPath", false, toolTitle = toolTitle)
            "MINIS_ERR:IS_DIR" ->
                return ToolExecutionResult("Error: Path is a directory: $displayPath", false, toolTitle = toolTitle)
        }

        val reportedSize = firstLine.removePrefix("MINIS_SIZE:").trim().toLongOrNull() ?: 0L
        val probeB64 = probeRes.stdout.substringAfter('\n', "")
        val probeBytes = decodeBase64Lenient(probeB64)
        if (containsNullByte(probeBytes)) {
            val sizeForHeader = if (reportedSize > 0L) reportedSize else probeBytes.size.toLong()
            return ToolExecutionResult(
                "[$displayPath | $sizeForHeader bytes | binary file — cannot display contents]",
                true,
                toolTitle = toolTitle,
            )
        }

        // Fast & exact path for regular/virtual files <= 2 MiB: fetch exact bytes via base64
        // and slice in Kotlin for byte-for-byte parity with FileReadTool.
        if (reportedSize <= FULL_READ_THRESHOLD_BYTES) {
            val fullRes = readFullBytes(hostPath, maxBytes = FULL_READ_THRESHOLD_BYTES)
            if (fullRes.isSuccess) {
                val allBytes = fullRes.getOrThrow()
                if (containsNullByte(allBytes, limit = BINARY_PROBE_BYTES)) {
                    return ToolExecutionResult(
                        "[$displayPath | ${allBytes.size} bytes | binary file — cannot display contents]",
                        true,
                        toolTitle = toolTitle,
                    )
                }
                val text = String(allBytes, Charsets.UTF_8)
                return sliceTextExact(
                    text = text,
                    byteSize = allBytes.size.toLong(),
                    displayPath = displayPath,
                    offset = safeOffset,
                    requestedLines = requestedLines,
                    maxLength = safeMax,
                    direction = direction,
                    toolTitle = toolTitle,
                )
            }
        }

        // Large-file streaming path (> 2 MiB): slice directly on host via shell.
        val countScript = """
            p=$quotedPath
            if command -v awk >/dev/null 2>&1; then
                awk 'END { print NR + 0 }' "${'$'}p" 2>/dev/null || wc -l < "${'$'}p" 2>/dev/null || echo 0
            else
                wc -l < "${'$'}p" 2>/dev/null || echo 0
            fi
        """.trimIndent()
        val countRes = RootSandboxManager.execRoot(countScript, timeoutMs = 20_000L)
        val totalLines = countRes.stdout.trim().toIntOrNull() ?: 0
        val capBytes = safeMax + 4096

        val sliceScript = if (direction == "tail") {
            val lineCount = (requestedLines ?: 400).coerceAtLeast(0)
            if (lineCount == 0) {
                "true"
            } else {
                "tail -n $lineCount $quotedPath 2>/dev/null | tail -c $capBytes | base64"
            }
        } else {
            val limit = requestedLines?.coerceAtLeast(0)
            if (limit == 0) {
                "true"
            } else if (limit != null) {
                val endLine = safeOffset + limit - 1
                "sed -n '${safeOffset},${endLine}p' $quotedPath 2>/dev/null | head -c $capBytes | base64"
            } else {
                "tail -n +$safeOffset $quotedPath 2>/dev/null | head -c $capBytes | base64"
            }
        }

        val sliceRes = RootSandboxManager.execRoot(sliceScript, timeoutMs = 20_000L)
        if (!sliceRes.ok && sliceRes.stdout.isBlank()) {
            return ToolExecutionResult(
                "Error reading file slice as root: ${sliceRes.combinedOutput.trim()}",
                false,
                toolTitle = toolTitle,
            )
        }

        val rawSlice = String(decodeBase64Lenient(sliceRes.stdout), Charsets.UTF_8)
            .trimEnd('\n')
        val sliceLines = if (rawSlice.isEmpty()) emptyList() else rawSlice.split('\n')
        val selectedCount = sliceLines.size
        val showStart = if (direction == "tail") {
            (totalLines - selectedCount + 1).coerceAtLeast(1)
        } else {
            safeOffset
        }
        val showEnd = if (selectedCount == 0) showStart - 1 else (showStart + selectedCount - 1)

        return formatSlicedResult(
            rawContent = rawSlice,
            byteSize = reportedSize,
            totalLines = totalLines,
            showStart = showStart,
            showEnd = showEnd,
            maxLength = safeMax,
            direction = direction,
            displayPath = displayPath,
            toolTitle = toolTitle,
        )
    }

    /**
     * Read full UTF-8 text of [hostPath] as root (`uid=0`) using base64 over
     * stdout to preserve exact newlines and byte sequences.
     */
    fun readFullText(
        hostPath: String,
        maxBytes: Long = FULL_READ_THRESHOLD_BYTES,
    ): Result<String> {
        return readFullBytes(hostPath, maxBytes).map { bytes ->
            String(bytes, Charsets.UTF_8)
        }
    }

    /**
     * Write UTF-8 [content] to [hostPath] as root (`uid=0`), staging through a
     * private temp file (or base64 fallback) so arbitrary bytes, quotes, and
     * newlines are written faithfully without clobbering existing SELinux labels.
     *
     * Returns the final file byte size on success.
     */
    fun writeText(
        hostPath: String,
        content: String,
        append: Boolean,
        createDirs: Boolean,
    ): Result<Long> {
        val bytes = content.toByteArray(Charsets.UTF_8)
        val stageDir = RootSandboxManager.appContextOrNull()?.cacheDir
        val tempFile: File? = runCatching {
            if (stageDir != null) {
                stageDir.mkdirs()
                File.createTempFile("root-write-", ".tmp", stageDir)
            } else {
                File.createTempFile("root-write-", ".tmp")
            }
        }.getOrNull()

        val quotedTarget = RootChrootEngine.shellQuote(hostPath)
        val parentPath = File(hostPath).parent ?: "/"
        val quotedParent = RootChrootEngine.shellQuote(parentPath)
        val redir = if (append) ">>" else ">"

        try {
            val res = if (tempFile != null) {
                tempFile.writeBytes(bytes)
                val quotedTmp = RootChrootEngine.shellQuote(tempFile.absolutePath)
                val script = buildString {
                    append("set -e\n")
                    if (createDirs) {
                        append("mkdir -p -- ").append(quotedParent).append('\n')
                    }
                    append("cat -- ").append(quotedTmp).append(' ').append(redir).append(' ')
                        .append(quotedTarget).append('\n')
                    append("stat -c %s ").append(quotedTarget)
                        .append(" 2>/dev/null || wc -c < ").append(quotedTarget).append('\n')
                }
                RootSandboxManager.execRoot(script, timeoutMs = 20_000L)
            } else {
                val b64 = Base64.getEncoder().encodeToString(bytes)
                val script = buildString {
                    append("set -e\n")
                    if (createDirs) {
                        append("mkdir -p -- ").append(quotedParent).append('\n')
                    }
                    append("printf '%s' ").append(RootChrootEngine.shellQuote(b64))
                        .append(" | base64 -d ").append(redir).append(' ')
                        .append(quotedTarget).append('\n')
                    append("stat -c %s ").append(quotedTarget)
                        .append(" 2>/dev/null || wc -c < ").append(quotedTarget).append('\n')
                }
                RootSandboxManager.execRoot(script, timeoutMs = 20_000L)
            }

            if (!res.ok) {
                val errText = res.combinedOutput.trim().ifEmpty { "exitCode=${res.exitCode}" }
                if (isReadOnlyFsError(errText)) {
                    return Result.failure(
                        IllegalStateException(
                            "Read-only file system while writing $hostPath ($errText). " +
                                "Run `remount-rw $parentPath` or `android-root-cli remount-rw $parentPath` " +
                                "first and retry.",
                        ),
                    )
                }
                return Result.failure(IllegalStateException("Root write failed for $hostPath: $errText"))
            }

            val finalSize = res.stdout.trim().lineSequence().lastOrNull()?.trim()?.toLongOrNull()
                ?: bytes.size.toLong()
            return Result.success(finalSize)
        } catch (t: Throwable) {
            return Result.failure(t)
        } finally {
            runCatching { tempFile?.delete() }
        }
    }

    /**
     * Search files or file contents under [hostPath] as root (`uid=0`) using
     * `find` / `grep` with strict output caps matching `FileSearchTool`.
     */
    fun searchFiles(
        hostPath: String,
        displayRoot: String,
        glob: String?,
        pattern: String?,
        ignoreCase: Boolean,
        literal: Boolean,
        includeHidden: Boolean,
        maxResults: Int,
        toolTitle: String,
    ): ToolExecutionResult {
        val safeMax = maxResults.coerceIn(1, MAX_RESULTS_HARD_CAP)
        val normalizedHost = hostPath.trimEnd('/').ifEmpty { "/" }
        val normalizedDisplay = displayRoot.trimEnd('/').ifEmpty { "/" }
        val quotedHost = RootChrootEngine.shellQuote(normalizedHost)

        val check = "[ -e $quotedHost ] || exit 44"
        fun error(message: String) = ToolExecutionResult(message, false, toolTitle = toolTitle)

        val findExpr = buildFindCommand(
            quotedHost = quotedHost,
            glob = glob,
            includeHidden = includeHidden,
        )

        // Mode 1: File discovery
        if (pattern.isNullOrEmpty()) {
            val limitPlusOne = safeMax + 1
            val script = """
                $check
                $findExpr 2>/dev/null | head -n $limitPlusOne | while IFS= read -r f; do
                    sz=${'$'}(stat -c %s "${'$'}f" 2>/dev/null || echo 0)
                    printf '%s\t%s\n' "${'$'}sz" "${'$'}f"
                done
            """.trimIndent()

            val res = RootSandboxManager.execRoot(script, timeoutMs = 25_000L)
            if (res.exitCode == 44) return error("Error: Path not found: $displayRoot")
            if (!res.ok) return error("Root file listing failed (${res.exitCode})")
            val rows = res.stdout.lineSequence()
                .filter { it.isNotBlank() }
                .mapNotNull { line ->
                    val tab = line.indexOf('\t')
                    if (tab < 0) return@mapNotNull null
                    val sz = line.substring(0, tab).toLongOrNull() ?: 0L
                    val foundHostPath = line.substring(tab + 1)
                    val mapped = remapDisplayPath(foundHostPath, normalizedHost, normalizedDisplay)
                    mapped to sz
                }
                .toList()

            val truncatedByCount = rows.size > safeMax
            val visible = if (truncatedByCount) rows.take(safeMax) else rows
            val body = StringBuilder()
            var emitted = 0
            var truncatedByChars = false
            for ((path, sz) in visible) {
                val entry = "$path (${formatSize(sz)})"
                if (body.length + entry.length + 1 > MAX_SEARCH_OUTPUT_CHARS) {
                    truncatedByChars = true
                    break
                }
                if (emitted > 0) body.append('\n')
                body.append(entry)
                emitted++
            }

            val header = buildString {
                append("[file_search | ").append(normalizedDisplay)
                if (glob != null) append(" | glob=").append(glob)
                append(" | ").append(emitted).append(" file")
                if (emitted != 1) append('s')
                if (truncatedByCount || truncatedByChars) {
                    append(" | truncated, refine path or glob")
                }
                append(']')
            }
            val output = if (body.isEmpty()) header else "$header\n$body"
            return ToolExecutionResult(output, true, toolTitle = toolTitle)
        }

        // Mode 2: Content search via grep
        val grepFlags = buildString {
            append("-n -H -I")
            if (ignoreCase) append(" -i")
            if (literal) append(" -F") else append(" -E")
        }
        val quotedPattern = RootChrootEngine.shellQuote(pattern)
        val limitPlusOne = safeMax + 1

        // Limit candidate files scanned so searching `/` or `/data` stays bounded and responsive.
        val script = "$check\n" + batchSearch(findExpr, grepFlags, quotedPattern, limitPlusOne)
        val res = RootSandboxManager.execRoot(script, timeoutMs = 30_000L)
        if (res.exitCode == 44) return error("Error: Path not found: $displayRoot")
        if (!res.ok) return error("Root search failed (${res.exitCode})")
        val rawLines = res.stdout.lineSequence().filter { it.isNotEmpty() }.toList()
        val truncatedByCount = rawLines.size > safeMax
        val visible = if (truncatedByCount) rawLines.take(safeMax) else rawLines

        val body = StringBuilder()
        var matchCount = 0
        val matchedFiles = LinkedHashSet<String>()
        var truncatedByChars = false

        for (raw in visible) {
            // grep -n -H format: <path>:<lineNum>:<content>
            val firstColon = raw.indexOf(':')
            val secondColon = if (firstColon >= 0) raw.indexOf(':', firstColon + 1) else -1
            val formatted = if (firstColon > 0 && secondColon > firstColon) {
                val foundPath = raw.substring(0, firstColon)
                val lineNum = raw.substring(firstColon + 1, secondColon)
                val content = raw.substring(secondColon + 1)
                val displayPath = remapDisplayPath(foundPath, normalizedHost, normalizedDisplay)
                matchedFiles.add(displayPath)
                val clipped = if (content.length > MAX_SEARCH_LINE_CHARS) {
                    content.substring(0, MAX_SEARCH_LINE_CHARS) + "…"
                } else {
                    content
                }
                "$displayPath:$lineNum: $clipped"
            } else {
                val clipped = if (raw.length > MAX_SEARCH_LINE_CHARS) {
                    raw.substring(0, MAX_SEARCH_LINE_CHARS) + "…"
                } else {
                    raw
                }
                clipped
            }

            if (body.length + formatted.length + 1 > MAX_SEARCH_OUTPUT_CHARS) {
                truncatedByChars = true
                break
            }
            if (matchCount > 0) body.append('\n')
            body.append(formatted)
            matchCount++
        }

        val header = buildString {
            append("[file_search | ").append(normalizedDisplay)
            if (glob != null) append(" | glob=").append(glob)
            append(" | pattern=").append(pattern)
            append(" | ").append(matchCount).append(" match")
            if (matchCount != 1) append("es")
            append(" across ").append(matchedFiles.size).append(" file")
            if (matchedFiles.size != 1) append('s')
            if (truncatedByCount || truncatedByChars) {
                append(" | truncated, narrow path/glob/pattern")
            }
            append(']')
        }
        val output = if (body.isEmpty()) header else "$header\n$body"
        return ToolExecutionResult(output, true, toolTitle = toolTitle)
    }

    /**
     * Attempt to remount [targetPath] (default `/system`) read-write in the
     * global Android mount namespace. Falls back to remounting `/` and reports
     * clear diagnostics when Android 10+ dynamic EROFS partitions are physically
     * read-only at the block layer.
     */
    fun remountReadWrite(targetPath: String = "/system"): RootExecResult {
        val target = targetPath.trim().ifEmpty { "/system" }
        val quotedTarget = RootChrootEngine.shellQuote(target)

        val script = """
            target=$quotedTarget
            err1=""
            err2=""
            if err1=${'$'}(mount -o rw,remount "${'$'}target" 2>&1); then
                echo "Remounted ${'$'}target read-write (rw)."
                exit 0
            fi
            if [ "${'$'}target" != "/" ]; then
                if err2=${'$'}(mount -o rw,remount / 2>&1); then
                    echo "Remounted / read-write (rw) as fallback for ${'$'}target."
                    exit 0
                fi
            fi
            fstype=""
            root_fs=""
            while read -r _ mp fs _; do
                if [ "${'$'}mp" = "${'$'}target" ]; then fstype="${'$'}fs"; break; fi
                if [ "${'$'}mp" = "/" ]; then root_fs="${'$'}fs"; fi
            done < /proc/mounts 2>/dev/null || true
            [ -z "${'$'}fstype" ] && fstype="${'$'}root_fs"
            printf 'Failed to remount %s rw.\n' "${'$'}target" >&2
            [ -n "${'$'}err1" ] && printf '  mount %s: %s\n' "${'$'}target" "${'$'}err1" >&2
            [ -n "${'$'}err2" ] && printf '  mount /: %s\n' "${'$'}err2" >&2
            printf '  detected fstype: %s\n' "${'$'}{fstype:-unknown}" >&2
            exit 1
        """.trimIndent()

        val res = RootSandboxManager.execRoot(
            shellScript = script,
            timeoutMs = 10_000L,
            globalMountNamespace = true,
        )
        if (res.ok) return res

        val combined = res.combinedOutput
        val looksDynamicRo = combined.contains("erofs", ignoreCase = true) ||
            combined.contains("read-only", ignoreCase = true) ||
            combined.contains("write-protected", ignoreCase = true) ||
            combined.contains("shared_blocks", ignoreCase = true) ||
            combined.contains("Permission denied", ignoreCase = true) ||
            combined.contains("Invalid argument", ignoreCase = true)

        val hint = if (looksDynamicRo) {
            "\nHint: On Android 10+ devices with dynamic partitions (EROFS or ext4 shared_blocks), " +
                "system/vendor/product block devices are physically read-only. " +
                "Use an overlayfs mount (`mount -t overlay`) or a Magisk/KernelSU module instead of remounting."
        } else {
            ""
        }
        return res.copy(stderr = res.stderr + hint)
    }

    private fun readFullBytes(hostPath: String, maxBytes: Long): Result<ByteArray> {
        val quotedPath = RootChrootEngine.shellQuote(hostPath)
        val script = """
            p=$quotedPath
            if [ ! -e "${'$'}p" ]; then echo "MINIS_ERR:NOT_FOUND" >&2; exit 2; fi
            if [ -d "${'$'}p" ]; then echo "MINIS_ERR:IS_DIR" >&2; exit 21; fi
            sz=${'$'}(stat -c %s "${'$'}p" 2>/dev/null || echo 0)
            if [ "${'$'}sz" -gt $maxBytes ] 2>/dev/null; then
                echo "MINIS_ERR:TOO_LARGE:${'$'}sz" >&2
                exit 27
            fi
            base64 < "${'$'}p"
        """.trimIndent()

        val res = RootSandboxManager.execRoot(script, timeoutMs = 20_000L)
        if (!res.ok) {
            val err = res.stderr.trim()
            return when {
                err.contains("MINIS_ERR:NOT_FOUND") ->
                    Result.failure(java.io.FileNotFoundException("File not found: $hostPath"))
                err.contains("MINIS_ERR:IS_DIR") ->
                    Result.failure(IllegalArgumentException("Path is a directory: $hostPath"))
                err.contains("MINIS_ERR:TOO_LARGE") ->
                    Result.failure(IllegalStateException("File exceeds maximum root read size ($maxBytes bytes): $hostPath"))
                else ->
                    Result.failure(IllegalStateException("Root read failed for $hostPath: ${err.ifEmpty { "exitCode=${res.exitCode}" }}"))
            }
        }

        val bytes = decodeBase64Lenient(res.stdout)
        if (bytes.size.toLong() > maxBytes) {
            return Result.failure(
                IllegalStateException("File exceeds maximum root read size ($maxBytes bytes): $hostPath"),
            )
        }
        return Result.success(bytes)
    }

    private fun sliceTextExact(
        text: String,
        byteSize: Long,
        displayPath: String,
        offset: Int,
        requestedLines: Int?,
        maxLength: Int,
        direction: String,
        toolTitle: String,
    ): ToolExecutionResult {
        val lines = mutableListOf<String>()
        text.reader().buffered().use { reader ->
            while (true) {
                val line = reader.readLine() ?: break
                lines.add(line)
            }
        }
        val totalLines = lines.size
        val selected: List<String>
        val showStart: Int

        if (direction == "tail") {
            val count = requestedLines?.coerceAtLeast(0) ?: totalLines
            val startIdx = (totalLines - count).coerceAtLeast(0)
            selected = if (count == 0) emptyList() else lines.subList(startIdx, totalLines)
            showStart = (totalLines - selected.size) + 1
        } else {
            val startIdx = (offset - 1).coerceAtLeast(0)
            if (startIdx >= totalLines) {
                selected = emptyList()
            } else {
                val limit = requestedLines?.coerceAtLeast(0)
                val endIdx = if (limit == null) totalLines else minOf(totalLines, startIdx + limit)
                selected = lines.subList(startIdx, endIdx)
            }
            showStart = offset
        }

        val showEnd = showStart + selected.size - 1
        return formatSlicedResult(
            rawContent = selected.joinToString("\n"),
            byteSize = byteSize,
            totalLines = totalLines,
            showStart = showStart,
            showEnd = showEnd,
            maxLength = maxLength,
            direction = direction,
            displayPath = displayPath,
            toolTitle = toolTitle,
        )
    }

    private fun formatSlicedResult(
        rawContent: String,
        byteSize: Long,
        totalLines: Int,
        showStart: Int,
        showEnd: Int,
        maxLength: Int,
        direction: String,
        displayPath: String,
        toolTitle: String,
    ): ToolExecutionResult {
        var content = rawContent
        var effectiveStart = showStart
        var effectiveEnd = showEnd
        var nextOffset: Int? = null
        var wasTruncated = false

        if (content.length > maxLength) {
            wasTruncated = true
            if (direction == "tail") {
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

        var header = "[$displayPath | $byteSize bytes | $totalLines lines | " +
            "showing $effectiveStart-$effectiveEnd of $totalLines"
        if (wasTruncated) {
            header += " | truncated at $maxLength chars"
            header += if (nextOffset != null) ", next_offset=$nextOffset"
            else ", retry with a smaller lines value"
        }
        header += "]"
        return ToolExecutionResult("$header\n$content", true, toolTitle = toolTitle)
    }

    // Android mksh and BusyBox support read -d. Keep a POSIX fallback for other shells.
    // Never interpolate a file name as shell code. Bound candidates before invoking grep.
    internal fun batchSearch(find: String, flags: String, quoted: String, count: Int): String = """
        if (printf 'x\0' | (IFS= read -r -d '' f)) 2>/dev/null; then
            ${find}0 2>/dev/null | (
                n=0
                while [ "${'$'}n" -lt 5000 ] && IFS= read -r -d '' f; do
                    printf '%s\0' "${'$'}f"
                    n=${'$'}((n + 1))
                done
            )
        else
            # On shells without read -d, pass names as arguments, never shell code.
            ${find}0 2>/dev/null | xargs -0 -n 64 sh -c '
                nl=${'$'}(printf "\nx")
                nl=${'$'}{nl%x}
                for f do
                    case "${'$'}f" in *"${'$'}nl"*) continue;; esac
                    printf "%s\n" "${'$'}f"
                done
            ' sh | head -n 5000 | while IFS= read -r f; do printf '%s\0' "${'$'}f"; done
        fi | xargs -0 -n 64 grep $flags -- $quoted 2>/dev/null | head -n $count
    """.trimIndent()

    private fun buildFindCommand(
        quotedHost: String,
        glob: String?,
        includeHidden: Boolean,
    ): String = buildString {
        append("find ").append(quotedHost)
        if (!includeHidden) {
            append(" \\( -type d \\( -name '.*'")
            for (skip in DEFAULT_SKIP_DIRS) {
                append(" -o -name ").append(RootChrootEngine.shellQuote(skip))
            }
            append(" \\) -prune \\) -o")
        }
        append(" -type f")
        if (!includeHidden) {
            append(" ! -name '.*'")
        }
        if (!glob.isNullOrBlank()) {
            val matcherFlag = if ('/' in glob) "-path" else "-name"
            val expr = if ('/' in glob && !glob.startsWith("*")) "*/$glob" else glob
            append(' ').append(matcherFlag).append(' ').append(RootChrootEngine.shellQuote(expr))
        }
        append(" -print")
    }

    private fun remapDisplayPath(
        foundHostPath: String,
        normalizedHost: String,
        normalizedDisplay: String,
    ): String {
        if (foundHostPath == normalizedHost) return normalizedDisplay
        if (normalizedHost == "/") {
            return if (normalizedDisplay == "/") foundHostPath else "$normalizedDisplay$foundHostPath"
        }
        val prefix = "$normalizedHost/"
        if (foundHostPath.startsWith(prefix)) {
            val rel = foundHostPath.removePrefix(prefix)
            return if (normalizedDisplay == "/") "/$rel" else "$normalizedDisplay/$rel"
        }
        return foundHostPath
    }

    private fun decodeBase64Lenient(raw: String): ByteArray {
        if (raw.isBlank()) return ByteArray(0)
        return try {
            Base64.getMimeDecoder().decode(raw)
        } catch (_: Throwable) {
            ByteArray(0)
        }
    }

    private fun containsNullByte(bytes: ByteArray, limit: Int = bytes.size): Boolean {
        val end = minOf(bytes.size, limit)
        for (i in 0 until end) {
            if (bytes[i] == 0.toByte()) return true
        }
        return false
    }

    private fun isReadOnlyFsError(err: String): Boolean =
        err.contains("Read-only file system", ignoreCase = true) ||
            err.contains("EROFS", ignoreCase = true) ||
            err.contains("read-only", ignoreCase = true)

    private fun formatSize(bytes: Long): String = when {
        bytes < 1024L -> "${bytes}B"
        bytes < 1024L * 1024L -> "${bytes / 1024L}KB"
        else -> String.format(Locale.US, "%.1fMB", bytes / (1024.0 * 1024.0))
    }
}
