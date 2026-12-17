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
import kotlinx.coroutines.CompletableDeferred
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
import tachiyomi.domain.category.anime.interactor.DeleteAnimeCategory
import tachiyomi.domain.category.anime.interactor.GetAnimeCategories
import tachiyomi.domain.category.manga.interactor.DeleteMangaCategory
import tachiyomi.domain.category.manga.interactor.GetMangaCategories
import tachiyomi.domain.category.model.Category
import tachiyomi.domain.library.service.LibraryPreferences

class CategoryReferenceLegacyCallbacksTest {
    private var references = mapOf<String, String?>("default_category" to "7\nproof-one")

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
    fun `cancelled legacy deletion callback cannot consume or dismiss a fresh preview`(stack: Stack) = runTest {
        val fixture = LegacyFixture(stack) { references.toMap() }
        try {
            runCurrent()
            fixture.model.open()
            runCurrent()
            val old = requireNotNull(fixture.model.dialog())
            fixture.model.dismiss(old)
            fixture.model.open()
            runCurrent()
            val fresh = requireNotNull(fixture.model.dialog())
            fixture.model.confirm(old)
            fixture.model.dismiss(old)
            runCurrent()
            fixture.model.dialog() shouldBe fresh
            fixture.deletions shouldBe 0
            fixture.model.confirm(fresh)
            runCurrent()
            fixture.deletions shouldBe 1
            fixture.delivered shouldBe fixture.preview
        } finally {
            fixture.model.dispose()
        }
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `same value with newer preference proof invalidates legacy deletion and fresh preview remains usable`(
        stack: Stack,
    ) = runTest {
        val fixture = LegacyFixture(stack) { references.toMap() }
        try {
            runCurrent()
            fixture.model.open()
            runCurrent()
            val old = requireNotNull(fixture.model.dialog())
            references = mapOf("default_category" to "7\nproof-two")
            fixture.model.confirm(old)
            runCurrent()
            fixture.deletions shouldBe 0
            fixture.model.open()
            runCurrent()
            fixture.model.confirm(requireNotNull(fixture.model.dialog()))
            runCurrent()
            fixture.deletions shouldBe 1
            fixture.delivered shouldBe fixture.preview
        } finally {
            fixture.model.dispose()
        }
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `failed old asynchronous preview cannot dismiss a newer ready dialog`(stack: Stack) = runTest {
        val fixture = LegacyFixture(stack) { references.toMap() }
        try {
            runCurrent()
            val delayed = CompletableDeferred<AssociationCategory>()
            fixture.previewBehavior = { delayed.await() }
            fixture.model.open()
            runCurrent()
            fixture.previewBehavior = { fixture.preview }
            fixture.model.open()
            runCurrent()
            val fresh = requireNotNull(fixture.model.dialog())
            delayed.completeExceptionally(IllegalStateException("old-preview-cut"))
            runCurrent()
            fixture.model.dialog() shouldBe fresh
            fixture.model.confirm(fresh)
            runCurrent()
            fixture.deletions shouldBe 1
        } finally {
            fixture.model.dispose()
        }
    }

    private interface Model {
        fun open()
        fun dialog(): Any?
        fun confirm(dialog: Any)
        fun dismiss(dialog: Any)
        fun dispose()
    }

    private class LegacyFixture(stack: Stack, observed: () -> Map<String, String?>) {
        val category = Category(7, "Category", 0, 4, false)
        val preview = AssociationCategory(7, "Category", 0, 4, false, emptySet(), "row-lifetime")
        var previewBehavior: suspend () -> AssociationCategory = { preview }
        val rows = MutableStateFlow(listOf(category))
        var deletions = 0
        var delivered: AssociationCategory? = null
        val model: Model

        init {
            val base = mockk<BasePreferences>()
            every { base.incognitoMode().get() } returns false
            every { base.incognitoMode().changes() } returns MutableStateFlow(false)
            val preferences = mockk<LibraryPreferences>(relaxed = true)
            every { preferences.hideHiddenCategoriesSettings().get() } returns false
            model = if (stack == Stack.MANGA) {
                val all = mockk<GetMangaCategories>()
                val delete = mockk<DeleteMangaCategory>()
                every { all.subscribe() } returns rows
                coEvery { delete.preview(7) } coAnswers { previewBehavior() }
                coEvery { delete.await(any<AssociationCategory>(), any()) } coAnswers {
                    delivered = firstArg()
                    if (arg<() -> Boolean>(1).invoke()) {
                        deletions++
                        DeleteMangaCategory.Result.LocalReferencesPending
                    } else {
                        DeleteMangaCategory.Result.Expired
                    }
                }
                val screen = MangaCategoryScreenModel(
                    all, mockk(), mockk(), mockk(), delete, mockk(), mockk(), preferences, base,
                    mutationGate = SecondaryRouteGate({ false }, onBlocked = {}),
                    onBlocked = {}, onReferencesBlocked = {}, onDecisionBlocked = {},
                    observedReferences = observed, affectedReferences = { emptyList() }, refreshReferences = { true },
                )
                object : Model {
                    override fun open() = screen.showDialog(MangaCategoryDialog.Delete(category))
                    override fun dialog() = (screen.state.value as MangaCategoryScreenState.Success).dialog
                    override fun confirm(dialog: Any) = screen.deleteCategory(7, dialog as MangaCategoryDialog)
                    override fun dismiss(dialog: Any) = screen.dismissDialog(dialog as MangaCategoryDialog)
                    override fun dispose() = screen.onDispose()
                }
            } else {
                val all = mockk<GetAnimeCategories>()
                val delete = mockk<DeleteAnimeCategory>()
                every { all.subscribe() } returns rows
                coEvery { delete.preview(7) } coAnswers { previewBehavior() }
                coEvery { delete.await(any<AssociationCategory>(), any()) } coAnswers {
                    delivered = firstArg()
                    if (arg<() -> Boolean>(1).invoke()) {
                        deletions++
                        DeleteAnimeCategory.Result.LocalReferencesPending
                    } else {
                        DeleteAnimeCategory.Result.Expired
                    }
                }
                val screen = AnimeCategoryScreenModel(
                    all, mockk(), mockk(), mockk(), delete, mockk(), mockk(), preferences, base,
                    mutationGate = SecondaryRouteGate({ false }, onBlocked = {}),
                    onBlocked = {}, onReferencesBlocked = {}, onDecisionBlocked = {},
                    observedReferences = observed, affectedReferences = { emptyList() }, refreshReferences = { true },
                )
                object : Model {
                    override fun open() = screen.showDialog(AnimeCategoryDialog.Delete(category))
                    override fun dialog() = (screen.state.value as AnimeCategoryScreenState.Success).dialog
                    override fun confirm(dialog: Any) = screen.deleteCategory(7, dialog as AnimeCategoryDialog)
                    override fun dismiss(dialog: Any) = screen.dismissDialog(dialog as AnimeCategoryDialog)
                    override fun dispose() = screen.onDispose()
                }
            }
        }
    }
}
