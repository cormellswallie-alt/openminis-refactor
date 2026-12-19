package com.openminis.app.sandbox

import com.openminis.app.tools.NativeSearch
import java.io.File
import java.nio.file.Files
import org.junit.*
import org.junit.Assert.*
import org.junit.rules.TemporaryFolder

class HostReadCommandTest {
    @get:Rule val tmp = TemporaryFolder()
    private val f="/var/minis/workspace/a.log"
    @Test fun restrictToExplicitSingleCommand() {
        for (cmd in listOf("cat ../foo", "cat $f;pwd", "cat $f && echo OK", "cat $f | grep hello",
            "cat /var/minis/workspace/../secret", "cat /var/minis/workspace//a", "cat /var/minis/workspace/./a",
            "cat $f\n", "head -c $f", "tail -n -1 $f", "wc $f", "cat $f $f", "echo $f")) {
            assertNull(cmd,HostReadCommand.parse(cmd))
        }
    }
    @Test fun preserveByteCountsAndFinalNewline() {
        for (s in listOf("", "line1\nline2", "one\n", "\n", "中🚀\nlast\n", "\n\n", "a\r\nb\n")) {
            val bytes=s.toByteArray()
            fun read(cmd:String) = HostReadCommand.parse("$cmd $f")!!.render(bytes)
            assertEquals(s,read("cat"))
            assertEquals("${bytes.size} $f\n",read("wc -c"))
            assertEquals("${s.count { it == '\n' }} $f\n",read("wc -l"))
            assertEquals(s.take(s.indexOf('\n').let { if(it<0) s.length else it+1 }),read("head -n 1"))
            assertEquals(s.substring(s.removeSuffix("\n").lastIndexOf('\n')+1),read("tail -n 1"))
        }
        assertNull(HostReadCommand.parse("cat $f")!!.render(byteArrayOf(0,5)))
    }
    @Test fun enforceBeneathAndBoundedReads() {
        if (!NativeSearch.available) return
        val root=tmp.newFolder("root")
        File(root,"a.log").writeText("ok")
        assertEquals("ok",HostReadCommand.parse("cat $f")!!.run(root))
        val outside=tmp.newFolder("other")
        val file=File(outside,"a").also { it.writeText("outside") }
        Files.createSymbolicLink(File(root,"direct").toPath(),file.toPath())
        Files.createSymbolicLink(File(root,"link").toPath(),outside.toPath())
        File(root,"big").writeBytes(ByteArray(262145))
        for (p in listOf("link/a","direct","../other/a","big",".","a.log\u0000")) {
            assertNull(p,NativeSearch.readBelow(root.path.toByteArray(),p.toByteArray()))
        }
    }
}
