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

class CategoryOrganizationScreenTest {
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
    fun `local categories remain visible while causal preparation is suspended`(stack: Stack) = runTest {
        val fixture = Fixture(stack)
        val ready = CompletableDeferred<Unit>()
        coEvery { fixture.repository.state() } coAnswers {
            ready.await()
            fixture.replica.state
        }
        fixture.installProvider()
        val model = fixture.model()
        runCurrent()
        model.rows() shouldBe listOf(fixture.category)
        model.showRename()
        fixture.blocked shouldBe 1
        fixture.commands shouldBe emptyList()
        val original = fixture.replica.operations.single().operation.operationId
        val remote = fixture.replica.author(EditCategory(fixture.stableId, "Remote"), setOf(original))
        fixture.rows.value = listOf(fixture.category.copy(name = "Remote"))
        runCurrent()
        model.rows().single().name shouldBe "Remote"
        ready.complete(Unit)
        runCurrent()
        model.showRename()
        model.rename("Mine")
        runCurrent()
        fixture.commands.single().payload shouldBe EditCategory(fixture.stableId, "Mine")
        fixture.commands.single().basis shouldBe setOf(remote.operation.operationId)
        model.dispose()
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `incognito dialog rename persists durably through sync while honoring privacy boundary`(stack: Stack) =
        runTest {
            val fixture = Fixture(stack, private = true)
            fixture.installProvider()
            val model = fixture.model()
            runCurrent()
            model.showRename()
            model.rename("DurablePrivate")
            runCurrent()
            fixture.commands.single().payload shouldBe EditCategory(fixture.stableId, "DurablePrivate")
            fixture.rows.value = listOf(fixture.category.copy(name = "Remote", flags = 53))
            runCurrent()
            model.rows().single() shouldBe fixture.category.copy(name = "Remote", flags = 53)
            model.showRename()
            ContentPrivacyBoundary.change { fixture.privacy.value = false }
            model.rename("StaleAfterBoundary")
            runCurrent()
            fixture.commands.size shouldBe 1
            model.dispose()
        }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `dialog keeps observed basis when remote rename arrives before confirmation`(stack: Stack) = runTest {
        val fixture = Fixture(stack)
        fixture.installProvider()
        val model = fixture.model()
        runCurrent()
        model.showRename()
        val original = fixture.replica.operations.single().operation.operationId
        fixture.replica.author(EditCategory(fixture.stableId, "Remote"), setOf(original))
        fixture.rows.value = listOf(fixture.category.copy(name = "Remote", flags = 81))
        runCurrent()
        model.rename("Mine")
        runCurrent()
        fixture.commands.single().basis shouldBe setOf(original)
        fixture.commands.single().payload shouldBe EditCategory(fixture.stableId, "Mine")
        model.rows().single().flags shouldBe 81
        model.dispose()
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `privacy ABA permanently rejects an already visible dialog`(stack: Stack) = runTest {
        val fixture = Fixture(stack)
        fixture.installProvider()
        val model = fixture.model()
        runCurrent()
        model.showRename()
        ContentPrivacyBoundary.change { Unit }
        model.rename("Stale")
        runCurrent()
        fixture.commands shouldBe emptyList()
        model.dispose()
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `same name in an unbound row does not authorize global rename`(stack: Stack) = runTest {
        val fixture = Fixture(stack)
        coEvery { fixture.repository.categoryBindings() } returns emptyMap()
        fixture.installProvider()
        val model = fixture.model()
        runCurrent()
        model.showRename()
        model.rename("Mine")
        runCurrent()
        fixture.commands shouldBe emptyList()
        fixture.blocked shouldBe 1
        model.dispose()
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `incognito old dialog cannot rename a category after observed id reuse`(stack: Stack) = runTest {
        val fixture = Fixture(stack, private = true)
        fixture.installProvider()
        val model = fixture.model()
        runCurrent()
        model.showRename()
        fixture.rows.value = emptyList()
        runCurrent()
        fixture.rows.value = listOf(fixture.category.copy(name = "Replacement"))
        runCurrent()
        model.rename("Stale private")
        runCurrent()
        model.rows().single().name shouldBe "Replacement"
        fixture.commands shouldBe emptyList()
        fixture.blocked shouldBe 1
        model.dispose()
    }

    private interface Model {
        fun showRename()
        fun rename(name: String)
        fun rows(): List<Category>
        fun dispose()
    }

    private class Fixture(val stack: Stack, private: Boolean = false) {
        val category = Category(1, "Public", 0, 7, false)
        val rows = MutableStateFlow(listOf(category))
        val privacy = MutableStateFlow(private)
        val stableId = "00000000-0000-4000-8000-000000000006"
        val replica = SimulatedReplica("collection", stack, "epoch", "device")
        val repository = mockk<SyncPersistence>()
        val commands = mutableListOf<SyncCommand>()
        var blocked = 0
        private val base = mockk<BasePreferences>()
        private val preferences = mockk<LibraryPreferences>(relaxed = true)

        init {
            replica.author(CreateCategory(stableId, category.name))
            every { repository.scope } returns SyncScope("collection", "epoch", "device")
            every { repository.organizationStack } returns stack
            coEvery { repository.state() } answers { replica.state }
            coEvery { repository.categoryBindings() } returns mapOf(stableId to category.id)
            coEvery { repository.authorOrganizationBatch(any(), any(), any(), any()) } coAnswers {
                check(arg<() -> Boolean>(3).invoke())
                commands.addAll(arg<List<SyncCommand>>(0))
                emptyList()
            }
            every { base.incognitoMode().get() } answers { privacy.value }
            every { base.incognitoMode().changes() } returns privacy
            every { preferences.hideHiddenCategoriesSettings().get() } returns false
        }

        fun installProvider() {
            ContentSessions.provider = object : ContentSyncProvider {
                override suspend fun target(stack: Stack, editionId: Long, itemId: Long): ContentSyncTarget? = null
                override suspend fun organizationTarget(stack: Stack): SyncPersistence = repository
            }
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
                mutationGate = SecondaryRouteGate({ false }, onBlocked = { blocked++ }),
                onBlocked = { blocked++ },
            )
            object : Model {
                private val dialog = MangaCategoryDialog.Rename(category)
                override fun showRename() = model.showDialog(dialog)
                override fun rename(name: String) = model.renameCategory(category, name, dialog)
                override fun rows() = (model.state.value as MangaCategoryScreenState.Success).categories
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
                mutationGate = SecondaryRouteGate({ false }, onBlocked = { blocked++ }),
                onBlocked = { blocked++ },
            )
            object : Model {
                private val dialog = AnimeCategoryDialog.Rename(category)
                override fun showRename() = model.showDialog(dialog)
                override fun rename(name: String) = model.renameCategory(category, name, dialog)
                override fun rows() = (model.state.value as AnimeCategoryScreenState.Success).categories
                override fun dispose() = model.onDispose()
            }
        }
    }
}
