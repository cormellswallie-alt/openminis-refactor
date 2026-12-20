package com.openminis.app.sandbox

import com.openminis.app.core.MinisCore
import java.io.InputStream
import java.io.InputStreamReader

/** The platform decoder owns incomplete scalars and malformed-input replacement. */
internal object ProcessOutputPipe {
    fun drain(stream: InputStream, output: BoundedHeadTailBuffer, tick: () -> Unit, line: ((String) -> Unit)?) {
        val chars = CharArray(16384)
        val reader = InputStreamReader(stream, Charsets.UTF_8)
        if (line == null) {
            while (true) {
                val n = reader.read(chars)
                if (n < 0) return
                tick()
                output.append(chars, n)
            }
        }
        val pending = BoundedHeadTailBuffer(500000)
        var ends: IntArray? = null
        while (true) {
            val size = reader.read(chars)
            if (size < 0) return
            tick()
            output.append(chars, size)
            var start = 0
            fun emit(i: Int) {
                if (!pending.isNotEmpty) line(String(chars, start, i-start)) else {
                    pending.appendPart(chars, start, i-start)
                    line(pending.toString())
                    pending.reset()
                }
                start = i+1
            }
            val count = if (size >= 4096 && MinisCore.available) {
                val out = ends ?: IntArray(2048).also { ends = it }
                MinisCore.lineEnds(chars, size, out) - 1
            } else -1
            if (count < 0) {
                for (i in 0 until size) if (chars[i] == '\n') emit(i)
            } else for (i in 0 until count) emit(ends!![i])
            if (start < size) pending.appendPart(chars, start, size-start)
        }
    }
}
