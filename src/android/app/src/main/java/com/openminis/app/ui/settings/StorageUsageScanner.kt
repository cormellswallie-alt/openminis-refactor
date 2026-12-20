package com.openminis.app.ui.settings

import com.openminis.app.data.db.ChatSessionEntity
import com.openminis.app.data.session.SessionStorage
import kotlinx.coroutines.Dispatchers
import java.io.File
import java.io.IOException
import java.nio.file.FileVisitResult
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.NoSuchFileException
import java.nio.file.Path
import java.nio.file.SimpleFileVisitor
import java.nio.file.attribute.BasicFileAttributes

/** Shared by the list, the shell measurement and the detail page, including during navigation. */
internal val storageIo = Dispatchers.IO.limitedParallelism(2)

/** Index the parent links once. Following a previously resolved path is O(1). */
internal class StorageSessionIndex(sessions: List<ChatSessionEntity>) {
    val byId = sessions.associateBy { it.id }
    private val rootById = HashMap<String, String>()
    val members: Map<String, List<String>> = byId.keys.groupBy { resolve(it) }

    private fun resolve(id: String): String {
        rootById[id]?.let { return it }
        var current = id
        val path = linkedSetOf<String>()
        while (path.add(current)) {
            val parent = byId[current]?.parentSessionId ?: break
            if (parent !in byId) break
            val known = rootById[parent]
            if (known != null) {
                current = known
                break
            }
            current = parent
        }
        // A corrupt cycle still has one visible row and contributes its bytes only once.
        for (member in path) rootById[member] = current
        return current
    }

    fun rootOf(id: String): String = rootById[id] ?: id

    fun row(root: String, sizes: StorageDiskUsage? = null): SessionStorageInfo {
        val ids = members.getValue(root)
        return SessionStorageInfo(
            id = root,
            title = byId.getValue(root).title,
            minisSize = if (sizes == null) 0L else ids.sumOf { sizes.workspaces[it] ?: 0L },
            mediaSize = if (sizes == null) 0L else ids.sumOf { sizes.media[it] ?: 0L },
            childCount = ids.size - 1,
        )
    }
}

internal class StorageDiskUsage {
    val workspaces = mutableMapOf<String, Long>()
    val media = mutableMapOf<String, Long>()
    var orphanBytes = 0L
    var orphanCount = 0
}

/**
 * Only visit metadata. One pass per tree combines measurement and orphan discovery.
 * For a detail/batch request, prune unrelated session directories before listing their files.
 * The media layout is media/yyyy/MM/dd/sessionId as written by MediaStore.
 */
internal fun scanSessionDisk(
    storage: SessionStorage,
    ids: Set<String>,
    includeOrphans: Boolean,
    nowMs: Long = System.currentTimeMillis(),
    checkActive: () -> Unit = {},
): StorageDiskUsage {
    val result = StorageDiskUsage()
    if (!includeOrphans && ids.isEmpty()) return result
    val cutoff = nowMs - SessionStorage.ORPHAN_GRACE_MS

    // Discover just the requested roots. Batch each ownership group once so that
    // shared hard links across all media dates have one consistent first owner.
    val work = mutableListOf<Path>()
    val media = mutableListOf<Path>()
    val orphans = mutableListOf<Path>()
    fun visit(parent: Path, levels: Int, paths: MutableList<Path>) {
        checkActive()
        if (!Files.isDirectory(parent, NOFOLLOW_LINKS)) return
        try {
            Files.newDirectoryStream(parent).use { entries ->
                for (path in entries) {
                    checkActive()
                    if (levels > 0) {
                        visit(path, levels - 1, paths)
                    } else if (path.fileName.toString() in ids) {
                        paths.add(path)
                    } else if (includeOrphans) {
                        val attrs = try {
                            Files.readAttributes(path, BasicFileAttributes::class.java, NOFOLLOW_LINKS)
                        } catch (_: NoSuchFileException) { continue }
                        if (attrs.isDirectory && attrs.lastModifiedTime().toMillis() < cutoff) orphans.add(path)
                    }
                }
            }
        } catch (_: NoSuchFileException) { /* Concurrent removal. */ }
    }
    visit(storage.sessionsRoot.toPath(), 0, work)
    visit(storage.mediaRoot.toPath(), 3, media)
    fun count(roots: List<Path>, sizes: MutableMap<String, Long>?, shared: Boolean) {
        if (roots.isEmpty()) return
        val native = treeSizes(roots, shared, checkActive)
        val keys = if (shared) HashSet<Any>() else null
        roots.forEachIndexed { i, path ->
            checkActive()
            val n = native?.get(i) ?: scanTreeSize(path, keys ?: HashSet(), checkActive)
            val id = path.fileName.toString()
            if (sizes == null) {
                result.orphanCount++
                result.orphanBytes += n
            } else if (n > 0L) sizes[id] = (sizes[id] ?: 0L) + n
        }
    }
    count(work, result.workspaces, false)
    count(media, result.media, true)
    count(orphans, null, false)
    return result
}

private fun treeSizes(roots: List<Path>, shared: Boolean, check: () -> Unit): LongArray? {
    if (!com.openminis.app.core.MinisCore.available || roots.size > 65536) return null
    val names = Array(roots.size) { i ->
        check()
        val path = roots[i].toAbsolutePath()
        if (path.toString().contains('\uFFFD')) return null
        path.toString().toByteArray()
    }
    return com.openminis.app.core.MinisCore.treeBytes(names, shared, Runnable { check() })?.takeIf { it.size == roots.size }
}

internal fun scanShellSize(root: File, checkActive: () -> Unit = {}): Long =
    treeSizes(listOf(root.toPath()), false, checkActive)?.first() ?: scanTreeSize(root.toPath(), HashSet(), checkActive)

/** Files.walkFileTree does not follow links by default. Check cancellation even in a single huge directory. */
private fun scanTreeSize(start: Path, keys: HashSet<Any>, checkActive: () -> Unit): Long {
    var bytes = 0L
    checkActive()
    Files.walkFileTree(start, object : SimpleFileVisitor<Path>() {
        override fun preVisitDirectory(dir: Path, attrs: BasicFileAttributes): FileVisitResult {
            checkActive()
            return FileVisitResult.CONTINUE
        }

        override fun visitFile(path: Path, attrs: BasicFileAttributes): FileVisitResult {
            checkActive()
            if (path != start && attrs.isRegularFile && !attrs.isSymbolicLink) {
                val key = attrs.fileKey()
                if (key == null || keys.add(key)) bytes += attrs.size()
            }
            return FileVisitResult.CONTINUE
        }

        override fun visitFileFailed(path: Path, exc: IOException): FileVisitResult {
            checkActive()
            // A tree may not exist yet, or entries may disappear during a concurrent write.
            if (path == start && exc !is NoSuchFileException) throw exc
            return FileVisitResult.CONTINUE
        }

        override fun postVisitDirectory(dir: Path, exc: IOException?): FileVisitResult {
            if (dir == start && exc != null) throw exc
            return FileVisitResult.CONTINUE
        }
    })
    return bytes
}
