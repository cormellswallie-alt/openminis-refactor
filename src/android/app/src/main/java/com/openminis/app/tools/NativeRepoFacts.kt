package com.openminis.app.tools

/** One compact record stream per source file, never a JNI call per identifier. */
internal object NativeRepoFacts {
    fun decode(bytes: ByteArray): RepoFacts {
        val data = bytes.decodeToString()
        val definitions = ArrayList<RepoMapTool.ExtractedSymbol>()
        val uses = ArrayList<RepoUse>()
        val hidden = HashSet<Int>()
        var pos = 0
        fun next(): String {
            val at = pos
            val end = data.indexOf('\u0000', at)
            require(end >= at)
            pos = end + 1
            return data.substring(at, end)
        }
        while (pos < data.length) {
            when (next()) {
                "D" -> {
                    val line = next().toInt()
                    if (next() == "1") hidden.add(line)
                    definitions.add(RepoMapTool.ExtractedSymbol(next(), line, next()))
                }
                "U" -> {
                    val line = next().toInt()
                    uses.add(RepoUse(next(), line, next().ifEmpty { null }, next().ifEmpty { null }))
                }
                "E" -> return RepoFacts(next(), hidden, definitions, uses, next() == "1")
                else -> error("Invalid native index record")
            }
        }
        error("Missing end of native index")
    }
}
