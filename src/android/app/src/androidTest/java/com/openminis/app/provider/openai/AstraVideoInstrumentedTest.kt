package com.openminis.app.provider.openai

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import android.media.MediaExtractor
import android.media.MediaFormat
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.nio.ByteBuffer
import java.security.MessageDigest

@RunWith(AndroidJUnit4::class)
class AstraVideoInstrumentedTest {
    @Test fun androidCopiesAacPacketsAndDecodesFrames() = runBlocking {
        val ctx = InstrumentationRegistry.getInstrumentation().context
        val dir = java.nio.file.Files.createTempDirectory("astra-check").toFile()
        try {
            val clip = File(dir, "clip.mp4")
            ctx.assets.open("astra-fixture.mp4").use { input -> clip.outputStream().use { input.copyTo(it) } }
            val result = AstraClip.readAndroidClip(clip, dir, this)
            assertArrayEquals(packetDigest(clip), packetDigest(requireNotNull(result.sound).file))
            assertTrue(result.frames.size >= 12)
            assertTrue(result.frames.all { it.second.length() > 0 })
        } finally { dir.deleteRecursively() }
    }

    private fun packetDigest(file: File): ByteArray {
        val ex = MediaExtractor()
        try {
            ex.setDataSource(file.absolutePath)
            ex.selectTrack((0 until ex.trackCount).first { ex.getTrackFormat(it).getString(MediaFormat.KEY_MIME) == "audio/mp4a-latm" })
            val digest = MessageDigest.getInstance("SHA-256")
            val buffer = ByteBuffer.allocateDirect(65536)
            do {
                buffer.clear()
                val n = ex.readSampleData(buffer, 0)
                if (n < 0) break
                buffer.position(0)
                buffer.limit(n)
                digest.update(buffer)
            } while (ex.advance())
            return digest.digest()
        } finally { ex.release() }
    }
}
