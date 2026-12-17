package eu.kanade.presentation.more.settings.screen.data

import aniyomi.domain.sync.causal.Stack
import eu.kanade.domain.sync.LibrarySyncHealth
import eu.kanade.domain.sync.LibrarySyncProgress
import eu.kanade.domain.sync.LibrarySyncState
import eu.kanade.domain.sync.LibrarySyncStatus
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test

class CloudBackupAvailabilityTest {
    private fun ready() = LibrarySyncState(
        authenticated = true,
        enabled = true,
        ready = true,
        stacks = Stack.entries.associateWith { LibrarySyncStatus.CURRENT },
        progress = Stack.entries.associateWith { LibrarySyncProgress(health = LibrarySyncHealth.CURRENT) },
    )

    @Test
    fun `disabling sync preserves cloud reads but blocks new cloud copies`() {
        val state = ready().copy(enabled = false)
        assertNull(cloudBackupReadBlock(state, true))
        assertNotNull(cloudBackupCreationBlock(state, true))
    }

    @Test
    fun `a current ready cut from both stacks allows cloud creation`() {
        assertNull(cloudBackupCreationBlock(ready(), true))
    }

    @Test
    fun `an unfinished anime or manga cut blocks creation`() {
        for (stack in Stack.entries) {
            val state = ready().copy(stacks = ready().stacks + (stack to LibrarySyncStatus.INCORPORATE))
            assertNotNull(cloudBackupCreationBlock(state, true))
        }
    }

    @Test
    fun `current projection with an active transfer still blocks creation`() {
        val state = ready().copy(
            progress = ready().progress + (Stack.ANIME to LibrarySyncProgress(health = LibrarySyncHealth.ACTIVE)),
        )
        assertNotNull(cloudBackupCreationBlock(state, true))
    }

    @Test
    fun `global incognito does not block cloud backup reads or creation`() {
        val state = ready().copy(globalIncognito = true)
        assertNull(cloudBackupReadBlock(state, true))
        assertNull(cloudBackupCreationBlock(state, true))
    }

    @Test
    fun `unavailable authentication service or profile never permits cloud writes`() {
        val states = listOf(
            ready().copy(authenticated = false),
            ready().copy(differentProfileOwner = true),
            ready().copy(switchingProfile = true),
            ready().copy(profileReadFailed = true),
        )
        for (state in states) {
            assertNotNull(cloudBackupReadBlock(state, true))
            assertNotNull(cloudBackupCreationBlock(state, true))
        }
        assertNotNull(cloudBackupCreationBlock(ready(), false))
        assertNotNull(cloudBackupCreationBlock(null, false))
    }
}
