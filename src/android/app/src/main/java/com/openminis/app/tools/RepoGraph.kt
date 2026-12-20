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
    internal class Owner(val file: Int, val symbol: ExtractedSymbol)
    internal class Edge(val owner: Owner, val line: Int)
    private class Node(val source: RepoSource, val focus: Int, val hits: Set<String>) {
        var outgoing: List<Edge> = emptyList()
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

    /** Only immutable edges and base scores survive a request. Focus and examples are per query. */
    class Links internal constructor(
        internal val sources: List<RepoSource>, internal val edges: List<List<Edge>>,
        internal val capped: BooleanArray, internal val scores: DoubleArray, val relinked: Int,
    )

    fun link(sources: List<RepoSource>, previous: Links?): Links {
        val old = previous?.takeIf { it.sources.size == sources.size && sources.indices.all { i ->
            it.sources[i].path == sources[i].path
        } }
        val changed = HashSet<String>()
        var modified = 0
        if (old != null) {
            for ((i, source) in sources.withIndex()) {
                val before = old.sources[i].facts
                if (before === source.facts) continue
                modified++
                // Includes rows whose visibility, namespace, receiver or ambiguity changed.
                before.symbols.forEach { changed.add(it.name) }
                source.facts.symbols.forEach { changed.add(it.name) }
            }
            if (modified == 0) return Links(sources, old.edges, old.capped, old.scores, 0)
        }
        val owners = HashMap<String, MutableList<Owner>>()
        for ((i, source) in sources.withIndex()) {
            checkRepoCancelled()
            for (symbol in source.facts.symbols) {
                val list = owners.getOrPut(symbol.name) { ArrayList(1) }
                if (list.size <= MAX_OWNERS && list.lastOrNull()?.file != i) list.add(Owner(i, symbol))
            }
        }
        var relinked = 0
        val capped = BooleanArray(sources.size)
        val edges = sources.mapIndexed { i, source ->
            checkRepoCancelled()
            if (old != null && source.facts === old.sources[i].facts && source.facts.uses.none {
                    (it.imported?.substringAfterLast('.') ?: it.name) in changed
                }) {
                capped[i] = old.capped[i]
                return@mapIndexed old.edges[i]
            }
            relinked++
            val seen = HashSet<Owner>()
            val row = ArrayList<Edge>()
            for (use in source.facts.uses) {
                val owner = resolve(i, use, sources, owners) ?: continue
                if (!seen.add(owner)) continue
                if (row.size == MAX_EDGES) { capped[i] = true; break }
                row.add(Edge(owner, use.line))
            }
            row
        }
        // Exact row comparison also covers edits which move a definition without changing its graph.
        val sameGraph = old != null && edges.indices.all { i ->
            val a = old.edges[i]
            val b = edges[i]
            a === b || a.size == b.size && a.indices.all { j -> a[j].owner.file == b[j].owner.file }
        }
        return Links(sources, edges, capped, if (sameGraph) old!!.scores else propagate(edges), relinked)
    }

    private fun propagate(nodes: List<List<Edge>>): DoubleArray {
        // Damped propagation over distinct symbol edges. A fixed pass count and
        // insertion order keep ties stable across cold, warm and incremental runs.
        val native = if (com.openminis.app.core.MinisCore.available && nodes.isNotEmpty()) {
            val offsets = IntArray(nodes.size + 1)
            nodes.forEachIndexed { i, node -> offsets[i + 1] = offsets[i] + node.size }
            val dest = IntArray(offsets.last())
            var pos = 0
            for (node in nodes) for (edge in node) dest[pos++] = edge.owner.file
            com.openminis.app.core.MinisCore.rank(offsets, dest)
        } else null
        var rank = native ?: DoubleArray(nodes.size) { 1.0 }
        if (native == null) repeat(4) {
            checkRepoCancelled()
            val next = DoubleArray(nodes.size) { 0.2 }
            for ((i, node) in nodes.withIndex()) {
                if (node.isEmpty()) continue
                val credit = 0.8 * rank[i] / node.size
                for (edge in node) next[edge.owner.file] += credit
            }
            rank = next
        }
        return rank
    }

    fun rank(graph: Links, hints: List<String>, parsed: Int, partial: Boolean): RepoResult {
        val sources = graph.sources
        val nodes = sources.map { checkRepoCancelled(); node(it, hints) }
        val limited = partial || sources.any { it.facts.limited } || graph.capped.any { it }
        val rank = graph.scores
        for ((i, node) in nodes.withIndex()) {
            node.outgoing = graph.edges[i]
            for (edge in node.outgoing) {
                val owner = edge.owner
                val dest = nodes[owner.file]
                dest.inbound++
                val hit = owner.symbol.name in dest.hits
                if (dest.example == null || hit && !dest.exampleMatches) {
                    dest.exampleMatches = hit
                    dest.example = "<- ${node.source.path}:L${edge.line} (${owner.symbol.name})"
                }
                if (node.focus > 0) dest.adjacent = maxOf(dest.adjacent, 1)
                if (dest.focus > 0) node.adjacent = maxOf(node.adjacent, if (hit) 2 else 1)
            }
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
