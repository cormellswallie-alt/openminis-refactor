package com.openminis.app.ui.settings

import com.openminis.app.data.db.ChatSessionEntity
import com.openminis.app.data.session.SessionStorage
import kotlinx.coroutines.CancellationException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.RandomAccessFile
import java.nio.file.Files

class StorageUsageScannerTest {
    @get:Rule val tmp = TemporaryFolder()

    private fun session(id: String, parent: String? = null) = ChatSessionEntity(
        id = id, title = id, modelId = "m", createdAt = 0, updatedAt = 0, parentSessionId = parent,
    )

    private fun write(path: String, size: Long): File = File(tmp.root, path).apply {
        parentFile!!.mkdirs()
        RandomAccessFile(this, "rw").use { it.setLength(size) }
    }

    @Test
    fun `thousands of roots and a deep child chain fold once without recursion`() {
        val sessions = List(5000) { session("r$it") } +
            List(5000) { session("c$it", if (it == 4999) "r0" else "c${it + 1}") }
        val index = StorageSessionIndex(sessions)
        assertEquals(5000, index.members.size)
        assertEquals(5000, index.row("r0").childCount)
        assertEquals(10000, index.members.values.sumOf { it.size })
        assertEquals("r0", index.rootOf("c0"))
        val sizes = StorageDiskUsage().apply {
            workspaces["r0"] = 7L
            media["c0"] = 9L
            workspaces["c4999"] = 4L
        }
        assertEquals(20L, index.row("r0", sizes).totalSize)
    }

    @Test
    fun `dangling parents and cycles keep each session in exactly one row`() {
        val index = StorageSessionIndex(listOf(
            session("a", "b"), session("b", "a"), session("c", "b"),
            session("d", "missing"), session("e", "e"),
        ))
        assertEquals(3, index.members.size)
        assertEquals(setOf("a", "b", "c"), index.members.getValue(index.rootOf("c")).toSet())
        assertEquals("d", index.rootOf("d"))
        assertEquals("e", index.rootOf("e"))
        assertEquals(5, index.members.values.sumOf { it.size })
    }

    @Test
    fun `six GiB sparse workspace and dated media match incremental sizes and orphan grace`() {
        val bytes = 6L * 1024 * 1024 * 1024
        val storage = SessionStorage(tmp.root)
        val large = write("minis-sessions/a/workspace/big", bytes)
        Files.createLink(large.resolveSibling("copy").toPath(), large.toPath())
        Files.createSymbolicLink(large.resolveSibling("alias").toPath(), large.toPath())
        val image = write("media/2026/01/01/a/a.png", 30)
        val second = write("media/2026/01/02/c/b.png", 20)
        Files.createLink(second.resolveSibling("duplicate").toPath(), image.toPath())
        write("minis-sessions/c/file", 11)
        val now = 1_800_000_000_000L
        val cutoff = now - SessionStorage.ORPHAN_GRACE_MS
        for (path in listOf("minis-sessions/dead", "media/2026/01/02/dead")) {
            assertTrue(write("$path/data", 100).parentFile!!.setLastModified(cutoff - 1000))
        }
        assertTrue(write("minis-sessions/new/file", 600).parentFile!!.setLastModified(cutoff))
        val sessions = listOf(session("a"), session("c", "a"), session("empty"))
        val index = StorageSessionIndex(sessions)
        val disk = scanSessionDisk(storage, index.byId.keys, true, now)
        val row = index.row("a", disk)
        assertEquals(bytes + 11, row.minisSize)
        assertEquals(50L, row.mediaSize)
        assertEquals(0L, index.row("empty", disk).totalSize)
        assertEquals(2, disk.orphanCount)
        assertEquals(200L, disk.orphanBytes)
        assertEquals(storage.findOrphanDiskEntries(index.byId.keys, nowMs = now).totalBytes, disk.orphanBytes)
        assertEquals(row, SessionStorageRows.measureRoots(setOf("c"), sessions, storage)["a"])
        assertEquals(bytes, scanShellSize(large.parentFile!!))
    }

    @Test
    fun `detail skips unrelated file trees and cancellation interrupts a single large directory`() {
        val storage = SessionStorage(tmp.root)
        write("minis-sessions/selected/own", 5)
        write("media/2026/01/01/selected/own", 7)
        repeat(200) {
            write("minis-sessions/other/file$it", 1)
            write("media/2026/01/01/other/file$it", 1)
        }
        var checks = 0
        val partial = scanSessionDisk(storage, setOf("selected"), false) { checks++ }
        assertEquals(mapOf("selected" to 5L), partial.workspaces)
        assertEquals(mapOf("selected" to 7L), partial.media)
        assertTrue("unrelated files must not be visited", checks < 50)
        checks = 0
        assertThrows(CancellationException::class.java) {
            scanSessionDisk(storage, setOf("other"), true) {
                if (++checks == 50) throw CancellationException("left the screen")
            }
        }
        assertEquals(50, checks)
    }
}
