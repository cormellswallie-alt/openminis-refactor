package com.openminis.app.core

import com.openminis.app.backup.BackupBlobStore
import com.openminis.app.backup.BackupZip
import com.openminis.app.ui.chat.stableParsePrefixEnd
import com.openminis.app.ui.markdown.SyntaxHighlighter
import com.openminis.app.ui.settings.scanShellSize
import java.io.File
import java.nio.file.Files
import java.security.MessageDigest
import java.util.function.LongConsumer
import java.util.zip.CRC32
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class MinisCore11Test {
    @get:Rule val temp = TemporaryFolder()
    @Before fun native() { assumeTrue(MinisCore.available) }

    @Test fun mixedQueryAndFallback() {
        val s = MinisCore.scores(arrayOf("user".toByteArray(), "测试".toByteArray()),
            arrayOf("userName 测试".toByteArray(), "User".toByteArray(), byteArrayOf(), "unrelated".toByteArray()))!!
        assertTrue(s[0] > s[1] && s[1] > 0.0)
        assertEquals(-1.0, s[2], 0.0)
        assertEquals(0.0, s[3], 0.0)
        assertNull(MinisCore.scores(arrayOf("a".toByteArray()), arrayOf("Σίσυφος".toByteArray())))
    }

    @Test fun openFenceAndList() {
        val intro = "🧪\n\n"
        assertEquals(intro.length, stableParsePrefixEnd(intro + "```kt\n" + "var x\n\n".repeat(900), 0))
        assertEquals(intro.length, stableParsePrefixEnd(intro + "- item\n\n".repeat(900) + "-", 0))
        val complete = intro + "- item\n\n".repeat(900)
        assertEquals(complete.length, stableParsePrefixEnd(complete + "done\n", 1))
    }

    @Test fun highlightPreservesAllCharacters() {
        for (lang in listOf("kt", "python", "sql", "js", "shell")) {
            val text = "🔥中文 val key = \"hello // \" // hi\r\n SELECT 19 # end\n".repeat(5)
            val result = SyntaxHighlighter.highlight(text, lang)
            assertEquals(text, result.text)
            assertTrue(result.spanStyles.isNotEmpty())
            val styles = result.spanStyles
            for (i in styles.indices) {
                val range = styles[i]
                assertTrue(range.start in 0 until range.end && range.end <= text.length)
                if (i > 0) assertTrue(styles[i - 1].end <= range.start)
            }
        }
    }

    @Test fun hugeCodeHasSafeBound() {
        val text = "fun 开始() = 1\n".repeat(50000)
        val result = SyntaxHighlighter.highlight(text, "kt")
        assertEquals(text, result.text)
        assertTrue(result.spanStyles.isEmpty())
    }

    @Test fun byteCountSharedLinksAndSymlinks() {
        val a = temp.newFolder()
        val b = temp.newFolder()
        val target = File(a,"测试.bin").apply { writeBytes(ByteArray(4507)) }
        Files.createLink(File(b,"copy").toPath(), target.toPath())
        Files.createSymbolicLink(File(a,"cycle").toPath(), a.toPath())
        val paths = arrayOf(a.path.toByteArray(), b.path.toByteArray())
        assertArrayEquals(longArrayOf(4507,0), MinisCore.treeBytes(paths,true,Runnable {}))
        assertArrayEquals(longArrayOf(4507,4507), MinisCore.treeBytes(paths,false,Runnable {}))
        assertEquals(4507L, scanShellSize(a) {})
    }

    @Test fun roundTripWithKnownDigestAndCrc() {
        val data = ByteArray(1_048_583) { (it * 43).toByte() }
        val file = temp.newFile().apply { writeBytes(data) }
        val stage = temp.newFolder()
        val blobs = BackupBlobStore(stage, null, deferCopy = true)
        blobs.addFile(file,"chats/id/workspace/测试.bin")
        blobs.addFile(file,"chats/id/workspace/again.bin")
        assertEquals(1, blobs.sources.size)
        val hex = MessageDigest.getInstance("SHA-256").digest(data).joinToString("") { "%02x".format(it) }
        val entry = "blobs/${hex.take(2)}/$hex"
        assertEquals(entry, blobs.sources.keys.single())
        assertEquals(CRC32().apply { update(data) }.value,blobs.sources.getValue(entry).crc)
        val archive = temp.newFile()
        BackupZip.archive(stage, archive, blobs.sources)
        val dest = temp.newFolder()
        BackupZip.extract(archive, dest)
        val restored = dest.walkTopDown().first { it.isFile && it.length()==data.size.toLong() }
        assertEquals(hex, BackupBlobStore.sha256OfFile(restored))
        assertArrayEquals(data,restored.readBytes())
    }

    @Test fun cancelledChecksumPropagatesAndCannotCommit() {
        val file = temp.newFile().apply { writeBytes(ByteArray(900_000)) }
        var calls = 0
        val store = BackupBlobStore(temp.newFolder(),null,deferCopy=true,checkActive={
            if (++calls == 2) throw java.util.concurrent.CancellationException("stop")
        })
        assertThrows(java.util.concurrent.CancellationException::class.java) { store.addFile(file,"test") }
        assertTrue(store.sources.isEmpty())
        assertNull(MinisCore.checksums(file.path.toByteArray(),1L,LongConsumer {}))
    }
}
