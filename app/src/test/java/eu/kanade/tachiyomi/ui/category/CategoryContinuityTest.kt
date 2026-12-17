package eu.kanade.tachiyomi.ui.category

import aniyomi.domain.sync.causal.AssociationCategory
import aniyomi.domain.sync.causal.ContentSessions
import aniyomi.domain.sync.causal.Stack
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
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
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
import tachiyomi.domain.category.anime.interactor.DeleteAnimeCategory
import tachiyomi.domain.category.anime.interactor.GetAnimeCategories
import tachiyomi.domain.category.anime.interactor.RenameAnimeCategory
import tachiyomi.domain.category.manga.interactor.CreateMangaCategoryWithName
import tachiyomi.domain.category.manga.interactor.DeleteMangaCategory
import tachiyomi.domain.category.manga.interactor.GetMangaCategories
import tachiyomi.domain.category.manga.interactor.RenameMangaCategory
import tachiyomi.domain.category.model.Category
import tachiyomi.domain.library.service.LibraryPreferences

class CategoryContinuityTest {
    @BeforeEach
    fun prepare() {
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
    fun `public deletion retires old snapshots while new create and rename dialogs remain usable`(stack: Stack) =
        runTest {
            val original = Category(1, "Original", 0, 7, false)
            val replacement = Category(2, "New", 0, 7, false)
            val rows = MutableStateFlow(listOf(original))
            val base = mockk<BasePreferences>()
            every { base.incognitoMode().get() } returns false
            every { base.incognitoMode().changes() } returns MutableStateFlow(false)
            val preferences = mockk<LibraryPreferences>(relaxed = true)
            every { preferences.hideHiddenCategoriesSettings().get() } returns false
            var creates = 0
            var renames = 0
            val model: Model = if (stack == Stack.MANGA) {
                val all = mockk<GetMangaCategories>()
                val create = mockk<CreateMangaCategoryWithName>()
                val delete = mockk<DeleteMangaCategory>()
                val rename = mockk<RenameMangaCategory>()
                every { all.subscribe() } returns rows
                coEvery { delete.preview(original.id) } returns AssociationCategory(
                    original.id,
                    original.name,
                    original.order,
                    original.flags,
                    original.hidden,
                    emptySet(),
                    "lifetime",
                )
                coEvery { delete.await(any<AssociationCategory>(), any()) } coAnswers {
                    check(arg<() -> Boolean>(1).invoke())
                    rows.value = emptyList()
                    DeleteMangaCategory.Result.Success
                }
                coEvery { create.await("New", any()) } coAnswers {
                    check(arg<() -> Boolean>(1).invoke())
                    creates++
                    rows.value = listOf(replacement)
                    CreateMangaCategoryWithName.Result.Success
                }
                coEvery { rename.await(any<Category>(), "Renamed", any()) } coAnswers {
                    check(arg<() -> Boolean>(2).invoke())
                    renames++
                    rows.value = listOf(replacement.copy(name = "Renamed"))
                    RenameMangaCategory.Result.Success
                }
                val screen = MangaCategoryScreenModel(
                    observedReferences = { emptyMap() },
                    affectedReferences = { emptyList() },
                    refreshReferences = { true },
                    getAllCategories = all,
                    getVisibleCategories = mockk(),
                    createCategoryWithName = create,
                    hideCategory = mockk(),
                    deleteCategory = delete,
                    reorderCategory = mockk(),
                    renameCategory = rename,
                    libraryPreferences = preferences,
                    basePreferences = base,
                    mutationGate = SecondaryRouteGate({ false }, onBlocked = {}),
                    onBlocked = {},
                )
                object : Model {
                    override fun openDelete() = screen.showDialog(MangaCategoryDialog.Delete(original))
                    override fun deleteOriginal() {
                        val state = screen.state.value as MangaCategoryScreenState.Success
                        val dialog = state.dialog as MangaCategoryDialog.Delete
                        screen.deleteCategory(original.id, dialog)
                        screen.dismissDialog(dialog)
                    }
                    override fun createNew() {
                        val dialog = MangaCategoryDialog.Create()
                        screen.showDialog(dialog)
                        screen.createCategory("New", dialog)
                        screen.dismissDialog()
                    }
                    override fun renameNew() {
                        val dialog = MangaCategoryDialog.Rename(replacement)
                        screen.showDialog(dialog)
                        screen.renameCategory(replacement, "Renamed", dialog)
                        screen.dismissDialog()
                    }
                    override fun rows() = (screen.state.value as MangaCategoryScreenState.Success).categories
                    override fun dispose() = screen.onDispose()
                }
            } else {
                val all = mockk<GetAnimeCategories>()
                val create = mockk<CreateAnimeCategoryWithName>()
                val delete = mockk<DeleteAnimeCategory>()
                val rename = mockk<RenameAnimeCategory>()
                every { all.subscribe() } returns rows
                coEvery { delete.preview(original.id) } returns AssociationCategory(
                    original.id,
                    original.name,
                    original.order,
                    original.flags,
                    original.hidden,
                    emptySet(),
                    "lifetime",
                )
                coEvery { delete.await(any<AssociationCategory>(), any()) } coAnswers {
                    check(arg<() -> Boolean>(1).invoke())
                    rows.value = emptyList()
                    DeleteAnimeCategory.Result.Success
                }
                coEvery { create.await("New", any()) } coAnswers {
                    check(arg<() -> Boolean>(1).invoke())
                    creates++
                    rows.value = listOf(replacement)
                    CreateAnimeCategoryWithName.Result.Success
                }
                coEvery { rename.await(any<Category>(), "Renamed", any()) } coAnswers {
                    check(arg<() -> Boolean>(2).invoke())
                    renames++
                    rows.value = listOf(replacement.copy(name = "Renamed"))
                    RenameAnimeCategory.Result.Success
                }
                val screen = AnimeCategoryScreenModel(
                    observedReferences = { emptyMap() },
                    affectedReferences = { emptyList() },
                    refreshReferences = { true },
                    getAllCategories = all,
                    getVisibleCategories = mockk(),
                    createCategoryWithName = create,
                    hideCategory = mockk(),
                    deleteCategory = delete,
                    reorderCategory = mockk(),
                    renameCategory = rename,
                    libraryPreferences = preferences,
                    basePreferences = base,
                    mutationGate = SecondaryRouteGate({ false }, onBlocked = {}),
                    onBlocked = {},
                )
                object : Model {
                    override fun openDelete() = screen.showDialog(AnimeCategoryDialog.Delete(original))
                    override fun deleteOriginal() {
                        val state = screen.state.value as AnimeCategoryScreenState.Success
                        val dialog = state.dialog as AnimeCategoryDialog.Delete
                        screen.deleteCategory(original.id, dialog)
                        screen.dismissDialog(dialog)
                    }
                    override fun createNew() {
                        val dialog = AnimeCategoryDialog.Create()
                        screen.showDialog(dialog)
                        screen.createCategory("New", dialog)
                        screen.dismissDialog()
                    }
                    override fun renameNew() {
                        val dialog = AnimeCategoryDialog.Rename(replacement)
                        screen.showDialog(dialog)
                        screen.renameCategory(replacement, "Renamed", dialog)
                        screen.dismissDialog()
                    }
                    override fun rows() = (screen.state.value as AnimeCategoryScreenState.Success).categories
                    override fun dispose() = screen.onDispose()
                }
            }
            runCurrent()
            model.openDelete()
            runCurrent()
            model.deleteOriginal()
            runCurrent()
            model.rows().isEmpty() shouldBe true
            model.createNew()
            runCurrent()
            creates shouldBe 1
            model.rows().single() shouldBe replacement
            model.renameNew()
            runCurrent()
            renames shouldBe 1
            model.rows().single().name shouldBe "Renamed"
            model.dispose()
        }

    private interface Model {
        fun openDelete()
        fun deleteOriginal()
        fun createNew()
        fun renameNew()
        fun rows(): List<Category>
        fun dispose()
    }
}
