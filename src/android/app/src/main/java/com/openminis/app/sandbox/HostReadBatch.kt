package com.openminis.app.sandbox

import com.openminis.app.core.MinisCore
import com.openminis.app.tools.NativeSearch
import java.io.File

/** Only for committed fresh commands. Never qualifies a command for speculative execution. */
internal class HostReadBatch private constructor(private val files: List<HostReadCommand.Request>) {
    val op: String get() = files.first().op

    fun run(
        filesDir: File, workspace: File, interrupted: java.util.function.BooleanSupplier? = null,
    ): String? {
        if (!NativeSearch.available && !MinisCore.available) return null
        val paths = Array(files.size) { files[it].path.removePrefix(BASE).toByteArray() }
        val base = filesDir.absolutePath + "/"
        val relative = workspace.absolutePath.removePrefix(base)
        if (!relative.startsWith("minis-sessions/") || !relative.endsWith("/workspace") ||
            relative.count { it == '/' } != 2) return null
        if (MinisCore.available && op == "cat") {
            // The native reader validates each operand separately, then returns one complete string.
            return MinisCore.concatenate(filesDir.absolutePath.toByteArray(), relative.toByteArray(), paths, interrupted)
        }
        if (MinisCore.available) {
            val req = files.first()
            val data = MinisCore.read(filesDir.absolutePath.toByteArray(), relative.toByteArray(),
                paths, req.nativeOp, req.lines, interrupted) ?: return null
            return render(data, true)
        }
        val bytes = NativeSearch.readBatchBelow(
            filesDir.absolutePath.toByteArray(), relative.toByteArray(), paths, interrupted,
        ) ?: return null
        return render(bytes)
    }

    // Complete the entire read and render before publishing even the first callback.
    internal fun render(bytes: Array<ByteArray>): String? = render(bytes, false)

    private fun render(bytes: Array<ByteArray>, native: Boolean): String? {
        if (bytes.size != files.size) return null
        val output = if (op == "cat") StringBuilder(bytes.sumOf { it.size }) else StringBuilder()
        var total = 0
        for ((i, request) in files.withIndex()) {
            val data = bytes[i]
            if (op == "wc") {
                val count = if (native) data.decodeToString().toInt() else if (request.option == "-l") data.count { it == 10.toByte() } else data.size
                total += count
                output.append(count.toString().padStart(9)).append(' ').append(request.path).append('\n')
            } else {
                val text = if (native && op != "cat") data.decodeToString() else request.render(data) ?: return null
                if ('\u001b' in text) return null
                if (op != "cat") {
                    if (i > 0) output.append('\n')
                    output.append("==> ").append(request.path).append(" <==\n")
                }
                output.append(text)
            }
        }
        if (op == "wc") output.append(total.toString().padStart(9)).append(" total\n")
        return output.toString()
    }

    companion object {
        private const val BASE = "/var/minis/workspace/"
        private const val MAX_FILES = 16
        private val spaces = Regex(" +")

        fun parse(command: String): HostReadBatch? {
            if (command.length > 4096) return null
            if (!command.startsWith("cat ") && !command.startsWith("head ") &&
                !command.startsWith("tail ") && !command.startsWith("wc ")) return null
            val start = command.indexOf(BASE)
            if (start <= 0 || command[start - 1] != ' ') return null
            val prefix = command.substring(0, start)
            val paths = command.substring(start).split(spaces, limit = MAX_FILES + 1)
            if (paths.size !in 2..MAX_FILES) return null
            // Reuse r7's whole-command grammar for *each* operand, including the options.
            val files = paths.map { path ->
                if (!path.startsWith(BASE)) return null
                HostReadCommand.parse(prefix + path) ?: return null
            }
            return HostReadBatch(files)
        }
    }
}
