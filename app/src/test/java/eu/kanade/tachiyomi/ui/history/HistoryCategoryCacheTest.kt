package eu.kanade.tachiyomi.ui.history

import aniyomi.domain.sync.causal.CategoryReferenceSafety
import aniyomi.domain.sync.causal.ContentSessions
import aniyomi.domain.sync.causal.SecondaryContentIdentity
import aniyomi.domain.sync.causal.Stack
import cafe.adriel.voyager.core.annotation.InternalVoyagerApi
import cafe.adriel.voyager.core.model.ScreenModelStore
import eu.kanade.domain.source.anime.interactor.GetAnimeIncognitoState
import eu.kanade.domain.source.manga.interactor.GetMangaIncognitoState
import eu.kanade.domain.source.service.SourcePreferences
import eu.kanade.domain.sync.SecondaryContentRows
import eu.kanade.domain.sync.showIncognitoBlocked
import eu.kanade.domain.sync.showSecondaryRouteBlocked
import eu.kanade.domain.sync.showStaleViewBlocked
import eu.kanade.domain.sync.showSyncRouteBlocked
import eu.kanade.presentation.history.anime.AnimeHistoryUiModel
import eu.kanade.presentation.history.manga.MangaHistoryUiModel
import eu.kanade.tachiyomi.ui.history.anime.AnimeHistoryScreenModel
import eu.kanade.tachiyomi.ui.history.manga.MangaHistoryScreenModel
import eu.kanade.test.disposeAndJoinScreenModels
import io.kotest.matchers.shouldBe
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.mockkStatic
import io.mockk.unmockkObject
import io.mockk.unmockkStatic
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withTimeout
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource
import tachiyomi.domain.category.anime.interactor.GetAnimeCategories
import tachiyomi.domain.category.manga.interactor.GetMangaCategories
import tachiyomi.domain.category.model.Category
import tachiyomi.domain.entries.anime.interactor.GetAnime
import tachiyomi.domain.entries.anime.model.Anime
import tachiyomi.domain.entries.anime.model.AnimeCover
import tachiyomi.domain.entries.manga.interactor.GetManga
import tachiyomi.domain.entries.manga.model.Manga
import tachiyomi.domain.entries.manga.model.MangaCover
import tachiyomi.domain.history.anime.interactor.GetAnimeHistory
import tachiyomi.domain.history.anime.model.AnimeHistoryWithRelations
import tachiyomi.domain.history.manga.interactor.GetMangaHistory
import tachiyomi.domain.history.manga.model.MangaHistoryWithRelations
import tachiyomi.domain.history.model.HistoryEntryIdentity
import tachiyomi.domain.library.service.LibraryPreferences
import java.util.Date
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger

@OptIn(ExperimentalCoroutinesApi::class, InternalVoyagerApi::class)
class HistoryCategoryCacheTest {
    private var previousAvailability = emptyMap<Stack, Boolean>()

    @BeforeEach
    fun prepare() {
        Dispatchers.setMain(UnconfinedTestDispatcher())
        ContentSessions.provider = null
        previousAvailability = Stack.entries.associateWith(CategoryReferenceSafety::allowed)
        Stack.entries.forEach { CategoryReferenceSafety.setAllowed(it, false) }
        mockkStatic("eu.kanade.domain.sync.SecondaryRouteGateKt")
        every { showSecondaryRouteBlocked() } returns Unit
        every { showIncognitoBlocked() } returns Unit
        every { showSyncRouteBlocked() } returns Unit
        every { showStaleViewBlocked() } returns Unit
        mockkObject(SecondaryContentRows)
        coEvery { SecondaryContentRows.current(any(), any()) } returns true
        coEvery { SecondaryContentRows.categoryLifetimes(any()) } returns mapOf(0L to "system", 9L to "category-life")
    }

    @AfterEach
    fun cleanup() {
        ContentSessions.provider = null
        previousAvailability.forEach { (stack, available) -> CategoryReferenceSafety.setAllowed(stack, available) }
        unmockkObject(SecondaryContentRows)
        unmockkStatic("eu.kanade.domain.sync.SecondaryRouteGateKt")
        Dispatchers.resetMain()
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `multiple history rows for the same parent query parent categories only once`(stack: Stack) =
        runBlocking<Unit> {
            val holder = "HistoryCategoryCache-${UUID.randomUUID()}"
            val category = Category(9, "Public category", 0, 0, false)
            val categoryCalls = ConcurrentHashMap<Long, AtomicInteger>()
            val parent1Identity = SecondaryContentIdentity(
                1,
                1,
                "/title-1",
                editionGeneration = 4,
                editionBindings = emptySet(),
            )
            val parent2Identity = SecondaryContentIdentity(
                2,
                1,
                "/title-2",
                editionGeneration = 5,
                editionBindings = emptySet(),
            )
            val sourcePreferences = mockk<SourcePreferences>()
            every { sourcePreferences.incognitoMangaExtensions().get() } returns emptySet()
            every { sourcePreferences.incognitoAnimeExtensions().get() } returns emptySet()
            every { sourcePreferences.incognitoMangaExtensions().changes() } returns MutableStateFlow(emptySet())
            every { sourcePreferences.incognitoAnimeExtensions().changes() } returns MutableStateFlow(emptySet())
            val libraryPreferences = mockk<LibraryPreferences>()
            every { libraryPreferences.defaultMangaCategory().get() } returns -1
            every { libraryPreferences.defaultAnimeCategory().get() } returns -1
            try {
                if (stack == Stack.MANGA) {
                    val rows = listOf(
                        MangaHistoryWithRelations(
                            11, 101, 1, "Title 1", 1.0, Date(1000), 0, MangaCover(1, 1, false, null, 0),
                            HistoryEntryIdentity(1, "/title-1", "/ch-1"), parent1Identity,
                        ),
                        MangaHistoryWithRelations(
                            12, 102, 1, "Title 1", 2.0, Date(2000), 0, MangaCover(1, 1, false, null, 0),
                            HistoryEntryIdentity(1, "/title-1", "/ch-2"), parent1Identity,
                        ),
                        MangaHistoryWithRelations(
                            13, 103, 1, "Title 1", 3.0, Date(3000), 0, MangaCover(1, 1, false, null, 0),
                            HistoryEntryIdentity(1, "/title-1", "/ch-3"), parent1Identity,
                        ),
                        MangaHistoryWithRelations(
                            14, 104, 2, "Title 2", 1.0, Date(4000), 0, MangaCover(2, 1, false, null, 0),
                            HistoryEntryIdentity(1, "/title-2", "/ch-4"), parent2Identity,
                        ),
                    )
                    val history = mockk<GetMangaHistory>()
                    every { history.subscribe(any()) } returns MutableStateFlow(rows)
                    val categories = mockk<GetMangaCategories>()
                    coEvery { categories.await() } returns listOf(category)
                    coEvery { categories.await(any()) } answers {
                        categoryCalls.computeIfAbsent(firstArg()) { AtomicInteger() }.incrementAndGet()
                        listOf(category)
                    }
                    every { categories.subscribe() } returns MutableStateFlow(listOf(category))
                    val getManga = mockk<GetManga>()
                    coEvery { getManga.await(1) } returns Manga.create().copy(id = 1, source = 1, url = "/title-1")
                    coEvery { getManga.await(2) } returns Manga.create().copy(id = 2, source = 1, url = "/title-2")
                    val privacy = mockk<GetMangaIncognitoState>()
                    every { privacy.await(any()) } returns false
                    every { privacy.subscribe(any()) } returns MutableStateFlow(false)
                    val model = ScreenModelStore.getOrPut<MangaHistoryScreenModel>(holder, "manga") {
                        MangaHistoryScreenModel(
                            addTracks = mockk(),
                            getCategories = categories,
                            getDuplicateLibraryManga = mockk(),
                            getHistory = history,
                            getManga = getManga,
                            getNextChapters = mockk(),
                            libraryPreferences = libraryPreferences,
                            removeHistory = mockk(),
                            sourceManager = mockk(),
                            getIncognitoState = privacy,
                            sourcePreferences = sourcePreferences,
                        )
                    }
                    val rendered = withTimeout(5_000) {
                        model.state.first { state ->
                            state.list?.count { it is MangaHistoryUiModel.Item } == 4
                        }
                    }
                    rendered.list!!.count { it is MangaHistoryUiModel.Item } shouldBe 4
                } else {
                    val rows = listOf(
                        AnimeHistoryWithRelations(
                            11, 101, 1, "Title 1", 1.0, Date(1000), AnimeCover(1, 1, false, null, 0),
                            HistoryEntryIdentity(1, "/title-1", "/ep-1"), parent1Identity,
                        ),
                        AnimeHistoryWithRelations(
                            12, 102, 1, "Title 1", 2.0, Date(2000), AnimeCover(1, 1, false, null, 0),
                            HistoryEntryIdentity(1, "/title-1", "/ep-2"), parent1Identity,
                        ),
                        AnimeHistoryWithRelations(
                            13, 103, 1, "Title 1", 3.0, Date(3000), AnimeCover(1, 1, false, null, 0),
                            HistoryEntryIdentity(1, "/title-1", "/ep-3"), parent1Identity,
                        ),
                        AnimeHistoryWithRelations(
                            14, 104, 2, "Title 2", 1.0, Date(4000), AnimeCover(2, 1, false, null, 0),
                            HistoryEntryIdentity(1, "/title-2", "/ep-4"), parent2Identity,
                        ),
                    )
                    val history = mockk<GetAnimeHistory>()
                    every { history.subscribe(any()) } returns MutableStateFlow(rows)
                    val categories = mockk<GetAnimeCategories>()
                    coEvery { categories.await() } returns listOf(category)
                    coEvery { categories.await(any()) } answers {
                        categoryCalls.computeIfAbsent(firstArg()) { AtomicInteger() }.incrementAndGet()
                        listOf(category)
                    }
                    every { categories.subscribe() } returns MutableStateFlow(listOf(category))
                    val getAnime = mockk<GetAnime>()
                    coEvery { getAnime.await(1) } returns Anime.create().copy(id = 1, source = 1, url = "/title-1")
                    coEvery { getAnime.await(2) } returns Anime.create().copy(id = 2, source = 1, url = "/title-2")
                    val privacy = mockk<GetAnimeIncognitoState>()
                    every { privacy.await(any()) } returns false
                    every { privacy.subscribe(any()) } returns MutableStateFlow(false)
                    val model = ScreenModelStore.getOrPut<AnimeHistoryScreenModel>(holder, "anime") {
                        AnimeHistoryScreenModel(
                            addTracks = mockk(),
                            getCategories = categories,
                            getDuplicateLibraryAnime = mockk(),
                            getHistory = history,
                            getAnime = getAnime,
                            getNextEpisodes = mockk(),
                            libraryPreferences = libraryPreferences,
                            removeHistory = mockk(),
                            sourceManager = mockk(),
                            getIncognitoState = privacy,
                            sourcePreferences = sourcePreferences,
                        )
                    }
                    val rendered = withTimeout(5_000) {
                        model.state.first { state ->
                            state.list?.count { it is AnimeHistoryUiModel.Item } == 4
                        }
                    }
                    rendered.list!!.count { it is AnimeHistoryUiModel.Item } shouldBe 4
                }
                categoryCalls[1L]?.get() shouldBe 1
                categoryCalls[2L]?.get() shouldBe 1
            } finally {
                disposeAndJoinScreenModels(holder)
            }
        }
}
