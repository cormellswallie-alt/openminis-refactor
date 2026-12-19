package com.openminis.app.core

import com.openminis.app.data.ModelTokenMeter
import com.openminis.app.data.model.LLMMessage
import com.openminis.app.tools.RepoMapTool
import com.openminis.app.tools.UnifiedDiffGenerator
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.nio.file.Files
import java.util.function.BooleanSupplier

class MinisCoreTest {
    private fun needNative() = assumeTrue(MinisCore.available)

    @Test fun unknownModelsStayOnTheirExistingEstimator() {
        assertEquals(0, ModelTokenMeter.encoding("astra6.3"))
        assertEquals(0, ModelTokenMeter.encoding("third-party-gpt-4o"))
        assertEquals(2, ModelTokenMeter.encoding("gpt-4o"))
    }

    @Test fun nativeModelCountsAreNotReusedAcrossVocabularies() {
        needNative()
        val text = "お誕生日おめでとう"
        assertEquals(9, MinisCore.count(text.toByteArray(), 1))
        assertEquals(8, MinisCore.count(text.toByteArray(), 2))
        val messages = listOf(LLMMessage(LLMMessage.Role.USER, text.repeat(100)))
        runBlocking { ModelTokenMeter.prepare(messages, "gpt-4o") }
        assertTrue(ModelTokenMeter.history(messages, "gpt-4o") > 700)
        ModelTokenMeter.trim()
        assertEquals(2, MinisCore.count("hello world".toByteArray(), 2))
    }

    @Test fun sparseLargeEditsKeepTheRealCounts() {
        needNative()
        val before = List(3000) { "line $it" }
        val after = before.toMutableList().apply { this[1] = "first"; this[2700] = "last" }
        val result = UnifiedDiffGenerator.generate("test.kt", before.joinToString("\n"), after.joinToString("\n"))
        assertEquals(2, result.addedLines); assertEquals(2, result.removedLines)
        assertTrue(result.unifiedText.contains("+last"))
    }

    @Test fun focusedKotlinRangesRefreshAfterEdit() {
        needNative()
        val root = Files.createTempDirectory("scope-test").toFile()
        try {
            val file = root.resolve("Demo.kt")
            file.writeText("class Demo {\n fun example() {\n println(1)\n }\n}\n")
            fun last() = RepoMapTool.rankFiles(root, listOf("Demo.kt")).single().symbols.first { it.name == "Demo" }.endLine
            assertEquals(5, last())
            file.writeText("class Demo {\n fun example() {}\n}\n")
            assertEquals(3, last())
        } finally { root.deleteRecursively() }
    }

    @Test fun nativeGraphRejectsBadEdgesAndPreservesDanglingNodes() {
        needNative()
        assertNull(MinisCore.rank(intArrayOf(0, 1), intArrayOf(2)))
        val result = MinisCore.rank(intArrayOf(0, 1, 1), intArrayOf(1))!!
        assertTrue(result[1] > result[0])
    }

    @Test fun ansiLineReplacementAndNonBmp() {
        needNative()
        val raw = "old\r\u001b[31m完成🚀\u001b[0m\n"
        assertEquals("完成🚀", String(MinisCore.sanitize(raw.toCharArray())!!).trimEnd())
    }

    @Test fun searchOffsetsAreByteOffsets() {
        needNative()
        val bytes = "💡\n中文\r\nfoo\nfoo".toByteArray()
        assertArrayEquals(intArrayOf(2, 5, 11, 3, 13, 16), MinisCore.find(bytes, "中\u0000foo".toByteArray(), false, 2))
        assertNull(MinisCore.find("İ".toByteArray(), "i".toByteArray(), true, 1))
    }

    @Test fun readRejectsLinksTraversalAndBatchCancellation() {
        needNative()
        val root = Files.createTempDirectory("native-read").toFile()
        try {
            val file = root.resolve("a").also { it.writeText("a\nb\n") }
            Files.createSymbolicLink(root.resolve("s").toPath(), file.toPath())
            fun read(path: String, stop: Boolean = false) = MinisCore.read(root.absolutePath.toByteArray(), null, arrayOf(path.toByteArray()), 0, 10, BooleanSupplier { stop })
            assertNull(read("s")); assertNull(read("../a")); assertNull(read("a", true))
            assertArrayEquals(file.readBytes(), read("a")!!.single())
        } finally { root.deleteRecursively() }
    }
}
