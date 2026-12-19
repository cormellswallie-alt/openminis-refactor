package com.openminis.app.ui.settings

/** Immutable, already sorted by size. Keep a stable identity across unrelated UI changes. */
internal class StorageSessionList(
    val rows: List<SessionStorageInfo> = emptyList(),
    val measured: Boolean = false,
    val orphanSize: Long = 0L,
    val orphanDirCount: Int = 0,
) {
    val totalSize = SessionStorageRows.total(rows)
    private val byId = rows.associateBy { it.id }
    val ids: Set<String> get() = byId.keys

    fun selectedSize(selected: Set<String>): Long =
        if (selected === ids) totalSize else selected.sumOf { byId[it]?.totalSize ?: 0L }

    fun updated(changes: Map<String, SessionStorageInfo?>): StorageSessionList = StorageSessionList(
        SessionStorageRows.applyMeasurements(rows, changes), measured, orphanSize, orphanDirCount,
    )

    fun withDetail(id: String, minis: Long, media: Long): StorageSessionList {
        val row = byId[id] ?: return this
        if (row.minisSize == minis && row.mediaSize == media) return this
        return updated(mapOf(id to row.copy(minisSize = minis, mediaSize = media)))
    }

    private val byName by lazy {
        rows.sortedWith(compareBy<SessionStorageInfo, String>(String.CASE_INSENSITIVE_ORDER) { it.title ?: "Untitled" }
            .thenBy { it.id })
    }

    fun visible(query: String, sortBySize: Boolean): List<SessionStorageInfo> {
        val base = if (sortBySize) rows else byName
        val q = query.trim()
        return if (q.isEmpty()) base else base.filter {
            (it.title ?: "Untitled").contains(q, ignoreCase = true) || it.id.contains(q, ignoreCase = true)
        }
    }
}

/** Null means unmeasured. Partial updates never advance the last full measurement time. */
internal data class StorageUsageSnapshot(
    val sessions: StorageSessionList = StorageSessionList(),
    val dbSize: Long? = null,
    val logsCachesSize: Long? = null,
    val shellSize: Long? = null,
    val deviceFreeBytes: Long = 0L,
    val measuredAt: Long? = null,
) {
    val complete: Boolean get() = sessions.measured && dbSize != null && logsCachesSize != null && shellSize != null

    fun remainingMs(now: Long): Long {
        val time = measuredAt ?: return 0L
        val age = now - time
        return if (age in 0L until FRESH_MS) FRESH_MS - age else 0L
    }

    companion object {
        const val FRESH_MS = 120_000L
    }
}
