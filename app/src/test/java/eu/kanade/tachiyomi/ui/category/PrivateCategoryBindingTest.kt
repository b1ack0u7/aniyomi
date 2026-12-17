package eu.kanade.tachiyomi.ui.category

import aniyomi.domain.sync.causal.ContentPrivacyBoundary
import aniyomi.domain.sync.causal.ContentSessions
import aniyomi.domain.sync.causal.ContentSyncProvider
import aniyomi.domain.sync.causal.ContentSyncTarget
import aniyomi.domain.sync.causal.CreateCategory
import aniyomi.domain.sync.causal.EditCategory
import aniyomi.domain.sync.causal.SimulatedReplica
import aniyomi.domain.sync.causal.Stack
import aniyomi.domain.sync.causal.SyncCommand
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
import tachiyomi.domain.category.anime.interactor.GetAnimeCategories
import tachiyomi.domain.category.manga.interactor.GetMangaCategories
import tachiyomi.domain.category.model.Category
import tachiyomi.domain.library.service.LibraryPreferences

class PrivateCategoryBindingTest {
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
    fun `incognito category rename persists durably and reflects identity replacement`(stack: Stack) =
        runTest {
            val fixture = Fixture(stack)
            val model = fixture.model()
            runCurrent()
            model.open()
            model.confirm("Durable A")
            runCurrent()
            fixture.commands.single().payload shouldBe EditCategory(fixture.originalId, "Durable A")
            fixture.replaceIdentity()
            runCurrent()
            model.rows().single() shouldBe fixture.replacement
            model.dispose()
        }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `dialog for identity A cannot modify identity B reusing its id in one emission`(stack: Stack) =
        runTest {
            val fixture = Fixture(stack)
            val model = fixture.model()
            runCurrent()
            model.open()
            fixture.replaceIdentity()
            runCurrent()
            model.confirm("Stale secret A")
            runCurrent()
            fixture.commands shouldBe emptyList()
            model.rows().single() shouldBe fixture.replacement
            model.dispose()
        }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `old hidden callback cannot adopt a replacement category current binding`(stack: Stack) = runTest {
        val fixture = Fixture(stack, isPrivate = false)
        val model = fixture.model()
        runCurrent()
        fixture.replaceIdentity()
        runCurrent()
        model.hideOriginal()
        runCurrent()
        fixture.hiddenCalls shouldBe 0
        model.dispose()
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `confirmation revalidates binding even before replacement rows reach the flow`(stack: Stack) =
        runTest {
            val fixture = Fixture(stack)
            val model = fixture.model()
            runCurrent()
            model.open()
            fixture.replaceIdentity(emitRows = false)
            model.confirm("Stale secret before flow")
            runCurrent()
            fixture.commands shouldBe emptyList()
            model.rows().single() shouldBe fixture.original
            model.dispose()
        }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `privacy ABA invalidates an open rename dialog so stale confirmation cannot author`(stack: Stack) =
        runTest {
            val fixture = Fixture(stack)
            val model = fixture.model()
            runCurrent()
            model.open()
            ContentPrivacyBoundary.invalidate()
            ContentPrivacyBoundary.invalidate()
            model.confirm("Stale after ABA")
            runCurrent()
            fixture.commands shouldBe emptyList()
            model.rows().single() shouldBe fixture.original
            model.dispose()
        }

    private interface Model {
        fun open()
        fun confirm(name: String)
        fun rows(): List<Category>
        fun hideOriginal()
        fun dispose()
    }

    private class Fixture(val stack: Stack, private val isPrivate: Boolean = true) {
        val originalId = "00000000-0000-4000-8000-000000000011"
        private val replacementId = "00000000-0000-4000-8000-000000000012"
        val original = Category(1, "Public A", 0, 7, false)
        val replacement = original.copy(name = "Public B", flags = 81)
        val rows = MutableStateFlow(listOf(original))
        val commands = mutableListOf<SyncCommand>()
        private val privacy = MutableStateFlow(isPrivate)
        var hiddenCalls = 0
        private val repository = mockk<SyncPersistence>()
        private var bindings: Map<String, Long?> = mapOf(originalId to 1L)
        private var replica = SimulatedReplica("collection", stack, "epoch", "device").apply {
            author(CreateCategory(originalId, original.name))
        }
        private val base = mockk<BasePreferences>()
        private val preferences = mockk<LibraryPreferences>(relaxed = true)

        init {
            every { repository.scope } returns SyncScope("collection", "epoch", "device")
            every { repository.organizationStack } returns stack
            coEvery { repository.state() } answers { replica.state }
            coEvery { repository.categoryBindings() } answers { bindings }
            coEvery { repository.authorOrganizationBatch(any(), any(), any(), any()) } coAnswers {
                check(arg<Map<String, Long?>>(1).all { (id, localId) -> bindings[id] == localId }) {
                    "Category binding changed"
                }
                check(arg<() -> Boolean>(3).invoke())
                commands.addAll(arg<List<SyncCommand>>(0))
                emptyList()
            }
            coEvery { repository.toggleCategoryHidden(any(), any(), any()) } coAnswers {
                check(arg<() -> Boolean>(2).invoke())
                hiddenCalls++
            }
            every { base.incognitoMode().get() } returns isPrivate
            every { base.incognitoMode().changes() } returns privacy
            every { preferences.hideHiddenCategoriesSettings().get() } returns false
            ContentSessions.provider = object : ContentSyncProvider {
                override suspend fun target(stack: Stack, editionId: Long, itemId: Long): ContentSyncTarget? = null
                override suspend fun organizationTarget(stack: Stack) = repository
            }
        }

        fun replaceIdentity(emitRows: Boolean = true) {
            bindings = mapOf(originalId to null, replacementId to 1L)
            replica = SimulatedReplica("collection", stack, "epoch", "device").apply {
                author(CreateCategory(replacementId, replacement.name))
            }
            if (emitRows) rows.value = listOf(replacement)
        }

        fun model(): Model = if (stack == Stack.MANGA) {
            val all = mockk<GetMangaCategories>()
            every { all.subscribe() } returns rows
            val model = MangaCategoryScreenModel(
                observedReferences = { emptyMap() },
                affectedReferences = { emptyList() },
                refreshReferences = { true },
                getAllCategories = all,
                getVisibleCategories = mockk(),
                createCategoryWithName = mockk(),
                hideCategory = mockk(),
                deleteCategory = mockk(),
                reorderCategory = mockk(),
                renameCategory = mockk(),
                libraryPreferences = preferences,
                basePreferences = base,
                mutationGate = SecondaryRouteGate({ false }, onBlocked = {}),
                onBlocked = {},
            )
            object : Model {
                private val dialog = MangaCategoryDialog.Rename(original)
                override fun open() = model.showDialog(dialog)
                override fun confirm(name: String) = model.renameCategory(original, name, dialog)
                override fun rows() = (model.state.value as MangaCategoryScreenState.Success).categories
                override fun hideOriginal() = model.hideCategory(original)
                override fun dispose() = model.onDispose()
            }
        } else {
            val all = mockk<GetAnimeCategories>()
            every { all.subscribe() } returns rows
            val model = AnimeCategoryScreenModel(
                observedReferences = { emptyMap() },
                affectedReferences = { emptyList() },
                refreshReferences = { true },
                getAllCategories = all,
                getVisibleCategories = mockk(),
                createCategoryWithName = mockk(),
                hideCategory = mockk(),
                deleteCategory = mockk(),
                reorderCategory = mockk(),
                renameCategory = mockk(),
                libraryPreferences = preferences,
                basePreferences = base,
                mutationGate = SecondaryRouteGate({ false }, onBlocked = {}),
                onBlocked = {},
            )
            object : Model {
                private val dialog = AnimeCategoryDialog.Rename(original)
                override fun open() = model.showDialog(dialog)
                override fun confirm(name: String) = model.renameCategory(original, name, dialog)
                override fun rows() = (model.state.value as AnimeCategoryScreenState.Success).categories
                override fun hideOriginal() = model.hideCategory(original)
                override fun dispose() = model.onDispose()
            }
        }
    }
}
