package com.openminis.app.ui.settings

import com.openminis.app.R
import com.openminis.app.ui.components.MinisTextButton

import android.content.Context
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.RadioButtonUnchecked
import androidx.compose.material3.Surface
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.compose.ui.res.pluralStringResource
import com.openminis.app.ui.components.MinisAlertDialog
import android.text.format.Formatter
import android.widget.Toast
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.material.icons.filled.CleaningServices
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Search
import androidx.compose.material3.IconButton
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import androidx.compose.material.icons.filled.SwapVert
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.referentialEqualityPolicy
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.res.stringResource
import com.openminis.app.data.db.ChatDao
import com.openminis.app.data.db.ChatSessionEntity
import com.openminis.app.data.session.SessionStorage
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

/**
 * [T-android-child-session-delete-storage] Size every session, then fold
 * hidden child sessions onto their root parent. Rows are ROOTS only; a child's
 * bytes appear exactly once, under its parent — so the overview total and the
 * list agree, and the user never sees a `Helper · …` session as a separate
 * thing to manage. Pure (given the entity list + a storage) so it is testable.
 */
internal fun aggregateSessionStorage(
    sessions: List<ChatSessionEntity>,
    storage: SessionStorage,
): List<Triple<ChatSessionEntity, Long, Long>> {
    val index = StorageSessionIndex(sessions)
    val sizes = scanSessionDisk(storage, index.byId.keys, includeOrphans = false)
    return index.members.keys.map { root ->
        val row = index.row(root, sizes)
        Triple(index.byId.getValue(root), row.minisSize, row.mediaSize)
    }
}

/**
 * Settings › Storage. The destination owns the measurements across detail navigation.
 * Show titles while sizing files, and publish the overview categories independently.
 *
 * Multi-select (like a mail list): the "Select" action in the top bar, or a
 * long-press on a session row, enters it; rows then toggle on tap, the top
 * bar offers Cancel / Select All, and a bottom bar offers Clear Files and
 * Delete for the selection, each behind a confirmation.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun StorageManagementScreen(
    vm: StorageUsageViewModel,
    onBack: () -> Unit,
    onRootfsClick: () -> Unit,
    onSessionClick: (sessionId: String) -> Unit = {},
) {
    val context = LocalContext.current
    val state by vm.state.collectAsStateWithLifecycle()
    val result by vm.result.collectAsStateWithLifecycle()
    var showClearLogsDialog by remember { mutableStateOf(false) }
    var showBatchClearDialog by remember { mutableStateOf(false) }
    var showBatchDeleteDialog by remember { mutableStateOf(false) }

    val lifecycle = LocalLifecycleOwner.current.lifecycle
    LaunchedEffect(vm, lifecycle) {
        lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) { vm.onListShown() }
    }

    val usage = state.usage
    val sessions = usage.sessions
    val query = state.searchQuery
    val bySize = state.sortBySize
    // Default ordering is already materialized. Keep search/sort out of composition, including
    // selection changes. Do not leave deleted rows clickable while a new snapshot is filtered.
    var filtered by remember(sessions) {
        mutableStateOf(emptyList<SessionStorageInfo>(), referentialEqualityPolicy())
    }
    val useDefault = query.isBlank() && bySize
    LaunchedEffect(sessions, query, bySize) {
        if (!useDefault) filtered = withContext(Dispatchers.Default) { sessions.visible(query, bySize) }
    }
    val visibleRows = if (useDefault) sessions.rows else filtered
    fun sizeLabel(bytes: Long?): String = bytes?.let { Formatter.formatFileSize(context, it) } ?: "…"

    // System back leaves selection first, like the home list.
    BackHandler(enabled = state.selecting) { vm.stopSelecting() }

    LaunchedEffect(result) {
        val r = result ?: return@LaunchedEffect
        val res = context.resources
        val message = when (r) {
            is StorageUsageViewModel.BatchResult.Cleared -> {
                val base = res.getQuantityString(
                    R.plurals.storage_batch_clear_result, r.sessions, r.sessions,
                    Formatter.formatFileSize(context, r.freed),
                )
                if (r.failedPaths.isEmpty()) base
                else base + "\n" + context.getString(
                    R.string.storage_clear_partial_failure, r.failedPaths.size, r.failedPaths.first(),
                )
            }
            is StorageUsageViewModel.BatchResult.Deleted -> res.getQuantityString(
                R.plurals.storage_batch_delete_result, r.sessions, r.sessions,
                Formatter.formatFileSize(context, r.freed),
            )
            is StorageUsageViewModel.BatchResult.Optimized -> context.getString(
                R.string.storage_optimize_result,
                Formatter.formatFileSize(context, r.dbReclaimed + r.orphanFreed),
                r.orphanDirsRemoved,
            )
        }
        Toast.makeText(context, message, Toast.LENGTH_LONG).show()
        vm.consumeResult()
    }

    val allSelected = state.rows.isNotEmpty() && state.selectedIds.size == state.rows.size

    SettingsScaffold(
        title = when {
            !state.selecting -> stringResource(R.string.storage_title)
            state.selectedIds.isEmpty() -> stringResource(R.string.sessionlist_select_title)
            else -> stringResource(R.string.sessionlist_n_selected, state.selectedIds.size)
        },
        onBack = onBack,
        navigation = if (state.selecting) {
            { MinisTextButton(onClick = { vm.stopSelecting() }) { Text(stringResource(R.string.cancel)) } }
        } else null,
        actions = {
            if (state.selecting) {
                MinisTextButton(onClick = { vm.toggleSelectAll() }) {
                    Text(
                        stringResource(
                            if (allSelected) R.string.sessionlist_deselect_all else R.string.sessionlist_select_all,
                        ),
                    )
                }
            } else {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    if (state.refreshing) {
                        com.openminis.app.ui.theme.ExpressiveLoadingIndicator(modifier = Modifier.size(20.dp))
                    } else {
                        IconButton(onClick = vm::refresh, enabled = !state.writing) {
                            Icon(Icons.Default.Refresh, contentDescription = stringResource(R.string.browser_reload))
                        }
                    }
                    if (state.canManage && state.rows.isNotEmpty()) {
                        MinisTextButton(onClick = { vm.startSelecting() }) {
                            Text(stringResource(R.string.sessionlist_select_action))
                        }
                    }
                }
            }
        },
        bottomBar = if (state.selecting) {
            {
                StorageSelectionBar(
                    busy = state.batchBusy,
                    hasSelection = state.selectedIds.isNotEmpty(),
                    canClear = state.selectedSize > 0,
                    onClear = { showBatchClearDialog = true },
                    onDelete = { showBatchDeleteDialog = true },
                )
            }
        } else null,
        // [T-android-storage-usage-cache] The session list can hold thousands
        // of rows (2382 on the test device). As children of the scaffold's
        // scrolling Column they were ALL composed at once: one 7 s frame
        // (Choreographer skipped 418 frames) every time the list appeared,
        // including on the way back from a detail page. A LazyColumn composes
        // only what is on screen, and keyed items make a re-sort a move.
        scrollable = false,
    ) {
        LazyColumn(modifier = Modifier.fillMaxSize()) {
            item(key = "overview") {
                SettingsSection(header = stringResource(R.string.storage_section_overview)) {
                    StorageBreakdownBarCard(usage)
                    if (state.failed && !state.refreshing) {
                        MinisTextButton(onClick = vm::refresh, enabled = !state.writing && !state.selecting) {
                            Text(stringResource(R.string.overlay_completion_failed) + " · " + stringResource(R.string.chat_longpress_retry))
                        }
                    }
                    StorageOverviewRow(
                        color = MaterialTheme.colorScheme.secondary,
                        label = stringResource(R.string.storage_overview_shell),
                        value = sizeLabel(usage.shellSize),
                        onClick = {
                            vm.onRootfsOpened()
                            onRootfsClick()
                        },
                        showDivider = true,
                    )
                    StorageOverviewRow(
                        color = MaterialTheme.colorScheme.primary,
                        label = stringResource(R.string.storage_overview_database),
                        value = sizeLabel(usage.dbSize),
                        showDivider = true,
                    )
                    StorageOverviewRow(
                        color = MaterialTheme.colorScheme.tertiary,
                        label = stringResource(R.string.storage_overview_sessions),
                        value = sizeLabel(if (sessions.measured) sessions.totalSize else null),
                        showDivider = true,
                    )
                    if (sessions.orphanSize > 0L || sessions.orphanDirCount > 0) {
                        StorageOverviewRow(
                            color = Color(0xFF8B5CF6),
                            label = stringResource(R.string.storage_overview_orphans, sessions.orphanDirCount),
                            value = Formatter.formatFileSize(context, sessions.orphanSize),
                            showDivider = true,
                        )
                    }
                    StorageOverviewRow(
                        color = Color(0xFFD97706),
                        label = stringResource(R.string.storage_overview_logs_caches),
                        value = sizeLabel(usage.logsCachesSize),
                        showDivider = false,
                    )
                }

            }
            item(key = "optimize") {
                SettingsSection(footer = stringResource(R.string.storage_optimize_footer)) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable(enabled = state.canManage && !state.selecting) { vm.optimizeStorage() }
                            .padding(horizontal = 16.dp, vertical = 12.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        if (state.isOptimizing) {
                            com.openminis.app.ui.theme.ExpressiveLoadingIndicator(modifier = Modifier.size(18.dp))
                            Spacer(Modifier.width(10.dp))
                            Text(
                                stringResource(R.string.storage_optimizing_status),
                                style = MaterialTheme.typography.bodyLarge,
                                color = MaterialTheme.colorScheme.primary,
                            )
                        } else {
                            Icon(
                                Icons.Default.CleaningServices,
                                contentDescription = null,
                                tint = MaterialTheme.colorScheme.primary,
                                modifier = Modifier.size(20.dp),
                            )
                            Spacer(Modifier.width(10.dp))
                            Text(
                                stringResource(R.string.storage_optimize_button),
                                style = MaterialTheme.typography.bodyLarge,
                                color = MaterialTheme.colorScheme.primary,
                                modifier = Modifier.weight(1f),
                            )
                        }
                    }
                }
            }
            item(key = "logs") {
                // [T-storage-clear-logs-caches]
                SettingsSection(footer = stringResource(R.string.storage_clear_logs_caches_footer)) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable(enabled = state.canManage && !state.selecting) { showClearLogsDialog = true }
                            .padding(horizontal = 16.dp, vertical = 12.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        if (state.isClearingLogs) {
                            com.openminis.app.ui.theme.ExpressiveLoadingIndicator(modifier = Modifier.size(18.dp))
                            Spacer(Modifier.width(10.dp))
                            Text(
                                stringResource(R.string.storage_clearing_status),
                                style = MaterialTheme.typography.bodyLarge,
                                color = MaterialTheme.colorScheme.error,
                            )
                        } else {
                            Text(
                                stringResource(R.string.storage_clear_logs_caches_button),
                                style = MaterialTheme.typography.bodyLarge,
                                color = MaterialTheme.colorScheme.error,
                                modifier = Modifier.weight(1f),
                            )
                        }
                    }
                }

            }
            item(key = "sessions-header") {
                SettingsSection(header = stringResource(R.string.storage_section_sessions)) {
                    when {
                        state.rows.isEmpty() && !sessions.measured && state.failed -> Unit
                        state.rows.isEmpty() && !sessions.measured -> Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(16.dp),
                            horizontalArrangement = Arrangement.Center,
                        ) {
                            com.openminis.app.ui.theme.ExpressiveLoadingIndicator(modifier = Modifier.size(22.dp))
                        }
                        state.rows.isEmpty() -> Text(
                            stringResource(R.string.storage_no_sessions),
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            style = MaterialTheme.typography.bodyMedium,
                            modifier = Modifier.padding(16.dp),
                        )
                        else -> StorageSessionSearchBar(
                            query = state.searchQuery,
                            onQueryChange = vm::setSearchQuery,
                            sortBySize = state.sortBySize,
                            onToggleSort = vm::toggleSortMode,
                        )
                    }
                }
            }
            if (visibleRows.isNotEmpty()) {
                itemsIndexed(visibleRows, key = { _, row -> "session-${row.id}" }) { index, session ->
                    val last = visibleRows.size - 1
                    val shape = RoundedCornerShape(
                        topStart = if (index == 0) 14.dp else 0.dp,
                        topEnd = if (index == 0) 14.dp else 0.dp,
                        bottomStart = if (index == last) 14.dp else 0.dp,
                        bottomEnd = if (index == last) 14.dp else 0.dp,
                    )
                    Box(
                        modifier = Modifier
                            .animateItem()
                            .padding(horizontal = 16.dp)
                            .clip(shape)
                            .background(MaterialTheme.colorScheme.surfaceContainerLow),
                    ) {
                        val subtitleParts = buildList {
                            if (session.minisSize > 0L) {
                                add(
                                    stringResource(
                                        R.string.storage_row_files_part,
                                        Formatter.formatFileSize(context, session.minisSize),
                                    ),
                                )
                            }
                            if (session.mediaSize > 0L) {
                                add(
                                    stringResource(
                                        R.string.storage_row_media_part,
                                        Formatter.formatFileSize(context, session.mediaSize),
                                    ),
                                )
                            }
                            if (session.childCount > 0) {
                                add(stringResource(R.string.storage_row_subagents_part, session.childCount))
                            }
                        }
                        StorageSessionRow(
                            title = session.title ?: "Untitled",
                            subtitle = subtitleParts.joinToString(" · ").takeIf { it.isNotEmpty() },
                            size = sizeLabel(if (sessions.measured) session.totalSize else null),
                            selecting = state.selecting,
                            selected = session.id in state.selectedIds,
                            onClick = {
                                if (state.selecting) vm.toggle(session.id) else if (!state.writing) onSessionClick(session.id)
                            },
                            onLongClick = {
                                if (state.selecting) vm.toggle(session.id) else vm.startSelecting(session.id)
                            },
                            showDivider = index < last,
                        )
                    }
                }
            }
            item(key = "bottom") { Spacer(Modifier.height(24.dp)) }
        }
    }

    if (showClearLogsDialog) {
        AlertDialog(
            shape = androidx.compose.foundation.shape.RoundedCornerShape(androidx.compose.ui.unit.Dp(28f)),
            containerColor = androidx.compose.material3.MaterialTheme.colorScheme.surfaceContainerHigh,
            onDismissRequest = { showClearLogsDialog = false },
            title = { Text(stringResource(R.string.storage_clear_logs_caches_confirm_title)) },
            text = { Text(stringResource(R.string.storage_clear_logs_caches_confirm_message)) },
            confirmButton = {
                MinisTextButton(onClick = {
                    showClearLogsDialog = false
                    // Only logs & caches change, so only they are re-measured.
                    vm.clearLogsAndCaches()
                }) { Text(stringResource(R.string.storage_clear_logs_caches_confirm)) }
            },
            dismissButton = {
                MinisTextButton(onClick = { showClearLogsDialog = false }) {
                    Text(stringResource(R.string.common_cancel))
                }
            },
        )
    }

    if (showBatchClearDialog) {
        val n = state.selectedIds.size
        val size = Formatter.formatFileSize(context, state.selectedSize)
        MinisAlertDialog(
            onDismissRequest = { showBatchClearDialog = false },
            title = pluralStringResource(R.plurals.storage_batch_clear_title, n, n),
            text = stringResource(R.string.storage_batch_clear_message, size),
            confirmText = stringResource(R.string.storage_clear_confirm_button, size),
            isDestructive = true,
            onConfirm = {
                showBatchClearDialog = false
                vm.clearSelectedFiles()
            },
        )
    }

    if (showBatchDeleteDialog) {
        val n = state.selectedIds.size
        MinisAlertDialog(
            onDismissRequest = { showBatchDeleteDialog = false },
            title = stringResource(R.string.sessionlist_delete_n_title, n),
            text = stringResource(
                R.string.storage_batch_delete_message,
                Formatter.formatFileSize(context, state.selectedSize),
            ),
            confirmText = stringResource(R.string.delete),
            isDestructive = true,
            onConfirm = {
                showBatchDeleteDialog = false
                vm.deleteSelected()
            },
        )
    }
}

/**
 * A session row in the storage list. Outside selection it is the usual value
 * row with a chevron; in selection a leading check mark shows the state and
 * the chevron goes, since tapping toggles instead of navigating.
 */
@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun StorageSessionRow(
    title: String,
    subtitle: String? = null,
    size: String,
    selecting: Boolean,
    selected: Boolean,
    onClick: () -> Unit,
    onLongClick: () -> Unit,
    showDivider: Boolean,
) {
    Column {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(min = 56.dp)
                .combinedClickable(onClick = onClick, onLongClick = onLongClick)
                .padding(horizontal = 16.dp, vertical = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            if (selecting) {
                Icon(
                    if (selected) Icons.Default.CheckCircle else Icons.Default.RadioButtonUnchecked,
                    contentDescription = null,
                    tint = if (selected) MaterialTheme.colorScheme.primary
                    else MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.5f),
                    modifier = Modifier.size(22.dp),
                )
                Spacer(Modifier.width(12.dp))
            }
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    title,
                    style = MaterialTheme.typography.bodyLarge,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                if (subtitle != null) {
                    Text(
                        subtitle,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
            Spacer(Modifier.width(8.dp))
            Text(
                size,
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
            )
            if (!selecting) {
                Spacer(Modifier.width(4.dp))
                Icon(
                    Icons.AutoMirrored.Filled.KeyboardArrowRight,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.5f),
                    modifier = Modifier.size(20.dp),
                )
            }
        }
        if (showDivider) {
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(start = if (selecting) 50.dp else 16.dp)
                    .height(1.dp)
                    .background(MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f)),
            )
        }
    }
}

/** Bottom bar of the selection mode: Clear Files and Delete for the selection. */
@Composable
private fun StorageSelectionBar(
    busy: Boolean,
    hasSelection: Boolean,
    canClear: Boolean,
    onClear: () -> Unit,
    onDelete: () -> Unit,
) {
    Surface(color = MaterialTheme.colorScheme.surfaceContainer, tonalElevation = 3.dp) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .navigationBarsPadding()
                .padding(horizontal = 8.dp, vertical = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            if (busy) {
                Row(
                    modifier = Modifier.weight(1f).padding(12.dp),
                    horizontalArrangement = Arrangement.Center,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    com.openminis.app.ui.theme.ExpressiveLoadingIndicator(modifier = Modifier.size(18.dp))
                    Spacer(Modifier.width(10.dp))
                    Text(stringResource(R.string.storage_clearing_status))
                }
            } else {
                MinisTextButton(
                    onClick = onClear,
                    enabled = hasSelection && canClear,
                    modifier = Modifier.weight(1f),
                ) {
                    Text(
                        stringResource(R.string.storage_batch_clear_button),
                        color = if (hasSelection && canClear) MaterialTheme.colorScheme.error
                        else MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.4f),
                    )
                }
                MinisTextButton(
                    onClick = onDelete,
                    enabled = hasSelection,
                    modifier = Modifier.weight(1f),
                ) {
                    Text(
                        stringResource(R.string.delete),
                        color = if (hasSelection) MaterialTheme.colorScheme.error
                        else MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.4f),
                    )
                }
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SessionStorageDetailScreen(
    sessionId: String,
    chatDao: ChatDao,
    onBack: () -> Unit,
    onBrowseFiles: (rootPath: String) -> Unit = {},
    // [T-android-storage-usage-cache] Every measurement this page makes is
    // also the list row's value; handing it back keeps the list current
    // (after a clear, or files deleted in the browser) with no second scan.
    onMeasured: (sessionId: String, minisSize: Long, mediaSize: Long) -> Unit = { _, _, _ -> },
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()

    var session by remember(sessionId) { mutableStateOf<SessionStorageInfo?>(null) }
    var isClearing by remember(sessionId) { mutableStateOf(false) }
    var showClearDialog by remember(sessionId) { mutableStateOf(false) }
    var failedLoad by remember(sessionId) { mutableStateOf(false) }
    var attempt by remember(sessionId) { mutableStateOf(0) }
    var memberIds by remember(sessionId) { mutableStateOf(emptyList<String>()) }

    LaunchedEffect(sessionId, chatDao, attempt) {
        failedLoad = false
        try {
            val (members, row) = withContext(storageIo) {
                val index = StorageSessionIndex(chatDao.listSessions())
                val members = index.members[sessionId].orEmpty()
                val sizes = scanSessionDisk(SessionStorage(context.filesDir), members.toSet(), false) { ensureActive() }
                members to if (members.isEmpty()) null else index.row(sessionId, sizes)
            }
            memberIds = members
            session = row
            if (row != null) onMeasured(sessionId, row.minisSize, row.mediaSize) else failedLoad = true
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            failedLoad = true
        }
    }

    val minisSize = session?.minisSize ?: 0L
    val mediaSize = session?.mediaSize ?: 0L
    val totalSize = minisSize + mediaSize
    val hasFiles = totalSize > 0

    SettingsScaffold(title = session?.title ?: "Session", onBack = onBack) {
        if (failedLoad) {
            MinisTextButton(onClick = { attempt++ }) { Text(stringResource(R.string.chat_longpress_retry)) }
            return@SettingsScaffold
        }
        if (session == null) {
            com.openminis.app.ui.theme.ExpressiveLoadingIndicator(modifier = Modifier.size(22.dp))
            return@SettingsScaffold
        }
        SettingsSection(header = stringResource(R.string.storage_section_minis_files)) {
            if (minisSize > 0) {
                SettingsValueRow(
                    title = stringResource(R.string.storage_browse_files),
                    value = Formatter.formatFileSize(context, minisSize),
                    onClick = {
                        if (!isClearing) scope.launch {
                            val path = withContext(storageIo) {
                                SessionStorage(context.filesDir).sessionDir(sessionId).absolutePath
                            }
                            onBrowseFiles(path)
                        }
                    },
                    valueColor = MaterialTheme.colorScheme.onSurfaceVariant,
                    showDivider = false,
                )
            } else {
                Text(
                    stringResource(R.string.storage_no_minis_files),
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    style = MaterialTheme.typography.bodyMedium,
                    modifier = Modifier.padding(16.dp),
                )
            }
        }

        SettingsSection(header = stringResource(R.string.storage_section_media)) {
            if (mediaSize > 0) {
                SettingsValueRow(
                    title = "Media",
                    value = Formatter.formatFileSize(context, mediaSize),
                    showDivider = false,
                )
            } else {
                Text(
                    stringResource(R.string.storage_no_media_files),
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    style = MaterialTheme.typography.bodyMedium,
                    modifier = Modifier.padding(16.dp),
                )
            }
        }

        SettingsSection(
            footer = stringResource(R.string.storage_clear_session_footer),
        ) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clickable(enabled = hasFiles && !isClearing) { showClearDialog = true }
                    .padding(horizontal = 16.dp, vertical = 12.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                if (isClearing) {
                    com.openminis.app.ui.theme.ExpressiveLoadingIndicator(modifier = Modifier.size(18.dp))
                    Spacer(Modifier.width(10.dp))
                    Text(
                        stringResource(R.string.storage_clearing_status),
                        style = MaterialTheme.typography.bodyLarge,
                        color = MaterialTheme.colorScheme.error,
                    )
                } else {
                    Text(
                        stringResource(R.string.storage_clear_session_button),
                        style = MaterialTheme.typography.bodyLarge,
                        color = if (hasFiles) MaterialTheme.colorScheme.error
                        else MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.4f),
                        modifier = Modifier.weight(1f),
                    )
                    if (hasFiles) {
                        Text(
                            Formatter.formatFileSize(context, totalSize),
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
            }
        }

        Spacer(Modifier.height(24.dp))
    }

    if (showClearDialog) {
        AlertDialog(
            shape = androidx.compose.foundation.shape.RoundedCornerShape(androidx.compose.ui.unit.Dp(28f)),
            containerColor = androidx.compose.material3.MaterialTheme.colorScheme.surfaceContainerHigh,
            onDismissRequest = { showClearDialog = false },
            title = { Text(stringResource(R.string.storage_clear_confirm_title)) },
            text = {
                Text("This will delete ${Formatter.formatFileSize(context, totalSize)} of files. This action cannot be undone.")
            },
            confirmButton = {
                MinisTextButton(onClick = {
                    showClearDialog = false
                    isClearing = true
                    scope.launch {
                        // [T-android-storage-delete-feedback] openminis/openminis#375:
                        // this used to discard the result and zero the sizes
                        // unconditionally, so a delete that removed nothing
                        // still looked like it worked. Report what survived,
                        // and re-measure rather than assuming zero.
                        val failed = try {
                            val (failures, remaining) = withContext(storageIo) {
                                val storage = SessionStorage(context.filesDir)
                                val failures = memberIds.flatMap { storage.deleteFilesDetailed(it).failedPaths }
                                val sizes = scanSessionDisk(storage, memberIds.toSet(), false) { ensureActive() }
                                failures to (sizes.workspaces.values.sum() to sizes.media.values.sum())
                            }
                            session = session?.copy(minisSize = remaining.first, mediaSize = remaining.second)
                            onMeasured(sessionId, remaining.first, remaining.second)
                            failures
                        } catch (e: CancellationException) {
                            throw e
                        } catch (_: Exception) {
                            failedLoad = true
                            return@launch
                        } finally {
                            isClearing = false
                        }
                        if (failed.isNotEmpty()) {
                            Toast.makeText(
                                context,
                                context.getString(
                                    R.string.storage_clear_partial_failure,
                                    failed.size,
                                    failed.first(),
                                ),
                                Toast.LENGTH_LONG,
                            ).show()
                        }
                    }
                }) {
                    Text(
                        "Clear ${Formatter.formatFileSize(context, totalSize)}",
                        color = MaterialTheme.colorScheme.error,
                    )
                }
            },
            dismissButton = {
                MinisTextButton(onClick = { showClearDialog = false }) { Text(stringResource(R.string.common_cancel)) }
            },
        )
    }
}

@Composable
private fun StorageBreakdownBarCard(usage: StorageUsageSnapshot) {
    val shellSize = usage.shellSize ?: 0L
    val dbSize = usage.dbSize ?: 0L
    val logsSize = usage.logsCachesSize ?: 0L
    val sessionsSize = usage.sessions.totalSize
    val orphanSize = usage.sessions.orphanSize
    val deviceFreeBytes = usage.deviceFreeBytes
    val context = LocalContext.current
    val total = (shellSize + dbSize + sessionsSize + logsSize + orphanSize).coerceAtLeast(1L)
    val segments = listOf(
        MaterialTheme.colorScheme.secondary to shellSize,
        MaterialTheme.colorScheme.primary to dbSize,
        MaterialTheme.colorScheme.tertiary to sessionsSize,
        Color(0xFF8B5CF6) to orphanSize,
        Color(0xFFD97706) to logsSize,
    ).filter { it.second > 0L }

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 12.dp),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = stringResource(
                    R.string.storage_total_used_label,
                    if (usage.complete) {
                        Formatter.formatFileSize(context, shellSize + dbSize + sessionsSize + logsSize + orphanSize)
                    } else "…",
                ),
                style = MaterialTheme.typography.titleSmall,
                color = MaterialTheme.colorScheme.onSurface,
                modifier = Modifier.weight(1f),
            )
            if (deviceFreeBytes > 0L) {
                Text(
                    text = stringResource(
                        R.string.storage_device_free_label,
                        Formatter.formatFileSize(context, deviceFreeBytes),
                    ),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
        Spacer(Modifier.height(8.dp))
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .height(10.dp)
                .clip(CircleShape)
                .background(MaterialTheme.colorScheme.surfaceContainerHighest),
            horizontalArrangement = Arrangement.spacedBy(2.dp),
        ) {
            if (usage.complete) for ((color, bytes) in segments) {
                val frac = (bytes.toFloat() / total.toFloat()).coerceAtLeast(0.03f)
                Box(
                    modifier = Modifier
                        .weight(frac)
                        .height(10.dp)
                        .background(color),
                )
            }
        }
    }
    Box(
        modifier = Modifier
            .fillMaxWidth()
            .padding(start = 16.dp)
            .height(1.dp)
            .background(MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f)),
    )
}

@Composable
private fun StorageSessionSearchBar(
    query: String,
    onQueryChange: (String) -> Unit,
    sortBySize: Boolean,
    onToggleSort: () -> Unit,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 12.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(
            Icons.Default.Search,
            contentDescription = null,
            tint = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.size(18.dp),
        )
        Spacer(Modifier.width(8.dp))
        com.openminis.app.ui.components.SectionTextField(
            value = query,
            onValueChange = onQueryChange,
            placeholder = stringResource(R.string.storage_search_sessions_placeholder),
            singleLine = true,
            modifier = Modifier.weight(1f),
            trailingIcon = if (query.isNotEmpty()) {
                {
                    androidx.compose.material3.IconButton(shapes = androidx.compose.material3.IconButtonDefaults.shapes(), onClick = { onQueryChange("") }) {
                        Icon(
                            Icons.Default.Close,
                            contentDescription = stringResource(R.string.common_clear),
                            modifier = Modifier.size(16.dp),
                        )
                    }
                }
            } else null,
        )
        Spacer(Modifier.width(6.dp))
        androidx.compose.material3.TextButton(shapes = androidx.compose.material3.ButtonDefaults.shapes(), onClick = onToggleSort) {
            Icon(
                Icons.Default.SwapVert,
                contentDescription = null,
                modifier = Modifier.size(16.dp),
            )
            Spacer(Modifier.width(4.dp))
            Text(
                text = stringResource(
                    if (sortBySize) R.string.storage_sort_by_size else R.string.storage_sort_by_name,
                ),
                style = MaterialTheme.typography.labelMedium,
            )
        }
    }
}

@Composable
private fun StorageOverviewRow(
    color: Color,
    label: String,
    value: String,
    onClick: (() -> Unit)? = null,
    showDivider: Boolean,
) {
    Column {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .then(if (onClick != null) Modifier.clickable(onClick = onClick) else Modifier)
                .padding(horizontal = 16.dp, vertical = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Box(
                modifier = Modifier
                    .size(21.dp)
                    .clip(CircleShape)
                    .background(color),
            )
            Spacer(Modifier.width(12.dp))
            Text(label, style = MaterialTheme.typography.bodyLarge, modifier = Modifier.weight(1f))
            Text(value, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
            if (onClick != null) {
                Spacer(Modifier.width(4.dp))
                Icon(
                    Icons.AutoMirrored.Filled.KeyboardArrowRight,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.5f),
                    modifier = Modifier.size(20.dp),
                )
            }
        }
        if (showDivider) {
            val divider = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f)
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(start = 16.dp)
                    .height(1.dp)
                    .background(divider),
            )
        }
    }
}

private fun directorySize(dir: File): Long = SessionStorage.directorySize(dir)

/**
 * [T-storage-clear-logs-caches] What "Logs & Caches" counts and clears.
 *
 * NOT all of cacheDir: this app keeps live state there that must survive —
 * `proot-tmp` (the running shell's /tmp), `pasted_text` (unsent drafts),
 * `share_inbound`, restore/import work dirs, the rootfs backup, rclone config.
 * So the set is an allowlist:
 *   * every log file (daily, crash, exit-info) via AppLogger.clearLogs(),
 *     which also drops the open writer so logging continues;
 *   * regenerable caches, refetched on demand (model lists, models.dev);
 *   * outbound share/export scratch, only entries untouched for an hour, so a
 *     share another app is still reading is not pulled out from under it.
 * The size shown is exactly what clear() removes.
 */
internal object LogsAndCachesCleaner {
    private val REGENERABLE = listOf("models-cache", "models-dev-cache")
    private val TRANSIENT = listOf("share", "shared", "export-staging", "large-messages")
    private const val TRANSIENT_MIN_AGE_MS = 60 * 60 * 1000L

    private fun transientEntries(cacheDir: File, now: Long): List<File> {
        val cutoff = now - TRANSIENT_MIN_AGE_MS
        return TRANSIENT.flatMap { name ->
            File(cacheDir, name).listFiles()?.filter { it.lastModified() < cutoff } ?: emptyList()
        }
    }

    /** Clearable cache bytes under [cacheDir] (logs excluded). */
    fun cachesSize(cacheDir: File, now: Long = System.currentTimeMillis()): Long =
        REGENERABLE.sumOf { directorySize(File(cacheDir, it)) } +
            transientEntries(cacheDir, now).sumOf { if (it.isDirectory) directorySize(it) else it.length() }

    /** Delete the clearable caches under [cacheDir] (logs excluded). */
    fun clearCaches(cacheDir: File, now: Long = System.currentTimeMillis()) {
        REGENERABLE.forEach { File(cacheDir, it).deleteRecursively() }
        transientEntries(cacheDir, now).forEach { it.deleteRecursively() }
    }

    fun size(context: Context): Long =
        com.openminis.app.logging.AppLogger.totalSize() + cachesSize(context.cacheDir)

    fun clear(context: Context) {
        com.openminis.app.logging.AppLogger.clearLogs()
        clearCaches(context.cacheDir)
    }
}
