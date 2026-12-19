package com.openminis.app.tools

import com.openminis.app.core.MinisCore
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.LinkOption
import java.security.MessageDigest
import java.util.concurrent.CancellationException
import java.util.concurrent.locks.ReentrantLock

internal fun checkRepoCancelled() {
    if (Thread.currentThread().isInterrupted) throw CancellationException("Repo map interrupted")
}

/** Incremental file facts plus one validated ranking. Owner changes invalidate all edges. */
internal object RepoIndex {
    private data class Entry(
        val stamp: WorkspaceIndex.Stamp?, val digest: ByteArray, val facts: RepoFacts, val cost: Int, val outlined: Boolean,
    )

    private val entries = LinkedHashMap<String, Entry>(256, .75f, true)
    private val budget = (Runtime.getRuntime().maxMemory() / 10).coerceIn(2L shl 20, 24L shl 20)
    private var bytes = 0L
    private var generation = 0L
    // A hit still walks the tree and verifies every file. Never rely on a root mtime.
    private class Ranking(
        val root: String, val hints: List<String>, val sources: List<RepoSource>, val result: RepoResult,
    ) {
        fun matches(root: String, hints: List<String>, current: List<RepoSource>): Boolean =
            this.root == root && this.hints == hints && sources.size == current.size && current.indices.all { i ->
                sources[i].path == current[i].path && sources[i].facts === current[i].facts
            }
    }
    private var lastRanking: Ranking? = null
    // Bound simultaneous parser/graph allocations. Never hold the cache monitor across I/O.
    private val scanLock = ReentrantLock(true)

    fun clear() = synchronized(entries) {
        entries.clear()
        lastRanking = null
        generation++
        bytes = 0L
    }

    private class Scan(val generation: Long, val hints: List<String>) {
        private var outlines = 0
        val digest = MessageDigest.getInstance("SHA-256")
        var weight = 0L
        var parsed = 0
        val sources = ArrayList<RepoSource>()

        fun visit(file: File, path: String, info: WorkspaceIndex.Stamp): Boolean {
            checkRepoCancelled()
            val entry = try {
                val focused = outlines < 4 && file.extension.lowercase() in setOf("kt", "kts") &&
                    info.size <= 131072 && path.lowercase() in hints && MinisCore.available
                if (focused) outlines++
                load(file, info, focused)
            } catch (_: IOException) {
                checkRepoCancelled()
                null
            } ?: return true
            weight += entry.cost
            if (weight > budget) return false
            sources.add(RepoSource(path, entry.facts))
            return true
        }

        private fun load(file: File, info: WorkspaceIndex.Stamp, focused: Boolean): Entry? {
            val key = file.absolutePath
            val cached = synchronized(entries) { entries[key] }
            val trusted = WorkspaceIndex.reliableStamp(key, info)
            if (trusted && info.same(cached?.stamp) && (!focused || cached?.outlined == true)) return cached

            // No byte cache here. Transient/coarse stamps and the JVM fallback require
            // actual content validation, even when size and mtime are identical.
            val data = Files.newInputStream(file.toPath(), LinkOption.NOFOLLOW_LINKS).use { input ->
                val buffer = ByteArray(info.size.toInt())
                var pos = 0
                while (pos < buffer.size) {
                    checkRepoCancelled()
                    val n = input.read(buffer, pos, minOf(32768, buffer.size - pos))
                    if (n <= 0) return null
                    pos += n
                }
                if (input.read() != -1) return null
                buffer
            }
            if (!info.same(WorkspaceIndex.stat(file)) || data.contains(0.toByte())) return null
            val fingerprint = digest.digest(data)
            val same = cached?.takeIf { it.digest.contentEquals(fingerprint) }
            var facts = same?.facts ?: run {
                parsed++
                val ext = file.extension.lowercase()
                val raw = if (MinisCore.available) MinisCore.facts(data, ext.toByteArray()) else null
                if (raw != null) NativeRepoFacts.decode(raw) else RepoParser.parse(data.toString(Charsets.UTF_8), ext)
            }
            checkRepoCancelled()
            // Parse exactly the bytes just fingerprinted, not a reopened path. Keep
            // only ranges for known definitions; the native tree dies with the call.
            if (focused && same?.outlined != true) {
                val ranges = MinisCore.outline(data)?.decodeToString()?.lineSequence()?.mapNotNull { row ->
                    val fields = row.split('\t')
                    if (fields.size != 3) null else (fields[0] to fields[1].toInt()) to fields[2].toInt()
                }?.toMap().orEmpty()
                if (ranges.isNotEmpty()) facts = RepoFacts(facts.namespace, facts.privateLines, facts.symbols.map { symbol ->
                    val end = ranges[symbol.name to symbol.lineNumber]
                    if (end != null && end > symbol.lineNumber) symbol.copy(endLine = end) else symbol
                }, facts.uses, facts.limited)
            }
            val entry = Entry(if (trusted) info else null, fingerprint, facts, 512 + key.length * 4 + facts.cost,
                focused || same?.outlined == true)
            if (weight + entry.cost <= budget) synchronized(entries) {
                if (generation == RepoIndex.generation) {
                    val old = entries.put(key, entry)
                    if (old != null && old.facts !== facts) lastRanking = null
                    bytes -= old?.cost ?: 0
                    bytes += entry.cost
                    val iterator = entries.values.iterator()
                    while (bytes > budget || entries.size > 3000) {
                        lastRanking = null
                        bytes -= iterator.next().cost
                        iterator.remove()
                    }
                }
            }
            return entry
        }
    }

    fun query(root: File, focus: List<String>): RepoResult {
        checkRepoCancelled()
        try {
            scanLock.lockInterruptibly()
        } catch (e: InterruptedException) {
            Thread.currentThread().interrupt()
            throw CancellationException("Repo map interrupted")
        }
        try {
            val hints = RepoGraph.normalizedHints(focus)
            val scan = Scan(synchronized(entries) { generation }, hints)
            val complete = RepoMapTool.walk(root, scan::visit)
            val path = root.absolutePath
            checkRepoCancelled()
            val previous = synchronized(entries) { lastRanking }
            if (complete && scan.parsed == 0 && previous != null && previous.matches(path, hints, scan.sources)) {
                return RepoResult(previous.result.files, 0, previous.result.limited)
            }
            val ranking = RepoGraph.rank(scan.sources, hints, scan.parsed, !complete)
            if (complete && scan.sources.isNotEmpty() && path.length <= 4096) synchronized(entries) {
                if (generation == scan.generation) lastRanking = Ranking(path, hints, scan.sources, ranking)
            }
            return ranking
        } finally {
            scanLock.unlock()
        }
    }
}
