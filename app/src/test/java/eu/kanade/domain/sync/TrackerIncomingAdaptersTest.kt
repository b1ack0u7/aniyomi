package eu.kanade.domain.sync

import aniyomi.data.sync.causal.TrackerIncomingRows
import aniyomi.domain.sync.causal.ContentSessions
import aniyomi.domain.sync.causal.ContentSyncProvider
import aniyomi.domain.sync.causal.SecondaryContentIdentity
import aniyomi.domain.sync.causal.Stack
import aniyomi.domain.sync.causal.TrackerIncomingChild
import aniyomi.domain.sync.causal.TrackerIncomingCommit
import aniyomi.domain.sync.causal.TrackerIncomingLocal
import aniyomi.domain.sync.causal.TrackerIncomingObservation
import aniyomi.domain.sync.causal.TrackerIncomingResult
import eu.kanade.domain.source.anime.interactor.GetAnimeIncognitoState
import eu.kanade.domain.source.manga.interactor.GetMangaIncognitoState
import eu.kanade.domain.source.service.SourcePreferences
import eu.kanade.domain.track.anime.interactor.AddAnimeTracks
import eu.kanade.domain.track.anime.interactor.RefreshAnimeTracks
import eu.kanade.domain.track.manga.interactor.AddMangaTracks
import eu.kanade.domain.track.manga.interactor.RefreshMangaTracks
import eu.kanade.tachiyomi.data.track.AnimeTracker
import eu.kanade.tachiyomi.data.track.BaseTracker
import eu.kanade.tachiyomi.data.track.MangaTracker
import eu.kanade.tachiyomi.data.track.Tracker
import eu.kanade.tachiyomi.data.track.TrackerManager
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.shouldBe
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.unmockkObject
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource
import tachiyomi.core.common.preference.Preference
import tachiyomi.data.handlers.anime.AnimeDatabaseHandler
import tachiyomi.data.handlers.manga.MangaDatabaseHandler
import tachiyomi.domain.track.anime.interactor.GetAnimeTracks
import tachiyomi.domain.track.manga.interactor.GetMangaTracks
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.InjektScope
import uy.kohesive.injekt.api.addSingleton
import uy.kohesive.injekt.registry.default.DefaultRegistrar

class TrackerIncomingAdaptersTest {
    private val originalInjekt = Injekt
    private val manager = mockk<TrackerManager>()
    private val mangaAccount = mockk<BaseTracker>(moreInterfaces = arrayOf(MangaTracker::class))
    private val mangaService = mangaAccount as MangaTracker
    private val animeAccount = mockk<BaseTracker>(moreInterfaces = arrayOf(AnimeTracker::class))
    private val animeService = animeAccount as AnimeTracker
    private val mangaPrivacy = mockk<GetMangaIncognitoState>()
    private val animePrivacy = mockk<GetAnimeIncognitoState>()
    private val mangaTracks = mockk<GetMangaTracks>()
    private val animeTracks = mockk<GetAnimeTracks>()
    private val mangaHandler = mockk<MangaDatabaseHandler>()
    private val animeHandler = mockk<AnimeDatabaseHandler>()
    private val sourcePreferences = mockk<SourcePreferences>()
    private var localMutation: (TrackerIncomingLocal) -> TrackerIncomingLocal = { it }
    private var privateSource = false
    private var currentStack = Stack.MANGA
    private val commits = mutableListOf<TrackerIncomingCommit>()

    @BeforeEach
    fun prepare() {
        Injekt = InjektScope(DefaultRegistrar())
        ContentSessions.provider = null
        TrackerIncomingInbox.plans.value.toList().forEach(TrackerIncomingInbox::dismiss)
        for (tracker in listOf(mangaService as Tracker, animeService as Tracker)) {
            every { tracker.id } returns 7
            every { tracker.isLoggedIn } returns true
            every { tracker.getUsername() } returns "controlled-fixture-user"
            every { tracker.getPassword() } returns "controlled-fixture-secret"
        }
        every { (mangaService as Tracker).mangaService } returns mangaService
        every { (animeService as Tracker).animeService } returns animeService
        every { manager.get(7) } answers { service(currentStack) }
        every { mangaPrivacy.await(any()) } answers { firstArg<Long?>() == 1L && privateSource }
        every { animePrivacy.await(any()) } answers { firstArg<Long?>() == 1L && privateSource }
        Injekt.addSingleton(manager)
        Injekt.addSingleton(mangaPrivacy)
        Injekt.addSingleton(animePrivacy)
        Injekt.addSingleton(mangaHandler)
        Injekt.addSingleton(animeHandler)
        mockkObject(TrackerIncomingRows, SecondaryContentRows)
        coEvery { SecondaryContentRows.identity(any(), any(), any(), any()) } answers {
            local(firstArg()).parent
        }
        coEvery { SecondaryContentRows.current(any(), any()) } returns true
        coEvery { TrackerIncomingRows.observe(mangaHandler, 11, 7, any()) } answers {
            check(arg<(Long) -> Boolean>(3)(1))
            localMutation(local(Stack.MANGA))
        }
        coEvery { TrackerIncomingRows.observe(animeHandler, 11, 7, any()) } answers {
            check(arg<(Long) -> Boolean>(3)(1))
            localMutation(local(Stack.ANIME))
        }
        coEvery { TrackerIncomingRows.commitLegacy(mangaHandler, any(), any()) } answers {
            check(arg<() -> Boolean>(2)())
            commits += secondArg<TrackerIncomingCommit>()
            TrackerIncomingResult.APPLIED
        }
        coEvery { TrackerIncomingRows.commitLegacy(animeHandler, any(), any()) } answers {
            check(arg<() -> Boolean>(2)())
            commits += secondArg<TrackerIncomingCommit>()
            TrackerIncomingResult.APPLIED
        }
        coEvery { mangaTracks.await(11) } returns listOf(mangaTrack())
        coEvery { animeTracks.await(11) } returns listOf(animeTrack())
        coEvery { mangaService.refresh(any()) } answers { mangaDb(progress = 2.0) }
        coEvery { animeService.refresh(any()) } answers { animeDb(progress = 2.0) }
        coEvery { mangaService.bind(any(), any()) } answers { mangaDb(progress = 2.0) }
        coEvery { animeService.bind(any(), any()) } answers { animeDb(progress = 2.0) }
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
    fun `refresh stages exact remote discrepancies without write or echo until explicit selection`(
        stack: Stack,
    ) = runBlocking<Unit> {
        currentStack = stack
        refresh(stack) shouldHaveSize 0
        val plan = TrackerIncomingInbox.plans.value.single()
        plan.remote.progress shouldBe 2.0
        plan.differences.map { it.identity.itemId } shouldBe listOf(21L, 22L)
        commits shouldHaveSize 0
        TrackerIncomingInbox.confirm(plan, setOf(22)) shouldBe TrackerIncomingResult.APPLIED
        commits.single().choices shouldBe mapOf(22L to true)
        commits.single().commands shouldHaveSize 0
        verifyNoEcho(stack)
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `physical target replacement during controlled refresh cannot offer old response`(
        stack: Stack,
    ) = runBlocking<Unit> {
        currentStack = stack
        val entered = CompletableDeferred<Unit>()
        val resume = CompletableDeferred<Unit>()
        if (stack == Stack.MANGA) {
            coEvery { mangaService.refresh(any()) } coAnswers {
                entered.complete(Unit)
                resume.await()
                mangaDb(progress = 2.0)
            }
        } else {
            coEvery { animeService.refresh(any()) } coAnswers {
                entered.complete(Unit)
                resume.await()
                animeDb(progress = 2.0)
            }
        }
        val result = async(start = CoroutineStart.UNDISPATCHED) { refresh(stack) }
        entered.await()
        localMutation = { it.copy(parent = it.parent.copy(editionGeneration = 99)) }
        resume.complete(Unit)
        result.await() shouldHaveSize 1
        TrackerIncomingInbox.plans.value shouldHaveSize 0
        commits shouldHaveSize 0
        verifyNoEcho(stack)
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `source privacy blocks fetch while unrelated private source configuration does not block public target`(
        stack: Stack,
    ) = runBlocking<Unit> {
        currentStack = stack
        privateSource = true
        refresh(stack) shouldHaveSize 1
        if (stack == Stack.MANGA) {
            coVerify(exactly = 0) { mangaService.refresh(any()) }
        } else {
            coVerify(exactly = 0) { animeService.refresh(any()) }
        }
        privateSource = false
        every { sourcePreferences.incognitoMangaExtensions().get() } returns setOf("other.private.fixture")
        every { sourcePreferences.incognitoAnimeExtensions().get() } returns setOf("other.private.fixture")
        refresh(stack) shouldHaveSize 0
        TrackerIncomingInbox.plans.value shouldHaveSize 1
        commits shouldHaveSize 0
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `account ABA during fetch rejects response even when final credentials equal original`(
        stack: Stack,
    ) = runBlocking<Unit> {
        currentStack = stack
        var value = "original"
        val delegate = mockk<Preference<String>>()
        every { delegate.get() } answers { value }
        every { delegate.set(any()) } answers { value = firstArg() }
        val credential = TrackerIncomingAccounts.protect(7, delegate)
        if (stack == Stack.MANGA) {
            coEvery { mangaService.refresh(any()) } answers {
                credential.set("replacement")
                credential.set("original")
                mangaDb(progress = 2.0)
            }
        } else {
            coEvery { animeService.refresh(any()) } answers {
                credential.set("replacement")
                credential.set("original")
                animeDb(progress = 2.0)
            }
        }
        refresh(stack) shouldHaveSize 1
        TrackerIncomingInbox.plans.value shouldHaveSize 0
        commits shouldHaveSize 0
        verifyNoEcho(stack)
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `explicit association bind stages import and never sends inferred local progress or dates`(
        stack: Stack,
    ) = runBlocking<Unit> {
        currentStack = stack
        localMutation = { it.copy(track = null, trackGeneration = null) }
        if (stack == Stack.MANGA) {
            val original = mangaDb()
            coEvery { TrackerIncomingRows.observe(mangaHandler, 11, 7, any()) } answers {
                check(arg<(Long) -> Boolean>(3)(1))
                original.remote_id = 999
                localMutation(local(stack))
            }
            coEvery { mangaService.bind(any(), false) } answers {
                val command = firstArg<eu.kanade.tachiyomi.data.database.models.manga.MangaTrack>()
                (command === original) shouldBe false
                command.remote_id shouldBe 100
                mangaDb(progress = 2.0)
            }
            AddMangaTracks(mockk(), mockk(), mockk(), manager, mockk(), mangaPrivacy, sourcePreferences, {}).bind(
                mangaService,
                original,
                11,
            )
        } else {
            val original = animeDb()
            coEvery { TrackerIncomingRows.observe(animeHandler, 11, 7, any()) } answers {
                check(arg<(Long) -> Boolean>(3)(1))
                original.remote_id = 999
                localMutation(local(stack))
            }
            coEvery { animeService.bind(any(), false) } answers {
                val command = firstArg<eu.kanade.tachiyomi.data.database.models.anime.AnimeTrack>()
                (command === original) shouldBe false
                command.remote_id shouldBe 100
                animeDb(progress = 2.0)
            }
            AddAnimeTracks(mockk(), mockk(), mockk(), manager, mockk(), animePrivacy, sourcePreferences, {}).bind(
                animeService,
                original,
                11,
            )
        }
        commits shouldHaveSize 0
        TrackerIncomingInbox.plans.value shouldHaveSize 1
        TrackerIncomingInbox.confirm(TrackerIncomingInbox.plans.value.single(), emptySet())
        commits.single().choices shouldBe emptyMap()
        verifyNoEcho(stack)
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `closing a sheet expires retained fetch capability without closing a newer sheet`(
        stack: Stack,
    ) = runBlocking<Unit> {
        currentStack = stack
        val parent = TrackerIncomingEntry.capture(stack, 11, 1, "/controlled/title") { false }
        try {
            val token = parent.token()
            val entry = requireNotNull(TrackerIncomingEntry.resolve(token))
            val entered = CompletableDeferred<Unit>()
            val resume = CompletableDeferred<Unit>()
            if (stack == Stack.MANGA) {
                coEvery { mangaService.refresh(any()) } coAnswers {
                    entered.complete(Unit)
                    resume.await()
                    mangaDb(progress = 2.0)
                }
            } else {
                coEvery { animeService.refresh(any()) } coAnswers {
                    entered.complete(Unit)
                    resume.await()
                    animeDb(progress = 2.0)
                }
            }
            val old = async(start = CoroutineStart.UNDISPATCHED) { refresh(stack, entry) }
            entered.await()
            TrackerIncomingEntry.release(token)
            entry.isCurrent shouldBe false
            parent.isCurrent shouldBe true
            val newToken = parent.token()
            val newEntry = requireNotNull(TrackerIncomingEntry.resolve(newToken))
            coEvery { mangaService.refresh(any()) } answers { mangaDb(progress = 2.0) }
            coEvery { animeService.refresh(any()) } answers { animeDb(progress = 2.0) }
            refresh(stack, newEntry) shouldHaveSize 0
            val newPlan = TrackerIncomingInbox.plans.value.single()
            resume.complete(Unit)
            old.await() shouldHaveSize 1
            TrackerIncomingInbox.plans.value.single() shouldBe newPlan
            newPlan.isCurrent shouldBe true
            commits shouldHaveSize 0
            verifyNoEcho(stack)
        } finally {
            parent.close()
        }
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `caller mutation during await cannot replace the explicitly selected child`(stack: Stack) = runBlocking<Unit> {
        val entered = CompletableDeferred<Unit>()
        val resume = CompletableDeferred<Unit>()
        var pause = false
        ContentSessions.provider = ContentSyncProvider { _, _, _ ->
            if (pause) {
                pause = false
                entered.complete(Unit)
                resume.await()
            }
            null
        }
        val observed = TrackerIncomingObservation.open(local(stack)) { true }
        val plan = observed.preview(requireNotNull(observed.local.track).copy(progress = 2.0))
        val selected = mutableSetOf(21L)
        var committed: TrackerIncomingCommit? = null
        pause = true
        val result = async(start = CoroutineStart.UNDISPATCHED) {
            plan.confirm(selected) { request, current ->
                current() shouldBe true
                committed = request
                TrackerIncomingResult.APPLIED
            }
        }
        entered.await()
        selected.clear()
        selected += 22L
        resume.complete(Unit)
        result.await() shouldBe TrackerIncomingResult.APPLIED
        requireNotNull(committed).choices shouldBe mapOf(21L to true)
        requireNotNull(committed).commands shouldHaveSize 0
    }

    private suspend fun refresh(stack: Stack, entry: TrackerIncomingEntry? = null) = if (stack == Stack.MANGA) {
        RefreshMangaTracks(mangaTracks, manager, mockk(), mockk(), mangaPrivacy, sourcePreferences, {}).await(11, entry)
    } else {
        RefreshAnimeTracks(animeTracks, manager, mockk(), mockk(), animePrivacy, sourcePreferences, {}).await(11, entry)
    }

    private fun service(stack: Stack) = if (stack == Stack.MANGA) mangaAccount else animeAccount

    private fun verifyNoEcho(stack: Stack) {
        if (stack == Stack.MANGA) {
            coVerify(exactly = 0) { mangaService.update(any(), any()) }
            coVerify(exactly = 0) { mangaService.setRemoteLastChapterRead(any(), any()) }
            coVerify(exactly = 0) { mangaService.setRemoteStartDate(any(), any()) }
        } else {
            coVerify(exactly = 0) { animeService.update(any(), any()) }
            coVerify(exactly = 0) { animeService.setRemoteLastEpisodeSeen(any(), any()) }
            coVerify(exactly = 0) { animeService.setRemoteStartDate(any(), any()) }
        }
    }

    private fun local(stack: Stack): TrackerIncomingLocal {
        val parent =
            SecondaryContentIdentity(11, 1, "/controlled/title", editionGeneration = 1, editionBindings = emptySet())
        val track = if (stack == Stack.MANGA) mangaTrack().incoming() else animeTrack().incoming()
        return TrackerIncomingLocal(
            stack,
            "Controlled public title",
            parent,
            7,
            track,
            8,
            listOf(21L, 22L).mapIndexed { index, id ->
                TrackerIncomingChild(
                    parent.copy(
                        itemId = id,
                        itemUrl = "/controlled/$id",
                        itemGeneration = id,
                        itemBindings = emptySet(),
                    ),
                    "Controlled child ${index + 1}",
                    (index + 1).toDouble(),
                    false,
                    17,
                    1,
                )
            },
        )
    }

    private fun mangaTrack() = tachiyomi.domain.track.manga.model.MangaTrack(
        8, 11, 7, 100, 200, "Controlled remote", 0.0, 12, 1, 0.0, "/controlled/remote", 0, 0, false,
    )
    private fun animeTrack() = tachiyomi.domain.track.anime.model.AnimeTrack(
        8, 11, 7, 100, 200, "Controlled remote", 0.0, 12, 1, 0.0, "/controlled/remote", 0, 0, false,
    )
    private fun mangaDb(
        progress: Double = 0.0,
    ) = eu.kanade.tachiyomi.data.database.models.manga.MangaTrack.create(7).apply {
        id = 8
        manga_id = 11
        remote_id = 100
        library_id = 200
        title = "Controlled remote"
        last_chapter_read = progress
        total_chapters = 12
        status = 1
        tracking_url = "/controlled/remote"
    }
    private fun animeDb(
        progress: Double = 0.0,
    ) = eu.kanade.tachiyomi.data.database.models.anime.AnimeTrack.create(7).apply {
        id = 8
        anime_id = 11
        remote_id = 100
        library_id = 200
        title = "Controlled remote"
        last_episode_seen = progress
        total_episodes = 12
        status = 1
        tracking_url = "/controlled/remote"
    }
}
