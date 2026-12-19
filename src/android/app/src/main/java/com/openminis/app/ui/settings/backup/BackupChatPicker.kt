package com.openminis.app.ui.settings.backup

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.toggleable
import androidx.compose.material3.Checkbox
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.openminis.app.R
import com.openminis.app.ui.components.MinisTextButton
import com.openminis.app.ui.settings.SettingsRow
import kotlinx.coroutines.CancellationException

internal data class BackupChatOption(
    val id: String,
    val title: String,
    val preview: String,
    val group: String?,
    val updatedAt: Long,
) {
    fun matches(query: String): Boolean = query.isEmpty() || title.contains(query, ignoreCase = true) ||
        preview.contains(query, ignoreCase = true) || group?.contains(query, ignoreCase = true) == true ||
        id.contains(query, ignoreCase = true)
}

/** null is the explicit All option. Removing the last chat leaves an invalid empty draft. */
internal fun updateChatDraft(ids: Set<String>?, id: String, checked: Boolean): Set<String> =
    if (checked) ids.orEmpty() + id else ids.orEmpty() - id

@Composable
internal fun BackupChatScopeRow(vm: BackupViewModel, enabled: Boolean) {
    val ids by vm.selectedSessionIds.collectAsStateWithLifecycle()
    var open by remember { mutableStateOf(false) }
    val summary = ids?.let { stringResource(R.string.backup_selected_chats, it.size) }
        ?: stringResource(R.string.backup_all_chats)
    SettingsRow(
        title = stringResource(R.string.backup_choose_chats),
        subtitle = summary,
        onClick = if (enabled) ({ open = true }) else null,
    )
    if (open && enabled) {
        BackupChatPicker(
            vm, ids, onDismiss = { open = false },
            onApply = { vm.selectChats(it); open = false },
        )
    }
}

@Composable
private fun BackupChatPicker(
    vm: BackupViewModel,
    initial: Set<String>?,
    onDismiss: () -> Unit,
    onApply: (Set<String>?) -> Unit,
) {
    var chats by remember { mutableStateOf<List<BackupChatOption>?>(null) }
    var failed by remember { mutableStateOf(false) }
    var draft by remember { mutableStateOf(initial) }
    var stale by remember { mutableStateOf(false) }
    var search by remember { mutableStateOf("") }
    LaunchedEffect(Unit) {
        try {
            val loaded = vm.loadBackupChats()
            val valid = initial?.intersect(loaded.mapTo(mutableSetOf()) { it.id })
            stale = valid != initial
            draft = valid
            chats = loaded
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            failed = true
        }
    }
    val listState = rememberLazyListState()
    LaunchedEffect(search) { listState.scrollToItem(0) }
    val matches = remember(chats, search) {
        val query = search.trim()
        chats.orEmpty().filter { it.matches(query) }
    }
    Dialog(onDismissRequest = onDismiss, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        Surface(modifier = Modifier.fillMaxSize()) {
            Column(Modifier.imePadding().padding(horizontal = 16.dp)) {
                Row(
                    Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    MinisTextButton(onClick = onDismiss) { Text(stringResource(R.string.cancel)) }
                    Text(
                        draft?.let { stringResource(R.string.backup_selected_chats, it.size) }
                            ?: stringResource(R.string.backup_all_chats),
                        style = MaterialTheme.typography.titleMedium,
                        modifier = Modifier.weight(1f),
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                    MinisTextButton(
                        onClick = { onApply(draft) },
                        enabled = chats != null && draft?.isEmpty() != true,
                    ) { Text(stringResource(R.string.backup_done)) }
                }
                OutlinedTextField(
                    value = search, onValueChange = { search = it },
                    modifier = Modifier.fillMaxWidth(), singleLine = true,
                    placeholder = { Text(stringResource(R.string.search_chats_placeholder)) },
                )
                LazyColumn(Modifier.weight(1f), state = listState) {
                    item {
                        Text(
                            stringResource(R.string.backup_chat_scope_hint),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.padding(top = 12.dp),
                        )
                        if (stale || failed) {
                            Text(stringResource(R.string.backup_chats_unavailable), color = MaterialTheme.colorScheme.error)
                        }
                        Row(
                            Modifier.fillMaxWidth().heightIn(min = 52.dp).selectable(
                                selected = draft == null, enabled = chats != null,
                                role = Role.RadioButton, onClick = { draft = null },
                            ),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            RadioButton(selected = draft == null, onClick = null)
                            Text(stringResource(R.string.backup_all_chats), Modifier.padding(start = 12.dp))
                        }
                    }
                    if (matches.isEmpty() && !failed) {
                        item {
                            Text(
                                when {
                                    chats == null -> stringResource(R.string.backup_dest_loading)
                                    chats.isNullOrEmpty() -> stringResource(R.string.no_sessions)
                                    else -> stringResource(R.string.search_no_results, search.trim())
                                },
                                modifier = Modifier.padding(vertical = 16.dp),
                            )
                        }
                    }
                    items(matches, key = { it.id }) { chat ->
                        val checked = draft?.contains(chat.id) == true
                        Row(
                            Modifier.fillMaxWidth().heightIn(min = 56.dp).toggleable(
                                value = checked, role = Role.Checkbox,
                                onValueChange = { add ->
                                    draft = updateChatDraft(draft, chat.id, add)
                                },
                            ).padding(vertical = 8.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Checkbox(checked, onCheckedChange = null)
                            Column(Modifier.weight(1f).padding(start = 12.dp)) {
                                val untitled = stringResource(R.string.move_to_sheet_untitled)
                                Text(
                                    chat.title.ifBlank { untitled }, maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                                if (chat.preview.isNotBlank()) {
                                    Text(
                                        chat.preview, style = MaterialTheme.typography.bodySmall,
                                        maxLines = 1, overflow = TextOverflow.Ellipsis,
                                    )
                                }
                                Text(
                                    remember(chat) {
                                        listOfNotNull(chat.group, formatTimestamp(chat.updatedAt), chat.id.take(8))
                                            .joinToString(" · ")
                                    },
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    maxLines = 1, overflow = TextOverflow.Ellipsis,
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}
