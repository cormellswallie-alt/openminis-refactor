package com.openminis.app.perf

import com.openminis.app.sandbox.BoundedHeadTailBuffer
import com.openminis.app.sandbox.TerminalSanitizer
import com.openminis.app.tools.FileReadTool
import com.openminis.app.tools.FileSearchTool
import com.openminis.app.tools.RepoMapTool
import com.openminis.app.ui.chat.ChatPayloadCodec
import org.junit.Test
import org.junit.Rule
import org.junit.rules.TemporaryFolder
import java.io.File
import java.security.MessageDigest

/** Opt-in, desktop JVM only. Run the same fixture on both revisions. */
class BackendProfileTest {
    @get:Rule val temp = TemporaryFolder()

    @Test fun compare() {
        if (System.getenv("MINIS_PROFILE") != "yes") return
        val bean = Class.forName("java.lang.management.ManagementFactory").getMethod("getThreadMXBean").invoke(null)
        val readAlloc = Class.forName("com.sun.management.ThreadMXBean")
            .getMethod("getThreadAllocatedBytes", Long::class.javaPrimitiveType)
        val id = Thread.currentThread().id
        fun measure(name: String, block: () -> String) {
            repeat(2) { block() }
            val times = mutableListOf<Long>()
            val alloc = mutableListOf<Long>()
            var first: String? = null
            repeat(7) {
                val startBytes = (readAlloc.invoke(bean, id) as Long)
                val start = System.nanoTime()
                val s = block()
                times += System.nanoTime() - start
                alloc += (readAlloc.invoke(bean, id) as Long) - startBytes
                val hash = MessageDigest.getInstance("SHA-256").digest(s.toByteArray()).joinToString("") { "%02x".format(it) }
                check(first == null || first == hash)
                first = hash
            }
            println("PROFILE $name ${times.sorted()[3]} ${alloc.sorted()[3]} $first")
        }
        val chunk = "abc工具结果123\n".repeat(24)
        measure("shell-tail") {
            val output = BoundedHeadTailBuffer()
            repeat(12000) { output.append(chunk) }
            output.toString()
        }
        val log = "abc\rdef\n\u001B[32mOK\u001B[0m\r\nnull\ncount nulls\n".repeat(9000)
        measure("terminal") { TerminalSanitizer.sanitize(log) }
        val tool = """{"tool_title": "Write \"code\"", "content": """ + "long text ".repeat(16000)
        measure("tool-title") { buildString { repeat(400) { append(ChatPayloadCodec.extractPartialStringValue("tool_title", tool)) } } }
        val f = temp.newFile()
        f.bufferedWriter().use { out -> repeat(150000) { out.write("log $it 字符\r\n") } }
        measure("file-head") { FileReadTool.readFileSlice(f,"file",100,30).output }
        measure("file-tail") { FileReadTool.readFileSlice(f,"file",requestedLines = 30, direction="tail").output }
        val tree = temp.newFolder()
        repeat(120) { i ->
            File(tree, "Test$i.kt").bufferedWriter().use { out ->
                out.write("class Unit$i {\n")
                repeat(600) { j -> out.write("    val local$j = Unit${(i+1)%120}().getData()\n") }
                out.write("}\n")
            }
        }
        measure("file-search") { FileSearchTool.searchOnDisk(tree,"root",pattern="abc123\\d+").output }
        measure("repo-map") { RepoMapTool.rankFiles(tree).joinToString("\n") }
    }
}
