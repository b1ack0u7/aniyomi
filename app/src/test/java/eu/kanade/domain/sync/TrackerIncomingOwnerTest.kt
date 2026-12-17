package eu.kanade.domain.sync

import aniyomi.data.sync.causal.TrackerIncomingRows
import aniyomi.domain.sync.causal.ContentSessions
import aniyomi.domain.sync.causal.SecondaryContentIdentity
import aniyomi.domain.sync.causal.Stack
import aniyomi.domain.sync.causal.TrackerIncomingChild
import aniyomi.domain.sync.causal.TrackerIncomingLocal
import aniyomi.domain.sync.causal.TrackerIncomingObservation
import aniyomi.domain.sync.causal.TrackerIncomingPlan
import aniyomi.domain.sync.causal.TrackerIncomingTrack
import eu.kanade.domain.source.anime.interactor.GetAnimeIncognitoState
import eu.kanade.domain.source.manga.interactor.GetMangaIncognitoState
import eu.kanade.tachiyomi.data.track.BaseTracker
import eu.kanade.tachiyomi.data.track.TrackerManager
import io.kotest.matchers.shouldBe
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.unmockkObject
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource
import tachiyomi.data.handlers.anime.AnimeDatabaseHandler
import tachiyomi.data.handlers.manga.MangaDatabaseHandler
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.InjektScope
import uy.kohesive.injekt.api.addSingleton
import uy.kohesive.injekt.registry.default.DefaultRegistrar

class TrackerIncomingOwnerTest {
    private val originalInjekt = Injekt
    private val tracker = mockk<BaseTracker>()

    @BeforeEach
    fun prepare() {
        ContentSessions.provider = null
        TrackerIncomingInbox.plans.value.toList().forEach(TrackerIncomingInbox::dismiss)
        Injekt = InjektScope(DefaultRegistrar())
        val manager = mockk<TrackerManager>()
        every { tracker.id } returns 7
        every { tracker.isLoggedIn } returns true
        every { tracker.getUsername() } returns "controlled-user"
        every { tracker.getPassword() } returns "controlled-test-password"
        every { manager.get(7) } returns tracker
        Injekt.addSingleton(manager)
        val mangaPrivacy = mockk<GetMangaIncognitoState>()
        val animePrivacy = mockk<GetAnimeIncognitoState>()
        every { mangaPrivacy.await(any()) } returns false
        every { animePrivacy.await(any()) } returns false
        Injekt.addSingleton(mangaPrivacy)
        Injekt.addSingleton(animePrivacy)
        val mangaHandler = mockk<MangaDatabaseHandler>()
        val animeHandler = mockk<AnimeDatabaseHandler>()
        Injekt.addSingleton(mangaHandler)
        Injekt.addSingleton(animeHandler)
        mockkObject(TrackerIncomingRows, SecondaryContentRows)
        coEvery { SecondaryContentRows.identity(any(), any(), any(), any()) } answers {
            local(firstArg(), secondArg()).parent
        }
        coEvery { SecondaryContentRows.current(any(), any()) } returns true
        coEvery { TrackerIncomingRows.observe(mangaHandler, any(), any(), any()) } answers {
            local(Stack.MANGA, secondArg())
        }
        coEvery { TrackerIncomingRows.observe(animeHandler, any(), any(), any()) } answers {
            local(Stack.ANIME, secondArg())
        }
    }

    @AfterEach
    fun cleanup() {
        TrackerIncomingInbox.plans.value.toList().forEach(TrackerIncomingInbox::dismiss)
        unmockkObject(TrackerIncomingRows, SecondaryContentRows)
        ContentSessions.provider = null
        Injekt = originalInjekt
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `response from an older request cannot cancel a newer pending review`(stack: Stack) = runBlocking<Unit> {
        val oldRequest = TrackerIncomingInbox.observe(stack, 1, tracker)
        val newRequest = TrackerIncomingInbox.observe(stack, 1, tracker)
        val newest = newRequest.preview(requireNotNull(newRequest.local.track).copy(progress = 2.0))
        TrackerIncomingInbox.offer(newest)
        offerLate(oldRequest, 1.0)
        TrackerIncomingInbox.plans.value.single() shouldBe newest
        newest.isCurrent shouldBe true
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `new request for another title does not expire a current public review`(stack: Stack) = runBlocking<Unit> {
        val first = TrackerIncomingInbox.observe(stack, 1, tracker)
        val second = TrackerIncomingInbox.observe(stack, 2, tracker)
        val firstPlan = first.preview(requireNotNull(first.local.track).copy(progress = 1.0))
        val secondPlan = second.preview(requireNotNull(second.local.track).copy(progress = 1.0))
        TrackerIncomingInbox.offer(firstPlan)
        TrackerIncomingInbox.offer(secondPlan)
        TrackerIncomingInbox.plans.value.toSet() shouldBe setOf(firstPlan, secondPlan)
        firstPlan.isCurrent shouldBe true
        secondPlan.isCurrent shouldBe true
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `expired entry callback cannot cancel a newer review before rejecting itself`(
        stack: Stack,
    ) = runBlocking<Unit> {
        val obsolete = TrackerIncomingEntry.capture(stack, 1, 1, "/title-1") { false }
        obsolete.close()
        val current = TrackerIncomingInbox.observe(stack, 1, tracker)
        val review = current.preview(requireNotNull(current.local.track).copy(progress = 1.0))
        TrackerIncomingInbox.offer(review)
        try {
            TrackerIncomingInbox.observe(stack, 1, tracker, obsolete)
        } catch (_: IllegalStateException) {
            Unit
        }
        TrackerIncomingInbox.plans.value.single() shouldBe review
        review.isCurrent shouldBe true
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `superseded offer cannot close a review published while its final account check was in flight`(
        stack: Stack,
    ) = runBlocking<Unit> {
        val oldRequest = TrackerIncomingInbox.observe(stack, 1, tracker)
        val oldPlan = oldRequest.preview(requireNotNull(oldRequest.local.track).copy(progress = 1.0))
        var newest: TrackerIncomingPlan? = null
        var interleaved = false
        every { tracker.getPassword() } answers {
            if (!interleaved) {
                interleaved = true
                runBlocking {
                    val freshRequest = TrackerIncomingInbox.observe(stack, 1, tracker)
                    val freshPlan = freshRequest.preview(requireNotNull(freshRequest.local.track).copy(progress = 2.0))
                    newest = freshPlan
                    TrackerIncomingInbox.offer(freshPlan)
                }
            }
            "controlled-test-password"
        }
        runCatching { TrackerIncomingInbox.offer(oldPlan) }
        interleaved shouldBe true
        (TrackerIncomingInbox.plans.value.single() === requireNotNull(newest)) shouldBe true
        requireNotNull(newest).isCurrent shouldBe true
        oldPlan.isCurrent shouldBe false
        TrackerIncomingInbox.offer(requireNotNull(newest))
        requireNotNull(newest).isCurrent shouldBe true
        (TrackerIncomingInbox.plans.value.single() === requireNotNull(newest)) shouldBe true
    }

    private suspend fun offerLate(observation: TrackerIncomingObservation, progress: Double) {
        var late: TrackerIncomingPlan? = null
        try {
            late = observation.preview(requireNotNull(observation.local.track).copy(progress = progress))
            TrackerIncomingInbox.offer(late)
        } catch (_: IllegalStateException) {
            late?.close()
        }
    }

    private fun local(stack: Stack, parent: Long): TrackerIncomingLocal {
        val identity = SecondaryContentIdentity(
            parent,
            1,
            "/title-$parent",
            editionGeneration = parent,
            editionBindings = emptySet(),
        )
        val track = TrackerIncomingTrack(
            parent, parent, 7, parent + 80, parent + 90, "Controlled tracker", 0.0,
            10, 1, 0.0, "/remote-$parent", 0, 0, false,
        )
        return TrackerIncomingLocal(
            stack,
            "Controlled title",
            identity,
            7,
            track,
            1,
            listOf(
                TrackerIncomingChild(
                    identity.copy(
                        itemId = parent + 10,
                        itemUrl = "/child",
                        itemGeneration = parent + 10,
                        itemBindings = emptySet(),
                    ),
                    "Child",
                    1.0,
                    false,
                    0,
                    0,
                ),
            ),
        )
    }
}
