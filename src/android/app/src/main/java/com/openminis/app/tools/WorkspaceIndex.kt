package com.openminis.app.tools

import com.openminis.app.core.MinisCore
import java.io.File
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.attribute.BasicFileAttributes
import java.util.concurrent.TimeUnit

/** Process-local and bounded. Cache names separately: a child write need not change its parent. */
internal object WorkspaceIndex {
    class Stamp(val directory: Boolean, val size: Long, val key: Any?, val modified: Long,
                val changed: Long, val device: Long, val mode: Long) {
        fun same(other: Stamp?) = other != null && key == other.key && size == other.size &&
            modified == other.modified && changed == other.changed && directory == other.directory &&
            device == other.device && mode == other.mode
    }
    private val scratch = ThreadLocal.withInitial { LongArray(6) }
    fun stat(file: File): Stamp? {
        if (NativeSearch.available) {
            val a = scratch.get()!!
            val kind = NativeSearch.stamp(file.path.toByteArray(), a)
            return if (kind <= 0) null else Stamp(kind == 2, a[2], a[1], a[3], a[4], a[0], a[5])
        }
        return try {
            val attrs = Files.readAttributes(file.toPath(), BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS)
            if (!attrs.isRegularFile && !attrs.isDirectory) return null
            Stamp(attrs.isDirectory, attrs.size(), attrs.fileKey(), attrs.lastModifiedTime().to(TimeUnit.NANOSECONDS),
                attrs.creationTime().to(TimeUnit.NANOSECONDS), 0, 0)
        } catch (_: java.io.IOException) { null }
    }

    // One immutable byte snapshot is shared by the search, file and symbol tools.
    class Snapshot(val data: ByteArray) {
        val binary = (0 until minOf(data.size, 8192)).any { data[it] == 0.toByte() }
    }
    class Directory(val file: File, val names: Array<String>) {
        private val packed: LongArray? = if (names.size in 12..4096 && MinisCore.available &&
            NativeSearch.available && names.none { '\uFFFD' in it }) {
            MinisCore.entries(file.absolutePath.toByteArray(), names.joinToString("\u0000").toByteArray())
        } else null
        fun version(i: Int, child: File): Stamp? {
            val rows = packed ?: return stat(child)
            val j = i * 7
            return if (rows[j] == 0L) null else Stamp(rows[j] == 2L, rows[j+3], rows[j+2], rows[j+4],
                rows[j+5], rows[j+1], rows[j+6])
        }
    }
    fun directory(dir: File, info: Stamp) = children(dir, info)?.let { Directory(dir, it) }

    private class Item(val version: Stamp, val data: Any, val cost: Int)
    private val limit = (Runtime.getRuntime().maxMemory() / 12).coerceIn(2L shl 20, 24L shl 20)
    private val items = LinkedHashMap<String, Item>(512, .75f, true)
    private var bytes = 0L
    private val locks = Array(32) { Any() }

    // BasicFileAttributes.creationTime is not ctime. A same-size rewrite can restore mtime,
    // while native ctime still changes. Both values belong to the file snapshot key.
    internal fun reliableStamp(path: String, version: Stamp): Boolean {
        if (!NativeSearch.available || version.key == null) return false
        // A rewrite can share the exact same filesystem tick. A whole-second mtime
        // on imported files is safe only with an independent, settled fine-grained ctime.
        val settled = (System.currentTimeMillis() - 2000L) * 1_000_000L
        if (version.modified >= settled || version.changed >= settled ||
            version.changed % 1_000_000_000L == 0L) return false
        return !path.startsWith("/proc/") && !path.startsWith("/sys/") && !path.startsWith("/storage/") &&
            !path.startsWith("/sdcard/") && !path.startsWith("/mnt/")
    }

    private fun shared(file: File, version: Stamp, load: () -> Any?): Any? {
        val path = file.absolutePath
        if (!reliableStamp(path, version)) return load()
        val stripe = locks[path.hashCode() and 31]
        synchronized(stripe) {
            synchronized(items) {
                val hit = items[path]
                if (hit != null && version.same(hit.version)) return hit.data
                if (hit != null) bytes -= items.remove(path)!!.cost
            }
            val value = load() ?: return null
            val weight = path.length * 2 + 256 + when (value) {
                is Snapshot -> value.data.size
                is Array<*> -> value.sumOf { 48 + (it as String).length * 2 }
                else -> return value
            }
            if (weight <= limit / 4 && version.same(stat(file))) synchronized(items) {
                items[path] = Item(version, value, weight)
                bytes += weight
                val iterator = items.values.iterator()
                while (bytes > limit || items.size > 12000) {
                    bytes -= iterator.next().cost
                    iterator.remove()
                }
            }
            return value
        }
    }

    @Suppress("UNCHECKED_CAST")
    fun children(dir: File, info: Stamp): Array<String>? =
        shared(dir, info) { dir.list()?.also { it.sort() } } as? Array<String>

    /** Callers must never mutate shared buffers. Keep a hard bound even if a file grows while open. */
    fun read(file: File, info: Stamp): ByteArray? = snapshot(file, info)?.data

    fun snapshot(file: File, info: Stamp): Snapshot? {
        if (info.directory || info.size !in 0..FileSearchTool.MAX_CONTENT_FILE_BYTES) return null
        return shared(file, info) {
            Files.newInputStream(file.toPath(), LinkOption.NOFOLLOW_LINKS).use { input ->
                val result = ByteArray(info.size.toInt())
                var pos = 0
                while (pos < result.size) {
                    val n = input.read(result, pos, result.size - pos)
                    if (n <= 0) return@use null
                    pos += n
                }
                if (input.read() != -1) return@use null
                Snapshot(result)
            }
        } as? Snapshot
    }

    fun invalidate(file: File) {
        for (f in listOfNotNull(file, file.parentFile)) {
            val path = f.absolutePath
            synchronized(locks[path.hashCode() and 31]) {
                synchronized(items) { bytes -= items.remove(path)?.cost ?: 0 }
            }
        }
        if (MinisCore.available) MinisCore.forget(file.absolutePath.toByteArray())
    }

    fun clear() {
        if (MinisCore.available) MinisCore.forget(byteArrayOf())
        synchronized(items) { items.clear(); bytes = 0 }
        RepoIndex.clear()
    }
}
