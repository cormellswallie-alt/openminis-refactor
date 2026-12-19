package com.openminis.app.ui.settings.backup

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class BackupChatPickerTest {
    @Test fun searchMatchesTitlePreviewGroupAndId() {
        val row = BackupChatOption("id-123", "Release notes", "最近一次检查", "Team A", 0)
        for (query in listOf("", "NOTES", "检查", "team a", "ID-12")) {
            assertTrue(query, row.matches(query))
        }
        assertFalse(row.matches("Team B"))
    }

    @Test fun switchingSearchResultsKeepsChoicesAndRemovingLastNeverSelectsAll() {
        val first = updateChatDraft(null, "one", true)
        assertEquals(setOf("one"), first)
        val rows = listOf(
            BackupChatOption("one", "Alpha", "", null, 0),
            BackupChatOption("two", "Beta", "", null, 1),
        )
        val match = rows.single { it.matches("beta") }
        val both = updateChatDraft(first, match.id, true)
        assertEquals(setOf("one", "two"), both)
        assertEquals(setOf("one"), first)
        val remaining = updateChatDraft(both, "one", false)
        assertEquals(setOf("two"), remaining)
        assertEquals(emptySet<String>(), updateChatDraft(remaining, "two", false))
    }
}
