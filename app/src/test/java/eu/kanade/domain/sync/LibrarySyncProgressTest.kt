package eu.kanade.domain.sync

import aniyomi.domain.sync.causal.Stack
import eu.kanade.tachiyomi.data.backup.cloud.CloudSettingsSyncStatus
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows

class LibrarySyncProgressTest {
    @Test
    fun `percentage never rounds an unfinished transfer up to one hundred`() {
        assertEquals(0, syncProgressPercent(0, 82_054))
        assertEquals(50, syncProgressPercent(41_027, 82_054))
        assertEquals(99, syncProgressPercent(82_053, 82_054))
        assertEquals(99, syncProgressPercent(Long.MAX_VALUE - 1, Long.MAX_VALUE))
        assertEquals(100, syncProgressPercent(Long.MAX_VALUE, Long.MAX_VALUE))
    }

    @Test
    fun `unknown or impossible totals have no percentage`() {
        assertThrows<IllegalArgumentException> { syncProgressPercent(0, 0) }
        assertThrows<IllegalArgumentException> { syncProgressPercent(-1, 10) }
        assertThrows<IllegalArgumentException> { syncProgressPercent(11, 10) }
    }

    @Test
    fun `settings cannot show a previous check as current while either library is publishing or waiting`() {
        val checked = LibrarySyncProgress(health = LibrarySyncHealth.CURRENT)
        for (stack in Stack.entries) {
            for (health in listOf(
                LibrarySyncHealth.ACTIVE,
                LibrarySyncHealth.RETRYING,
                LibrarySyncHealth.WAITING_CONNECTION,
            )) {
                val state = LibrarySyncState(
                    stacks = Stack.entries.associateWith { LibrarySyncStatus.CURRENT },
                    progress = Stack.entries.associateWith { checked } + (
                        stack to LibrarySyncProgress(phase = LibrarySyncPhase.PUBLISHING, health = health)
                        ),
                )
                assertFalse(state.settingsLibrariesReady)
            }
        }
    }

    @Test
    fun `settings are ready only after both library checks and their progress completed`() {
        val checked = LibrarySyncState(
            stacks = Stack.entries.associateWith { LibrarySyncStatus.CURRENT },
            progress = Stack.entries.associateWith { LibrarySyncProgress(health = LibrarySyncHealth.CURRENT) },
        )
        assertTrue(checked.settingsLibrariesReady)
        assertFalse(checked.copy(progress = emptyMap()).settingsLibrariesReady)
        assertFalse(
            checked.copy(stacks = checked.stacks + (Stack.MANGA to LibrarySyncStatus.WAITING))
                .settingsLibrariesReady,
        )
    }

    @Test
    fun `global incognito preserves current sync progress and settings readiness`() {
        val visible = LibrarySyncProgress(
            phase = LibrarySyncPhase.IDLE,
            health = LibrarySyncHealth.CURRENT,
            confirmedChanges = 200,
            lastCheckedAt = 10,
        )
        val state = LibrarySyncState(
            globalIncognito = true,
            settingsSync = CloudSettingsSyncStatus(checked = true),
            stacks = Stack.entries.associateWith { LibrarySyncStatus.CURRENT },
            progress = Stack.entries.associateWith { visible },
        )
        assertTrue(state.settingsLibrariesReady)
        assertTrue(state.settingsSync.checked)
        assertEquals(visible, state.progress.getValue(Stack.MANGA))
        assertEquals(visible, state.progress.getValue(Stack.ANIME))
        assertFalse(LibrarySyncStatus.entries.any { it.name == "PRIVATE" })
        assertFalse(LibrarySyncHealth.entries.any { it.name == "PRIVATE" })
    }

    @Test
    fun `starting a phase does not invent a confirmed advance`() {
        val connecting = LibrarySyncProgress().advance(LibrarySyncProgressUpdate(LibrarySyncPhase.CONNECTING), 10)
        assertNull(connecting.lastProgressAt)
        assertNull(connecting.total)
        val verified = connecting.advance(
            LibrarySyncProgressUpdate(
                LibrarySyncPhase.DOWNLOADING,
                64,
                128,
                LibrarySyncProgressUnit.BYTES,
                advanced = true,
            ),
            20,
        )
        val applying = verified.advance(LibrarySyncProgressUpdate(LibrarySyncPhase.APPLYING), 30)
        assertEquals(20L, applying.lastProgressAt)
        assertNull(applying.processed)
        assertNull(applying.total)
    }

    @Test
    fun `phase changes preserve durable publication totals without claiming new receipts`() {
        val confirmed = LibrarySyncProgress().advance(
            LibrarySyncProgressUpdate(
                LibrarySyncPhase.PUBLISHING,
                pendingChanges = 1_024,
                confirmedChanges = 128,
                advanced = true,
            ),
            100,
        )
        val checking = confirmed.advance(LibrarySyncProgressUpdate(LibrarySyncPhase.CHECKING), 200)
        assertEquals(128L, checking.confirmedChanges)
        assertEquals(1_024L, checking.pendingChanges)
        assertEquals(100L, checking.lastProgressAt)
        assertNull(checking.total)
    }

    @Test
    fun `bounded passes keep the current transfer and do not reset its bar for technical checks`() {
        val publishing = LibrarySyncProgress(
            phase = LibrarySyncPhase.PUBLISHING,
            processed = 12,
            total = 209,
            unit = LibrarySyncProgressUnit.TITLES,
            pendingChanges = 80_000,
            confirmedChanges = 2_000,
        )
        for (phase in listOf(LibrarySyncPhase.CONNECTING, LibrarySyncPhase.CHECKING, LibrarySyncPhase.PREPARING)) {
            val checked = publishing.advance(LibrarySyncProgressUpdate(phase), 100)
            assertEquals(LibrarySyncPhase.PUBLISHING, checked.phase)
            assertEquals(12L, checked.processed)
            assertEquals(209L, checked.total)
            assertEquals(LibrarySyncProgressUnit.TITLES, checked.unit)
        }
        val receiving = publishing.advance(
            LibrarySyncProgressUpdate(LibrarySyncPhase.DOWNLOADING, 2_000, 82_000, LibrarySyncProgressUnit.CHANGES),
            200,
        )
        assertEquals(LibrarySyncPhase.DOWNLOADING, receiving.phase)
        assertEquals(2_000L, receiving.processed)
        assertEquals(82_000L, receiving.total)
        val checked = receiving.advance(LibrarySyncProgressUpdate(LibrarySyncPhase.CONNECTING), 300)
        assertEquals(receiving, checked)
    }

    @Test
    fun `empty checks keep the current presentation while internal checks remain active`() {
        var progress = LibrarySyncProgress(health = LibrarySyncHealth.CURRENT, lastCheckedAt = 10)
        val updates = listOf(
            LibrarySyncProgressUpdate(LibrarySyncPhase.CONNECTING),
            LibrarySyncProgressUpdate(LibrarySyncPhase.CHECKING, pendingChanges = 0),
            LibrarySyncProgressUpdate(
                LibrarySyncPhase.DOWNLOADING,
                100,
                unit = LibrarySyncProgressUnit.CHANGES,
                quiet = true,
            ),
            LibrarySyncProgressUpdate(
                LibrarySyncPhase.APPLYING,
                100,
                100,
                LibrarySyncProgressUnit.CHANGES,
                quiet = true,
            ),
        )
        for (update in updates) {
            progress = progress.advance(update, 20)
            assertTrue(progress.displayCurrent)
            assertEquals(LibrarySyncHealth.ACTIVE, progress.health)
            assertEquals(10L, progress.lastCheckedAt)
        }
        assertFalse(progress.copy(health = LibrarySyncHealth.FAILED).displayCurrent)
        assertFalse(progress.copy(health = LibrarySyncHealth.REVIEW_REQUIRED).displayCurrent)
        assertFalse(progress.copy(health = LibrarySyncHealth.RETRYING).displayCurrent)
    }

    @Test
    fun `new work cannot become quiet again before its next confirmed current state`() {
        val quiet = LibrarySyncProgress(health = LibrarySyncHealth.CURRENT).advance(
            LibrarySyncProgressUpdate(LibrarySyncPhase.CONNECTING),
            10,
        )
        for (update in listOf(
            LibrarySyncProgressUpdate(LibrarySyncPhase.DOWNLOADING, 100, 200, LibrarySyncProgressUnit.CHANGES),
            LibrarySyncProgressUpdate(LibrarySyncPhase.APPLYING),
            LibrarySyncProgressUpdate(LibrarySyncPhase.PUBLISHING, 0, 1, LibrarySyncProgressUnit.TITLES),
            LibrarySyncProgressUpdate(LibrarySyncPhase.VERIFYING),
        )) {
            val working = quiet.advance(update, 20)
            assertFalse(working.displayCurrent)
            assertFalse(
                working.advance(LibrarySyncProgressUpdate(LibrarySyncPhase.DOWNLOADING, quiet = true), 30)
                    .displayCurrent,
            )
        }
        assertFalse(
            LibrarySyncProgress().advance(LibrarySyncProgressUpdate(LibrarySyncPhase.DOWNLOADING, quiet = true), 30)
                .displayCurrent,
        )
    }

    @Test
    fun `waiting and attention states are never active work`() {
        LibrarySyncHealth.entries.filter { it != LibrarySyncHealth.ACTIVE }.forEach { health ->
            assertFalse(LibrarySyncProgress(phase = LibrarySyncPhase.PUBLISHING, health = health).working)
        }
        assertFalse(LibrarySyncProgress().working)
    }

    @Test
    fun `unverified or impossible counters cannot become progress`() {
        assertThrows<IllegalArgumentException> {
            LibrarySyncProgress().advance(LibrarySyncProgressUpdate(LibrarySyncPhase.DOWNLOADING, 129, 128), 1)
        }
        assertThrows<IllegalArgumentException> {
            LibrarySyncProgress().advance(
                LibrarySyncProgressUpdate(LibrarySyncPhase.PUBLISHING, pendingChanges = -1),
                1,
            )
        }
    }
}
