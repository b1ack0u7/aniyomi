package eu.kanade.tachiyomi.ui.category

import aniyomi.domain.sync.causal.AssociationCategory
import aniyomi.domain.sync.causal.CategoryDeletionPreview
import aniyomi.domain.sync.causal.ContentSessions
import aniyomi.domain.sync.causal.ContentSyncProvider
import aniyomi.domain.sync.causal.ContentSyncTarget
import aniyomi.domain.sync.causal.CreateCategory
import aniyomi.domain.sync.causal.DeleteCategory
import aniyomi.domain.sync.causal.SimulatedReplica
import aniyomi.domain.sync.causal.Stack
import aniyomi.domain.sync.causal.StoredOperation
import aniyomi.domain.sync.causal.SyncCommand
import aniyomi.domain.sync.causal.SyncPersistence
import aniyomi.domain.sync.causal.SyncReducer
import aniyomi.domain.sync.causal.SyncScope
import eu.kanade.domain.base.BasePreferences
import eu.kanade.domain.sync.SecondaryRouteGate
import eu.kanade.domain.sync.categoryHasLocalReferences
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
import org.junit.jupiter.params.provider.Arguments
import org.junit.jupiter.params.provider.EnumSource
import org.junit.jupiter.params.provider.MethodSource
import tachiyomi.core.common.preference.InMemoryPreferenceStore.InMemoryPreference
import tachiyomi.core.common.preference.Preference
import tachiyomi.core.common.preference.PreferenceStore
import tachiyomi.domain.category.anime.interactor.GetAnimeCategories
import tachiyomi.domain.category.manga.interactor.GetMangaCategories
import tachiyomi.domain.category.model.Category
import tachiyomi.domain.download.service.DownloadPreferences
import tachiyomi.domain.library.service.LibraryPreferences
import java.util.stream.Stream

class CategoryReferencePolicyTest {
    enum class Reference { DEFAULT, UPDATE_INCLUDE, UPDATE_EXCLUDE, DOWNLOAD_INCLUDE, DOWNLOAD_EXCLUDE, REMOVE_EXCLUDE }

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
    @MethodSource("referenceCases")
    fun `scoped delete retains local reference values and reports pending review`(stack: Stack, reference: Reference) =
        runTest {
            val fixture = Fixture(stack)
            fixture.preferences.reference(stack, reference)
            fixture.preferences.has(stack, 42) shouldBe true
            fixture.preferences.has(stack, 43) shouldBe false
            fixture.preferences.has(if (stack == Stack.MANGA) Stack.ANIME else Stack.MANGA, 42) shouldBe false
            val model = fixture.model()
            try {
                runCurrent()
                model.openDelete()
                runCurrent()
                model.delete()
                runCurrent()
                fixture.authored.single().payload shouldBe DeleteCategory("category")
                fixture.referencesBlocked shouldBe 1
                fixture.preferences.has(stack, 42) shouldBe true
                model.rows() shouldBe emptyList()
            } finally {
                model.dispose()
            }
        }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `scoped delete without references remains connected`(stack: Stack) = runTest {
        val fixture = Fixture(stack)
        val model = fixture.model()
        try {
            runCurrent()
            model.openDelete()
            runCurrent()
            model.delete()
            runCurrent()
            fixture.authored.size shouldBe 1
            fixture.authored.single().payload shouldBe DeleteCategory("category")
            fixture.referencesBlocked shouldBe 0
            model.rows().isEmpty() shouldBe true
        } finally {
            model.dispose()
        }
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `incognito category delete persists durably and reports pending reference review`(stack: Stack) = runTest {
        val fixture = Fixture(stack, private = true)
        fixture.preferences.reference(stack, Reference.DEFAULT)
        val model = fixture.model()
        try {
            runCurrent()
            model.openDelete()
            runCurrent()
            model.delete()
            runCurrent()
            fixture.authored.single().payload shouldBe DeleteCategory("category")
            fixture.referencesBlocked shouldBe 1
            fixture.preferences.has(stack, 42) shouldBe true
            model.rows().isEmpty() shouldBe true
            fixture.publicRows.value shouldBe emptyList()
        } finally {
            model.dispose()
        }
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `create rename and reorder refresh references without firing pending-review toast`(stack: Stack) = runTest {
        val second = Category(43, "Second", 1, 17, false)

        // Create
        run {
            val fixture = Fixture(stack)
            fixture.preferences.reference(stack, Reference.UPDATE_EXCLUDE)
            val model = fixture.model()
            try {
                runCurrent()
                model.create("Third")
                runCurrent()
                fixture.refreshCalls shouldBe 1
                fixture.referencesBlocked shouldBe 0
            } finally {
                model.dispose()
            }
        }

        // Rename
        run {
            val fixture = Fixture(stack)
            fixture.preferences.reference(stack, Reference.UPDATE_EXCLUDE)
            val model = fixture.model()
            try {
                runCurrent()
                model.rename("Renamed")
                runCurrent()
                fixture.refreshCalls shouldBe 1
                fixture.referencesBlocked shouldBe 0
            } finally {
                model.dispose()
            }
        }

        // Reorder
        run {
            val fixture = Fixture(stack, extraCategories = listOf(second))
            fixture.preferences.reference(stack, Reference.UPDATE_EXCLUDE)
            val model = fixture.model()
            try {
                runCurrent()
                model.reorder(1)
                runCurrent()
                fixture.refreshCalls shouldBe 1
                fixture.referencesBlocked shouldBe 0
            } finally {
                model.dispose()
            }
        }

        // Delete still fires pending-review notification
        run {
            val fixture = Fixture(stack)
            fixture.preferences.reference(stack, Reference.UPDATE_EXCLUDE)
            val model = fixture.model()
            try {
                runCurrent()
                model.openDelete()
                runCurrent()
                model.delete()
                runCurrent()
                fixture.refreshCalls shouldBe 1
                fixture.referencesBlocked shouldBe 1
            } finally {
                model.dispose()
            }
        }
    }

    private interface Model {
        fun create(name: String)
        fun rename(name: String)
        fun reorder(newIndex: Int)
        fun openDelete()
        fun delete()
        fun rows(): List<Category>
        fun dispose()
    }

    private class PublicPreferences {
        private val integers = mutableMapOf<String, InMemoryPreference<Int>>()
        private val sets = mutableMapOf<String, InMemoryPreference<Set<String>>>()
        private val booleans = mutableMapOf<String, InMemoryPreference<Boolean>>()
        private val store = mockk<PreferenceStore>()

        init {
            every { store.getBoolean(any(), any()) } answers {
                booleans.getOrPut(firstArg()) { InMemoryPreference(firstArg(), null, secondArg()) }
            }
            every { store.getInt(any(), any()) } answers {
                integers.getOrPut(firstArg()) { InMemoryPreference(firstArg(), null, secondArg()) }
            }
            every { store.getStringSet(any(), any()) } answers {
                sets.getOrPut(firstArg()) { InMemoryPreference(firstArg(), null, secondArg()) }
            }
        }

        val library = LibraryPreferences(store)
        val downloads = DownloadPreferences(store)

        fun has(stack: Stack, id: Long) = categoryHasLocalReferences(stack, id, library, downloads)

        fun reference(stack: Stack, kind: Reference) {
            if (kind == Reference.DEFAULT) {
                if (stack == Stack.MANGA) {
                    library.defaultMangaCategory().set(42)
                } else {
                    library.defaultAnimeCategory().set(42)
                }
                return
            }
            val preference: Preference<Set<String>> = when (kind) {
                Reference.UPDATE_INCLUDE -> if (stack == Stack.MANGA) {
                    library.mangaUpdateCategories()
                } else {
                    library.animeUpdateCategories()
                }
                Reference.UPDATE_EXCLUDE -> if (stack == Stack.MANGA) {
                    library.mangaUpdateCategoriesExclude()
                } else {
                    library.animeUpdateCategoriesExclude()
                }
                Reference.DOWNLOAD_INCLUDE -> if (stack == Stack.MANGA) {
                    downloads.downloadNewChapterCategories()
                } else {
                    downloads.downloadNewEpisodeCategories()
                }
                Reference.DOWNLOAD_EXCLUDE -> if (stack == Stack.MANGA) {
                    downloads.downloadNewChapterCategoriesExclude()
                } else {
                    downloads.downloadNewEpisodeCategoriesExclude()
                }
                Reference.REMOVE_EXCLUDE -> if (stack == Stack.MANGA) {
                    downloads.removeExcludeCategories()
                } else {
                    downloads.removeExcludeAnimeCategories()
                }
                Reference.DEFAULT -> error("Default is an Int preference")
            }
            preference.set(setOf("42", "99"))
        }
    }

    private class Fixture(
        val stack: Stack,
        val private: Boolean = false,
        extraCategories: List<Category> = emptyList(),
    ) {
        val preferences = PublicPreferences()
        val category = Category(42, "Public", 0, 17, false)
        val publicRows = MutableStateFlow(listOf(category) + extraCategories)
        private val privacy = MutableStateFlow(private)
        val authored = mutableListOf<SyncCommand>()
        var referencesBlocked = 0
        var referenceChecks = 0
        var refreshCalls = 0
        private val base = mockk<BasePreferences>()
        private val repository = mockk<SyncPersistence>()
        private val initialBindings = linkedMapOf("category" to category.id).apply {
            extraCategories.forEachIndexed { index, extra -> put("extra-$index", extra.id) }
        }
        private val operations = buildList {
            val replica = SimulatedReplica("collection", stack, "epoch", "device")
            add(replica.author(CreateCategory("category", category.name)).operation)
            extraCategories.forEachIndexed { index, extra ->
                add(replica.author(CreateCategory("extra-$index", extra.name)).operation)
            }
        }.toMutableList()

        init {
            every { base.incognitoMode().get() } returns private
            every { base.incognitoMode().changes() } returns privacy
            every { repository.scope } returns SyncScope("collection", "epoch", "device")
            every { repository.organizationStack } returns stack
            coEvery { repository.state() } answers { SyncReducer.reduce(operations) }
            coEvery { repository.categoryBindings() } answers {
                val present = publicRows.value.map { it.id }.toSet()
                initialBindings.mapValues { (_, id) -> id.takeIf { it in present } }
            }
            coEvery { repository.authorOrganizationBatch(any(), any(), any(), any()) } coAnswers {
                check(arg<() -> Boolean>(3).invoke())
                val commands = arg<List<SyncCommand>>(0)
                val result = commands.map { command ->
                    val prior = operations.last()
                    val operation = prior.copy(
                        sequence = prior.sequence + 1,
                        context = mapOf("device" to prior.sequence),
                        operationId = command.operationId,
                        payload = command.payload,
                        basis = command.basis,
                    )
                    operations += operation
                    StoredOperation.create(operation)
                }
                authored += commands
                if (commands.any { it.payload is DeleteCategory }) publicRows.value = emptyList()
                result
            }
            coEvery { repository.previewCategoryDeletion(any(), any()) } answers {
                CategoryDeletionPreview(
                    repository.scope,
                    "category",
                    mapOf("category" to category.id),
                    SyncReducer.reduce(operations).organization,
                    AssociationCategory(
                        category.id,
                        category.name,
                        category.order,
                        category.flags,
                        category.hidden,
                        emptySet(),
                        "lifetime",
                    ),
                    operations.map { it.operationId }.toSet(),
                )
            }
            coEvery { repository.deleteCategoryPreview(any(), any(), any()) } coAnswers {
                check(arg<() -> Boolean>(2).invoke())
                val command = arg<SyncCommand>(1)
                val prior = operations.last()
                val operation = prior.copy(
                    sequence = prior.sequence + 1,
                    context = mapOf("device" to prior.sequence),
                    operationId = command.operationId,
                    payload = command.payload,
                    basis = command.basis,
                )
                operations += operation
                authored += command
                publicRows.value = emptyList()
                StoredOperation.create(operation)
            }
            ContentSessions.provider = object : ContentSyncProvider {
                override suspend fun target(stack: Stack, editionId: Long, itemId: Long): ContentSyncTarget? = null
                override suspend fun organizationTarget(stack: Stack) = repository
            }
        }

        private fun referenced(id: Long): Boolean {
            referenceChecks++
            return preferences.has(stack, id)
        }

        fun model(): Model = if (stack == Stack.MANGA) {
            val all = mockk<GetMangaCategories>()
            every { all.subscribe() } returns publicRows
            val screen = MangaCategoryScreenModel(
                observedReferences = { emptyMap() },
                affectedReferences = { emptyList() },
                refreshReferences = {
                    refreshCalls++
                    !preferences.has(stack, category.id)
                },
                getAllCategories = all,
                getVisibleCategories = mockk(),
                createCategoryWithName = mockk(),
                hideCategory = mockk(),
                deleteCategory = mockk(),
                reorderCategory = mockk(),
                renameCategory = mockk(),
                libraryPreferences = preferences.library,
                basePreferences = base,
                mutationGate = SecondaryRouteGate({ false }, onBlocked = {}),
                onBlocked = {},
                hasCategoryReferences = ::referenced,
                onReferencesBlocked = { referencesBlocked++ },
            )
            object : Model {
                override fun create(name: String) = screen.createCategory(name)
                override fun rename(name: String) = screen.renameCategory(category, name)
                override fun reorder(newIndex: Int) = screen.changeOrder(category, newIndex)
                override fun openDelete() = screen.showDialog(MangaCategoryDialog.Delete(category))
                override fun delete() {
                    val state = screen.state.value as MangaCategoryScreenState.Success
                    val dialog = state.dialog as MangaCategoryDialog.Delete
                    screen.deleteCategory(category.id, dialog)
                    screen.dismissDialog(dialog)
                }
                override fun rows() = (screen.state.value as MangaCategoryScreenState.Success).categories
                override fun dispose() = screen.onDispose()
            }
        } else {
            val all = mockk<GetAnimeCategories>()
            every { all.subscribe() } returns publicRows
            val screen = AnimeCategoryScreenModel(
                observedReferences = { emptyMap() },
                affectedReferences = { emptyList() },
                refreshReferences = {
                    refreshCalls++
                    !preferences.has(stack, category.id)
                },
                getAllCategories = all,
                getVisibleCategories = mockk(),
                createCategoryWithName = mockk(),
                hideCategory = mockk(),
                deleteCategory = mockk(),
                reorderCategory = mockk(),
                renameCategory = mockk(),
                libraryPreferences = preferences.library,
                basePreferences = base,
                mutationGate = SecondaryRouteGate({ false }, onBlocked = {}),
                onBlocked = {},
                hasCategoryReferences = ::referenced,
                onReferencesBlocked = { referencesBlocked++ },
            )
            object : Model {
                override fun create(name: String) = screen.createCategory(name)
                override fun rename(name: String) = screen.renameCategory(category, name)
                override fun reorder(newIndex: Int) = screen.changeOrder(category, newIndex)
                override fun openDelete() = screen.showDialog(AnimeCategoryDialog.Delete(category))
                override fun delete() {
                    val state = screen.state.value as AnimeCategoryScreenState.Success
                    val dialog = state.dialog as AnimeCategoryDialog.Delete
                    screen.deleteCategory(category.id, dialog)
                    screen.dismissDialog(dialog)
                }
                override fun rows() = (screen.state.value as AnimeCategoryScreenState.Success).categories
                override fun dispose() = screen.onDispose()
            }
        }
    }

    companion object {
        @JvmStatic
        fun referenceCases(): Stream<Arguments> = Stack.entries.flatMap { stack ->
            Reference.entries.map { reference -> Arguments.of(stack, reference) }
        }.stream()
    }
}
