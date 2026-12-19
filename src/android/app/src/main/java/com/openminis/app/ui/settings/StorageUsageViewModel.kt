package com.openminis.app.ui.settings

import android.content.Context
import android.os.SystemClock
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import com.openminis.app.data.db.ChatSessionEntity
import com.openminis.app.data.db.DatabaseMaintenance
import com.openminis.app.data.repository.ChatRepository
import com.openminis.app.data.session.SessionDeleter
import com.openminis.app.data.session.SessionStorage
import com.openminis.app.logging.AppLogger
import java.io.File
import java.lang.ref.WeakReference
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/** One row of the storage list: a ROOT session with its hidden children folded in. */
internal data class SessionStorageInfo(
    val id: String,
    val title: String?,
    val minisSize: Long,
    val mediaSize: Long,
    /** Hidden helper (child) sessions folded into this row. */
    val childCount: Int = 0,
) {
    val totalSize: Long get() = minisSize + mediaSize
}

/**
 * [T-android-storage-usage-cache] Pure bookkeeping for the cached session
 * list, kept apart from the ViewModel so the incremental rules are testable
 * without a device.
 *
 * The invariant every operation keeps: the list is sorted by total size,
 * largest first, and holds each root session at most once.
 */
internal object SessionStorageRows {

    /** Largest first; ties keep a stable order by id so rows do not jitter. */
    fun sorted(rows: Collection<SessionStorageInfo>): List<SessionStorageInfo> =
        rows.sortedWith(compareByDescending<SessionStorageInfo> { it.totalSize }.thenBy { it.id })

    /**
     * Apply fresh measurements for [measured] root ids. A value of null means
     * the session no longer exists (deleted), so its row goes; any other value
     * replaces the row. Rows not mentioned are left exactly as they were —
     * that is the whole point: nothing else is re-measured.
     */
    fun applyMeasurements(
        rows: List<SessionStorageInfo>,
        measured: Map<String, SessionStorageInfo?>,
    ): List<SessionStorageInfo> {
        if (measured.isEmpty()) return rows
        val byId = LinkedHashMap<String, SessionStorageInfo>()
        rows.forEach { byId[it.id] = it }
        for ((id, info) in measured) {
            if (info == null) byId.remove(id) else byId[id] = info
        }
        return sorted(byId.values)
    }

    fun total(rows: List<SessionStorageInfo>): Long = rows.sumOf { it.totalSize }

    /**
     * Measure only [rootIds]: each one's own files plus its hidden children's,
     * the same folding [aggregateSessionStorage] does for the full scan, so an
     * incremental value always equals what a full rescan would show.
     *
     * A root that is not in [sessions] (deleted) maps to null. A child id
     * passed by mistake is measured as the root it folds into, because the
     * list only ever shows roots.
     */
    fun measureRoots(
        rootIds: Collection<String>,
        sessions: List<ChatSessionEntity>,
        storage: SessionStorage,
        checkActive: () -> Unit = {},
    ): Map<String, SessionStorageInfo?> = measureRoots(rootIds, StorageSessionIndex(sessions), storage, checkActive)

    fun measureRoots(
        rootIds: Collection<String>,
        index: StorageSessionIndex,
        storage: SessionStorage,
        checkActive: () -> Unit = {},
    ): Map<String, SessionStorageInfo?> {
        val roots = rootIds.mapTo(linkedSetOf(), index::rootOf)
        val ids = roots.flatMapTo(HashSet()) { index.members[it].orEmpty() }
        val sizes = scanSessionDisk(storage, ids, includeOrphans = false, checkActive = checkActive)
        return roots.associateWith { if (it in index.members) index.row(it, sizes) else null }
    }
}

/** Storage measurements outlive detail navigation. Only completed snapshots can seed another visit. */
internal class StorageUsageViewModel(
    context: Context,
    private val repo: ChatRepository,
) : ViewModel() {

    private val appContext = context.applicationContext
    private val storage by lazy { SessionStorage(appContext.filesDir) }

    data class UiState(
        val usage: StorageUsageSnapshot = StorageUsageSnapshot(),
        val refreshingSessions: Boolean = false,
        val refreshingShell: Boolean = false,
        val retryAfter: Long? = null,
        val isClearingLogs: Boolean = false,
        val isOptimizing: Boolean = false,
        val searchQuery: String = "",
        val sortBySize: Boolean = true,
        val selecting: Boolean = false,
        val selectedIds: Set<String> = emptySet(),
        val batchBusy: Boolean = false,
    ) {
        val failed get() = retryAfter != null
        val rows get() = usage.sessions.rows
        val selectedSize get() = usage.sessions.selectedSize(selectedIds)
        val writing get() = isClearingLogs || isOptimizing || batchBusy
        val refreshing get() = refreshingSessions || refreshingShell
        val canManage get() = usage.sessions.measured && !refreshingSessions && !writing

        fun nextRefresh(now: Long, manual: Boolean = false): Refresh {
            if (refreshing || writing || selecting) return Refresh.Busy
            if (manual) return Refresh.All
            val wait = retryAfter?.let { it - now } ?: usage.remainingMs(now)
            return when {
                wait <= 0L -> Refresh.All
                usage.shellSize == null && !failed -> Refresh.Shell
                else -> Refresh.Wait(wait)
            }
        }
    }

    sealed interface Refresh {
        data object Busy : Refresh
        data object All : Refresh
        data object Shell : Refresh
        data class Wait(val ms: Long) : Refresh
    }

    /** Outcome of a batch or optimization action, shown once as a toast. */
    sealed interface BatchResult {
        data class Cleared(val sessions: Int, val freed: Long, val failedPaths: List<String>) : BatchResult
        data class Deleted(val sessions: Int, val freed: Long) : BatchResult
        data class Optimized(val dbReclaimed: Long, val orphanFreed: Long, val orphanDirsRemoved: Int) : BatchResult
    }

    // Accessed on Main, scoped by repository identity. Never retain an Activity or a database.
    private val _state = MutableStateFlow(UiState(
        usage = cached?.takeIf { cacheOwner?.get() === repo && it.remainingMs(now()) > 0L }
            ?: StorageUsageSnapshot(),
    ))
    val state: StateFlow<UiState> = _state.asStateFlow()
    private val _result = MutableStateFlow<BatchResult?>(null)
    val result: StateFlow<BatchResult?> = _result.asStateFlow()
    private val sessionMutex = Mutex()
    private var shellJob: Job? = null
    private var rootfsOpened = false
    private var pendingDetails = 0

    private fun now() = SystemClock.elapsedRealtime()
    private fun freeBytes() = DatabaseMaintenance.usableSpaceBytes(appContext.filesDir)

    /** Run only while the list is resumed. A visit, rotation or detail return cannot start a second scan. */
    suspend fun onListShown() {
        if (rootfsOpened) {
            rootfsOpened = false
            _state.update { it.copy(usage = it.usage.copy(shellSize = null)) }
        }
        while (true) {
            val st = state.value
            when (val next = st.nextRefresh(now())) {
                Refresh.Busy -> state.first { it !== st }
                Refresh.All -> refresh()
                Refresh.Shell -> refreshShell()
                is Refresh.Wait -> withTimeoutOrNull(next.ms) {
                    // A manual refresh, failure, or mutation may change the deadline.
                    state.first { it !== st }
                }
            }
        }
    }

    private fun invalidateCache() {
        if (cacheOwner?.get() === repo) cached = null
    }

    private fun cacheCompleted() {
        val st = state.value
        if (rootfsOpened || pendingDetails > 0 || st.failed || st.refreshing || st.writing) return
        if (!st.usage.complete || st.usage.measuredAt == null) return
        cacheOwner = WeakReference(repo)
        cached = st.usage
    }

    fun refresh() {
        if (state.value.nextRefresh(now(), manual = true) != Refresh.All) return
        invalidateCache()
        _state.update { it.copy(refreshingSessions = true, retryAfter = null) }
        refreshShell()
        viewModelScope.launch {
            try {
                sessionMutex.withLock { scanSessions() }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                reportFailure(e)
            } finally {
                _state.update { it.copy(refreshingSessions = false) }
                if (isActive) cacheCompleted()
            }
        }
    }

    private suspend fun scanSessions() {
        val started = now()
        val (db, free) = withContext(storageIo) { databaseSize(appContext) to freeBytes() }
        _state.update { it.copy(usage = it.usage.copy(dbSize = db, deviceFreeBytes = free)) }
        val index = withContext(storageIo) { StorageSessionIndex(repo.dao.listSessions()) }
        if (!state.value.usage.sessions.measured) {
            val pending = withContext(storageIo) { StorageSessionList(index.members.keys.map { index.row(it) }) }
            _state.update { it.copy(usage = it.usage.copy(sessions = pending)) }
        }
        val measured = withContext(storageIo) {
            val sizes = scanSessionDisk(storage, index.byId.keys, includeOrphans = true) { ensureActive() }
            val rows = SessionStorageRows.sorted(index.members.keys.map { index.row(it, sizes) })
            StorageSessionList(rows, true, sizes.orphanBytes, sizes.orphanCount)
        }
        _state.update { it.copy(usage = it.usage.copy(sessions = measured)) }
        val logs = withContext(storageIo) {
            AppLogger.info(TAG, "${measured.rows.size} roots in ${now() - started}ms")
            LogsAndCachesCleaner.size(appContext)
        }
        // Only a completed session pass advances the deadline. A shell-only refresh after
        // rootfs navigation or a detail measurement must not keep old rows fresh forever.
        _state.update { it.copy(usage = it.usage.copy(logsCachesSize = logs, measuredAt = now())) }
    }

    private fun refreshShell() {
        _state.update { it.copy(refreshingShell = true) }
        shellJob = viewModelScope.launch {
            try {
                val (size, free) = withContext(storageIo) {
                    scanShellSize(File(appContext.filesDir, "alpine-rootfs")) { ensureActive() } to freeBytes()
                }
                _state.update { it.copy(usage = it.usage.copy(shellSize = size, deviceFreeBytes = free)) }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                reportFailure(e)
            } finally {
                _state.update { it.copy(refreshingShell = false) }
                if (isActive) cacheCompleted()
            }
        }
    }

    private fun reportFailure(e: Exception) {
        viewModelScope.launch(storageIo) {
            AppLogger.warning(TAG, "Storage measurement or action failed: ${e.message}")
        }
        invalidateCache()
        _state.update { it.copy(retryAfter = now() + 30_000L, usage = it.usage.copy(measuredAt = null)) }
    }

    fun onRootfsOpened() {
        invalidateCache()
        rootfsOpened = true
        shellJob?.cancel()
    }

    /** Queue behind a running measurement so a late initial scan cannot undo a detail clear. */
    fun onSessionMeasured(sessionId: String, minisSize: Long, mediaSize: Long) {
        invalidateCache()
        pendingDetails++
        viewModelScope.launch {
            try {
                sessionMutex.withLock {
                    val rows = state.value.usage.sessions
                    val (next, free) = withContext(storageIo) {
                        rows.withDetail(sessionId, minisSize, mediaSize) to freeBytes()
                    }
                    _state.update { it.copy(usage = it.usage.copy(sessions = next, deviceFreeBytes = free)) }
                }
            } finally {
                pendingDetails--
                if (isActive) cacheCompleted()
            }
        }
    }

    /** Serialize mutations with session scans. A concurrent shell result only patches its own fields. */
    private fun mutate(busy: UiState, action: suspend () -> Unit) {
        if (!state.value.canManage) return
        invalidateCache()
        _state.value = busy
        viewModelScope.launch {
            try {
                sessionMutex.withLock { action() }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                reportFailure(e)
                _state.update { it.copy(selecting = false, selectedIds = emptySet()) }
            } finally {
                _state.update { it.copy(batchBusy = false, isClearingLogs = false, isOptimizing = false) }
                if (isActive) cacheCompleted()
            }
        }
    }

    fun clearLogsAndCaches() = mutate(state.value.copy(isClearingLogs = true)) {
        val (size, free) = withContext(storageIo) {
            LogsAndCachesCleaner.clear(appContext)
            LogsAndCachesCleaner.size(appContext) to freeBytes()
        }
        _state.update { it.copy(usage = it.usage.copy(logsCachesSize = size, deviceFreeBytes = free)) }
    }

    fun optimizeStorage() = mutate(state.value.copy(isOptimizing = true)) {
        val (db, sweep, remaining) = withContext(storageIo) {
            val ids = repo.dao.listSessions().mapTo(HashSet()) { it.id }
            val sweep = storage.sweepOrphanDiskEntries(ids)
            val compact = DatabaseMaintenance.compact(appContext)
            Triple(compact, sweep, storage.findOrphanDiskEntries(ids))
        }
        val current = state.value.usage.sessions
        val (next, free) = withContext(storageIo) {
            StorageSessionList(current.rows, true, remaining.totalBytes, remaining.dirCount) to freeBytes()
        }
        _state.update {
            it.copy(usage = it.usage.copy(dbSize = db.afterBytes, sessions = next, deviceFreeBytes = free))
        }
        _result.value = BatchResult.Optimized(db.reclaimedBytes, sweep.bytesFreed, sweep.dirsRemoved)
    }

    fun setSearchQuery(query: String) {
        _state.update { it.copy(searchQuery = query) }
    }

    fun toggleSortMode() {
        _state.update { it.copy(sortBySize = !it.sortBySize) }
    }

    // ─── Multi-select ──────────────────────────────────────────────────────

    fun startSelecting(initial: String? = null) {
        if (!state.value.canManage || (initial != null && initial !in state.value.usage.sessions.ids)) return
        _state.update { it.copy(selecting = true, selectedIds = setOfNotNull(initial)) }
    }

    fun stopSelecting() {
        if (state.value.batchBusy) return
        _state.update { it.copy(selecting = false, selectedIds = emptySet()) }
    }

    fun toggle(id: String) {
        if (state.value.batchBusy || id !in state.value.usage.sessions.ids) return
        _state.update { st ->
            st.copy(selectedIds = if (id in st.selectedIds) st.selectedIds - id else st.selectedIds + id)
        }
    }

    fun toggleSelectAll() {
        if (state.value.batchBusy) return
        _state.update { st ->
            val all = st.usage.sessions.ids
            st.copy(selectedIds = if (st.selectedIds.size == all.size) emptySet() else all)
        }
    }

    fun clearSelectedFiles() = runBatch(delete = false)

    fun deleteSelected() = runBatch(delete = true)

    private fun runBatch(delete: Boolean) {
        val ids = state.value.selectedIds
        if (ids.isEmpty()) return
        mutate(state.value.copy(batchBusy = true)) {
            val rows = state.value.usage.sessions
            val failed = mutableListOf<String>()
            val (next, db, free) = withContext(storageIo) {
                if (delete) {
                    ids.forEach { SessionDeleter.deleteTree(appContext, repo, it, "storage-multi") }
                }
                val index = StorageSessionIndex(repo.dao.listSessions())
                if (!delete) {
                    for (root in ids) {
                        for (id in index.members[root].orEmpty()) {
                            ensureActive()
                            failed += storage.deleteFilesDetailed(id).failedPaths
                        }
                    }
                }
                val measured = SessionStorageRows.measureRoots(ids, index, storage) { ensureActive() }
                Triple(rows.updated(measured), databaseSize(appContext), freeBytes())
            }
            val freed = (rows.totalSize - next.totalSize).coerceAtLeast(0L)
            _state.update {
                it.copy(
                    usage = it.usage.copy(sessions = next, dbSize = db, deviceFreeBytes = free),
                    selecting = false,
                    selectedIds = emptySet(),
                )
            }
            _result.value = if (delete) {
                BatchResult.Deleted(rows.rows.size - next.rows.size, freed)
            } else {
                BatchResult.Cleared(ids.size, freed, failed)
            }
        }
    }

    fun consumeResult() {
        _result.value = null
    }

    companion object {
        private var cacheOwner: WeakReference<ChatRepository>? = null
        private var cached: StorageUsageSnapshot? = null
        private const val TAG = "StorageUsage"

        fun factory(context: Context, repo: ChatRepository): ViewModelProvider.Factory =
            object : ViewModelProvider.Factory {
                @Suppress("UNCHECKED_CAST")
                override fun <T : ViewModel> create(modelClass: Class<T>): T =
                    StorageUsageViewModel(context.applicationContext, repo) as T
            }
    }
}

internal fun databaseSize(context: Context): Long =
    DatabaseMaintenance.measureDatabaseBytes(context.getDatabasePath(DatabaseMaintenance.DB_NAME))
