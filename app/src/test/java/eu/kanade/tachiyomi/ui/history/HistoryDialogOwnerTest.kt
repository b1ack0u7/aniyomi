package eu.kanade.tachiyomi.ui.history

import aniyomi.domain.sync.causal.CategoryReferenceSafety
import aniyomi.domain.sync.causal.ContentSessions
import aniyomi.domain.sync.causal.HistoryDeletionDecision
import aniyomi.domain.sync.causal.SecondaryContentIdentity
import aniyomi.domain.sync.causal.Stack
import cafe.adriel.voyager.core.annotation.InternalVoyagerApi
import cafe.adriel.voyager.core.model.ScreenModelStore
import cafe.adriel.voyager.core.model.screenModelScope
import eu.kanade.domain.source.anime.interactor.GetAnimeIncognitoState
import eu.kanade.domain.source.manga.interactor.GetMangaIncognitoState
import eu.kanade.domain.source.service.SourcePreferences
import eu.kanade.domain.sync.HistoryLibraryAction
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

@OptIn(ExperimentalCoroutinesApi::class, InternalVoyagerApi::class)
class HistoryDialogOwnerTest {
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
        mockkObject(SecondaryContentRows)
        coEvery { SecondaryContentRows.current(any(), any()) } returns true
        coEvery { SecondaryContentRows.categoryLifetimes(any()) } returns mapOf(0L to "system", 9L to "category-life")
    }

    @AfterEach
    fun cleanup() {
        ContentSessions.provider = null
        previousAvailability.forEach { (stack, available) -> CategoryReferenceSafety.setAllowed(stack, available) }
        unmockkObject(SecondaryContentRows)
        unmockkStatic("eu.kanade.domain.sync.SecondaryRouteGateKt")
        Dispatchers.resetMain()
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `a rejected history deletion cannot cancel the current private favorite chooser`(
        stack: Stack,
    ) = runBlocking<Unit> {
        Fixture(stack, private = true).use { f ->
            f.ready()
            f.favoriteCurrent()
            val chooser = f.awaitChooser()
            val owner = f.libraryOwner()
            owner.isPrivate shouldBe true
            owner.isCurrent shouldBe true
            f.requestUnrenderedRow()
            (f.dialog === chooser) shouldBe true
            (f.libraryOwner() === owner) shouldBe true
            owner.isCurrent shouldBe true
            f.previewCalls shouldBe 0
        }
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `a history preview finishing late cannot replace a newer favorite chooser`(stack: Stack) = runBlocking<Unit> {
        Fixture(stack).use { f ->
            f.ready()
            val baseline = f.scope.coroutineContext.job.children.toSet()
            val resume = CompletableDeferred<Unit>()
            f.previewWait = resume
            f.requestAll()
            withTimeout(5000) { f.previewEntered.await() }
            val previewJob = f.scope.coroutineContext.job.children.single { it !in baseline }
            f.favoriteCurrent()
            val chooser = f.awaitChooser()
            val owner = f.libraryOwner()
            resume.complete(Unit)
            withTimeout(5000) { previewJob.join() }
            (f.dialog === chooser) shouldBe true
            (f.libraryOwner() === owner) shouldBe true
            owner.isCurrent shouldBe true
        }
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `dismissing an old deletion after a new favorite chooser cannot consume its owner`(
        stack: Stack,
    ) = runBlocking<Unit> {
        Fixture(stack).use { f ->
            f.ready()
            f.requestAll()
            val deletedDialog = f.awaitDeletion()
            f.dismissDeletion(deletedDialog)
            f.favoriteCurrent()
            val chooser = f.awaitChooser()
            val owner = f.libraryOwner()
            f.dismissDeletion(deletedDialog)
            f.unownedNullDismiss()
            (f.dialog === chooser) shouldBe true
            (f.libraryOwner() === owner) shouldBe true
            owner.isCurrent shouldBe true
        }
    }

    private class Fixture(stack: Stack, private: Boolean = false) : AutoCloseable {
        private val holder = "HistoryOwner2b16-${UUID.randomUUID()}"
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
        var previewWait: CompletableDeferred<Unit>? = null
        val previewEntered = CompletableDeferred<Unit>()
        var previewCalls = 0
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
                coEvery { categories.await() } returns listOf(category)
                coEvery { categories.await(any()) } returns emptyList()
                every { categories.subscribe() } returns MutableStateFlow(listOf(category))
                val parent = mockk<GetManga>()
                coEvery { parent.await(any()) } returns Manga.create().copy(id = 1, source = 1, url = "/title")
                val duplicates = mockk<GetDuplicateLibraryManga>()
                coEvery { duplicates.await(any()) } returns emptyList()
                val privacy = mockk<GetMangaIncognitoState>()
                every { privacy.await(any()) } answers { mode.value }
                every { privacy.subscribe(any()) } returns mode
                val remove = mockk<RemoveMangaHistory>()
                coEvery { remove.preview(any(), any(), any()) } coAnswers { preview() }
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
                coEvery { categories.await() } returns listOf(category)
                coEvery { categories.await(any()) } returns emptyList()
                every { categories.subscribe() } returns MutableStateFlow(listOf(category))
                val parent = mockk<GetAnime>()
                coEvery { parent.await(any()) } returns Anime.create().copy(id = 1, source = 1, url = "/title")
                val duplicates = mockk<GetDuplicateLibraryAnime>()
                coEvery { duplicates.await(any()) } returns emptyList()
                val privacy = mockk<GetAnimeIncognitoState>()
                every { privacy.await(any()) } answers { mode.value }
                every { privacy.subscribe(any()) } returns mode
                val remove = mockk<RemoveAnimeHistory>()
                coEvery { remove.preview(any(), any(), any()) } coAnswers { preview() }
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

        private suspend fun preview(): HistoryDeletionDecision {
            previewCalls++
            previewEntered.complete(Unit)
            previewWait?.await()
            return mockk<HistoryDeletionDecision>(relaxed = true) {
                every { isCurrent(any()) } returns true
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

        suspend fun awaitChooser(): Any = withTimeout(5000) {
            if (manga != null) {
                manga.state.first { it.dialog is MangaHistoryScreenModel.Dialog.ChangeCategory }.dialog!!
            } else {
                requireNotNull(anime).state.first {
                    it.dialog is AnimeHistoryScreenModel.Dialog.ChangeCategory
                }.dialog!!
            }
        }

        fun libraryOwner(): HistoryLibraryAction = manga?.state?.value?.libraryOwner
            ?: requireNotNull(anime).state.value.libraryOwner!!

        fun unownedNullDismiss() {
            if (manga != null) manga.setDialog(null) else requireNotNull(anime).setDialog(null)
        }

        fun requestUnrenderedRow() {
            if (manga != null) {
                manga.setDialog(MangaHistoryScreenModel.Dialog.Delete(mangaRow.copy(id = 999L)))
            } else {
                requireNotNull(anime).setDialog(AnimeHistoryScreenModel.Dialog.Delete(animeRow.copy(id = 999L)))
            }
        }

        fun requestAll() {
            if (manga != null) {
                manga.setDialog(MangaHistoryScreenModel.Dialog.DeleteAll())
            } else {
                requireNotNull(anime).setDialog(AnimeHistoryScreenModel.Dialog.DeleteAll())
            }
        }

        suspend fun awaitDeletion(): Any = withTimeout(5000) {
            if (manga != null) {
                manga.state.first { it.dialog is MangaHistoryScreenModel.Dialog.DeleteAll }.dialog!!
            } else {
                requireNotNull(anime).state.first { it.dialog is AnimeHistoryScreenModel.Dialog.DeleteAll }.dialog!!
            }
        }

        fun dismissDeletion(value: Any) {
            if (manga != null) {
                manga.dismissDeletion(value as MangaHistoryScreenModel.Dialog)
            } else {
                requireNotNull(anime).dismissDeletion(value as AnimeHistoryScreenModel.Dialog)
            }
        }

        override fun close() {
            val jobs = listOf(initialScope.coroutineContext.job, scope.coroutineContext.job).distinct()
            ScreenModelStore.onDisposeNavigator(holder)
            runBlocking { jobs.joinAll() }
        }
    }
}
