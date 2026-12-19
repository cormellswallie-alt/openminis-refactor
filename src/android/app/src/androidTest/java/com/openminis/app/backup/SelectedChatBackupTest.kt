package com.openminis.app.backup

import android.content.Context
import android.content.ContextWrapper
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.openminis.app.data.db.AppDatabase
import com.openminis.app.data.db.ChatSessionEntity
import com.openminis.app.data.db.CompactMarkerEntity
import com.openminis.app.data.db.FolderEntity
import com.openminis.app.data.db.MessageEntity
import java.io.File
import java.util.UUID
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class SelectedChatBackupTest {
    @Test fun exportAndMergeOnlyChosenFamilies() = runBlocking {
        val app = ApplicationProvider.getApplicationContext<Context>()
        val root = File(app.cacheDir, "selected-backup-${UUID.randomUUID()}").apply { mkdirs() }
        fun isolated(name: String) = object : ContextWrapper(app) {
            override fun getFilesDir() = File(root, "$name/files").apply { mkdirs() }
            override fun getCacheDir() = File(root, "$name/cache").apply { mkdirs() }
        }
        val source = isolated("source")
        val dest = isolated("dest")
        fun database() = Room.inMemoryDatabaseBuilder(app, AppDatabase::class.java).build()
        val original = database()
        val restored = database()
        try {
            val dao = original.chatDao()
            val stamp = 1_700_000_000_000L
            for (group in listOf("chosen-group", "excluded-group")) {
                dao.insertFolder(FolderEntity(group, group, createdAt = stamp, updatedAt = stamp))
            }
            val families = mapOf(
                "one" to null, "two" to null, "child" to "one", "grandchild" to "child",
                "excluded" to null, "excluded-child" to "excluded",
            )
            for ((id, parent) in families) {
                dao.insertSession(ChatSessionEntity(
                    id = id, title = "Identical title", modelId = "test", createdAt = stamp, updatedAt = stamp,
                    parentSessionId = parent, parentToolUseId = parent?.let { "tool-$it" },
                    folderId = if (id == "excluded-child") "excluded-group" else "chosen-group",
                ))
                val path = "2025/10/01/$id/photo.png"
                val parts = """[{"type":"mediaRef","value":{"id":"photo-$id","relativePath":"$path","mimeType":"image/png"}}]"""
                dao.insertMessage(MessageEntity("msg-$id", id, "user", parts, stamp, sortOrder = 0))
                dao.insertCompactMarker(CompactMarkerEntity("marker-$id", id, "summary-$id", 1, 1, stamp))
                for (relative in listOf("minis-sessions/$id/workspace/note", "media/$path")) {
                    File(source.filesDir, relative).apply { parentFile?.mkdirs(); writeText("content-$id") }
                }
            }
            File(source.filesDir, "minis-global/shared/excluded.txt").apply {
                parentFile?.mkdirs()
                writeText("excluded shared category")
            }
            val options = BackupExporter.Options(
                categories = setOf(BackupCategory.CHATS), includeCredentials = false,
                selectedSessionIds = setOf("one", "two"),
            )
            val exporter = BackupExporter(source, original)
            val summary = exporter.export(options)
            val unpacked = File(root, "package").apply { mkdirs() }
            BackupZip.extract(summary.packageFile, unpacked)
            val manifest = BackupPackageReader(BackupZip.packageRoot(unpacked)).readManifest()
            val chats = manifest.categories.getValue(BackupCategory.CHATS.key)
            assertEquals(2, chats.selectedChats)
            assertEquals(4, chats.messages)
            assertEquals(8, chats.files)
            // Fixtures are entirely text, including the otherwise opaque blob bytes.
            for (file in unpacked.walkTopDown().filter { it.isFile }) {
                assertFalse(file.name, file.readText().contains("excluded"))
            }
            val target = restored.chatDao()
            target.insertSession(ChatSessionEntity(
                id = "excluded", title = "Keep local", modelId = "local", createdAt = stamp, updatedAt = stamp - 1,
            ))
            val report = BackupImporter(dest, restored).import(unpacked)
            assertTrue(report.integrityFailed.isEmpty())
            assertNull(report.categories.single().failed)
            assertEquals(8, report.categories.single().filesWritten)
            assertEquals(setOf("chosen-group"), target.listFolders().map { it.id }.toSet())
            assertEquals("Keep local", target.getSession("excluded")?.title)
            assertNull(target.getSession("excluded-child"))
            assertEquals("child", target.getSession("grandchild")?.parentSessionId)
            assertEquals("tool-one", target.getSession("child")?.parentToolUseId)
            for (id in listOf("one", "two", "child", "grandchild")) {
                assertEquals("msg-$id", target.loadMessages(id).single().id)
                assertEquals("summary-$id", target.listCompactMarkers(id).single().summary)
                assertEquals("content-$id", File(dest.filesDir, "minis-sessions/$id/workspace/note").readText())
                assertEquals("content-$id", File(dest.filesDir, "media/2025/10/01/$id/photo.png").readText())
            }
            assertFalse(File(dest.filesDir, "minis-sessions/excluded").exists())
            assertFalse(File(dest.filesDir, "media/2025/10/01/excluded").exists())
            val full = exporter.export(options.copy(selectedSessionIds = null)).categories.getValue("chats")
            assertNull(full.selectedChats)
            assertEquals(6, full.messages)
            assertEquals(12, full.files)
        } finally {
            original.close()
            restored.close()
            root.deleteRecursively()
        }
    }
}
