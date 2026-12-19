package com.openminis.app.backup

import com.openminis.app.data.db.ChatSessionEntity

internal data class BackupChatScope(
    val sessions: List<ChatSessionEntity>,
    /** null preserves all folders, including empty ones, for a full backup. */
    val folderIds: Set<String>?,
)

/**
 * Resolve explicit roots against the export snapshot, never against the picker cache.
 * A missing, hidden or too-new root invalidates the request. A too-new child cuts
 * off its entire branch so a grandchild cannot be restored without its parent.
 * Full backups keep the existing per-row cutoff in the exporter.
 */
internal fun resolveBackupChats(
    sessions: List<ChatSessionEntity>,
    selectedSessionIds: Set<String>?,
    snapshotAtMillis: Long,
): BackupChatScope? {
    if (selectedSessionIds == null) return BackupChatScope(sessions, folderIds = null)
    if (selectedSessionIds.isEmpty()) return null

    val roots = mutableListOf<ChatSessionEntity>()
    val children = mutableMapOf<String, MutableList<ChatSessionEntity>>()
    for (session in sessions) {
        if (session.updatedAt > snapshotAtMillis) continue
        val parent = session.parentSessionId
        if (parent != null) {
            children.getOrPut(parent) { mutableListOf() }.add(session)
        } else if (session.id in selectedSessionIds) {
            roots.add(session)
        }
    }
    if (roots.size != selectedSessionIds.size) return null

    // Room session IDs are unique. Traverse from actual roots only, parent first.
    // Detached cycles and orphaned children cannot be reached by this walk.
    val included = roots
    val folders = mutableSetOf<String>()
    var index = 0
    while (index < included.size) {
        val session = included[index++]
        // IDs are also directory names. Never let an imported ID name another tree.
        val id = session.id
        if (id.isBlank() || id == "." || id == ".." || '/' in id || '\\' in id || '\u0000' in id) {
            return null
        }
        session.folderId?.let(folders::add)
        children.remove(id)?.let(included::addAll)
    }
    return BackupChatScope(included, folders)
}
