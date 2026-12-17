package eu.kanade.tachiyomi.ui.category

import aniyomi.domain.sync.causal.AssociationCategory
import aniyomi.domain.sync.causal.CategoryAssociationPreview
import aniyomi.domain.sync.causal.ContentSessions
import aniyomi.domain.sync.causal.ContentSyncProvider
import aniyomi.domain.sync.causal.ContentSyncTarget
import aniyomi.domain.sync.causal.CreateCategory
import aniyomi.domain.sync.causal.SimulatedReplica
import aniyomi.domain.sync.causal.Stack
import aniyomi.domain.sync.causal.SyncPersistence
import aniyomi.domain.sync.causal.SyncScope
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
import tachiyomi.domain.category.anime.interactor.GetAnimeCategories
import tachiyomi.domain.category.manga.interactor.GetMangaCategories
import tachiyomi.domain.category.model.Category
import tachiyomi.domain.library.service.LibraryPreferences

class CategoryAssociationScreenTest {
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
    fun `late preview cannot replace a reopened dialog`(stack: Stack) = runTest {
        val fixture = Fixture(stack)
        val pending = CompletableDeferred<CategoryAssociationPreview>()
        coEvery { fixture.repository.previewCategoryAssociation(any(), any()) } coAnswers { pending.await() }
        val model = fixture.model()
        runCurrent()
        model.open()
        model.preview()
        runCurrent()
        model.dismiss()
        model.open()
        pending.complete(fixture.preview)
        runCurrent()
        model.hasPreview() shouldBe false
        coVerify(exactly = 0) { fixture.repository.associateCategoryPreview(any(), any(), any()) }
        model.dispose()
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `confirmation refuses a preference changed after the displayed preview`(stack: Stack) = runTest {
        val fixture = Fixture(stack)
        val model = fixture.model()
        runCurrent()
        model.open()
        model.preview()
        runCurrent()
        model.hasPreview() shouldBe true
        fixture.hasReferences = true
        model.confirm()
        runCurrent()
        fixture.referencesBlocked shouldBe 1
        coVerify(exactly = 0) { fixture.repository.associateCategoryPreview(any(), any(), any()) }
        model.dispose()
    }

    private interface Model {
        fun open()
        fun preview()
        fun dismiss()
        fun hasPreview(): Boolean
        fun confirm()
        fun dispose()
    }

    private class Fixture(stack: Stack) {
        val categories = listOf(Category(1, "First", 0, 0, false), Category(2, "Second", 1, 0, false))
        val rows = MutableStateFlow(categories)
        val privacy = MutableStateFlow(false)
        val repository = mockk<SyncPersistence>()
        val replica = SimulatedReplica("collection", stack, "epoch", "device")
        val scope = SyncScope("collection", "epoch", "device")
        val preview: CategoryAssociationPreview
        var hasReferences = false
        var referencesBlocked = 0
        private val base = mockk<BasePreferences>()
        private val prefs = mockk<LibraryPreferences>(relaxed = true)
        private val stack = stack

        init {
            val first = replica.author(CreateCategory("a", "First"))
            val second = replica.author(CreateCategory("b", "Second"))
            val bindings = mapOf("a" to 1L, "b" to 2L)
            preview = CategoryAssociationPreview(
                scope,
                setOf("a", "b"),
                bindings,
                replica.state.organization,
                categories.map { AssociationCategory(it.id, it.name, it.order, it.flags, it.hidden, emptySet()) },
                1,
                setOf(first.operation.operationId, second.operation.operationId),
            )
            every { repository.scope } returns scope
            every { repository.organizationStack } returns stack
            coEvery { repository.state() } answers { replica.state }
            coEvery { repository.categoryBindings() } returns bindings
            coEvery { repository.previewCategoryAssociation(any(), any()) } returns preview
            coEvery { repository.associateCategoryPreview(any(), any(), any()) } returns mockk()
            every { base.incognitoMode().get() } answers { privacy.value }
            every { base.incognitoMode().changes() } returns privacy
            every { prefs.hideHiddenCategoriesSettings().get() } returns false
            ContentSessions.provider = object : ContentSyncProvider {
                override suspend fun target(stack: Stack, editionId: Long, itemId: Long): ContentSyncTarget? = null
                override suspend fun organizationTarget(stack: Stack): SyncPersistence = repository
            }
        }

        fun model(): Model = if (stack == Stack.MANGA) {
            val all = mockk<GetMangaCategories>()
            every { all.subscribe() } returns rows
            val model = MangaCategoryScreenModel(
                observedReferences = { mapOf("local-setting" to hasReferences.toString()) },
                affectedReferences = { emptyList() },
                refreshReferences = { true },
                getAllCategories = all, getVisibleCategories = mockk(), createCategoryWithName = mockk(),
                hideCategory = mockk(), deleteCategory = mockk(), reorderCategory = mockk(), renameCategory = mockk(),
                libraryPreferences = prefs,
                basePreferences = base,
                mutationGate = SecondaryRouteGate({ privacy.value }),
                onBlocked = {},
                hasCategoryReferences = { hasReferences },
                onReferencesBlocked = { referencesBlocked++ },
            )
            object : Model {
                var selected = MangaCategoryDialog.Associate()
                override fun open() {
                    selected = MangaCategoryDialog.Associate()
                    model.showDialog(selected)
                }
                override fun preview() = model.previewAssociation(selected, setOf(1, 2))
                override fun dismiss() = model.dismissDialog()
                override fun hasPreview(): Boolean {
                    val current = model.state.value as MangaCategoryScreenState.Success
                    return current.dialog is MangaCategoryDialog.AssociationPreview
                }
                override fun confirm() {
                    val current = model.state.value as MangaCategoryScreenState.Success
                    val dialog = current.dialog as MangaCategoryDialog.AssociationPreview
                    model.confirmAssociation(dialog)
                }
                override fun dispose() = model.onDispose()
            }
        } else {
            val all = mockk<GetAnimeCategories>()
            every { all.subscribe() } returns rows
            val model = AnimeCategoryScreenModel(
                observedReferences = { mapOf("local-setting" to hasReferences.toString()) },
                affectedReferences = { emptyList() },
                refreshReferences = { true },
                getAllCategories = all, getVisibleCategories = mockk(), createCategoryWithName = mockk(),
                hideCategory = mockk(), deleteCategory = mockk(), reorderCategory = mockk(), renameCategory = mockk(),
                libraryPreferences = prefs,
                basePreferences = base,
                mutationGate = SecondaryRouteGate({ privacy.value }),
                onBlocked = {},
                hasCategoryReferences = { hasReferences },
                onReferencesBlocked = { referencesBlocked++ },
            )
            object : Model {
                var selected = AnimeCategoryDialog.Associate()
                override fun open() {
                    selected = AnimeCategoryDialog.Associate()
                    model.showDialog(selected)
                }
                override fun preview() = model.previewAssociation(selected, setOf(1, 2))
                override fun dismiss() = model.dismissDialog()
                override fun hasPreview(): Boolean {
                    val current = model.state.value as AnimeCategoryScreenState.Success
                    return current.dialog is AnimeCategoryDialog.AssociationPreview
                }
                override fun confirm() {
                    val current = model.state.value as AnimeCategoryScreenState.Success
                    val dialog = current.dialog as AnimeCategoryDialog.AssociationPreview
                    model.confirmAssociation(dialog)
                }
                override fun dispose() = model.onDispose()
            }
        }
    }
}
