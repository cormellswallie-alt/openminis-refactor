package com.openminis.app.backup

import java.io.File
import java.nio.file.Files
import kotlin.coroutines.coroutineContext
import kotlinx.coroutines.ensureActive

/**
 * MediaStore keeps MediaRef.relativePath under filesDir/media, separately from
 * minis-sessions. Keep its original layout in the existing CHATS file index.
 * Readers that only understand chats/<sid>/... ignore this additional prefix.
 */
internal object BackupChatMedia {
    const val PREFIX = "media/"
    private val year = Regex("[0-9]{4}")
    private val month = Regex("0[1-9]|1[0-2]")
    private val day = Regex("0[1-9]|[12][0-9]|3[01]")

    private fun File.directories(): Sequence<File> = listFiles().orEmpty().asSequence()
        .filter { it.isDirectory && !Files.isSymbolicLink(it.toPath()) }

    /** Walk the date hierarchy once. Never descend into an unselected session. */
    suspend fun export(
        root: File,
        sessionIds: Set<String>,
        trees: BackupFileTreeExporter,
    ): BackupFileTreeExporter.Result {
        val result = BackupFileTreeExporter.Result()
        if (sessionIds.isEmpty() || !root.isDirectory || Files.isSymbolicLink(root.toPath())) return result
        for (y in root.directories().filter { year.matches(it.name) }) {
            for (m in y.directories().filter { month.matches(it.name) }) {
                for (d in m.directories().filter { day.matches(it.name) }) {
                    coroutineContext.ensureActive()
                    for (dir in d.directories()) {
                        if (dir.name !in sessionIds) continue
                        val prefix = "$PREFIX${y.name}/${m.name}/${d.name}/${dir.name}"
                        val files = trees.export(dir, prefix, BackupCategory.CHATS, dir.name)
                        result.filesIncluded += files.filesIncluded
                        result.bytesIncluded += files.bytesIncluded
                    }
                }
            }
        }
        return result
    }

    fun destination(root: File, path: String, restoredSessionIds: Set<String>): File? {
        if (!path.startsWith(PREFIX)) return null
        val relative = path.removePrefix(PREFIX)
        val parts = relative.split('/')
        if (parts.size < 5 || !year.matches(parts[0]) || !month.matches(parts[1]) ||
            !day.matches(parts[2]) || parts[3] !in restoredSessionIds ||
            parts.any { it.isEmpty() || it == "." || it == ".." || '\\' in it || '\u0000' in it }
        ) return null
        return File(root, relative)
    }
}
