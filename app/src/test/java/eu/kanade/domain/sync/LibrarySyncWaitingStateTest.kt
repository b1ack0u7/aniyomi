package eu.kanade.domain.sync

import aniyomi.domain.sync.causal.Stack
import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test

class LibrarySyncWaitingStateTest {
    @Test
    fun `offline waits for connection and preserves progress and unrelated review states`() {
        for (stack in Stack.entries) {
            val transfer = LibrarySyncProgress(
                phase = LibrarySyncPhase.PUBLISHING,
                health = LibrarySyncHealth.ACTIVE,
                processed = 17,
                total = 32,
                pendingChanges = 15,
                confirmedChanges = 17,
                quietCheck = true,
            )
            val other = Stack.entries.single { it != stack }
            val review = LibrarySyncProgress(health = LibrarySyncHealth.REVIEW_REQUIRED)
            val state = LibrarySyncState(
                stacks = mapOf(stack to LibrarySyncStatus.WAITING, other to LibrarySyncStatus.REVIEW_PENDING),
                progress = mapOf(stack to transfer, other to review),
                lastSyncAt = 1234,
            )
            val waiting = state.withUnavailableSync(online = false)
            waiting.progress.getValue(stack) shouldBe transfer.copy(
                health = LibrarySyncHealth.WAITING_CONNECTION,
                quietCheck = false,
            )
            waiting.progress.getValue(stack).displayCurrent shouldBe false
            waiting.progress.getValue(other) shouldBe review
            waiting.stacks shouldBe state.stacks
            waiting.lastSyncAt shouldBe 1234L
        }
    }

    @Test
    fun `restored connectivity distinguishes waiting for foreground from being current`() {
        val state = LibrarySyncState(
            progress = Stack.entries.associateWith {
                LibrarySyncProgress(health = LibrarySyncHealth.WAITING_CONNECTION)
            },
        )
        val waiting = state.withUnavailableSync(online = true)
        waiting.progress.values.all { it.health == LibrarySyncHealth.WAITING_FOREGROUND } shouldBe true
        waiting.progress.values.none { it.displayCurrent } shouldBe true
        waiting.settingsLibrariesReady shouldBe false
    }

    @Test
    fun `transport availability cannot replace failed or review health with a generic waiting label`() {
        for (status in LibrarySyncStatus.entries.filter { it != LibrarySyncStatus.WAITING }) {
            val progress = LibrarySyncProgress(health = LibrarySyncHealth.REVIEW_REQUIRED)
            val state = LibrarySyncState(
                stacks = Stack.entries.associateWith { status },
                progress = Stack.entries.associateWith { progress },
            )
            state.withUnavailableSync(online = false) shouldBe state
            state.withUnavailableSync(online = true) shouldBe state
        }
    }

    @Test
    fun `pending local changes move only the edited current stack to waiting connection while offline`() {
        for (stack in Stack.entries) {
            val other = Stack.entries.single { it != stack }
            val currentProgress = LibrarySyncProgress(health = LibrarySyncHealth.CURRENT, lastCheckedAt = 500L)
            val state = LibrarySyncState(
                stacks = mapOf(stack to LibrarySyncStatus.CURRENT, other to LibrarySyncStatus.CURRENT),
                progress = mapOf(stack to currentProgress, other to currentProgress),
            )
            val offlinePending = state.withPendingLocalChanges(stack).withUnavailableSync(online = false)
            offlinePending.stacks.getValue(stack) shouldBe LibrarySyncStatus.WAITING
            offlinePending.progress.getValue(stack).health shouldBe LibrarySyncHealth.WAITING_CONNECTION
            offlinePending.progress.getValue(stack).displayCurrent shouldBe false
            offlinePending.stacks.getValue(other) shouldBe LibrarySyncStatus.CURRENT
            offlinePending.progress.getValue(other) shouldBe currentProgress
        }
    }

    @Test
    fun `pending local changes preserve non-current stack statuses`() {
        for (status in listOf(
            LibrarySyncStatus.FAILED,
            LibrarySyncStatus.REVIEW_PENDING,
            LibrarySyncStatus.INCORPORATE,
        )) {
            val state = LibrarySyncState(
                stacks = Stack.entries.associateWith { status },
                progress = Stack.entries.associateWith {
                    LibrarySyncProgress(health = LibrarySyncHealth.REVIEW_REQUIRED)
                },
            )
            state.withPendingLocalChanges(Stack.MANGA).withUnavailableSync(online = false) shouldBe state
            state.withPendingLocalChanges(Stack.ANIME).withUnavailableSync(online = false) shouldBe state
        }
    }
}
