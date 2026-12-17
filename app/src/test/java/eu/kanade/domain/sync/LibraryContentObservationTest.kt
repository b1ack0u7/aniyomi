package eu.kanade.domain.sync

import aniyomi.domain.sync.causal.ContentPrivacyBoundary
import aniyomi.domain.sync.causal.ContentSessions
import aniyomi.domain.sync.causal.ContentSyncProvider
import aniyomi.domain.sync.causal.ContentSyncTarget
import aniyomi.domain.sync.causal.SecondaryContentWitness
import aniyomi.domain.sync.causal.Stack
import aniyomi.domain.sync.causal.SyncPersistence
import aniyomi.domain.sync.causal.SyncScope
import io.kotest.matchers.shouldBe
import io.mockk.coEvery
import io.mockk.mockk
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource

class LibraryContentObservationTest {
    @AfterEach
    fun cleanup() {
        ContentSessions.provider = null
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `rows read between witnesses cannot be published with a later causal basis`(stack: Stack) = runBlocking<Unit> {
        var revision = 1L
        val repository = mockk<SyncPersistence>()
        coEvery { repository.secondaryContentWitness(any()) } answers {
            check(firstArg<() -> Boolean>()())
            SecondaryContentWitness(SyncScope("collection", "epoch", "phone"), revision, revision, emptyMap())
        }
        val provider = object : ContentSyncProvider {
            override suspend fun target(stack: Stack, editionId: Long, itemId: Long): ContentSyncTarget? = null
            override suspend fun organizationTarget(stack: Stack) = repository
        }
        ContentSessions.provider = provider
        val beforeRows = LibraryContentObservation.capture(stack)
        beforeRows.isCurrent() shouldBe true
        revision++
        beforeRows.isCurrent() shouldBe false
        val afterRows = LibraryContentObservation.capture(stack)
        afterRows.isCurrent() shouldBe true
        ContentSessions.provider = null
        ContentSessions.provider = provider
        afterRows.isCurrent() shouldBe false
        val afterAba = LibraryContentObservation.capture(stack)
        ContentPrivacyBoundary.change { Unit }
        afterAba.isCurrent() shouldBe false
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `cancellation of witness validation is propagated`(stack: Stack) = runBlocking<Unit> {
        val repository = mockk<SyncPersistence>()
        val witness = SecondaryContentWitness(SyncScope("collection", "epoch", "phone"), 1, 1, emptyMap())
        coEvery { repository.secondaryContentWitness(any()) } returns witness
        ContentSessions.provider = object : ContentSyncProvider {
            override suspend fun target(stack: Stack, editionId: Long, itemId: Long): ContentSyncTarget? = null
            override suspend fun organizationTarget(stack: Stack) = repository
        }
        val observation = LibraryContentObservation.capture(stack)
        coEvery { repository.secondaryContentWitness(any()) } throws CancellationException("cancelled")
        assertThrows<CancellationException> { observation.isCurrent() }
    }
}
