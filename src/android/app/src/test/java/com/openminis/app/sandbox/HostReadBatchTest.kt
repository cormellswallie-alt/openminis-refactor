package com.openminis.app.sandbox

import com.openminis.app.tools.NativeSearch
import java.io.File
import java.nio.file.Files
import java.nio.file.Paths
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class HostReadBatchTest {
    @get:Rule val tmp = TemporaryFolder()
    private val a = "/var/minis/workspace/a"
    private val b = "/var/minis/workspace/sub/b"

    @Test fun onlyExplicitOperandsAfterCommit() {
        for (op in listOf("cat", "head", "head  -n  23", "tail -n 1", "tail", "wc -l", "wc -c")) {
            assertNotNull(HostReadBatch.parse("$op $a  $b $a"))
            assertNull(HostReadCommand.parse("$op $a $b"))
            assertNull(HostReadBatch.parse("$op $a"))
        }
        for (bad in listOf("../a", "/etc/test", "$a/..", "$b/./x", "$b//x", "$b/", "$b*", "$b\n",
            "$b\u0000", "$b;pwd", "'$b'", "$b | cat", "$b && pwd", "-", "-n 1 $b", "$b >$a")) {
            assertNull(bad, HostReadBatch.parse("cat $a $bad"))
            assertNull(bad, HostReadBatch.parse("cat $bad $a"))
        }
        for (op in listOf(" cat", "cat -n 1", "head -c", "tail -n +1", "wc", "wc -w", "ls", "echo")) {
            assertNull(op, HostReadBatch.parse("$op $a $b"))
        }
        assertNull(HostReadBatch.parse("cat $a $b "))
        assertNotNull(HostReadBatch.parse("cat" + " $a".repeat(16)))
        assertNull(HostReadBatch.parse("cat" + " $a".repeat(17)))
        assertNull(HostReadBatch.parse("cat $a $b" + "z".repeat(4096)))
    }

    @Test fun busyBoxHeadersCountsAndConcatenation() {
        fun output(op: String) = HostReadBatch.parse("$op $a $b $a")!!.render(
            arrayOf("中\n🚀".toByteArray(), byteArrayOf(), "中\n🚀".toByteArray()))
        assertEquals("中\n🚀中\n🚀", output("cat"))
        assertEquals("==> $a <==\n中\n\n==> $b <==\n\n==> $a <==\n中\n", output("head -n 1"))
        assertEquals("==> $a <==\n🚀\n==> $b <==\n\n==> $a <==\n🚀", output("tail -n 1"))
        assertEquals("        1 $a\n        0 $b\n        1 $a\n        2 total\n", output("wc -l"))
        assertEquals("        8 $a\n        0 $b\n        8 $a\n       16 total\n", output("wc -c"))
        for (bad in listOf(byteArrayOf(0), byteArrayOf(-1), byteArrayOf(27))) {
            val data = arrayOf("ok\n".toByteArray(), bad)
            assertNull(HostReadBatch.parse("cat $a $b")!!.render(data))
            assertNotNull(HostReadBatch.parse("wc -c $a $b")!!.render(data))
        }
    }

    // Optional host oracle. Point -Dopenminis.busybox at an Alpine BusyBox binary.
    @Test fun compareWithBusyBox() {
        val busyBox = File(System.getProperty("openminis.busybox", "/bin/busybox"))
        assumeTrue(busyBox.canExecute())
        val dir = tmp.newFolder("inputs")
        val inputs = listOf("a\nb\n", "a\n\n\n", "中\r\n🚀", "last", "a\n".repeat(27), "\n", "", "a\nb\nc")
        val files = inputs.indices.map { File(dir, "f$it") }
        val guest = files.joinToString(" ") { "/var/minis/workspace/${it.name}" }
        for (rotation in 0..2) {
            files.forEachIndexed { i, file -> file.writeText(inputs[(i + rotation) % inputs.size]) }
            val data = files.map { it.readBytes() }.toTypedArray()
            for (op in listOf("cat", "head", "head -n 1", "tail", "tail -n 3", "wc -c", "wc -l")) {
                val argv = listOf(busyBox.absolutePath) + op.split(' ') + files.map { it.absolutePath }
                val child = ProcessBuilder(argv).redirectErrorStream(true).start()
                val expected = child.inputStream.bufferedReader().use { it.readText() }
                assertEquals(op, 0, child.waitFor())
                assertEquals(op, expected.replace(dir.absolutePath, "/var/minis/workspace"),
                    HostReadBatch.parse("$op $guest")!!.render(data))
            }
        }
    }

    @Test fun customCommandsStayInGuest() {
        val defaults = mapOf("PATH" to HostReadPolicy.DEFAULT_PATH, "ENV" to "/etc/profile")
        assertTrue(HostReadPolicy.allowsEnvironment(defaults, emptyMap()))
        for (key in listOf("PATH", "ENV", "LD_PRELOAD", "LD_LIBRARY_PATH")) {
            val override = mapOf(key to "custom")
            assertFalse(HostReadPolicy.allowsEnvironment(defaults, override))
            assertFalse(HostReadPolicy.allowsEnvironment(defaults + override, emptyMap()))
        }
    }

    @Test fun nativeRequiresUnshadowedBusyBox() {
        assumeTrue(NativeSearch.available)
        val root = tmp.newFolder("guest")
        File(root, "usr").mkdir()
        File(root, "bin").mkdir()
        File(root, "bin/busybox").apply { createNewFile(); setExecutable(true) }
        Files.createSymbolicLink(File(root, "bin/sh").toPath(), Paths.get("busybox"))
        Files.createSymbolicLink(File(root, "bin/cat").toPath(), Paths.get("/bin/busybox"))
        assertTrue(HostReadPolicy.busyBox(root, "cat"))
        assertFalse(HostReadPolicy.busyBox(root, "head"))
        File(root, "usr/local/bin").mkdirs()
        File(root, "usr/local/bin/cat").createNewFile()
        assertFalse(HostReadPolicy.busyBox(root, "cat"))
        File(root, "usr/local/bin/cat").delete()
        Files.createSymbolicLink(File(root, "usr/local/bin/cat").toPath(), Paths.get("/bin/other"))
        assertFalse(HostReadPolicy.busyBox(root, "cat"))
        Files.createSymbolicLink(File(root, "usr/bin").toPath(), File(root, "bin").toPath())
        assertFalse(HostReadPolicy.busyBox(root, "wc"))
    }

    @Test fun nativeUsesOneSessionAndOneBudget() {
        assumeTrue(NativeSearch.available)
        val base = tmp.newFolder("files")
        val one = File(base, "minis-sessions/one/workspace")
        val two = File(base, "minis-sessions/two/workspace")
        for (dir in listOf(one, two)) {
            File(dir, "sub").mkdirs()
            File(dir, "a").writeText(dir.parentFile!!.name)
            File(dir, "sub/b").writeText("!")
        }
        val request = HostReadBatch.parse("cat $a $b")!!
        var checks = 0
        assertNull(request.run(base, one) { ++checks == 2 })
        assertEquals(2, checks)
        assertEquals("one!", request.run(base, one))
        assertEquals("two!", request.run(base, two))
        Files.createSymbolicLink(File(base, "minis-sessions/alias").toPath(), two.parentFile!!.toPath())
        assertNull(request.run(base, File(base, "minis-sessions/alias/workspace")))
        Files.createSymbolicLink(File(one, "link").toPath(), two.toPath())
        Files.createSymbolicLink(File(one, "direct").toPath(), File(two, "a").toPath())
        Files.createLink(File(one, "hard").toPath(), File(two, "a").toPath())
        fun read(vararg names: String) = NativeSearch.readBatchBelow(base.path.toByteArray(),
            "minis-sessions/one/workspace".toByteArray(), names.map { it.toByteArray() }.toTypedArray())
        for (name in listOf("direct", "hard", "link/a", "sub", "/a", "../a", "a\u0000x", "sub//b", "sub/./b", "missing")) {
            assertNull(name, read("a", name))
        }
        assertNull(NativeSearch.readBatchBelow(base.path.toByteArray(),
            "minis-sessions/one/workspace/sub".toByteArray(), arrayOf("b".toByteArray(), "b".toByteArray())))
        assertNull(read("a"))
        assertNull(read(*Array(17) { "a" }))
        File(one, "a").writeBytes(ByteArray(131072))
        assertNotNull(read("a", "a"))
        assertNull(read("a", "a", "sub/b"))
    }
}
