package com.openminis.app.backup

import com.openminis.app.data.db.ChatSessionEntity
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Test

class BackupChatScopeTest {
    private fun chat(id: String, parent: String? = null, group: String? = null, time: Long = 10) =
        ChatSessionEntity(
            id = id, modelId = "test", createdAt = 1, updatedAt = time,
            parentSessionId = parent, folderId = group,
        )

    private val sessions = listOf(
        chat("grandchild", "child"), chat("other-child", "other"),
        chat("child", "a", "child-group"), chat("a", group = "shared"),
        chat("other", group = "shared"), chat("b", group = "group-b"),
        chat("orphan", "missing"), chat("cycle-1", "cycle-2"), chat("cycle-2", "cycle-1"),
        chat("new", "a", "new-group", time = 11), chat("old-grandchild", "new"),
    )

    @Test fun fullExportKeepsAllRowsForExistingSnapshotFilterAndAllFolders() {
        val opts = BackupExporter.Options()
        assertNull(opts.selectedSessionIds)
        val scope = requireNotNull(resolveBackupChats(sessions, opts.selectedSessionIds, 10))
        assertSame(sessions, scope.sessions)
        assertNull(scope.folderIds)
    }

    @Test fun oneRootIncludesOnlyItsReachableDescendantsAndReferencedGroups() {
        val scope = requireNotNull(resolveBackupChats(sessions, setOf("a"), 10))
        assertEquals(listOf("a", "child", "grandchild"), scope.sessions.map { it.id })
        assertEquals(setOf("shared", "child-group"), scope.folderIds)
    }

    @Test fun severalRootsKeepParentLinksWithoutPullingInGroupPeers() {
        val scope = requireNotNull(resolveBackupChats(sessions, setOf("a", "b"), 10))
        assertEquals(setOf("a", "b", "child", "grandchild"), scope.sessions.map { it.id }.toSet())
        assertEquals("child", scope.sessions.single { it.id == "grandchild" }.parentSessionId)
        assertEquals(setOf("shared", "group-b", "child-group"), scope.folderIds)
    }

    @Test fun invalidSelectionNeverFallsBackToFullOrSilentlyDropsARoot() {
        for (ids in listOf(emptySet(), setOf("a", "missing"), setOf("orphan"), setOf("child"), setOf("cycle-1"))) {
            assertNull(resolveBackupChats(sessions, ids, 10))
        }
        assertNull(resolveBackupChats(sessions, setOf("a"), 9))
        for (bad in listOf("", ".", "..", "../other", "a/b", "a\\b", "\u0000")) {
            assertNull(resolveBackupChats(listOf(chat(bad)), setOf(bad), 10))
            assertNull(resolveBackupChats(listOf(chat("a"), chat(bad, "a")), setOf("a"), 10))
        }
    }

    @Test fun manifestCountIsOptionalAndAbsentOnLegacyOrFullBackups() {
        val codec = BackupManifest.CategoryStat.serializer()
        val legacy = BackupFormat.json.decodeFromString(codec, """{"entries":2,"messages":1,"files":1}""")
        assertNull(legacy.selectedChats)
        assertFalse(BackupFormat.json.encodeToString(codec, legacy).contains("selected_chats"))
        val limited = legacy.copy(selectedChats = 1)
        val payload = BackupFormat.json.encodeToString(codec, limited)
        assertEquals(limited, BackupFormat.json.decodeFromString(codec, payload))
    }
}
