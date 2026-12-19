package com.openminis.app.tools

import com.openminis.app.tools.RepoMapTool.ExtractedSymbol

internal class RepoUse(val name: String, val line: Int, val qualifier: String?, val imported: String?)

internal class RepoFacts(
    val namespace: String,
    val privateLines: Set<Int>,
    val symbols: List<ExtractedSymbol>,
    val uses: List<RepoUse>,
    val limited: Boolean,
) {
    val cost = 256 + namespace.length * 2 +
        privateLines.size * 64 +
        symbols.sumOf { 160 + 2 * (it.name.length + it.signature.length) } +
        uses.sumOf { 104 + 2 * it.name.length + (it.qualifier?.let { q -> 48 + 2 * q.length } ?: 0) +
            (it.imported?.let { target -> 48 + 2 * target.length } ?: 0) }
}

/** Bounded lexical index. Keep call/type candidates independently of the current declaration set. */
internal object RepoParser {
    private const val MAX_DEFS = 192
    private const val MAX_USES = 1024
    private const val MAX_IMPORTS = 192
    private const val ID = """[\p{L}_$][\p{L}\p{N}_$]*"""
    private val declaration = Regex(
        """^(?:@$ID(?:\([^)]*\))?\s+)*(?:(?:public|private|internal|protected|open|final|sealed|abstract|data|value|inline|export|default|static|declare|override|suspend|operator|infix|actual|expect|annotation|pub(?:\([^)]*\))?|async|unsafe|extern|partial|virtual|const|readonly|synchronized)\s+)*(?:(?:class|interface|object|enum(?:\s+class)?|struct|protocol|trait|record|typealias|def|function|type)\s+|(?:fun|func|fn)\s+(?:<[^>]+>\s*)?(?:\([^)]*\)\s*)?(?:[\p{L}\p{N}_.*<>?]+\.)?)($ID)""",
    ).toPattern()
    private val exported = Regex("""^export\s+(?:const|let|var)\s+($ID)""").toPattern()
    private val method = Regex(
        """^(?:(?:public|protected|private|static|final|synchronized|virtual|async|override|inline|extern|const|abstract)\s+)*(?:<[^>]+>\s+)?$ID(?:\.$ID)*(?:<[^;{}]+>)?(?:\[\]|[?*&])*\s+(?:$ID::)?($ID)\s*\(""",
    ).toPattern()
    private val methodLanguages = setOf("java", "cs", "c", "h", "cc", "cpp", "hpp", "")
    private val keywords = setOf("if", "for", "while", "when", "switch", "catch", "return", "else", "constructor",
        "init", "super", "this", "new", "throw", "try", "do", "in", "as", "is", "class", "fun", "import", "package", "object", "val", "var")
    // Common implicit types and receiver methods supply no project ownership evidence.
    // Explicitly imported names and qualified type names can still resolve.
    private val implicitTypes = setOf("List", "Map", "Set", "String", "Char", "Boolean", "Int", "Long", "Double",
        "Float", "Unit", "Any", "Array", "Pair", "Triple", "System", "Exception", "Byte", "Short", "Object", "Math")
    private val commonMethods = setOf("equals", "hashCode", "toString", "get", "set", "isEmpty", "isNotEmpty", "copy",
        "map", "filter", "contains", "format", "take", "size", "length", "add", "put", "remove", "append", "apply",
        "let", "also", "trim", "firstOrNull", "startsWith", "endsWith", "substring", "run", "forEach", "joinToString",
        "split", "getString", "getInt", "getBoolean", "getLong", "isBlank", "isNotBlank", "toList", "toInt")
    private val binding = Regex("""\b($ID)\s*:\s*($ID)""").toPattern()
    private val header = Regex("""^(package|import)\s+(?:static\s+)?($ID(?:\.$ID)*)(?:\s+as\s+($ID))?\s*;?\s*$""").toPattern()

    private class Lexer(val ext: String) {
        private val hash = ext in setOf("py", "rb", "php")
        private val slash = ext != "py" && ext != "rb"
        private val backtick = ext in setOf("ts", "tsx", "js", "jsx", "cjs", "mjs", "go")
        private val nested = ext in setOf("kt", "kts", "rs", "swift", "")
        private var comment = 0
        private var quote = ' '
        private var triple = false

        // Replace non-code with spaces, preserving source offsets and original CR/LF boundaries.
        fun mask(text: String, chars: CharArray, start: Int, end: Int) {
            var i = start
            while (i < end) {
                if (i and 4095 == 0) checkRepoCancelled()
                val ch = text[i]
                val next = if (i + 1 < end) text[i + 1] else ' '
                val width = when {
                    comment > 0 -> when {
                        ch == '*' && next == '/' -> { comment--; 2 }
                        nested && ch == '/' && next == '*' -> { comment++; 2 }
                        else -> 1
                    }
                    quote != ' ' -> when {
                        ch == '\\' && !triple && i + 1 < end -> 2
                        ch == quote && !triple -> { quote = ' '; 1 }
                        triple && ch == quote && next == quote && i + 2 < end && text[i + 2] == quote -> {
                            quote = ' '; triple = false; 3
                        }
                        else -> 1
                    }
                    (hash && ch == '#') || (slash && ch == '/' && next == '/') -> end - i
                    slash && ch == '/' && next == '*' -> { comment = 1; 2 }
                    ch == '"' || (ch == '\'' && !(ext == "rs" && next.isLetter())) || (backtick && ch == '`') -> {
                        quote = ch
                        triple = next == ch && i + 2 < end && text[i + 2] == ch
                        if (triple) 3 else 1
                    }
                    else -> { i++; continue }
                }
                chars.fill(' ', i, i + width)
                i += width
            }
            if (!triple && quote != '`') quote = ' '
        }
    }

    private inline fun lines(text: String, visit: (Int, Int, Int) -> Unit) {
        var start = 0
        var line = 1
        while (start < text.length) {
            if (line and 127 == 1) checkRepoCancelled()
            var end = start
            while (end < text.length && text[end] != '\n' && text[end] != '\r') end++
            visit(start, end, line++)
            start = end + 1
            if (start < text.length && text[end] == '\r' && text[start] == '\n') start++
        }
    }

    private fun Char.identifierPart() = isLetterOrDigit() || this == '_' || this == '$'

    fun parse(text: String, ext: String): RepoFacts {
        val lexer = Lexer(ext)
        val buffer = text.toCharArray()
        lines(text) { start, end, _ -> lexer.mask(text, buffer, start, end) }
        val code = buffer.concatToString()
        val decl = declaration.matcher(code)
        val export = exported.matcher(code)
        val typed = if (ext in methodLanguages) method.matcher(code) else null
        val directive = header.matcher(code)
        val bindings = if (ext == "kt" || ext == "kts") binding.matcher(code) else null
        val receiverTypes = HashMap<String, String>()
        val symbols = ArrayList<ExtractedSymbol>()
        val imports = HashMap<String, String>()
        val privateLines = HashSet<Int>()
        val uses = LinkedHashMap<String, RepoUse>()
        var namespace = ""
        var limited = false
        lines(code) { start, end, line ->
            var first = start
            while (first < end && (code[first].isWhitespace() || code[first] == '\uFEFF')) first++
            if (first == end) return@lines
            if (code.startsWith("import ", first) || code.startsWith("package ", first)) {
                if (end - first <= 512 && directive.region(first, end).matches()) {
                    val target = directive.group(2)!!
                    if (directive.group(1) == "package") namespace = target
                    else if (imports.size < MAX_IMPORTS) imports[directive.group(3) ?: target.substringAfterLast('.')] = target
                    else limited = true
                    return@lines
                }
            }
            // Only track simple explicitly typed Kotlin bindings. Discard conflicting
            // bindings instead of assuming a variable has the same type in every scope.
            if (bindings != null && end - first <= 512 && (first until end).any { code[it] == ':' }) {
                bindings.region(first, end)
                while (bindings.find() && receiverTypes.size < 128) {
                    val variable = bindings.group(1)!!
                    val type = bindings.group(2)!!
                    if (type !in imports) continue
                    val previous = receiverTypes[variable]
                    receiverTypes[variable] = if (previous == null || previous == type) type else ""
                }
            }
            var definition = -1
            val stop = minOf(end, first + 512)
            if ((code[first].isLetter() || code[first] == '@') &&
                !code.startsWith("val ", first) && !code.startsWith("var ", first) &&
                !code.startsWith("return ", first) && !code.startsWith("throw ", first) && !code.startsWith("new ", first)) {
                val match = when {
                    decl.region(first, stop).lookingAt() -> decl
                    code[first] == 'e' && export.region(first, stop).lookingAt() -> export
                    typed != null && typed.region(first, stop).lookingAt() -> typed
                    else -> null
                }
                if (match != null && match.end(1) - match.start(1) <= 128) {
                    val name = match.group(1)!!
                    if (name !in keywords) {
                        definition = match.start(1)
                        if (symbols.size < MAX_DEFS) {
                            val signature = text.substring(first, minOf(end, first + 100)).substringBefore('{').trimEnd()
                            symbols.add(ExtractedSymbol(name, line, signature))
                            if ("private " in code.substring(first, definition)) privateLines.add(line)
                        } else limited = true
                    }
                }
            }

            var pos = first
            while (pos < end) {
                if (uses.size == MAX_USES) { limited = true; break }
                if (!code[pos].identifierPart()) { pos++; continue }
                val at = pos++
                while (pos < end && code[pos].identifierPart()) pos++
                if (at == definition || pos - at > 128 || code[at].isDigit()) continue
                var next = pos
                while (next < end && code[next].isWhitespace()) next++
                val call = next < end && (code[next] == '(' || code[next] == '{')
                val type = code[at].isUpperCase() || code[at].code > 127 ||
                    (at >= 2 && code[at - 1] == ':' && code[at - 2] == ':')
                if (!call && !type && (imports.isEmpty() || at > first && code[at - 1] == '.')) continue
                val name = code.substring(at, pos)
                if (name in keywords || (!type && !call && name !in imports)) continue
                var left = at
                if (at > first && code[at - 1] == '.') {
                    left--
                    while (left > first && at - left < 256 && (code[left - 1].identifierPart() || code[left - 1] == '.')) left--
                }
                val member = at > start && code[at - 1] == '.'
                val receiver = if (left < at - 1) code.substring(left, at - 1) else null
                val receiverType = receiver?.let { receiverTypes[it] ?: it }.orEmpty()
                val qualifier = when {
                    receiverType.isEmpty() -> null
                    receiverType in imports -> imports[receiverType]
                    type || receiverType.first().isUpperCase() -> receiverType
                    else -> null
                }
                val imported = if (member) null else imports[name]
                if (qualifier == null && imported == null && name in implicitTypes) continue
                if (member && qualifier == null && name in commonMethods) continue
                val key = if (qualifier == null) name else "$qualifier.$name"
                if (key !in uses) uses[key] = RepoUse(name, line, qualifier, imported)
            }
        }
        return RepoFacts(namespace, privateLines, symbols, uses.values.toList(), limited)
    }
}
