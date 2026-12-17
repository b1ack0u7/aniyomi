package eu.kanade.tachiyomi.ui.category

import aniyomi.domain.sync.causal.ContentPrivacyBoundary
import aniyomi.domain.sync.causal.ContentSessions
import aniyomi.domain.sync.causal.ContentSyncProvider
import aniyomi.domain.sync.causal.Stack
import eu.kanade.domain.base.BasePreferences
import eu.kanade.domain.sync.SecondaryRouteGate
import eu.kanade.tachiyomi.ui.category.anime.AnimeCategoryScreenModel
import eu.kanade.tachiyomi.ui.category.manga.MangaCategoryScreenModel
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource
import tachiyomi.domain.category.anime.interactor.CreateAnimeCategoryWithName
import tachiyomi.domain.category.anime.interactor.GetAnimeCategories
import tachiyomi.domain.category.anime.interactor.ReorderAnimeCategory
import tachiyomi.domain.category.anime.repository.AnimeCategoryRepository
import tachiyomi.domain.category.manga.interactor.CreateMangaCategoryWithName
import tachiyomi.domain.category.manga.interactor.GetMangaCategories
import tachiyomi.domain.category.manga.interactor.ReorderMangaCategory
import tachiyomi.domain.category.manga.repository.MangaCategoryRepository
import tachiyomi.domain.category.model.Category
import tachiyomi.domain.library.anime.model.AnimeLibrarySort
import tachiyomi.domain.library.manga.model.MangaLibrarySort
import tachiyomi.domain.library.service.LibraryPreferences

class CategoryAwaitBoundaryTest {
    @BeforeEach
    fun mainDispatcher() {
        Dispatchers.setMain(StandardTestDispatcher())
        ContentSessions.provider = null
    }

    @AfterEach
    fun cleanup() {
        ContentSessions.provider = null
        Dispatchers.resetMain()
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `category screen create cannot write after privacy ABA during real interactor lookup`(stack: Stack) = runTest {
        val fixture = Fixture { ContentPrivacyBoundary.change { Unit } }
        if (stack == Stack.MANGA) {
            val model = fixture.manga()
            model.createCategory("New")
            runCurrent()
            coVerify(exactly = 0) { fixture.mangaRepository.insertMangaCategory(any()) }
            model.onDispose()
        } else {
            val model = fixture.anime()
            model.createCategory("New")
            runCurrent()
            coVerify(exactly = 0) { fixture.animeRepository.insertAnimeCategory(any()) }
            model.onDispose()
        }
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `category screen reorder cannot write after provider ABA during real interactor lookup`(
        stack: Stack,
    ) = runTest {
        val fixture = Fixture {
            ContentSessions.provider = ContentSyncProvider { _, _, _ -> null }
            ContentSessions.provider = null
        }
        if (stack == Stack.MANGA) {
            val model = fixture.manga()
            model.changeOrder(fixture.first, 1)
            runCurrent()
            coVerify(exactly = 0) { fixture.mangaRepository.updatePartialMangaCategories(any()) }
            model.onDispose()
        } else {
            val model = fixture.anime()
            model.changeOrder(fixture.first, 1)
            runCurrent()
            coVerify(exactly = 0) { fixture.animeRepository.updatePartialAnimeCategories(any()) }
            model.onDispose()
        }
    }

    private class Fixture(onRead: () -> Unit) {
        val first = Category(id = 1, name = "First", order = 0, flags = 0, hidden = false)
        private val second = first.copy(id = 2, name = "Second", order = 1)
        val mangaRepository = mockk<MangaCategoryRepository>(relaxed = true)
        val animeRepository = mockk<AnimeCategoryRepository>(relaxed = true)
        private val base = mockk<BasePreferences>()
        private val preferences = mockk<LibraryPreferences>(relaxed = true)
        private val mangaCategories = mockk<GetMangaCategories>()
        private val animeCategories = mockk<GetAnimeCategories>()

        init {
            every { base.incognitoMode().get() } returns false
            every { base.incognitoMode().changes() } returns MutableStateFlow(false)
            every { preferences.hideHiddenCategoriesSettings().get() } returns false
            every { preferences.mangaSortingMode().get() } returns MangaLibrarySort.default
            every { preferences.animeSortingMode().get() } returns AnimeLibrarySort.default
            every { mangaCategories.subscribe() } returns emptyFlow()
            every { animeCategories.subscribe() } returns emptyFlow()
            coEvery { mangaRepository.getAllMangaCategories() } coAnswers {
                onRead()
                listOf(first, second)
            }
            coEvery { animeRepository.getAllAnimeCategories() } coAnswers {
                onRead()
                listOf(first, second)
            }
        }

        fun manga() = MangaCategoryScreenModel(
            observedReferences = { emptyMap() },
            affectedReferences = { emptyList() },
            refreshReferences = { true },
            getAllCategories = mangaCategories,
            getVisibleCategories = mockk(),
            createCategoryWithName = CreateMangaCategoryWithName(mangaRepository, preferences),
            hideCategory = mockk(),
            deleteCategory = mockk(),
            reorderCategory = ReorderMangaCategory(mangaRepository),
            renameCategory = mockk(),
            libraryPreferences = preferences,
            basePreferences = base,
            mutationGate = SecondaryRouteGate({ false }, onBlocked = {}),
        )

        fun anime() = AnimeCategoryScreenModel(
            observedReferences = { emptyMap() },
            affectedReferences = { emptyList() },
            refreshReferences = { true },
            getAllCategories = animeCategories,
            getVisibleCategories = mockk(),
            createCategoryWithName = CreateAnimeCategoryWithName(animeRepository, preferences),
            hideCategory = mockk(),
            deleteCategory = mockk(),
            reorderCategory = ReorderAnimeCategory(animeRepository),
            renameCategory = mockk(),
            libraryPreferences = preferences,
            basePreferences = base,
            mutationGate = SecondaryRouteGate({ false }, onBlocked = {}),
        )
    }
}
