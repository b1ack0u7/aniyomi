package eu.kanade.tachiyomi.ui.category

import aniyomi.domain.sync.causal.AssociationCategory
import aniyomi.domain.sync.causal.ContentSessions
import aniyomi.domain.sync.causal.ContentSyncProvider
import eu.kanade.domain.base.BasePreferences
import eu.kanade.domain.sync.SecondaryRouteGate
import eu.kanade.tachiyomi.ui.category.anime.AnimeCategoryDialog
import eu.kanade.tachiyomi.ui.category.anime.AnimeCategoryScreenModel
import eu.kanade.tachiyomi.ui.category.anime.AnimeCategoryScreenState
import eu.kanade.tachiyomi.ui.category.manga.MangaCategoryDialog
import eu.kanade.tachiyomi.ui.category.manga.MangaCategoryScreenModel
import eu.kanade.tachiyomi.ui.category.manga.MangaCategoryScreenState
import io.kotest.matchers.shouldBe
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
import org.junit.jupiter.api.Test
import tachiyomi.domain.category.anime.interactor.CreateAnimeCategoryWithName
import tachiyomi.domain.category.anime.interactor.DeleteAnimeCategory
import tachiyomi.domain.category.anime.interactor.GetAnimeCategories
import tachiyomi.domain.category.anime.interactor.GetVisibleAnimeCategories
import tachiyomi.domain.category.anime.interactor.HideAnimeCategory
import tachiyomi.domain.category.anime.interactor.RenameAnimeCategory
import tachiyomi.domain.category.anime.interactor.ReorderAnimeCategory
import tachiyomi.domain.category.manga.interactor.CreateMangaCategoryWithName
import tachiyomi.domain.category.manga.interactor.DeleteMangaCategory
import tachiyomi.domain.category.manga.interactor.GetMangaCategories
import tachiyomi.domain.category.manga.interactor.GetVisibleMangaCategories
import tachiyomi.domain.category.manga.interactor.HideMangaCategory
import tachiyomi.domain.category.manga.interactor.RenameMangaCategory
import tachiyomi.domain.category.manga.interactor.ReorderMangaCategory
import tachiyomi.domain.category.model.Category
import tachiyomi.domain.library.service.LibraryPreferences

class SecondaryCategoryGateTest {
    @BeforeEach
    fun mainDispatcher() {
        Dispatchers.setMain(StandardTestDispatcher())
    }

    @AfterEach
    fun cleanup() {
        ContentSessions.provider = null
        Dispatchers.resetMain()
    }

    @Test
    fun `manga category CRUD and reorder persist durably under incognito without sync`() = runTest {
        val fixture = MangaFixture(private = true)
        val model = fixture.model()
        runCurrent()
        model.createCategory("QA")
        model.renameCategory(fixture.category, "Renamed")
        model.changeOrder(fixture.category, 0)
        model.showDialog(MangaCategoryDialog.Delete(fixture.category))
        runCurrent()
        val dialog = (model.state.value as MangaCategoryScreenState.Success).dialog as MangaCategoryDialog.Delete
        model.deleteCategory(fixture.category.id, dialog)
        runCurrent()

        coVerify(exactly = 1) { fixture.create.await(any(), any()) }
        coVerify(exactly = 1) { fixture.rename.await(any<Category>(), any(), any()) }
        coVerify(exactly = 1) { fixture.reorder.await(any(), any(), any()) }
        coVerify(exactly = 1) { fixture.delete.await(any<AssociationCategory>(), any()) }
        fixture.blocked shouldBe 0
        model.onDispose()
    }

    @Test
    fun `manga installed sync gates global organization before any legacy mutation`() = runTest {
        val fixture = MangaFixture(private = false)
        ContentSessions.provider = ContentSyncProvider { _, _, _ -> null }
        val model = fixture.model()
        model.createCategory("QA")
        model.renameCategory(fixture.category, "Renamed")
        model.changeOrder(fixture.category, 0)
        model.deleteCategory(fixture.category.id)
        runCurrent()

        coVerify(exactly = 0) { fixture.create.await(any(), any()) }
        coVerify(exactly = 0) { fixture.rename.await(any<Category>(), any(), any()) }
        coVerify(exactly = 0) { fixture.reorder.await(any(), any(), any()) }
        coVerify(exactly = 0) { fixture.delete.await(any<Long>(), any()) }
        fixture.blocked shouldBe 4
        model.onDispose()
    }

    @Test
    fun `manga public organization without sync keeps its local legacy behavior`() = runTest {
        val fixture = MangaFixture(private = false)
        val model = fixture.model()
        runCurrent()
        model.createCategory("QA")
        model.renameCategory(fixture.category, "Renamed")
        model.changeOrder(fixture.category, 0)
        model.showDialog(MangaCategoryDialog.Delete(fixture.category))
        runCurrent()
        val dialog = (model.state.value as MangaCategoryScreenState.Success).dialog as MangaCategoryDialog.Delete
        model.deleteCategory(fixture.category.id, dialog)
        runCurrent()

        coVerify(exactly = 1) { fixture.create.await(any(), any()) }
        coVerify(exactly = 1) { fixture.rename.await(any<Category>(), any(), any()) }
        coVerify(exactly = 1) { fixture.reorder.await(any(), any(), any()) }
        coVerify(exactly = 1) { fixture.delete.await(any<AssociationCategory>(), any()) }
        fixture.blocked shouldBe 0
        model.onDispose()
    }

    private class MangaFixture(private: Boolean) {
        val privacy = MutableStateFlow(private)
        val category = Category(id = 1, name = "QA", order = 0, flags = 0, hidden = false)
        val create = mockk<CreateMangaCategoryWithName>()
        val rename = mockk<RenameMangaCategory>()
        val reorder = mockk<ReorderMangaCategory>()
        val delete = mockk<DeleteMangaCategory>()
        var blocked = 0
        private val base = mockk<BasePreferences>()
        private val preferences = mockk<LibraryPreferences>(relaxed = true)
        private val all = mockk<GetMangaCategories>()
        private val visible = mockk<GetVisibleMangaCategories>()

        init {
            every { preferences.hideHiddenCategoriesSettings().get() } returns false
            every { base.incognitoMode().get() } answers { privacy.value }
            every { base.incognitoMode().changes() } returns privacy
            every { all.subscribe() } returns MutableStateFlow(listOf(category))
            every { visible.subscribe() } returns emptyFlow()
            coEvery { create.await(any(), any()) } returns CreateMangaCategoryWithName.Result.Success
            coEvery { rename.await(any<Category>(), any(), any()) } returns RenameMangaCategory.Result.Success
            coEvery { reorder.await(any(), any(), any()) } returns ReorderMangaCategory.Result.Success
            coEvery { delete.preview(category.id) } returns AssociationCategory(
                category.id,
                category.name,
                category.order,
                category.flags,
                category.hidden,
                emptySet(),
                "lifetime",
            )
            coEvery { delete.await(any<AssociationCategory>(), any()) } returns DeleteMangaCategory.Result.Success
        }

        fun model() = MangaCategoryScreenModel(
            observedReferences = { emptyMap() },
            affectedReferences = { emptyList() },
            refreshReferences = { true },
            getAllCategories = all,
            getVisibleCategories = visible,
            createCategoryWithName = create,
            hideCategory = mockk<HideMangaCategory>(),
            deleteCategory = delete,
            reorderCategory = reorder,
            renameCategory = rename,
            libraryPreferences = preferences,
            basePreferences = base,
            mutationGate = SecondaryRouteGate(privateNow = { false }, onBlocked = { blocked++ }),
            onBlocked = { blocked++ },
        )
    }

    @Test
    fun `anime category CRUD and reorder persist durably under incognito without sync`() = runTest {
        val fixture = AnimeFixture(private = true)
        val model = fixture.model()
        runCurrent()
        model.createCategory("QA")
        model.renameCategory(fixture.category, "Renamed")
        model.changeOrder(fixture.category, 0)
        model.showDialog(AnimeCategoryDialog.Delete(fixture.category))
        runCurrent()
        val dialog = (model.state.value as AnimeCategoryScreenState.Success).dialog as AnimeCategoryDialog.Delete
        model.deleteCategory(fixture.category.id, dialog)
        runCurrent()

        coVerify(exactly = 1) { fixture.create.await(any(), any()) }
        coVerify(exactly = 1) { fixture.rename.await(any<Category>(), any(), any()) }
        coVerify(exactly = 1) { fixture.reorder.await(any(), any(), any()) }
        coVerify(exactly = 1) { fixture.delete.await(any<AssociationCategory>(), any()) }
        fixture.blocked shouldBe 0
        model.onDispose()
    }

    @Test
    fun `anime installed sync gates global organization before any legacy mutation`() = runTest {
        val fixture = AnimeFixture(private = false)
        ContentSessions.provider = ContentSyncProvider { _, _, _ -> null }
        val model = fixture.model()
        model.createCategory("QA")
        model.renameCategory(fixture.category, "Renamed")
        model.changeOrder(fixture.category, 0)
        model.deleteCategory(fixture.category.id)
        runCurrent()

        coVerify(exactly = 0) { fixture.create.await(any(), any()) }
        coVerify(exactly = 0) { fixture.rename.await(any<Category>(), any(), any()) }
        coVerify(exactly = 0) { fixture.reorder.await(any(), any(), any()) }
        coVerify(exactly = 0) { fixture.delete.await(any<Long>(), any()) }
        fixture.blocked shouldBe 4
        model.onDispose()
    }

    @Test
    fun `anime public organization without sync keeps its local legacy behavior`() = runTest {
        val fixture = AnimeFixture(private = false)
        val model = fixture.model()
        runCurrent()
        model.createCategory("QA")
        model.renameCategory(fixture.category, "Renamed")
        model.changeOrder(fixture.category, 0)
        model.showDialog(AnimeCategoryDialog.Delete(fixture.category))
        runCurrent()
        val dialog = (model.state.value as AnimeCategoryScreenState.Success).dialog as AnimeCategoryDialog.Delete
        model.deleteCategory(fixture.category.id, dialog)
        runCurrent()

        coVerify(exactly = 1) { fixture.create.await(any(), any()) }
        coVerify(exactly = 1) { fixture.rename.await(any<Category>(), any(), any()) }
        coVerify(exactly = 1) { fixture.reorder.await(any(), any(), any()) }
        coVerify(exactly = 1) { fixture.delete.await(any<AssociationCategory>(), any()) }
        fixture.blocked shouldBe 0
        model.onDispose()
    }

    private class AnimeFixture(private: Boolean) {
        val privacy = MutableStateFlow(private)
        val category = Category(id = 1, name = "QA", order = 0, flags = 0, hidden = false)
        val create = mockk<CreateAnimeCategoryWithName>()
        val rename = mockk<RenameAnimeCategory>()
        val reorder = mockk<ReorderAnimeCategory>()
        val delete = mockk<DeleteAnimeCategory>()
        var blocked = 0
        private val base = mockk<BasePreferences>()
        private val preferences = mockk<LibraryPreferences>(relaxed = true)
        private val all = mockk<GetAnimeCategories>()
        private val visible = mockk<GetVisibleAnimeCategories>()

        init {
            every { preferences.hideHiddenCategoriesSettings().get() } returns false
            every { base.incognitoMode().get() } answers { privacy.value }
            every { base.incognitoMode().changes() } returns privacy
            every { all.subscribe() } returns MutableStateFlow(listOf(category))
            every { visible.subscribe() } returns emptyFlow()
            coEvery { create.await(any(), any()) } returns CreateAnimeCategoryWithName.Result.Success
            coEvery { rename.await(any<Category>(), any(), any()) } returns RenameAnimeCategory.Result.Success
            coEvery { reorder.await(any(), any(), any()) } returns ReorderAnimeCategory.Result.Success
            coEvery { delete.preview(category.id) } returns AssociationCategory(
                category.id,
                category.name,
                category.order,
                category.flags,
                category.hidden,
                emptySet(),
                "lifetime",
            )
            coEvery { delete.await(any<AssociationCategory>(), any()) } returns DeleteAnimeCategory.Result.Success
        }

        fun model() = AnimeCategoryScreenModel(
            observedReferences = { emptyMap() },
            affectedReferences = { emptyList() },
            refreshReferences = { true },
            getAllCategories = all,
            getVisibleCategories = visible,
            createCategoryWithName = create,
            hideCategory = mockk<HideAnimeCategory>(),
            deleteCategory = delete,
            reorderCategory = reorder,
            renameCategory = rename,
            libraryPreferences = preferences,
            basePreferences = base,
            mutationGate = SecondaryRouteGate(privateNow = { false }, onBlocked = { blocked++ }),
            onBlocked = { blocked++ },
        )
    }
}
