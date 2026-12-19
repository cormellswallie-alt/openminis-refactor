package com.openminis.app.backup

import java.io.File
import java.nio.file.Files
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class BackupChatMediaTest {
    @get:Rule val temp = TemporaryFolder()

    @Test fun onlyExactOwnersAtTheSessionLevelAreExportedAndRestored() = runBlocking {
        val media = temp.newFolder("media")
        val stage = temp.newFolder("stage")
        val indexFile = File(stage, "files.index.jsonl")
        fun write(path: String, contents: String) = File(media, path).apply {
            parentFile.mkdirs()
            writeText(contents)
        }
        val selected = setOf("a", "child")
        write("2026/03/01/a/photo.png", "image")
        write("2026/03/02/a/duplicate.png", "image")
        write("2026/03/02/child/audio.mp3", "audio")
        write("2026/03/02/a/large", "too big")
        write("2026/03/01/aa/a/secret", "secret")
        write("2026/03/02/a/future", "later").setLastModified(System.currentTimeMillis() + 86_400_000)
        val secret = write("2026/03/02/other/private", "other")
        Files.createSymbolicLink(File(media, "2026/03/02/a/link").toPath(), secret.toPath())
        Files.createSymbolicLink(File(media, "2026/03/02/a/dir").toPath(), secret.parentFile.toPath())
        Files.createSymbolicLink(File(media, "2026/03/01/child").toPath(), secret.parentFile.toPath())
        Files.createSymbolicLink(File(media, "2026/03/03").toPath(), secret.parentFile.parentFile.toPath())
        val blobs = BackupBlobStore(stage, maxFileBytes = 5)
        BackupFileIndexWriter(indexFile).use { writer ->
            val trees = BackupFileTreeExporter(blobs, writer, System.currentTimeMillis(), restrictToRoots = true)
            val result = BackupChatMedia.export(media, selected, trees)
            assertEquals(3, result.filesIncluded)
            assertEquals(0, trees.export(File(media, "2026/03/01/child"), "chats/child", BackupCategory.CHATS).filesIncluded)
        }
        val index = indexFile.readLines().map {
            BackupFormat.json.decodeFromString(BackupFileIndexEntry.serializer(), it)
        }
        assertEquals(
            setOf("media/2026/03/01/a/photo.png", "media/2026/03/02/a/duplicate.png",
                "media/2026/03/02/child/audio.mp3", "media/2026/03/02/a/large"),
            index.map { it.path }.toSet(),
        )
        assertEquals(2, blobs.blobIndex.size)
        val restored = temp.newFolder("restored")
        val report = BackupRestoreFiles.restore(stage, index, BackupCategory.CHATS, restored) {
            BackupChatMedia.destination(restored, it, selected)
        }
        assertEquals(3, report.written)
        assertEquals(1, report.sizeSkippedInPackage)
        assertEquals("image", File(restored, "2026/03/01/a/photo.png").readText())
        assertEquals("audio", File(restored, "2026/03/02/child/audio.mp3").readText())
        assertFalse(File(restored, "2026/03/02/a/large").exists())
    }

    @Test fun rejectMalformedPathsAndFilesNotOwnedByARestoredSession() {
        for (path in listOf(
            "chats/a/workspace/photo", "media/2026/03/01/other/x", "media/2026/03/01/a/../other/x",
            "media/2026/03/01/a//x", "media/2026/03/01/a", "media/2026/99/01/a/x",
        )) {
            assertNull(BackupChatMedia.destination(temp.root, path, setOf("a")))
        }
    }
}
