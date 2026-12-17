package eu.kanade.tachiyomi.ui.browse

import aniyomi.domain.sync.causal.ContentSessions
import aniyomi.domain.sync.causal.Stack
import cafe.adriel.voyager.core.annotation.InternalVoyagerApi
import cafe.adriel.voyager.core.model.ScreenModelStore
import eu.kanade.domain.source.anime.interactor.GetAnimeIncognitoState
import eu.kanade.domain.source.manga.interactor.GetMangaIncognitoState
import eu.kanade.domain.source.service.SourcePreferences
import eu.kanade.domain.sync.SecondaryContentRows
import eu.kanade.tachiyomi.animesource.AnimeSource
import eu.kanade.tachiyomi.source.MangaSource
import eu.kanade.tachiyomi.ui.browse.anime.source.browse.BrowseAnimeSourceScreenModel
import eu.kanade.tachiyomi.ui.browse.manga.source.browse.BrowseMangaSourceScreenModel
import eu.kanade.test.disposeAndJoinScreenModels
import io.kotest.matchers.shouldBe
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.unmockkObject
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.onSubscription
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
import tachiyomi.domain.library.model.LibraryDisplayMode
import tachiyomi.domain.source.anime.service.AnimeSourceManager
import tachiyomi.domain.source.manga.service.MangaSourceManager
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger

@OptIn(ExperimentalCoroutinesApi::class, InternalVoyagerApi::class)
class BrowseCategoryHoistTest {
    @BeforeEach
    fun prepare() {
        Dispatchers.setMain(UnconfinedTestDispatcher())
        ContentSessions.provider = null
        mockkObject(SecondaryContentRows)
    }

    @AfterEach
    fun cleanup() {
        ContentSessions.provider = null
        unmockkObject(SecondaryContentRows)
        Dispatchers.resetMain()
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `concurrent browse card subscribers share one categories subscription and lifetimes query`(stack: Stack) =
        runBlocking<Unit> {
            val holder = "BrowseCategoryHoist-${UUID.randomUUID()}"
            val system = Category(0, "", -1, 0, false)
            val firstCategory = Category(9, "Action", 0, 0, false)
            val secondCategory = Category(10, "Comedy", 1, 0, false)
            val categoriesFlow = MutableStateFlow(listOf(system, firstCategory))
            val upstreamSubscriptions = AtomicInteger(0)
            val lifetimeCalls = AtomicInteger(0)
            coEvery { SecondaryContentRows.categoryLifetimes(stack) } coAnswers {
                val n = lifetimeCalls.incrementAndGet()
                mapOf(9L to "life-$n")
            }

            val sourcePreferences = mockk<SourcePreferences>(relaxed = true)
            every { sourcePreferences.sourceDisplayMode().get() } returns LibraryDisplayMode.CompactGrid
            every { sourcePreferences.sourceDisplayMode().changes() } returns
                MutableStateFlow(LibraryDisplayMode.CompactGrid)
            every { sourcePreferences.hideInMangaLibraryItems().get() } returns false
            every { sourcePreferences.hideInAnimeLibraryItems().get() } returns false
            try {
                val model: Any = if (stack == Stack.MANGA) {
                    val manager = mockk<MangaSourceManager>()
                    every { manager.getOrStub(1) } returns mockk<MangaSource> { every { id } returns 1 }
                    val privacy = mockk<GetMangaIncognitoState>()
                    every { privacy.await(any()) } returns false
                    every { privacy.subscribe(any()) } returns MutableStateFlow(false)
                    val categories = mockk<GetMangaCategories>()
                    every { categories.subscribe() } returns categoriesFlow.onSubscription {
                        upstreamSubscriptions.incrementAndGet()
                    }
                    ScreenModelStore.getOrPut<BrowseMangaSourceScreenModel>(holder, "manga") {
                        BrowseMangaSourceScreenModel(
                            1,
                            null,
                            manager,
                            sourcePreferences,
                            libraryPreferences = mockk(),
                            getRemoteManga = mockk(),
                            getDuplicateLibraryManga = mockk(),
                            getCategories = categories,
                            getManga = mockk(),
                            networkToLocalManga = mockk(),
                            addTracks = mockk(),
                            getIncognitoState = privacy,
                        )
                    }
                } else {
                    val manager = mockk<AnimeSourceManager>()
                    every { manager.getOrStub(1) } returns mockk<AnimeSource> { every { id } returns 1 }
                    val privacy = mockk<GetAnimeIncognitoState>()
                    every { privacy.await(any()) } returns false
                    every { privacy.subscribe(any()) } returns MutableStateFlow(false)
                    val categories = mockk<GetAnimeCategories>()
                    every { categories.subscribe() } returns categoriesFlow.onSubscription {
                        upstreamSubscriptions.incrementAndGet()
                    }
                    ScreenModelStore.getOrPut<BrowseAnimeSourceScreenModel>(holder, "anime") {
                        BrowseAnimeSourceScreenModel(
                            1,
                            null,
                            manager,
                            sourcePreferences,
                            libraryPreferences = mockk(),
                            getRemoteAnime = mockk(),
                            getDuplicateAnimelibAnime = mockk(),
                            getCategories = categories,
                            getAnime = mockk(),
                            networkToLocalAnime = mockk(),
                            addTracks = mockk(),
                            getIncognitoState = privacy,
                        )
                    }
                }

                upstreamSubscriptions.get() shouldBe 0
                lifetimeCalls.get() shouldBe 0

                @Suppress("UNCHECKED_CAST")
                val shared = model.javaClass.getDeclaredField("sharedCategories").apply {
                    isAccessible = true
                }.get(model) as SharedFlow<Pair<List<Category>, Map<Long, String>>>

                val initial = withTimeout(5_000) {
                    List(5) { async { shared.first() } }.awaitAll()
                }
                initial.all { (cats, lifetimes) ->
                    cats == listOf(firstCategory) && lifetimes == mapOf(9L to "life-1")
                } shouldBe true
                upstreamSubscriptions.get() shouldBe 1
                lifetimeCalls.get() shouldBe 1

                val refreshed = List(5) {
                    async { shared.first { (cats, _) -> cats.size == 2 } }
                }
                categoriesFlow.value = listOf(system, firstCategory, secondCategory)
                val updated = withTimeout(5_000) { refreshed.awaitAll() }
                updated.all { (cats, lifetimes) ->
                    cats == listOf(firstCategory, secondCategory) && lifetimes == mapOf(9L to "life-2")
                } shouldBe true
                upstreamSubscriptions.get() shouldBe 1
                lifetimeCalls.get() shouldBe 2
            } finally {
                disposeAndJoinScreenModels(holder)
            }
        }
}
