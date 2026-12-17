package eu.kanade.domain.sync

import aniyomi.data.sync.causal.TrackerIncomingRows
import aniyomi.domain.sync.causal.ContentSessions
import aniyomi.domain.sync.causal.SecondaryContentIdentity
import aniyomi.domain.sync.causal.Stack
import aniyomi.domain.sync.causal.TrackerIncomingLocal
import aniyomi.domain.sync.causal.TrackerIncomingObservation
import aniyomi.domain.sync.causal.TrackerIncomingTrack
import eu.kanade.domain.source.anime.interactor.GetAnimeIncognitoState
import eu.kanade.domain.source.manga.interactor.GetMangaIncognitoState
import eu.kanade.domain.track.anime.interactor.AddAnimeTracks
import eu.kanade.domain.track.manga.interactor.AddMangaTracks
import eu.kanade.tachiyomi.data.track.AnimeTracker
import eu.kanade.tachiyomi.data.track.BaseTracker
import eu.kanade.tachiyomi.data.track.EnhancedAnimeTracker
import eu.kanade.tachiyomi.data.track.EnhancedMangaTracker
import eu.kanade.tachiyomi.data.track.MangaTracker
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.shouldBe
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.unmockkObject
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.Arguments
import org.junit.jupiter.params.provider.EnumSource
import org.junit.jupiter.params.provider.MethodSource
import tachiyomi.data.handlers.anime.AnimeDatabaseHandler
import tachiyomi.data.handlers.manga.MangaDatabaseHandler
import java.util.stream.Stream

class TrackerIncomingPolicyTest {
    @BeforeEach
    fun prepare() {
        ContentSessions.provider = null
        TrackerIncomingInbox.plans.value.toList().forEach(TrackerIncomingInbox::dismiss)
        mockkObject(TrackerIncomingRows)
    }

    @AfterEach
    fun cleanup() {
        unmockkObject(TrackerIncomingRows)
        TrackerIncomingInbox.plans.value.toList().forEach(TrackerIncomingInbox::dismiss)
        ContentSessions.provider = null
    }

    @ParameterizedTest
    @MethodSource("gated")
    fun `gated services reject every incoming boundary before rows HTTP or commit`(
        stack: Stack,
        serviceId: Long,
    ) = runBlocking<Unit> {
        val account = mockk<BaseTracker>(
            moreInterfaces = arrayOf(
                MangaTracker::class,
                AnimeTracker::class,
                EnhancedMangaTracker::class,
                EnhancedAnimeTracker::class,
            ),
        )
        every { account.id } returns serviceId
        val observation = TrackerIncomingObservation.open(local(stack, serviceId)) { true }
        val plan = observation.preview(requireNotNull(observation.local.track).copy(progress = 1.0))
        shouldThrow<TrackerIncomingAccountContextException> { TrackerIncomingInbox.observe(stack, 11, account) }
        shouldThrow<TrackerIncomingAccountContextException> { TrackerIncomingInbox.claim(observation) }
        shouldThrow<TrackerIncomingAccountContextException> { TrackerIncomingInbox.offer(plan) }
        shouldThrow<TrackerIncomingAccountContextException> { TrackerIncomingInbox.confirm(plan, emptySet()) }
        shouldThrow<TrackerIncomingAccountContextException> { TrackerIncomingInbox.validate(observation) }
        var blocked = 0
        if (stack == Stack.MANGA) {
            val privacy = mockk<GetMangaIncognitoState>()
            every { privacy.await(null) } returns false
            val add = AddMangaTracks(mockk(), mockk(), mockk(), mockk(), mockk(), privacy, mockk(), {}, { blocked++ })
            val request = eu.kanade.tachiyomi.data.database.models.manga.MangaTrack.create(serviceId)
            add.bind(account as MangaTracker, request, 11)
            add.bindObserved(account as MangaTracker, request, 11, observation)
            add.matchObserved(mockk(), account as EnhancedMangaTracker, observation)
            coVerify(exactly = 0) { (account as MangaTracker).bind(any(), any()) }
            coVerify(exactly = 0) { (account as MangaTracker).refresh(any()) }
            coVerify(exactly = 0) { (account as EnhancedMangaTracker).match(any()) }
        } else {
            val privacy = mockk<GetAnimeIncognitoState>()
            every { privacy.await(null) } returns false
            val add = AddAnimeTracks(mockk(), mockk(), mockk(), mockk(), mockk(), privacy, mockk(), {}, { blocked++ })
            val request = eu.kanade.tachiyomi.data.database.models.anime.AnimeTrack.create(serviceId)
            add.bind(account as AnimeTracker, request, 11)
            add.bindObserved(account as AnimeTracker, request, 11, observation)
            add.matchObserved(mockk(), account as EnhancedAnimeTracker, observation)
            coVerify(exactly = 0) { (account as AnimeTracker).bind(any(), any()) }
            coVerify(exactly = 0) { (account as AnimeTracker).refresh(any()) }
            coVerify(exactly = 0) { (account as EnhancedAnimeTracker).match(any()) }
        }
        blocked shouldBe 3
        TrackerIncomingInbox.plans.value.isEmpty() shouldBe true
        coVerify(exactly = 0) { TrackerIncomingRows.observe(any<MangaDatabaseHandler>(), any(), any(), any()) }
        coVerify(exactly = 0) { TrackerIncomingRows.observe(any<AnimeDatabaseHandler>(), any(), any(), any()) }
        coVerify(exactly = 0) { TrackerIncomingRows.commitLegacy(any<MangaDatabaseHandler>(), any(), any()) }
        coVerify(exactly = 0) { TrackerIncomingRows.commitLegacy(any<AnimeDatabaseHandler>(), any(), any()) }
    }

    @ParameterizedTest
    @MethodSource("controlled")
    fun `controlled IDs keep the complete-context route`(stack: Stack, serviceId: Long) = runBlocking<Unit> {
        TrackerIncomingPolicy.permits(serviceId) shouldBe true
        val observation = TrackerIncomingObservation.open(local(stack, serviceId)) { true }
        TrackerIncomingInbox.offer(observation.preview(requireNotNull(observation.local.track).copy(progress = 1.0)))
        TrackerIncomingInbox.plans.value.single().local.trackerId shouldBe serviceId
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `query owner rejects stale results and reused objects while accepting the current result`(stack: Stack) {
        val oldOwner = Any()
        val newOwner = Any()
        val old = local(stack, 7)
        val current = old.copy()
        trackerIncomingSelectionCurrent(Result.success(listOf(current)), old, newOwner, newOwner, newOwner)
            .shouldBe(false)
        trackerIncomingSelectionCurrent(Result.success(listOf(old)), old, oldOwner, newOwner, newOwner) shouldBe false
        trackerIncomingSelectionCurrent(Result.success(listOf(old)), old, newOwner, newOwner, newOwner) shouldBe true
        trackerIncomingSelectionCurrent(null, old, newOwner, newOwner, newOwner) shouldBe false
        trackerIncomingSelectionCurrent(Result.failure(IllegalStateException()), old, newOwner, newOwner, newOwner)
            .shouldBe(false)
        val blocked = trackerIncomingSearchFailure(TrackerIncomingAccountContextException())
        (blocked is TrackerIncomingAccountContextException) shouldBe true
        trackerIncomingSearchFailure(IllegalStateException("controlled raw payload")).message shouldBe
            "Tracker search is unavailable. Search again."
    }

    private fun local(stack: Stack, serviceId: Long) = TrackerIncomingLocal(
        stack,
        "Controlled fixture",
        SecondaryContentIdentity(11, 1, "/title", editionGeneration = 1, editionBindings = emptySet()),
        serviceId,
        TrackerIncomingTrack(8, 11, serviceId, 100, null, "Controlled remote", 0.0, 12, 1, 0.0, "/remote", 0, 0, false),
        1,
        emptyList(),
    )

    companion object {
        @JvmStatic
        fun gated(): Stream<Arguments> = Stack.entries.flatMap { stack ->
            listOf(1L, 2L, 3L, 4L, 5L, 101L).map { Arguments.of(stack, it) }
        }.stream()

        @JvmStatic
        fun controlled(): Stream<Arguments> = Stack.entries.flatMap { stack ->
            listOf(7L, 181818L).map { Arguments.of(stack, it) }
        }.stream()
    }
}
