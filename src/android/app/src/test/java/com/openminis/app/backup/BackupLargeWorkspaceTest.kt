package com.openminis.app.backup

import java.io.File
import java.io.RandomAccessFile
import java.util.zip.ZipFile
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.decodeFromStream
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class BackupLargeWorkspaceTest {
    @get:Rule val tmp = TemporaryFolder()

    @Test
    @OptIn(kotlinx.serialization.ExperimentalSerializationApi::class)
    fun oldProgressHistoryIsCompactedDuringRead() {
        val file = tmp.newFile()
        file.bufferedWriter().use { writer ->
            writer.write("""{"backupId":"1","startedAt":1,"status":"RUNNING","log":[""")
            repeat(100_000) { i ->
                writer.write("""{"at":$i,"message":"Saving to Local… ${i/1000}%"},""")
            }
            writer.write("""{"at":100000,"message":"Interrupted","isProblem":true}]}""")
        }
        val record = file.inputStream().use { Json.decodeFromStream(BackupHistory.Record.serializer(), it) }
        assertEquals(2, record.log.size)
        assertEquals(99999L, record.log.first().at)
        assertTrue(record.log.last().isProblem)
    }

    @Test
    fun changingSameLengthFileAbortsArchive() {
        val dir = tmp.newFolder()
        val file = tmp.newFile().apply { writeText("first") }
        val blobs = BackupBlobStore(dir, null, deferCopy = true)
        blobs.addFile(file, "chats/id/workspace/source")
        file.writeText("later")
        assertThrows(BackupZip.ZipException::class.java) {
            BackupZip.archive(dir, tmp.newFile(), blobs.sources)
        }
        assertEquals("later", file.readText())
    }

    @Test
    fun directBlobsRoundTripAndDeduplicate() {
        val size = if (System.getenv("OPENMINIS_LARGE_TEST") == "1") 6L shl 30 else 1048577L
        val dir = tmp.newFolder()
        val source = tmp.newFile()
        RandomAccessFile(source, "rw").use {
            it.setLength(size)
            it.writeUTF("OpenMinis")
            it.seek(size - 12)
            it.writeUTF("end-of-zip")
        }
        val blobs = BackupBlobStore(dir, null, deferCopy = true)
        val stored = blobs.addFile(source, "chats/id/workspace/source") as BackupBlobStore.Outcome.Stored
        assertTrue(blobs.addFile(source, "shared/other") is BackupBlobStore.Outcome.Duplicate)
        assertFalse(dir.walk().any { it.isFile })
        File(dir, "manifest.json").writeText("{}")
        val out = tmp.newFile()
        BackupZip.archive(dir, out, blobs.sources, consumeStaging = true)
        val rel = blobs.sources.keys.single()
        ZipFile(out).use { assertEquals(size, it.getEntry(rel).size) }
        val dest = tmp.newFolder()
        BackupZip.extract(out, dest)
        assertEquals(size, File(dest, rel).length())
        assertEquals(stored.sha256, BackupBlobStore.sha256OfFile(File(dest, rel)))
        assertTrue(source.exists())
        println("Verified ZIP round trip $size bytes, archive ${out.length()} bytes, SHA-256 ${stored.sha256}")
    }
}
