package com.openminis.app.data.memory

import com.openminis.app.core.MinisCore

/** A single process-wide corpus. Identity and exact String equality are checked before deltas. */
internal object MemoryPostings {
    private var owner: Any? = null
    private var contents: Array<String> = emptyArray()
    private var version = 0L
    private var unsupported = false

    @Synchronized fun rank(key: Any, docs: Array<String>, terms: Array<ByteArray>): DoubleArray? {
        val cost = docs.sumOf { it.length.toLong() }
        if (cost > 512 * 1024 || docs.size < 8) {
            clear()
            return MinisCore.scores(terms, Array(docs.size) { docs[it].toByteArray() })
        }
        val changes = IntArray(docs.size)
        var n = 0
        val reset = key !== owner || docs.size != contents.size
        for (i in docs.indices) if (reset || contents[i] != docs[i]) changes[n++] = i
        if (n == 0 && unsupported) return single(docs, terms)
        if (reset || unsupported) {
            version++
            n = docs.size
            for (i in docs.indices) changes[i] = i
        }
        val rows = changes.copyOf(n)
        var scores = MinisCore.postings(version, docs.size, rows, Array(n) { docs[rows[it]].toByteArray() }, terms)
        if (scores == null && n != docs.size) {
            scores = MinisCore.postings(++version, docs.size, IntArray(docs.size) { it },
                Array(docs.size) { docs[it].toByteArray() }, terms)
        }
        if (scores == null) MinisCore.clearIndex()
        unsupported = scores == null
        owner = key
        contents = docs
        return scores ?: single(docs, terms)
    }
    private fun single(docs: Array<String>, terms: Array<ByteArray>) =
        MinisCore.scores(terms, Array(docs.size) { docs[it].toByteArray() })
    @Synchronized fun clear() {
        contents = emptyArray()
        owner = null
        unsupported = false
        if (MinisCore.available) MinisCore.clearIndex()
    }
}
