package com.openminis.app.sandbox

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.openminis.app.tools.FileSearchTool
import com.openminis.app.tools.NativeSearch
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.nio.file.Files

@RunWith(AndroidJUnit4::class)
class NativeSearchInstrumentedTest {
    @Test fun nativeRoutesAndExternalWrites() {
        assertTrue(NativeSearch.available)
        val ctx = InstrumentationRegistry.getInstrumentation().targetContext
        val dir=Files.createTempDirectory(ctx.cacheDir.toPath(), "search").toFile()
        try {
            val f=File(dir,"a.txt")
            f.writeText("中🚀\nhello")
            fun read()=HostReadCommand.parse("tail -n 1 /var/minis/workspace/a.txt")!!.run(dir)
            assertEquals("hello",read())
            fun scan()=FileSearchTool.searchOnDisk(dir,"test",pattern="HELLO|bingo",ignoreCase=true).output
            assertTrue(scan().contains("a.txt:2: hello"))
            f.writeText("中🚀\nworld")
            assertEquals("world",read())
            assertTrue(scan().contains("0 matches"))
        } finally { dir.deleteRecursively() }
    }
}
