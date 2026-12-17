package eu.kanade.tachiyomi.ui.history

import aniyomi.domain.sync.causal.CategoryReferenceSafety
import aniyomi.domain.sync.causal.ContentSessions
import aniyomi.domain.sync.causal.SecondaryContentIdentity
import aniyomi.domain.sync.causal.Stack
import cafe.adriel.voyager.core.annotation.InternalVoyagerApi
import cafe.adriel.voyager.core.model.ScreenModelStore
import cafe.adriel.voyager.core.model.screenModelScope
import eu.kanade.domain.source.anime.interactor.GetAnimeIncognitoState
import eu.kanade.domain.source.manga.interactor.GetMangaIncognitoState
import eu.kanade.domain.source.service.SourcePreferences
import eu.kanade.domain.sync.HistoryLibraryAction
import eu.kanade.domain.sync.NotificationContentRows
import eu.kanade.domain.sync.SecondaryContentRows
import eu.kanade.domain.sync.showIncognitoBlocked
import eu.kanade.domain.sync.showSecondaryRouteBlocked
import eu.kanade.domain.sync.showStaleViewBlocked
import eu.kanade.domain.sync.showSyncRouteBlocked
import eu.kanade.presentation.history.anime.AnimeHistoryUiModel
import eu.kanade.presentation.history.manga.MangaHistoryUiModel
import eu.kanade.tachiyomi.ui.history.anime.AnimeHistoryScreenModel
import eu.kanade.tachiyomi.ui.history.manga.MangaHistoryScreenModel
import io.kotest.matchers.shouldBe
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.mockkStatic
import io.mockk.unmockkObject
import io.mockk.unmockkStatic
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.job
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withTimeout
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource
import org.junit.jupiter.params.provider.MethodSource
import tachiyomi.domain.category.anime.interactor.GetAnimeCategories
import tachiyomi.domain.category.manga.interactor.GetMangaCategories
import tachiyomi.domain.category.model.Category
import tachiyomi.domain.entries.anime.interactor.GetAnime
import tachiyomi.domain.entries.anime.interactor.GetDuplicateLibraryAnime
import tachiyomi.domain.entries.anime.model.Anime
import tachiyomi.domain.entries.anime.model.AnimeCover
import tachiyomi.domain.entries.manga.interactor.GetDuplicateLibraryManga
import tachiyomi.domain.entries.manga.interactor.GetManga
import tachiyomi.domain.entries.manga.model.Manga
import tachiyomi.domain.entries.manga.model.MangaCover
import tachiyomi.domain.history.anime.interactor.GetAnimeHistory
import tachiyomi.domain.history.anime.interactor.RemoveAnimeHistory
import tachiyomi.domain.history.anime.model.AnimeHistoryWithRelations
import tachiyomi.domain.history.manga.interactor.GetMangaHistory
import tachiyomi.domain.history.manga.interactor.RemoveMangaHistory
import tachiyomi.domain.history.manga.model.MangaHistoryWithRelations
import tachiyomi.domain.history.model.HistoryEntryIdentity
import tachiyomi.domain.library.service.LibraryPreferences
import java.util.Date
import java.util.UUID
import java.util.stream.Stream

@OptIn(ExperimentalCoroutinesApi::class, InternalVoyagerApi::class)
class HistoryDuplicateAwaitTest {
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
        mockkObject(SecondaryContentRows, NotificationContentRows)
        coEvery { NotificationContentRows.dispatchCurrent(any(), any(), any()) } coAnswers {
            thirdArg<() -> Boolean>().invoke()
        }
        coEvery { SecondaryContentRows.current(any(), any()) } returns true
        coEvery { SecondaryContentRows.categoryLifetimes(any()) } returns mapOf(0L to "system", 9L to "category-life")
    }

    @AfterEach
    fun cleanup() {
        ContentSessions.provider = null
        previousAvailability.forEach { (stack, available) -> CategoryReferenceSafety.setAllowed(stack, available) }
        unmockkObject(SecondaryContentRows, NotificationContentRows)
        unmockkStatic("eu.kanade.domain.sync.SecondaryRouteGateKt")
        Dispatchers.resetMain()
    }

    @ParameterizedTest
    @MethodSource("routes")
    fun `duplicate replacement during category await cannot authorize a retained warning`(
        stack: Stack,
        operation: String,
    ) = runBlocking<Unit> {
        Fixture(stack).use { f ->
            f.ready()
            f.favoriteCurrent()
            val warning = f.duplicate()
            var duplicateCurrent = true
            coEvery { SecondaryContentRows.current(stack, listOf(f.duplicateIdentity)) } coAnswers { duplicateCurrent }
            coEvery { NotificationContentRows.dispatchCurrent(stack, any(), any()) } coAnswers {
                duplicateCurrent && thirdArg<() -> Boolean>().invoke()
            }
            val resume = CompletableDeferred<Unit>()
            f.categoriesWait = resume
            f.markWorkers()
            var opened = 0
            f.invoke(operation, warning) { opened++ }
            withTimeout(5000) { f.categoriesEntered.await() }
            duplicateCurrent = false
            resume.complete(Unit)
            f.finishWorkers()
            opened shouldBe 0
            f.isChooser() shouldBe false
            f.isMigration() shouldBe false
        }
    }

    @ParameterizedTest
    @MethodSource("routes")
    fun `current warning authorizes its explicit action once`(stack: Stack, operation: String) = runBlocking<Unit> {
        Fixture(stack).use { f ->
            f.ready()
            f.favoriteCurrent()
            val warning = f.duplicate()
            f.markWorkers()
            var opened = 0
            f.invoke(operation, warning) { opened++ }
            f.finishWorkers()
            opened shouldBe if (operation == "open") 1 else 0
            f.isChooser() shouldBe (operation == "add")
            f.isMigration() shouldBe (operation == "migrate")
        }
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `add anyway hands off a new owner and old warning cannot consume it`(stack: Stack) = runBlocking<Unit> {
        Fixture(stack).use { f ->
            f.ready()
            f.favoriteCurrent()
            val warning = f.duplicate()
            val old = f.libraryOwner()
            f.markWorkers()
            f.invoke("add", warning)
            f.finishWorkers()
            f.isChooser() shouldBe true
            val current = f.libraryOwner()
            (current === old) shouldBe false
            old.isCurrent shouldBe false
            current.isCurrent shouldBe true
            (current.selection === old.selection) shouldBe true
            (current.context === old.context) shouldBe true
            (current.categories === old.categories) shouldBe true
            (current.references === old.references) shouldBe true
            val chooser = f.dialog
            f.markWorkers()
            f.invoke("add", warning)
            f.invoke("open", warning) { error("Old warning navigated") }
            f.finishWorkers()
            (f.dialog === chooser) shouldBe true
            (f.libraryOwner() === current) shouldBe true
            current.isCurrent shouldBe true
        }
    }

    companion object {
        @JvmStatic
        fun routes(): Stream<org.junit.jupiter.params.provider.Arguments> = Stack.entries.flatMap { stack ->
            listOf("open", "add", "migrate").map { org.junit.jupiter.params.provider.Arguments.of(stack, it) }
        }.stream()
    }

    private class Fixture(val stack: Stack, private: Boolean = false) : AutoCloseable {
        private val holder = "HistoryDuplicate2b18-${UUID.randomUUID()}"
        private val mode = MutableStateFlow(private)
        private val category = Category(9, "Public category", 0, 0, false)
        private val identity = SecondaryContentIdentity(
            1,
            1,
            "/title",
            editionGeneration = 4,
            editionBindings = emptySet(),
        )
        private val historyIdentity = HistoryEntryIdentity(1, "/title", "/item")
        private val mangaRow = MangaHistoryWithRelations(
            3, 2, 1, "Public title", 1.0, Date(12345), 0, MangaCover(1, 1, false, null, 0),
            historyIdentity, identity,
        )
        private val animeRow = AnimeHistoryWithRelations(
            3, 2, 1, "Public title", 1.0, Date(12345), AnimeCover(1, 1, false, null, 0),
            historyIdentity, identity,
        )
        val duplicateIdentity = SecondaryContentIdentity(
            8,
            2,
            "/duplicate",
            editionGeneration = 14,
            editionBindings = emptySet(),
        )
        private val duplicateManga = Manga.create().copy(id = 8, source = 2, url = "/duplicate", favorite = true)
        private val duplicateAnime = Anime.create().copy(id = 8, source = 2, url = "/duplicate", favorite = true)
        var categoriesWait: CompletableDeferred<Unit>? = null
        val categoriesEntered = CompletableDeferred<Unit>()
        private suspend fun currentCategories(): List<Category> {
            categoriesWait?.let {
                categoriesEntered.complete(Unit)
                it.await()
            }
            return listOf(category)
        }
        private lateinit var initialScope: CoroutineScope
        private val manga: MangaHistoryScreenModel?
        private val anime: AnimeHistoryScreenModel?

        init {
            val sourcePreferences = mockk<SourcePreferences>()
            every { sourcePreferences.incognitoMangaExtensions().get() } returns emptySet()
            every { sourcePreferences.incognitoAnimeExtensions().get() } returns emptySet()
            every { sourcePreferences.incognitoMangaExtensions().changes() } returns MutableStateFlow(emptySet())
            every { sourcePreferences.incognitoAnimeExtensions().changes() } returns MutableStateFlow(emptySet())
            val libraryPreferences = mockk<LibraryPreferences>()
            every { libraryPreferences.defaultMangaCategory().get() } returns -1
            every { libraryPreferences.defaultAnimeCategory().get() } returns -1
            if (stack == Stack.MANGA) {
                val history = mockk<GetMangaHistory>()
                every { history.subscribe(any()) } returns MutableStateFlow(listOf(mangaRow))
                val categories = mockk<GetMangaCategories>()
                coEvery { categories.await() } coAnswers { currentCategories() }
                coEvery { categories.await(any()) } returns emptyList()
                every { categories.subscribe() } returns MutableStateFlow(listOf(category))
                val parent = mockk<GetManga>()
                coEvery { parent.await(any()) } returns Manga.create().copy(id = 1, source = 1, url = "/title")
                val duplicates = mockk<GetDuplicateLibraryManga>()
                coEvery { duplicates.await(any()) } returns listOf(duplicateManga)
                coEvery { SecondaryContentRows.observeMangaDuplicate(any()) } returns
                    (duplicateManga to duplicateIdentity)
                val privacy = mockk<GetMangaIncognitoState>()
                every { privacy.await(any()) } answers { mode.value }
                every { privacy.subscribe(any()) } returns mode
                val remove = mockk<RemoveMangaHistory>()
                manga = ScreenModelStore.getOrPut<MangaHistoryScreenModel>(holder, "manga") {
                    MangaHistoryScreenModel(
                        addTracks = mockk(), getCategories = categories, getDuplicateLibraryManga = duplicates,
                        getHistory = history, getManga = parent, getNextChapters = mockk(),
                        libraryPreferences = libraryPreferences, removeHistory = remove, snackbarHostState = mockk(),
                        sourceManager = mockk(), getIncognitoState = privacy, sourcePreferences = sourcePreferences,
                    ).also { initialScope = it.screenModelScope }
                }
                anime = null
            } else {
                val history = mockk<GetAnimeHistory>()
                every { history.subscribe(any()) } returns MutableStateFlow(listOf(animeRow))
                val categories = mockk<GetAnimeCategories>()
                coEvery { categories.await() } coAnswers { currentCategories() }
                coEvery { categories.await(any()) } returns emptyList()
                every { categories.subscribe() } returns MutableStateFlow(listOf(category))
                val parent = mockk<GetAnime>()
                coEvery { parent.await(any()) } returns Anime.create().copy(id = 1, source = 1, url = "/title")
                val duplicates = mockk<GetDuplicateLibraryAnime>()
                coEvery { duplicates.await(any()) } returns listOf(duplicateAnime)
                coEvery { SecondaryContentRows.observeAnimeDuplicate(any()) } returns
                    (duplicateAnime to duplicateIdentity)
                val privacy = mockk<GetAnimeIncognitoState>()
                every { privacy.await(any()) } answers { mode.value }
                every { privacy.subscribe(any()) } returns mode
                val remove = mockk<RemoveAnimeHistory>()
                anime = ScreenModelStore.getOrPut<AnimeHistoryScreenModel>(holder, "anime") {
                    AnimeHistoryScreenModel(
                        addTracks = mockk(), getCategories = categories, getDuplicateLibraryAnime = duplicates,
                        getHistory = history, getAnime = parent, getNextEpisodes = mockk(),
                        libraryPreferences = libraryPreferences, removeHistory = remove, snackbarHostState = mockk(),
                        sourceManager = mockk(), getIncognitoState = privacy, sourcePreferences = sourcePreferences,
                    ).also { initialScope = it.screenModelScope }
                }
                manga = null
            }
        }

        val scope: CoroutineScope get() = manga?.screenModelScope ?: requireNotNull(anime).screenModelScope
        val dialog: Any? get() = manga?.state?.value?.dialog ?: anime?.state?.value?.dialog

        suspend fun ready() {
            withTimeout(5000) {
                if (manga != null) {
                    manga.state.first { !it.list.isNullOrEmpty() }
                } else {
                    requireNotNull(anime).state.first { !it.list.isNullOrEmpty() }
                }
            }
        }

        fun favoriteCurrent() {
            if (manga != null) {
                manga.addFavorite(manga.state.value.list!!.filterIsInstance<MangaHistoryUiModel.Item>().single().item)
            } else {
                val model = requireNotNull(anime)
                model.addFavorite(model.state.value.list!!.filterIsInstance<AnimeHistoryUiModel.Item>().single().item)
            }
        }

        fun libraryOwner(): HistoryLibraryAction = manga?.state?.value?.libraryOwner
            ?: requireNotNull(anime).state.value.libraryOwner!!

        suspend fun duplicate(): Any = withTimeout(5000) {
            if (manga != null) {
                manga.state.first { it.dialog is MangaHistoryScreenModel.Dialog.DuplicateManga }.dialog!!
            } else {
                requireNotNull(anime).state.first {
                    it.dialog is AnimeHistoryScreenModel.Dialog.DuplicateAnime
                }.dialog!!
            }
        }

        fun invoke(operation: String, value: Any, navigate: () -> Unit = {}) {
            if (manga != null) {
                val warning = value as MangaHistoryScreenModel.Dialog.DuplicateManga
                when (operation) {
                    "open" -> manga.openDuplicate(warning, navigate)
                    "add" -> manga.confirmDuplicate(warning)
                    "migrate" -> manga.showMigrateDialog(warning)
                }
            } else {
                val model = requireNotNull(anime)
                val warning = value as AnimeHistoryScreenModel.Dialog.DuplicateAnime
                when (operation) {
                    "open" -> model.openDuplicate(warning, navigate)
                    "add" -> model.confirmDuplicate(warning)
                    "migrate" -> model.showMigrateDialog(warning)
                }
            }
        }

        suspend fun finishWorkers() {
            val workers = scope.coroutineContext.job.children.filter { it.isActive }.toSet()
            withTimeout(5000) { workers.filter { it !in initialWorkers }.joinAll() }
        }

        private var initialWorkers = emptySet<kotlinx.coroutines.Job>()
        fun markWorkers() {
            initialWorkers = scope.coroutineContext.job.children.toSet()
        }

        fun isChooser() = dialog is MangaHistoryScreenModel.Dialog.ChangeCategory ||
            dialog is AnimeHistoryScreenModel.Dialog.ChangeCategory
        fun isMigration() = dialog is MangaHistoryScreenModel.Dialog.Migrate ||
            dialog is AnimeHistoryScreenModel.Dialog.Migrate

        override fun close() {
            val jobs = listOf(initialScope.coroutineContext.job, scope.coroutineContext.job).distinct()
            ScreenModelStore.onDisposeNavigator(holder)
            runBlocking { jobs.joinAll() }
        }
    }
}
