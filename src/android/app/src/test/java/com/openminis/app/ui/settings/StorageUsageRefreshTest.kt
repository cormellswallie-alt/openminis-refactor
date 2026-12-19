package com.openminis.app.ui.settings

import com.openminis.app.ui.settings.StorageUsageViewModel.Refresh
import com.openminis.app.ui.settings.StorageUsageViewModel.UiState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class StorageUsageRefreshTest {
    private val rows = listOf(
        SessionStorageInfo("x", "Zebra", 10, 3),
        SessionStorageInfo("id-b", "Alpha", 9, 0),
        SessionStorageInfo("id-a", "alpha", 8, 0),
    )
    private val snapshot = StorageUsageSnapshot(
        sessions = StorageSessionList(rows, measured = true),
        dbSize = 40, logsCachesSize = 0, shellSize = 60, measuredAt = 100,
    )

    @Test
    fun `metadata and real zero bytes are distinct and sessions need not wait for shell`() {
        val initial = UiState()
        assertEquals(Refresh.All, initial.nextRefresh(0))
        assertFalse(initial.usage.complete)
        val metadata = snapshot.copy(sessions = StorageSessionList(rows), measuredAt = null)
        assertFalse(metadata.complete)
        assertFalse(UiState(metadata).canManage)
        val pendingShell = UiState(snapshot.copy(shellSize = null), refreshingShell = true)
        assertFalse(pendingShell.usage.complete)
        assertTrue(pendingShell.canManage)
        assertTrue(snapshot.copy(shellSize = 0L).complete)
    }

    @Test
    fun `detail and shell changes keep original expiry even across repeated list visits`() {
        val expires = 100L + StorageUsageSnapshot.FRESH_MS
        val changed = snapshot.copy(sessions = snapshot.sessions.withDetail("x", 0, 0))
        assertEquals(Refresh.Wait(1L), UiState(changed).nextRefresh(expires - 1))
        val missingShell = UiState(changed.copy(shellSize = null))
        assertEquals(Refresh.Shell, missingShell.nextRefresh(expires - 1))
        assertEquals(Refresh.All, missingShell.nextRefresh(expires))
        assertEquals(Refresh.All, UiState(changed.copy(shellSize = 1)).nextRefresh(expires))
        assertEquals(Refresh.All, UiState(changed).nextRefresh(99))
        assertEquals(Refresh.All, UiState(changed).nextRefresh(101, manual = true))
    }

    @Test
    fun `concurrent refresh requests coalesce and failed scans back off but allow manual retry`() {
        val st = UiState(snapshot)
        for (busy in listOf(
            st.copy(refreshingSessions = true), st.copy(refreshingShell = true),
            st.copy(batchBusy = true), st.copy(isOptimizing = true),
            st.copy(isClearingLogs = true), st.copy(selecting = true),
        )) {
            assertEquals(Refresh.Busy, busy.nextRefresh(Long.MAX_VALUE))
            assertEquals(Refresh.Busy, busy.nextRefresh(101, manual = true))
        }
        val failed = UiState(retryAfter = 30000)
        assertEquals(Refresh.Wait(25000), failed.nextRefresh(5000))
        assertEquals(Refresh.All, failed.nextRefresh(5000, manual = true))
        assertEquals(Refresh.All, failed.nextRefresh(30000))
    }

    @Test
    fun `default ordering and cached name ordering are reused until measurements change`() {
        val sessions = snapshot.sessions
        assertSame(rows, sessions.visible(" ", true))
        val byName = sessions.visible("", false)
        assertSame(byName, sessions.visible("", false))
        assertEquals(listOf("id-a", "id-b", "x"), byName.map { it.id })
        assertEquals(listOf("id-b", "id-a"), sessions.visible(" ALPHA ", true).map { it.id })
        assertEquals(listOf("id-a"), sessions.visible("ID-A", true).map { it.id })
        assertSame(sessions, sessions.withDetail("x", 10, 3))
        val changed = sessions.withDetail("x", 0, 1)
        assertEquals("x", changed.rows.last().id)
        assertEquals(18L, changed.totalSize)
        assertEquals(10L, changed.selectedSize(setOf("id-b", "x")))
        val deleted = changed.updated(mapOf("x" to null))
        assertSame(deleted, deleted.withDetail("x", 100, 10))
        assertEquals(17L, deleted.totalSize)
    }
}
