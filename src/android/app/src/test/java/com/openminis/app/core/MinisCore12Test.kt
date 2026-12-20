package com.openminis.app.core

import com.openminis.app.provider.StreamEvents
import com.openminis.app.tools.*
import com.openminis.app.data.repository.HistorySql
import com.openminis.app.data.repository.SessionSearch
import java.io.File
import java.sql.DriverManager
import java.nio.file.Files
import kotlinx.coroutines.runBlocking
import okio.Buffer
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class MinisCore12Test {
    @get:Rule val temp = TemporaryFolder()

    @Test fun incrementalOwnerChangeAndFocus() {
        val root = temp.root
        fun write(file: String, data: String) = File(root, file).writeText(data)
        write("a.kt", "class A")
        write("b.kt", "fun caller() = A()")
        write("c.kt", "class Extra")
        RepoIndex.query(root, listOf("A"))
        RepoIndex.query(root, listOf("caller"))
        assertEquals(0, RepoIndex.relinked)
        write("a.kt", "class Other")
        val changed = RepoIndex.query(root, listOf("Other"))
        assertEquals(2, RepoIndex.relinked)
        assertEquals(0, changed.files.sumOf { it.inboundRefs })
        WorkspaceIndex.clear()
        assertEquals(changed.files, RepoIndex.query(root, listOf("Other")).files)
    }

    @Test fun batchStampsAndWindow() {
        assumeTrue(MinisCore.available)
        val list = (0..12).map { temp.newFile("测试$it.kt").apply { writeText("class C$it") } }
        val file = list.first()
        file.writeText((0..20000).joinToString("\r\n") { "行 $it 🌍" })
        val dir = WorkspaceIndex.directory(temp.root, WorkspaceIndex.stat(temp.root)!!)!!
        dir.names.forEachIndexed { i, name ->
            val f = File(temp.root, name)
            assertTrue(WorkspaceIndex.stat(f)!!.same(dir.version(i, f)))
        }
        fun read() = FileReadTool.readFileSlice(file, "sample", 17998, 2).output
        assertTrue(read().endsWith("行 17997 🌍\n行 17998 🌍"))
        assertTrue(FileReadTool.readFileSlice(file,"sample",requestedLines = 1,direction="tail").output.endsWith("行 20000 🌍"))
        val time = file.lastModified()
        file.writeText(file.readText().replace("17997", "00000"))
        file.setLastModified(time)
        assertTrue(read().contains("行 00000 🌍"))
    }

    @Test fun replaceOrLeaveIntact() {
        assumeTrue(MinisCore.available)
        val path = "minis-sessions/test/workspace/code.txt"
        val file = File(temp.root, path)
        file.parentFile.mkdirs()
        val initial = "k".repeat(65535) + "🌍中文\r\n🌍中文"
        file.writeText(initial)
        val base = temp.root.path.toByteArray()
        fun replace(target: String, all: Boolean, stop: Boolean = false): ToolExecutionResult {
            val raw = MinisCore.replaceFile(base, target.toByteArray(), "🌍中文".toByteArray(), "新".toByteArray(), all) { stop }
            return FileEditTool.editResult(target, raw!!.decodeToString(), "edit")
        }
        assertFalse(replace(path,false).success)
        assertFalse(replace(path,true,true).success)
        assertEquals(initial, file.readText())
        Files.createSymbolicLink(file.resolveSibling("link").toPath(),file.toPath())
        assertFalse(replace(path.substringBeforeLast('/') + "/link",true).success)
        assertEquals(initial,file.readText())
        assertTrue(replace(path,true).success)
        assertEquals(initial.replace("🌍中文", "新"),file.readText())
        assertFalse(file.parentFile.list()!!.any { it.startsWith(".minis-edit-") })
    }

    @Test fun mixedFrameBatches() = runBlocking {
        assumeTrue(MinisCore.available)
        val frames = listOf(
            """{"type":"response.output_text.delta","delta":"中文\n🌍"}""",
            """{"choices":[{"index":0,"finish_reason":null,"delta":{"content":"中文\n🌍"}}]}""",
            """{"type":"content_block_delta","delta":{"type":"input_json_delta","partial_json":"中文\n🌍"}}""",
            """{"candidates":[{"content":{"role":"model","parts":[{"thought":true,"text":"中文\n🌍"}]}}]}""",
        )
        for ((i, json) in frames.withIndex()) {
            val raw = ("data: $json\r\n\r\n").repeat(90) + "data: {\"error\":{}}\n\ndata: [DONE]\n\n"
            val events = StreamEvents(Buffer().writeUtf8(raw))
            var count = 0
            while (events.drainDeltas(i + 1) { kind, text, _ ->
                assertEquals(listOf(1,1,3,2)[i],kind)
                assertEquals("中文\n🌍",text)
                count++
            }) Unit
            assertEquals(90,count)
            assertEquals("{\"error\":{}}",events.next())
            assertEquals("[DONE]",events.next())
        }
    }

    @Test fun historyFTS() {
        assumeTrue(MinisCore.available)
        DriverManager.getConnection("jdbc:sqlite::memory:").use { db ->
            val st = db.createStatement()
            st.execute("CREATE TABLE sessions(id TEXT PRIMARY KEY,title TEXT,updated_at INTEGER)")
            st.execute("CREATE TABLE messages(id TEXT PRIMARY KEY,session_id TEXT,sort_order INTEGER,parts_json TEXT)")
            for (i in 1..6) st.execute("INSERT INTO sessions VALUES('s$i','Title$i',$i)")
            fun set(i: Int, text: String) {
                db.prepareStatement("INSERT OR REPLACE INTO messages VALUES(?, ?,1,?)").use {
                    it.setString(1,"m$i"); it.setString(2,"s$i")
                    it.setString(3,"""[{"type":"text","value":"$text","secret":"HiddenOnly"}]""")
                    it.execute()
                }
            }
            fun rebuild() {
                val queue = buildList {
                    st.executeQuery(HistorySql.PENDING).use { rs -> while (rs.next()) add(rs.getLong(1) to rs.getString(2)) }
                }
                for ((k, value) in queue) {
                    db.prepareStatement(HistorySql.STORE).use { it.setLong(1,k);it.setString(2,HistorySql.grams(value));it.execute() }
                    db.prepareStatement(HistorySql.DONE).use { it.setLong(1,k);it.execute() }
                }
            }
            fun compare() {
                for (q in listOf("abc","中","文🚀", "HiddenOnly", "title", "updated", "empty", "newword")) {
                    fun run(sql: String) = db.prepareStatement(sql).use { query ->
                        query.setString(1,"%$q%");query.setString(2,q)
                        query.executeQuery().use { rs -> buildList { while (rs.next()) add(rs.getString(1) to rs.getString(4)) } }
                    }
                    assertEquals(q, run(SessionSearch.VISIBLE_SEARCH_SQL),run(SessionSearch.indexed(HistorySql.clause(q)!!)))
                }
            }
            set(1,"ABC xyz中文🚀");set(2,"中文abc");set(3,"x".repeat(17000)+" abc")
            HistorySql.setup.forEach { st.execute(it) }
            compare();rebuild();compare()
            st.execute("UPDATE messages SET parts_json=replace(parts_json,'ABC','Updated') WHERE id='m1'")
            st.execute("DELETE FROM messages WHERE id='m2'")
            set(3,"newword");set(4,"abc");compare();rebuild();compare()
            st.execute("VACUUM");compare()
            assertNull(HistorySql.clause("a_b"));assertNull(HistorySql.clause("%"))
        }
    }

    @Test fun concatenateValidatesEachOperand() {
        assumeTrue(MinisCore.available)
        val dir = "minis-sessions/test/workspace"
        val folder = File(temp.root, dir).apply { mkdirs() }
        val a = File(folder, "a")
        val b = File(folder, "b")
        fun cat() = MinisCore.concatenate(temp.root.path.toByteArray(), dir.toByteArray(),
            arrayOf("a".toByteArray(), "b".toByteArray()), null)
        a.writeText("中文🚀"); b.writeText("🌍\r\n")
        assertEquals("中文🚀🌍\r\n", cat())
        a.writeBytes(byteArrayOf(0xc2.toByte())); b.writeBytes(byteArrayOf(0xa3.toByte()))
        assertNull(cat())
        a.writeText(""); b.writeText("")
        assertEquals("", cat())
    }
}
