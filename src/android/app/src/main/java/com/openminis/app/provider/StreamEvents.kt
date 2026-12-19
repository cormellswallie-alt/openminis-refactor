package com.openminis.app.provider

import java.io.BufferedReader
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.job
import okhttp3.Call

/** A cancellation must close the socket even while execute() or readLine() blocks.
 * Register before execute, rather than waiting for callbackFlow's awaitClose. */
@OptIn(kotlinx.coroutines.InternalCoroutinesApi::class)
internal fun CoroutineScope.cancelCallOnStop(call: Call) {
    coroutineContext.job.invokeOnCompletion(onCancelling = true, invokeImmediately = true) { cause ->
        if (cause != null) call.cancel()
    }
}

/** SSE JSON providers. Preserve data line breaks, ignore comments, tolerate
 * proxies that omit the blank separator between complete JSON objects. */
internal class StreamEvents(private val reader: BufferedReader) {
    private var first = true
    private var held: String? = null
    var event: String? = null
        private set

    fun next(): String? {
        var data: String? = null
        var joined: StringBuilder? = null
        event = null
        while (true) {
            var line = held ?: reader.readLine() ?: return joined?.toString() ?: data
            held = null
            if (first) { first = false; line = line.removePrefix("\uFEFF") }
            if (line.isEmpty()) {
                if (data != null) return joined?.toString() ?: data
                event = null
                continue
            }
            if (line.startsWith(':')) continue
            val split = line.indexOf(':')
            val key = if (split == -1) line else line.substring(0, split)
            if (key != "data" && key != "event") continue
            if (data != null && (key == "event" || (joined == null && data.trimEnd().endsWith('}') &&
                    (line.substringAfter(':').trimStart().let { it.startsWith('{') || it == "[DONE]" })))) {
                held = line
                return joined?.toString() ?: data
            }
            val value = if (split < 0) "" else line.substring(split + 1).removePrefix(" ")
            if (key == "event") { event = value; continue }
            if (data == null) {
                data = value
                if (data.trim() == "[DONE]") return "[DONE]"
            } else {
                if (joined == null) joined = StringBuilder(data)
                joined.append('\n').append(value)
            }
        }
    }
}
