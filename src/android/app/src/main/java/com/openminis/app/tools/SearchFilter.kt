package com.openminis.app.tools

/** A prefilter is allowed false positives, never false negatives. */
internal class SearchFilter private constructor(
    private val keys: List<String>, private val folded: Boolean, val plain: Boolean,
) {
    private val encoded = keys.joinToString("\u0000", postfix = "\u0000").toByteArray()
    val nativeTerms = if (plain) encoded.copyOf(encoded.size - 1) else null
    fun maybe(bytes: ByteArray): Boolean = !NativeSearch.available ||
        NativeSearch.possibleMatch(bytes, encoded, folded)
    fun maybe(text: String): Boolean = folded || keys.any { text.contains(it) }

    companion object {
        private val alternatives = Regex("[a-zA-Z0-9_]+(?:\\|[a-zA-Z0-9_]+)*")
        fun create(pattern: String, literal: Boolean, ignoreCase: Boolean): SearchFilter? {
            if (pattern.length !in 1..256) return null
            val plain = literal || alternatives.matches(pattern)
            val keys = when {
                literal -> listOf(pattern)
                plain -> pattern.split('|').distinct()
                else -> {
                    val prefix = when {
                        pattern.startsWith("^") -> pattern.drop(1)
                        pattern.startsWith("\\b") -> pattern.drop(2)
                        else -> pattern
                    }
                    listOf(FileSearchTool.requiredSubstring(prefix, false, false) ?: return null)
                }
            }
            if (keys.size > 12 || keys.any { key -> key.any { it.code !in 1..127 } }) return null
            return SearchFilter(if (ignoreCase) keys.map { it.lowercase() } else keys, ignoreCase, plain)
        }
    }
}
