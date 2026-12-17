package eu.kanade.tachiyomi.ui.entries.anime

import aniyomi.data.sync.causal.AnimeSeasonPresentationWriter
import aniyomi.data.sync.causal.AnimeSeasonPresentationWriter.Observation
import aniyomi.domain.sync.causal.ContentPrivacyBoundary
import aniyomi.domain.sync.causal.ContentSessions
import aniyomi.domain.sync.causal.ContentSyncProvider
import aniyomi.domain.sync.causal.SecondaryContentIdentity
import aniyomi.domain.sync.causal.Stack
import aniyomi.domain.sync.causal.SyncPersistence
import aniyomi.domain.sync.causal.SyncScope
import io.kotest.matchers.shouldBe
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import tachiyomi.core.common.preference.AndroidPreferenceStore
import tachiyomi.core.common.preference.Preference
import tachiyomi.domain.entries.anime.model.Anime
import tachiyomi.domain.entries.anime.model.ObservedAnime
import tachiyomi.domain.library.service.LibraryPreferences

class SeasonDefaultsWorkflowTest {
    @AfterEach
    fun clearProvider() {
        ContentSessions.provider = null
    }

    @Test
    fun `reopening can confirm while the canceled dialog is still releasing its earlier action`() {
        val owner = SeasonDefaultsActionOwner<Any>()
        val oldDialog = Any()
        val newDialog = Any()
        var shown: Any? = oldDialog

        owner.claim(oldDialog) { shown === oldDialog } shouldBe true
        owner.claim(oldDialog) { shown === oldDialog } shouldBe false

        shown = null
        owner.claim(oldDialog) { shown === oldDialog } shouldBe false
        shown = newDialog
        owner.claim(newDialog) { shown === newDialog } shouldBe true
        owner.release(oldDialog)
        owner.owns(oldDialog) shouldBe false
        owner.owns(newDialog) shouldBe true
    }

    @Test
    fun `identical rendered values cannot rebind to the replacement after the display emission`() = runTest {
        val f = Fixture()
        val replacement = row(1, 11, 700)
        coEvery { f.writer.observe(1, any()) } returns replacement

        assertThrows<IllegalStateException> { f.workflow.observeOrigin(f.displayed) { true } }
        coVerify(exactly = 0) { f.writer.apply(any(), any(), any(), any()) }
    }

    @Test
    fun `provider reassigned away and back invalidates a pending active scope target lookup`() = runTest {
        val f = Fixture()
        val provider = mockk<ContentSyncProvider>()
        val repository = mockk<SyncPersistence>()
        every { repository.organizationStack } returns Stack.ANIME
        every { repository.scope } returns SyncScope("collection", "epoch", "device")
        every { provider.historyIntentOwner(Stack.ANIME) } returns "owner"
        coEvery { provider.organizationTarget(Stack.ANIME) } returns repository
        coEvery { provider.target(Stack.ANIME, any(), -1) } returns null
        ContentSessions.provider = provider
        val draft = f.draft()
        val waiting = CompletableDeferred<Unit>()
        val resume = CompletableDeferred<Unit>()
        coEvery { provider.target(Stack.ANIME, any(), -1) } coAnswers {
            waiting.complete(Unit)
            resume.await()
            null
        }

        val preview = async { runCatching { f.workflow.preview(draft) { true } }.exceptionOrNull() }
        waiting.await()
        ContentSessions.provider = null
        ContentSessions.provider = provider
        resume.complete(Unit)

        (preview.await() is IllegalStateException) shouldBe true
        coVerify(exactly = 0) { f.writer.candidates(any(), any(), any(), any()) }
    }

    @Test
    fun `review preferences and dismissed selection require fresh authorization while private sources stay allowed`() =
        runTest {
            val f = Fixture()
            val draft = f.draft()
            val preview = f.workflow.preview(draft) { true }
            preview.destinations.map { it.id } shouldBe listOf(2L)
            preview.excludedCount shouldBe 1
            var open = false
            assertThrows<IllegalStateException> { f.workflow.apply(preview, setOf(2)) { open } }
            open = true
            f.privateSources += 13L
            f.workflow.apply(preview, setOf(2)) { open }
            coVerify(exactly = 1) { f.writer.apply(f.donor, listOf(f.destination), preview.draft.presentation, any()) }
            f.privateSources -= 13L
            every { f.store.isCompared(f.basis) } returns false
            assertThrows<IllegalStateException> { f.workflow.apply(preview, setOf(2)) { open } }
            assertThrows<IllegalArgumentException> { f.workflow.apply(preview, setOf(900)) { open } }
            coVerify(exactly = 1) { f.writer.apply(any(), any(), any(), any()) }
        }

    @Test
    fun `either privacy or source ownership transition expires prior settings even after the same values return`() =
        runTest {
            val f = Fixture()
            val oldPrivacy = f.draft()
            ContentPrivacyBoundary.change { }
            assertThrows<IllegalStateException> { f.workflow.preview(oldPrivacy) { true } }

            val oldOwner = f.draft()
            f.ownershipGeneration += 2
            assertThrows<IllegalStateException> { f.workflow.preview(oldOwner) { true } }
            val fresh = f.workflow.preview(f.draft()) { true }
            fresh.destinations.map { it.id } shouldBe listOf(2L)
        }

    @Test
    fun `saving and applying call their separate writers only after their own confirmation`() = runTest {
        val f = Fixture()
        coEvery {
            f.writer.withObservedDonor<AndroidPreferenceStore.CommitResult>(any(), any(), any(), any())
        } coAnswers { arg<() -> AndroidPreferenceStore.CommitResult>(3)() }
        every { f.store.commitCompared(any(), any(), any()) } returns AndroidPreferenceStore.CommitResult.Saved

        f.workflow.save(f.draft()) { true } shouldBe AndroidPreferenceStore.CommitResult.Saved
        coVerify(exactly = 0) { f.writer.apply(any(), any(), any(), any()) }
        val preview = f.workflow.preview(f.draft()) { true }
        f.workflow.apply(preview, setOf(2)) { true }

        coVerify(exactly = 1) { f.writer.apply(f.donor, listOf(f.destination), preview.draft.presentation, any()) }
        coVerify(exactly = 1) {
            f.writer.withObservedDonor<AndroidPreferenceStore.CommitResult>(any(), any(), any(), any())
        }
    }

    private class Fixture {
        val writer = mockk<AnimeSeasonPresentationWriter>()
        val store = mockk<AndroidPreferenceStore>()
        val basis = mockk<AndroidPreferenceStore.Comparison>()
        val donor = row(1, 11, 50)
        val destination = row(2, 13, 60)
        val privateSources = mutableSetOf(99L)
        var ownershipGeneration = 0L
        val displayed = ObservedAnime(
            Anime.create().copy(
                id = 1,
                source = 11,
                url = "/1",
                title = "Title 1",
                seasonFlags = Anime.SEASON_SHOW_UNSEEN,
            ),
            50,
        )
        val workflow = SeasonDefaultsWorkflow(
            writer,
            store,
            mockk<LibraryPreferences> {
                every { seasonDefaultValues(any(), any()) } returns mapOf("unseen" to Anime.SEASON_SHOW_UNSEEN)
            },
            mockk<Preference<Boolean>> {
                every { key() } returns "downloaded-only"
                every { get() } returns false
            },
            privateSources::contains,
            { "Source $it" },
            { ownershipGeneration },
        )

        init {
            every { store.compareKeys(any()) } returns basis
            every { store.isCompared(basis) } returns true
            coEvery { writer.observe(1, any()) } returns donor
            coEvery { writer.candidates(donor, any(), any(), any()) } coAnswers {
                val isPublic = arg<(Long) -> Boolean>(2)
                isPublic(99L) shouldBe true
                AnimeSeasonPresentationWriter.Candidates(listOf(destination), 1)
            }
            coEvery { writer.apply(donor, listOf(destination), any(), any()) } returns Unit
        }

        suspend fun draft(): SeasonDefaultsWorkflow.Draft {
            val origin = workflow.observeOrigin(displayed) { true }
            return workflow.begin(origin, displayed.anime, false) { true }
        }
    }

    companion object {
        private fun row(id: Long, source: Long, generation: Long): Observation = mockk {
            every { identity } returns SecondaryContentIdentity(id, source, "/$id", editionGeneration = generation)
            every { title } returns "Title $id"
            every { matchesRendered(any(), any(), any(), any(), any(), any()) } returns true
            every { matchesTarget(any(), null) } returns true
            every { matchesTarget(null, null) } returns true
            every { sameLifetime(this@mockk) } returns true
        }
    }
}
