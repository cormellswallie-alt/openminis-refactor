package com.openminis.app.sandbox

import com.openminis.app.core.MinisCore
/**
 * Strips ANSI escape sequences and handles CR-based line overwrites
 * from terminal output. Corresponds to iOS AIChatViewModel.sanitizeTerminalOutput().
 */
object TerminalSanitizer {

    // Matches ANSI/VT escape sequences:
    //   ESC [ ... final_byte (CSI sequences)
    //   ESC ] ... ST (OSC sequences terminated by BEL or ESC\)
    //   ESC followed by single character (simple escapes)
    private val ANSI_REGEX = Regex(
        """\x1B(?:\[[0-9;]*[A-Za-z]|\][^\x07]*(?:\x07|\x1B\\)|\[[0-9;]*m|[()][0-2AB]|[A-Za-z])"""
    )
    private val REPEATED_NULL_REGEX = Regex("(?:null){2,}")
    private val EXCESS_BLANK_LINES_REGEX = Regex("\n{3,}")

    /**
     * [T-android-longsession-sanitize-pretrim / GH#326] Ceiling applied to
     * [sanitize]'s INPUT, before its multi-pass rewrite.
     *
     * Sized at 8x the 50 000-char output cap rather than close to it, because
     * the trim happens before escape-stripping: the margin has to absorb
     * whatever the passes are about to delete, so that a result which would
     * have fitted under the final cap after cleaning is never shortened by
     * this. 400k chars is ~800 KB — bounded work for the passes, while still
     * far more text than the 50k that ultimately survives.
     */
    private const val PRE_SANITIZE_MAX_CHARS = 400_000

    /**
     * Sanitize terminal output in two passes:
     * 1. CR folding — simulate carriage return overwriting
     * 2. Strip remaining ANSI/VT escape sequences
     */
    fun sanitize(raw: String): String {
        if (raw.isEmpty()) return raw

        // [T-android-longsession-sanitize-pretrim / GH#326] Cut the input down
        // BEFORE the five full-copy passes below.
        //
        // Those passes each materialise another string the size of their input
        // (foldCarriageReturns builds a StringBuilder, then two Regex.replace,
        // a .filter, and a .lines()/joinToString), so peak transient memory is
        // several times the raw output — while the caller throws all but
        // [truncateIfNeeded]'s 50k away one line later. A command that dumps a
        // large file or a runaway build log therefore allocates hundreds of MB
        // of char[] for a result that was always going to be discarded, and
        // those large contiguous allocations are served by the allocator's
        // secondary (mmap) path — the documented shape of the
        // `Scudo ERROR: internal map failure` self-abort seen in the field.
        //
        // Pre-trimming keeps a generous margin over the final cap so the
        // visible result is unchanged in every realistic case: sanitising can
        // only ever SHRINK the text (it deletes escapes and control bytes), so
        // any input already under the margin is untouched, and for a larger one
        // the head/tail this keeps still bracket far more than the 50k that
        // survives. Only the discarded middle of an enormous dump is affected,
        // and that middle was never going to be shown.
        val pre = truncateIfNeeded(raw, PRE_SANITIZE_MAX_CHARS)

        // OSC strings can span lines and need the existing greedy terminator semantics.
        if (pre.length >= 128 && MinisCore.available) {
            MinisCore.sanitize(pre.toCharArray())?.let { return it.concatToString() }
        }

        // Pass 1: CR folding (skip full split+copy when no carriage return exists)
        val crFolded = if ('\r' in pre) foldCarriageReturns(pre) else pre

        // Pass 2: Strip ANSI sequences (skip regex scan when no ESC byte exists)
        val stripped = if ('\u001B' in crFolded) ANSI_REGEX.replace(crFolded, "") else crFolded

        // Pass 3: Remove null bytes and non-printable control chars (except \n \t)
        val cleaned = if (hasDisallowedControlChar(stripped)) {
            stripped.filter { it == '\n' || it == '\t' || it.code >= 0x20 }
        } else {
            stripped
        }

        // Pass 4: Remove "null" artifacts from PRoot/pipe issues (skip split/regex when absent)
        val noNullLines = if ("null" in cleaned) {
            val filtered = removeNullLines(cleaned)
            if ("nullnull" in filtered) REPEATED_NULL_REGEX.replace(filtered, "") else filtered
        } else {
            cleaned
        }

        // Pass 5: Collapse excessive blank lines (3+ consecutive → 2)
        val collapsed = if ("\n\n\n" in noNullLines) {
            EXCESS_BLANK_LINES_REGEX.replace(noNullLines, "\n\n")
        } else {
            noNullLines
        }
        return collapsed.trim()
    }

    // CR folding and control filtering have already normalized the line endings.
    private fun removeNullLines(text: String): String {
        var start = 0
        var kept = false
        val result = StringBuilder(text.length)
        while (start <= text.length) {
            val end = text.indexOf('\n', start).let { if (it < 0) text.length else it }
            var a = start
            var b = end
            while (a < b && text[a].isWhitespace()) a++
            while (b > a && text[b - 1].isWhitespace()) b--
            if (b - a != 4 || !text.startsWith("null", a)) {
                if (kept) result.append('\n')
                result.append(text, start, end)
                kept = true
            }
            start = end + 1
        }
        return result.toString()
    }

    private fun hasDisallowedControlChar(text: String): Boolean {
        for (i in 0 until text.length) {
            val c = text[i]
            if (c.code < 0x20 && c != '\n' && c != '\t') return true
        }
        return false
    }

    /**
     * Truncate output if it exceeds maxChars, keeping head and tail.
     */
    fun truncateIfNeeded(output: String, maxChars: Int = 50_000): String {
        if (output.length <= maxChars) return output

        val keepEach = maxChars / 2
        val head = output.substring(0, keepEach)
        val tail = output.substring(output.length - keepEach)
        val omitted = output.length - maxChars
        return "$head\n\n[... $omitted characters omitted ...]\n\n$tail"
    }

    /**
     * Simulate CR (\r) behavior: when a line contains \r (without \n),
     * the text after \r overwrites from the beginning of the line.
     *
     * Real terminal semantics, not "last segment wins": each \r moves the
     * cursor to column 0 and the next segment overwrites character by
     * character, so whatever the previous content had BEYOND the new
     * segment's length stays visible — `"AAAA\rBB"` renders as `"BBAA"`,
     * and a progress line that shrinks (`"  50%[=====>    ]\r100%"`) keeps
     * its old tail. Keeping only the last non-empty segment (the behavior
     * this replaced) silently dropped that tail whenever a later segment
     * was shorter. Empty segments (a trailing \r, or \r\r) move the cursor
     * without writing, so they are no-ops.
     *
     * [T-android-sanitize-cr-escapes] Escape sequences are ZERO-width here.
     * The fold used to run on the raw text, before escape stripping, so the
     * invisible bytes counted as screen columns: `Downloading 50%\r\e[KDone`
     * (pip / npm / apk / git progress) rendered as "Doneding 50%" because
     * ESC[K was treated as 3 printable chars instead of "erase to end of
     * line", and a coloured segment overwritten by a plain one kept the old
     * visible text while the overwrite landed on the colour codes. Lines with
     * a \r are now simulated cursor-wise: escapes are consumed without
     * advancing the cursor, EL (ESC[K / ESC[1K / ESC[2K) is interpreted, and
     * other control bytes (which pass 3 deletes anyway) take no column.
     * Lines without \r are untouched; pass 2 strips their escapes as before.
     *
     * O(line length): every char is visited once.
     */
    private fun foldCarriageReturns(text: String): String {
        val result = StringBuilder(text.length)
        val matcher = ANSI_REGEX.toPattern().matcher(text)
        val buffer = StringBuilder()
        var start = 0
        var nextCr = text.indexOf('\r')
        while (start < text.length) {
            val end = text.indexOf('\n', start).let { if (it < 0) text.length else it }
            if (nextCr < 0 || nextCr >= end) {
                result.append(text, start, minOf(end + 1, text.length))
                start = end + 1
                continue
            }
            buffer.setLength(0)
            var cursor = 0
            var i = start
            while (i < end) {
                val c = text[i]
                if (c == '\r') {
                    cursor = 0
                    i++
                    continue
                }
                if (c == '\u001B') {
                    matcher.region(i, end)
                    if (matcher.lookingAt()) {
                        val last = matcher.end() - 1
                        if (last >= i + 2 && text[i + 1] == '[' && text[last] == 'K') {
                            eraseInLine(buffer, cursor, text.substring(i + 2, last))
                        }
                        i = matcher.end()
                    } else {
                        i++ // lone ESC: zero-width, removed by pass 3
                    }
                    continue
                }
                if (c != '\t' && c.code < 0x20) {
                    i++ // non-printable: zero-width, removed by pass 3
                    continue
                }
                if (cursor < buffer.length) buffer.setCharAt(cursor, c) else buffer.append(c)
                cursor++
                i++
            }
            result.append(buffer)
            if (end < text.length) result.append('\n')
            start = end + 1
            nextCr = text.indexOf('\r', start)
        }

        return result.toString()
    }

    /** EL — `ESC[<param>K`: 0/empty = cursor to end, 1 = start to cursor, 2 = whole line. */
    private fun eraseInLine(buffer: StringBuilder, cursor: Int, param: String) {
        when (param) {
            "", "0" -> if (cursor < buffer.length) buffer.setLength(cursor)
            "1" -> for (k in 0..minOf(cursor, buffer.length - 1)) buffer.setCharAt(k, ' ')
            "2" -> {
                val keep = minOf(cursor, buffer.length)
                buffer.setLength(keep)
                for (k in 0 until keep) buffer.setCharAt(k, ' ')
            }
        }
    }
}

/**
 * Memory-bounded output accumulator for shell executors.
 *
 * Keeps exact output verbatim up to [maxChars] (default 500k, safely above
 * [TerminalSanitizer]'s 400k pre-sanitize ceiling). Beyond [maxChars], retains
 * the head half plus a rolling tail half so a runaway multi-hundred-MB command
 * dump cannot OOM the Android process.
 */
internal class BoundedHeadTailBuffer(
    private val maxChars: Int = DEFAULT_MAX_CHARS,
) {
    private val headCap: Int = maxChars / 2
    private val tailCap: Int = maxChars - headCap
    private val head = StringBuilder()
    // Allocate only on overflow. The oldest char is at writePos and the tail
    // is always full. A small append never slides the other 250k characters.
    private var tail: CharArray? = null
    private var writePos = 0
    private var totalChars = 0L

    val isNotEmpty: Boolean get() = totalChars > 0L

    fun lastCharOrNull(): Char? {
        val ring = tail ?: return head.lastOrNull()
        return if (ring.isEmpty()) null else ring[if (writePos == 0) ring.lastIndex else writePos - 1]
    }

    fun append(chunk: String) = appendRange(chunk.length,
        { from, size -> head.append(chunk, from, from + size) },
        { dst, at, from, size -> chunk.toCharArray(dst, at, from, from + size) },
    )

    fun append(chunk: CharArray, length: Int) = appendPart(chunk, 0, length)
    fun appendPart(chunk: CharArray, start: Int, length: Int) = appendRange(length,
        { from, size -> head.append(chunk, start + from, size) },
        { dst, at, from, size -> chunk.copyInto(dst, at, start + from, start + from + size) },
    )

    fun reset() {
        totalChars = 0
        writePos = 0
        tail = null
        head.setLength(0)
        if (head.capacity() > 16384) head.trimToSize()
    }

    fun append(ch: Char) = appendRange(1, { _, _ -> head.append(ch) }, { dst, at, _, _ -> dst[at] = ch })

    private inline fun appendRange(
        n: Int, appendHead: (Int, Int) -> Unit,
        copy: (CharArray, Int, Int, Int) -> Unit,
    ) {
        if (n == 0) return
        totalChars += n
        var ring = tail
        if (ring == null) {
            if (n <= maxChars - head.length) {
                appendHead(0, n)
                return
            }
            ring = CharArray(tailCap)
            val old = (tailCap - n).coerceAtLeast(0)
            if (old > 0) head.getChars(head.length - old, head.length, ring, 0)
            if (head.length < headCap) appendHead(0, headCap - head.length)
            else head.setLength(headCap)
            if (tailCap > old) copy(ring, old, n - (tailCap - old), tailCap - old)
            tail = ring
        } else if (n >= tailCap) {
            if (tailCap > 0) copy(ring, 0, n - tailCap, tailCap)
            writePos = 0
        } else {
            val first = minOf(n, tailCap - writePos)
            copy(ring, writePos, 0, first)
            if (n > first) copy(ring, 0, first, n - first)
            writePos = (writePos + n) % tailCap
        }
    }

    override fun toString(): String {
        val ring = tail ?: return head.toString()
        return buildString(maxChars + 48) {
            append(head)
            append("\n\n[... ")
            append(totalChars - maxChars)
            append(" characters omitted ...]\n\n")
            append(ring, writePos, tailCap - writePos)
            append(ring, 0, writePos)
        }
    }

    companion object {
        const val DEFAULT_MAX_CHARS = 500_000
    }
}
