package com.openminis.app.tools

import com.openminis.app.tools.RepoMapTool.ExtractedSymbol
import com.openminis.app.tools.RepoMapTool.RankedFile

internal class RepoSource(val path: String, val facts: RepoFacts)
internal class RepoResult(val files: List<RankedFile>, val parsed: Int, val limited: Boolean)

/** Re-link cached use sites against just this query's definitions. Never fan out a guessed
 * reference to all files with the same spelling. One vote per (caller, owner, name). */
internal object RepoGraph {
    private const val MAX_EDGES = 256
    private const val MAX_OWNERS = 32
    private class Owner(val file: Int, val symbol: ExtractedSymbol)
    private class Edge(val owner: Owner, val line: Int)
    private class Node(val source: RepoSource, val focus: Int, val hits: Set<String>) {
        val outgoing = ArrayList<Edge>()
        var inbound = 0
        var example: String? = null
        var adjacent = 0
        var exampleMatches = false
    }

    private fun resolve(
        caller: Int, use: RepoUse, sources: List<RepoSource>, owners: Map<String, List<Owner>>,
    ): Owner? {
        val from = sources[caller].facts
        val imported = use.imported
        val name = imported?.substringAfterLast('.') ?: use.name
        val candidates = owners[name] ?: return null
        if (candidates.size > MAX_OWNERS) return null
        val qualifier = use.qualifier
        val explicit = imported?.substringBeforeLast('.', "") ?: qualifier
        val receiver = qualifier?.substringAfterLast('.')
        val receiverPackage = qualifier?.substringBeforeLast('.', "")
        var best: Owner? = null
        var strength = -1
        for (candidate in candidates) {
            val target = sources[candidate.file].facts
            if (candidate.file != caller && candidate.symbol.lineNumber in target.privateLines) continue
            val score = when {
                explicit != null && explicit == target.namespace -> 4
                receiver != null && (receiverPackage.isNullOrEmpty() || receiverPackage == target.namespace) &&
                    target.symbols.any { it.name == receiver } -> 3
                qualifier != null || imported != null && '.' in imported -> continue
                candidate.file == caller -> 2
                from.namespace.isNotEmpty() && from.namespace == target.namespace -> 1
                // Avoid attributing arbitrary receiver methods to an unrelated package.
                from.namespace.isNotEmpty() && target.namespace.isNotEmpty() -> continue
                else -> 0
            }
            if (score > strength) {
                strength = score
                best = candidate
            } else if (score == strength) best = null
        }
        return best?.takeUnless { it.file == caller }
    }

    private fun node(source: RepoSource, hints: List<String>): Node {
        if (hints.isEmpty()) return Node(source, 0, emptySet())
        val path = source.path.lowercase()
        var focus = when {
            path in hints -> 5
            path.substringAfterLast('/') in hints -> 4
            hints.any { path.contains(it) } -> 2
            else -> 0
        }
        val hits = HashSet<String>()
        val exact = HashSet<String>()
        for (symbol in source.facts.symbols) {
            val name = symbol.name.lowercase()
            if (name in hints) {
                focus = maxOf(focus, 4)
                exact.add(symbol.name)
            } else if (hints.any { name.contains(it) }) {
                focus = maxOf(focus, 2)
                hits.add(symbol.name)
            }
        }
        return Node(source, focus, exact.ifEmpty { hits })
    }

    fun normalizedHints(focus: List<String>) = focus.take(32).map { it.trim().removePrefix("./").trimEnd('/').take(512).lowercase() }
            .filter { it.isNotEmpty() }.distinct()

    fun rank(sources: List<RepoSource>, hints: List<String>, parsed: Int, partial: Boolean): RepoResult {
        val nodes = sources.map { checkRepoCancelled(); node(it, hints) }
        var limited = partial || sources.any { it.facts.limited }
        val owners = HashMap<String, MutableList<Owner>>()
        for ((i, source) in sources.withIndex()) {
            checkRepoCancelled()
            for (symbol in source.facts.symbols) {
                val list = owners.getOrPut(symbol.name) { ArrayList(1) }
                if (list.size <= MAX_OWNERS && list.lastOrNull()?.file != i) list.add(Owner(i, symbol))
            }
        }
        for ((i, node) in nodes.withIndex()) {
            checkRepoCancelled()
            val seen = HashSet<Owner>()
            for (use in node.source.facts.uses) {
                val owner = resolve(i, use, sources, owners) ?: continue
                if (!seen.add(owner)) continue
                if (node.outgoing.size == MAX_EDGES) { limited = true; break }
                node.outgoing.add(Edge(owner, use.line))
                val dest = nodes[owner.file]
                dest.inbound++
                val hit = owner.symbol.name in dest.hits
                if (dest.example == null || hit && !dest.exampleMatches) {
                    dest.exampleMatches = hit
                    dest.example = "<- ${node.source.path}:L${use.line} (${owner.symbol.name})"
                }
                if (node.focus > 0) dest.adjacent = maxOf(dest.adjacent, 1)
                if (dest.focus > 0) node.adjacent = maxOf(node.adjacent, if (hit) 2 else 1)
            }
        }

        // Damped propagation over distinct symbol edges. A fixed pass count and
        // insertion order keep ties stable across cold, warm and incremental runs.
        val native = if (com.openminis.app.core.MinisCore.available && nodes.isNotEmpty()) {
            val offsets = IntArray(nodes.size + 1)
            nodes.forEachIndexed { i, node -> offsets[i + 1] = offsets[i] + node.outgoing.size }
            val dest = IntArray(offsets.last())
            var pos = 0
            for (node in nodes) for (edge in node.outgoing) dest[pos++] = edge.owner.file
            com.openminis.app.core.MinisCore.rank(offsets, dest)
        } else null
        var rank = native ?: DoubleArray(nodes.size) { 1.0 }
        if (native == null) repeat(4) {
            checkRepoCancelled()
            val next = DoubleArray(nodes.size) { 0.2 }
            for ((i, node) in nodes.withIndex()) {
                if (node.outgoing.isEmpty()) continue
                val credit = 0.8 * rank[i] / node.outgoing.size
                for (edge in node.outgoing) next[edge.owner.file] += credit
            }
            rank = next
        }
        val files = nodes.mapIndexed { i, node ->
            checkRepoCancelled()
            val all = node.source.facts.symbols
            val symbols = if (node.hits.isEmpty()) all.take(RepoMapTool.MAX_SYMBOLS_PER_FILE) else
                all.sortedByDescending { it.name in node.hits }.take(RepoMapTool.MAX_SYMBOLS_PER_FILE)
            val path = node.source.path
            val tier = if (node.focus > 0) node.focus + 2 else node.adjacent
            val score = tier * 100.0 + 4 * kotlin.math.ln(1.0 + node.inbound) +
                3 * kotlin.math.ln(1.0 + rank[i]) + minOf(all.size, 12) * 0.15 - minOf(2.0, path.count { it == '/' } * 0.1)
            val edge = node.outgoing.maxByOrNull {
                val to = nodes[it.owner.file]
                to.focus * 2 + if (it.owner.symbol.name in to.hits) 1 else 0
            }
            val target = edge?.let {
                val def = it.owner.symbol
                "L${it.line} -> ${sources[it.owner.file].path}:L${def.lineNumber} (${def.name})"
            }
            RankedFile(path, java.util.Collections.unmodifiableList(symbols), score, node.inbound, node.example, target)
        }.sortedWith(compareByDescending<RankedFile> { it.score }.thenBy { it.relativePath })
        return RepoResult(java.util.Collections.unmodifiableList(files), parsed, limited)
    }
}
