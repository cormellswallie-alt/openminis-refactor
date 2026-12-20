package com.openminis.app.sandbox

import com.openminis.app.core.MinisCore
import com.openminis.app.tools.NativeSearch
import java.io.File

/** Strictly a single BusyBox read of an explicit regular workspace file. */
internal object HostReadCommand {
    private const val BASE = "/var/minis/workspace/"
    private val form = Regex("(cat|head|tail|wc) +(?:(-n +[1-9][0-9]{0,5}|-l|-c) +)?(/var/minis/workspace/[A-Za-z0-9._/+@-]+)")
    data class Request(val op: String, val path: String, val option: String) {
        val nativeOp: Int get() = when (op) {
            "head" -> 1
            "tail" -> 2
            "wc" -> if (option == "-l") 3 else 4
            else -> 0
        }
        val lines: Int get() = option.substringAfterLast(' ').toIntOrNull() ?: 10
        fun run(workspace: File): String? {
            if (MinisCore.available) {
                val part = MinisCore.read(workspace.absolutePath.toByteArray(), null,
                    arrayOf(path.removePrefix(BASE).toByteArray()), nativeOp, lines, null)?.singleOrNull() ?: return null
                return when (op) {
                    "wc" -> "${part.decodeToString()} $path\n"
                    "head", "tail" -> part.decodeToString()
                    else -> render(part)
                }
            }
            if (!NativeSearch.available) return null
            val data = NativeSearch.readBelow(workspace.absolutePath.toByteArray(), path.removePrefix(BASE).toByteArray()) ?: return null
            return render(data)
        }
        fun render(data: ByteArray): String? {
            if (op == "wc") {
                val n = if (option == "-l") data.count { it == 10.toByte() } else data.size
                return "$n $path\n"
            }
            if (data.contains(0.toByte())) return null
            val s = try { data.decodeToString(throwOnInvalidSequence = true) } catch (_: java.nio.charset.CharacterCodingException) { return null }
            val lines = option.substringAfterLast(' ').toIntOrNull() ?: 10
            return when (op) {
                "head" -> {
                    var pos = 0
                    repeat(lines) {
                        val end = s.indexOf('\n', pos)
                        if (end < 0) return s
                        pos = end + 1
                    }
                    s.substring(0, pos)
                }
                "tail" -> {
                    var pos = s.length - (if (s.endsWith('\n')) 2 else 1)
                    repeat(lines) {
                        val end = s.lastIndexOf('\n', pos)
                        if (end < 0) return s
                        pos = end - 1
                    }
                    s.substring(pos + 2)
                }
                else -> s
            }
        }
    }

    fun parse(command: String): Request? {
        if (command.length > 4096) return null
        val (op, option, path) = form.matchEntire(command)?.destructured ?: return null
        if (path.removePrefix(BASE).split('/').any { it.isEmpty() || it == "." || it == ".." }) return null
        if (when (op) {
            "cat" -> option.isNotEmpty()
            "wc" -> option != "-l" && option != "-c"
            else -> option.isNotEmpty() && !option.startsWith("-n ")
        }) return null
        return Request(op, path, option)
    }
}
