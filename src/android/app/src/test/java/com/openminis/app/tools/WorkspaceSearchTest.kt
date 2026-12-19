package com.openminis.app.tools

import java.io.File
import java.nio.file.Files
import kotlinx.coroutines.*
import org.junit.*
import org.junit.Assert.*
import org.junit.rules.TemporaryFolder

class WorkspaceSearchTest {
    @get:Rule val tmp = TemporaryFolder()
    private fun scan(p: String, lit: Boolean = false, ic: Boolean = false, n: Int = 50) =
        FileSearchTool.searchOnDisk(tmp.root, "work", pattern = p, literal = lit, ignoreCase = ic, maxResults = n).output

    @Test fun sameSizeRewriteAndExternalRenameAreVisible() {
        val f = tmp.newFile("my-file.txt")
        f.writeText("hello")
        assertTrue(scan("hello").contains("my-file.txt:1:"))
        assertTrue(scan("hello").contains("my-file.txt:1:"))
        f.writeText("tools")
        assertFalse(scan("hello").contains("my-file.txt:1:"))
        assertTrue(scan("tools").contains("my-file.txt:1:"))
        val g = File(tmp.root, "重命名🚀.txt")
        Files.move(f.toPath(), g.toPath())
        assertTrue(scan("tools").contains("重命名🚀.txt:1:"))
        assertTrue(g.delete())
        assertFalse(scan("tools").contains("重命名🚀.txt:1:"))
    }

    @Test fun multiLanguageMixedEndingsAndUnicodeCaseFolding() {
        tmp.newFile("mixed").writeText("λ\rLINUX\nKelvin\r\nIstanbul\n🚀👩‍💻\n[.*]\n\nésc\r")
        assertTrue(scan("kelvin|world",ic=true).contains("mixed:3: Kelvin"))
        assertTrue(scan("Istanbul|LINUX").contains("mixed:4: Istanbul"))
        assertTrue(scan("[.*]",lit=true).contains("mixed:6: [.*]"))
        assertTrue(scan("^$").contains("mixed:7:"))
        assertTrue(scan("(?<=🚀)👩").contains("mixed:5:"))
        assertTrue(scan("(?i)^linu[X]$").contains("mixed:2:"))
        assertFalse(scan("^$").contains("mixed:9:"))
    }

    @Test fun thresholdAndEndOfMaxSizedFile() {
        for (len in listOf(65535,65536,65537,2097152,2097153)) {
            tmp.newFile("f$len").writeText("x".repeat(len-7)+"\r\nHELLO")
        }
        val output = scan("hello",lit=true,ic=true)
        assertTrue(output, output.contains("4 matches across 4 files"))
        assertTrue(output.contains("skipped 1 binary/large"))
        assertTrue(output.contains("f2097152:2: HELLO"))
    }

    @Test fun stopAtFirstMatchAndSkipLinks() {
        val a = tmp.newFolder("a")
        val symlink = File(a,"loop").toPath()
        Files.createSymbolicLink(symlink, tmp.root.toPath())
        File(a,"inside").writeText("match me")
        tmp.newFile("z").writeText("match me")
        tmp.newFile(".hidden").writeText("match me")
        assertTrue(scan("match", n=1).endsWith("work/z:1: match me"))
        assertTrue(scan("match").contains("2 matches across 2 files"))
    }

    @Test fun onlyOverlappingRequestsAreShared() = runBlocking {
        val gate = CompletableDeferred<Unit>()
        var count = 0
        val tasks = List(5) { async(start=CoroutineStart.UNDISPATCHED) {
            SearchScheduler.coalesce(listOf("A")) { count++; gate.await(); ToolExecutionResult("result", true) }
        } }
        gate.complete(Unit)
        assertEquals(5, tasks.awaitAll().count { it.success })
        assertEquals(1, count)
        SearchScheduler.coalesce(listOf("A")) { count++; ToolExecutionResult("other", true) }
        assertEquals(2, count)
    }

    @Test fun survivingReaderReacquiresAfterLeaderCancellation() = runBlocking {
        val a = launch(start=CoroutineStart.UNDISPATCHED) { SearchScheduler.coalesce(listOf("C")) { awaitCancellation() } }
        val b = async(start=CoroutineStart.UNDISPATCHED) { SearchScheduler.coalesce(listOf("C")) { ToolExecutionResult("ok",true) } }
        a.cancelAndJoin()
        assertEquals("ok", withTimeout(1500) { b.await() }.output)
    }

    @Test fun rootBatchQuotesSpecialNamesAndStopsAtCap() {
        val root=tmp.root
        for (i in 1..150) File(root,"quoted $i ' [-].kt").writeText("$i\nTwo words\n")
        val script=com.openminis.app.sandbox.root.RootFileBridge.batchSearch(
            "find '${root.absolutePath}' -type f -print", "-HnF", "'Two words'", 53)
        val proc=ProcessBuilder("/bin/sh","-c",script).start()
        val rows=proc.inputStream.bufferedReader().readLines()
        assertEquals(0, proc.waitFor())
        assertEquals(53,rows.size)
        assertTrue(rows.all { it.endsWith(":2:Two words") })
    }
}
