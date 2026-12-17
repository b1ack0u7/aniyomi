package eu.kanade.tachiyomi.ui.history

import aniyomi.domain.sync.causal.ClearHistory
import aniyomi.domain.sync.causal.ContentPrivacyBoundary
import aniyomi.domain.sync.causal.ContentSessions
import aniyomi.domain.sync.causal.ContentSyncProvider
import aniyomi.domain.sync.causal.ContentSyncTarget
import aniyomi.domain.sync.causal.EditionKey
import aniyomi.domain.sync.causal.HistoryClearBinding
import aniyomi.domain.sync.causal.HistoryClearPreview
import aniyomi.domain.sync.causal.HistoryScope
import aniyomi.domain.sync.causal.ItemKey
import aniyomi.domain.sync.causal.Operation
import aniyomi.domain.sync.causal.Stack
import aniyomi.domain.sync.causal.StoredOperation
import aniyomi.domain.sync.causal.SyncPersistence
import aniyomi.domain.sync.causal.SyncScope
import cafe.adriel.voyager.core.annotation.InternalVoyagerApi
import cafe.adriel.voyager.core.model.ScreenModelStore
import cafe.adriel.voyager.core.model.screenModelScope
import eu.kanade.domain.source.anime.interactor.GetAnimeIncognitoState
import eu.kanade.domain.source.manga.interactor.GetMangaIncognitoState
import eu.kanade.domain.source.service.SourcePreferences
import eu.kanade.domain.sync.SecondaryContentRows
import eu.kanade.domain.sync.showIncognitoBlocked
import eu.kanade.domain.sync.showSecondaryRouteBlocked
import eu.kanade.domain.sync.showStaleViewBlocked
import eu.kanade.domain.sync.showSyncRouteBlocked
import eu.kanade.tachiyomi.ui.history.anime.AnimeHistoryScreenModel
import eu.kanade.tachiyomi.ui.history.manga.MangaHistoryScreenModel
import io.kotest.matchers.shouldBe
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.mockkStatic
import io.mockk.unmockkObject
import io.mockk.unmockkStatic
import io.mockk.verify
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.job
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource
import tachiyomi.domain.entries.anime.interactor.GetAnime
import tachiyomi.domain.entries.anime.model.Anime
import tachiyomi.domain.entries.anime.model.AnimeCover
import tachiyomi.domain.entries.manga.interactor.GetManga
import tachiyomi.domain.entries.manga.model.Manga
import tachiyomi.domain.entries.manga.model.MangaCover
import tachiyomi.domain.history.anime.interactor.GetAnimeHistory
import tachiyomi.domain.history.anime.interactor.RemoveAnimeHistory
import tachiyomi.domain.history.anime.model.AnimeHistoryWithRelations
import tachiyomi.domain.history.anime.repository.AnimeHistoryRepository
import tachiyomi.domain.history.manga.interactor.GetMangaHistory
import tachiyomi.domain.history.manga.interactor.RemoveMangaHistory
import tachiyomi.domain.history.manga.model.MangaHistoryWithRelations
import tachiyomi.domain.history.manga.repository.MangaHistoryRepository
import tachiyomi.domain.history.model.HistoryEntryIdentity
import java.util.Date
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

@OptIn(ExperimentalCoroutinesApi::class, InternalVoyagerApi::class)
class HistoryObservationTest {
    @BeforeEach
    fun prepare() {
        Dispatchers.setMain(UnconfinedTestDispatcher())
        mockkStatic("eu.kanade.domain.sync.SecondaryRouteGateKt")
        every { showSecondaryRouteBlocked() } returns Unit
        every { showIncognitoBlocked() } returns Unit
        every { showSyncRouteBlocked() } returns Unit
        every { showStaleViewBlocked() } returns Unit
        mockkObject(SecondaryContentRows)
        coEvery { SecondaryContentRows.categoryLifetimes(any()) } returns emptyMap()
    }

    @AfterEach
    fun cleanup() {
        ContentSessions.provider = null
        Dispatchers.resetMain()
        unmockkStatic("eu.kanade.domain.sync.SecondaryRouteGateKt")
        unmockkObject(SecondaryContentRows)
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `old rendered title cannot capture deletion of a rebound parent id`(stack: Stack) = runBlocking<Unit> {
        Harness(stack).use { fixture ->
            fixture.ready()
            fixture.current.set(fixture.rendered.copy(sourceId = 2, editionUrl = "/replacement-parent"))
            fixture.requestRow()
            fixture.nextEvent() shouldBe "InternalError"
            fixture.dialog shouldBe null
            coVerify(exactly = 0) { fixture.sync.clearHistory(any(), any(), any()) }
        }
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `old rendered child cannot capture a different url under the same parent`(stack: Stack) = runBlocking<Unit> {
        Harness(stack).use { fixture ->
            fixture.ready()
            fixture.current.set(fixture.rendered.copy(itemUrl = "/replacement-child"))
            fixture.requestRow()
            fixture.nextEvent() shouldBe "InternalError"
            fixture.dialog shouldBe null
            coVerify(exactly = 0) { fixture.sync.clearHistory(any(), any(), any()) }
        }
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `cancelled row callback cannot borrow the new confirmation`(stack: Stack) = runBlocking<Unit> {
        Harness(stack).use { fixture ->
            fixture.ready()
            fixture.requestRow()
            val old = fixture.awaitRowDialog()
            fixture.dismiss(old)
            fixture.requestRow()
            val fresh = fixture.awaitRowDialog()
            (old === fresh) shouldBe false
            fixture.confirmRow(old)
            fixture.dismiss(old)
            (fixture.dialog === fresh) shouldBe true
            coVerify(exactly = 0) { fixture.sync.clearHistory(any(), any(), any()) }
            fixture.confirmRow(fresh)
            fixture.nextEvent() shouldBe "HistoryPending"
            coVerify(exactly = 1) { fixture.sync.clearHistory(any(), any(), any()) }
        }
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `cancelled whole stack callback cannot consume another whole stack dialog`(stack: Stack) = runBlocking<Unit> {
        Harness(stack).use { fixture ->
            fixture.ready()
            fixture.requestFull()
            val old = fixture.awaitFullDialog()
            fixture.dismiss(old)
            fixture.requestFull()
            val fresh = fixture.awaitFullDialog()
            (old === fresh) shouldBe false
            fixture.confirmFull(old)
            fixture.dismiss(old)
            (fixture.dialog === fresh) shouldBe true
            coVerify(exactly = 0) { fixture.sync.clearHistory(any(), any(), any()) }
            fixture.confirmFull(fresh)
            fixture.nextEvent() shouldBe "HistoryPending"
            coVerify(exactly = 1) { fixture.sync.clearHistory(any(), any(), any()) }
        }
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `late preview of a superseded request cannot replace the new dialog`(stack: Stack) = runBlocking<Unit> {
        Harness(stack).use { fixture ->
            fixture.ready()
            val baseline = fixture.scope.coroutineContext.job.children.toSet()
            val pending = CompletableDeferred<Unit>()
            fixture.previewGate.set(pending)
            fixture.requestRow()
            withTimeout(5000) { fixture.previewEntered.await() }
            val oldJob = fixture.scope.coroutineContext.job.children.single { it !in baseline }
            fixture.requestRow()
            val fresh = fixture.awaitRowDialog()
            pending.complete(Unit)
            withTimeout(5000) { oldJob.join() }
            (fixture.dialog === fresh) shouldBe true
            fixture.confirmRow(fresh)
            fixture.nextEvent() shouldBe "HistoryPending"
            coVerify(exactly = 1) { fixture.sync.clearHistory(any(), any(), any()) }
        }
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `blocked deletion gate inside executeDeletion does not emit InternalError`(stack: Stack) = runBlocking<Unit> {
        val blocked = CompletableDeferred<Unit>()
        every { showStaleViewBlocked() } answers {
            blocked.complete(Unit)
        }
        Harness(stack).use { fixture ->
            fixture.ready()
            fixture.requestRow()
            val dialog = fixture.awaitRowDialog()
            ContentPrivacyBoundary.change { }
            fixture.confirmRow(dialog)
            withTimeout(5000) { blocked.await() }
            withTimeoutOrNull(250) { fixture.nextEvent() } shouldBe null
            verify(exactly = 1) { showStaleViewBlocked() }
            coVerify(exactly = 0) { fixture.sync.clearHistory(any(), any(), any()) }
        }
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `toggling incognito off renews deletion gate while stale dialog stays blocked`(stack: Stack) =
        runBlocking<Unit> {
            Harness(stack).use { fixture ->
                fixture.ready()
                fixture.requestRow()
                val staleDialog = fixture.awaitRowDialog()

                val beforeOn = fixture.categoryReads.get()
                ContentPrivacyBoundary.change { fixture.privateFlow.value = true }
                withTimeout(5000) {
                    while (fixture.categoryReads.get() <= beforeOn || fixture.dialog != null) {
                        delay(1)
                    }
                }
                fixture.dialog shouldBe null

                val beforeOff = fixture.categoryReads.get()
                ContentPrivacyBoundary.change { fixture.privateFlow.value = false }
                withTimeout(5000) {
                    while (fixture.categoryReads.get() <= beforeOff) {
                        delay(1)
                    }
                }

                fixture.confirmRow(staleDialog)
                verify(exactly = 1) { showStaleViewBlocked() }
                coVerify(exactly = 0) { fixture.sync.clearHistory(any(), any(), any()) }

                fixture.requestRow()
                val freshDialog = fixture.awaitRowDialog()
                fixture.confirmRow(freshDialog)
                fixture.nextEvent() shouldBe "HistoryPending"
                coVerify(exactly = 1) { fixture.sync.clearHistory(any(), any(), any()) }
                verify(exactly = 1) { showStaleViewBlocked() }
            }
        }

    private class Harness(private val stack: Stack) : AutoCloseable {
        private val holderKey = "HistoryObservation2b11-${UUID.randomUUID()}"
        val rendered = HistoryEntryIdentity(1, "/displayed-parent", "/displayed-child")
        val current = AtomicReference(rendered)
        val sync = mockk<SyncPersistence>()
        val previewGate = AtomicReference<CompletableDeferred<Unit>?>(null)
        val previewEntered = CompletableDeferred<Unit>()
        val privateFlow = MutableStateFlow(false)
        val privateMode = AtomicBoolean(false)
        val flipPrivateAfterNextPrivacyCheck = AtomicBoolean(false)
        val categoryReads = AtomicInteger()
        private val scopeId = SyncScope("ui-collection", "epoch", "device")
        private val mangaRow = MangaHistoryWithRelations(
            3, 2, 1, "Same visible title", 1.0, Date(12345), 0, MangaCover(1, 1, false, null, 0), rendered,
        )
        private val animeRow = AnimeHistoryWithRelations(
            3,
            2,
            1,
            "Same visible title",
            1.0,
            Date(12345),
            AnimeCover(1, 1, false, null, 0),
            rendered,
        )
        private lateinit var initializationScope: CoroutineScope
        private val manga: MangaHistoryScreenModel?
        private val anime: AnimeHistoryScreenModel?

        init {
            every { sync.scope } returns scopeId
            every { sync.organizationStack } returns stack
            coEvery { sync.previewHistoryClear(any(), any(), any()) } coAnswers {
                check(thirdArg<() -> Boolean>()())
                previewGate.getAndSet(null)?.let {
                    previewEntered.complete(Unit)
                    it.await()
                }
                snapshot(firstArg(), secondArg())
            }
            coEvery { sync.clearHistory(any(), any(), any()) } answers {
                check(thirdArg<() -> Boolean>()())
                StoredOperation.create(
                    Operation(
                        scopeId.collectionId,
                        stack,
                        scopeId.dataEpoch,
                        scopeId.deviceId,
                        1,
                        secondArg(),
                        ClearHistory(firstArg<HistoryClearPreview>().target),
                    ),
                )
            }
            ContentSessions.provider = object : ContentSyncProvider {
                override suspend fun target(stack: Stack, editionId: Long, itemId: Long): ContentSyncTarget {
                    val value = current.get()
                    val edition = EditionKey(scopeId.collectionId, stack, value.sourceId, value.editionUrl)
                    return ContentSyncTarget(
                        sync,
                        edition,
                        value.itemUrl?.let { if (itemId >= 0) ItemKey(edition.id, it) else null },
                    )
                }
                override suspend fun organizationTarget(stack: Stack) = sync
                override fun historyIntentOwner(stack: Stack) = "ui-owner"
            }
            val preferences = mockk<SourcePreferences>()
            every { preferences.incognitoMangaExtensions().get() } returns emptySet()
            every { preferences.incognitoAnimeExtensions().get() } returns emptySet()
            every { preferences.incognitoMangaExtensions().changes() } returns MutableStateFlow(emptySet())
            every { preferences.incognitoAnimeExtensions().changes() } returns MutableStateFlow(emptySet())
            val libraryPreferences = mockk<tachiyomi.domain.library.service.LibraryPreferences>()
            every { libraryPreferences.defaultMangaCategory().get() } returns -1
            every { libraryPreferences.defaultMangaCategory().changes() } returns MutableStateFlow(-1)
            every { libraryPreferences.defaultAnimeCategory().get() } returns -1
            every { libraryPreferences.defaultAnimeCategory().changes() } returns MutableStateFlow(-1)
            if (stack == Stack.MANGA) {
                val legacy = mockk<MangaHistoryRepository>()
                every { legacy.getMangaHistory(any()) } returns MutableStateFlow(listOf(mangaRow))
                val parent = mockk<GetManga>()
                coEvery { parent.await(any()) } answers {
                    current.get().let { Manga.create().copy(id = 1, source = it.sourceId, url = it.editionUrl) }
                }
                val privacy = mockk<GetMangaIncognitoState>()
                every { privacy.await(any()) } answers {
                    if (flipPrivateAfterNextPrivacyCheck.compareAndSet(true, false)) {
                        privateMode.set(true)
                        false
                    } else {
                        privateFlow.value || privateMode.get()
                    }
                }
                every { privacy.subscribe(any()) } returns privateFlow
                val categories = mockk<tachiyomi.domain.category.manga.interactor.GetMangaCategories>()
                coEvery { categories.await() } answers {
                    categoryReads.incrementAndGet()
                    emptyList()
                }
                every { categories.subscribe() } returns MutableStateFlow(emptyList())
                manga = ScreenModelStore.getOrPut<MangaHistoryScreenModel>(holderKey, "manga") {
                    MangaHistoryScreenModel(
                        addTracks = mockk(), getCategories = categories, getDuplicateLibraryManga = mockk(),
                        getHistory = GetMangaHistory(legacy), getManga = parent, getNextChapters = mockk(),
                        libraryPreferences = libraryPreferences, removeHistory = RemoveMangaHistory(legacy),
                        snackbarHostState = mockk(),
                        sourceManager = mockk(), getIncognitoState = privacy, sourcePreferences = preferences,
                    ).also { initializationScope = it.screenModelScope }
                }
                anime = null
            } else {
                val legacy = mockk<AnimeHistoryRepository>()
                every { legacy.getAnimeHistory(any()) } returns MutableStateFlow(listOf(animeRow))
                val parent = mockk<GetAnime>()
                coEvery { parent.await(any()) } answers {
                    current.get().let { Anime.create().copy(id = 1, source = it.sourceId, url = it.editionUrl) }
                }
                val privacy = mockk<GetAnimeIncognitoState>()
                every { privacy.await(any()) } answers {
                    if (flipPrivateAfterNextPrivacyCheck.compareAndSet(true, false)) {
                        privateMode.set(true)
                        false
                    } else {
                        privateFlow.value || privateMode.get()
                    }
                }
                every { privacy.subscribe(any()) } returns privateFlow
                val categories = mockk<tachiyomi.domain.category.anime.interactor.GetAnimeCategories>()
                coEvery { categories.await() } answers {
                    categoryReads.incrementAndGet()
                    emptyList()
                }
                every { categories.subscribe() } returns MutableStateFlow(emptyList())
                anime = ScreenModelStore.getOrPut<AnimeHistoryScreenModel>(holderKey, "anime") {
                    AnimeHistoryScreenModel(
                        addTracks = mockk(), getCategories = categories, getDuplicateLibraryAnime = mockk(),
                        getHistory = GetAnimeHistory(legacy), getAnime = parent, getNextEpisodes = mockk(),
                        libraryPreferences = libraryPreferences, removeHistory = RemoveAnimeHistory(legacy),
                        snackbarHostState = mockk(),
                        sourceManager = mockk(), getIncognitoState = privacy, sourcePreferences = preferences,
                    ).also { initializationScope = it.screenModelScope }
                }
                manga = null
            }
        }

        val scope: CoroutineScope get() = manga?.screenModelScope ?: requireNotNull(anime).screenModelScope
        val dialog: Any? get() = manga?.state?.value?.dialog ?: anime?.state?.value?.dialog
        private val events: Flow<String> get() = manga?.events?.map { it.javaClass.simpleName }
            ?: requireNotNull(anime).events.map { it.javaClass.simpleName }

        suspend fun ready() {
            withTimeout(5000) {
                if (manga != null) {
                    manga.state.first { !it.list.isNullOrEmpty() }
                } else {
                    requireNotNull(anime).state.first { !it.list.isNullOrEmpty() }
                }
            }
        }
        suspend fun nextEvent(): String = withTimeout(5000) { events.first() }
        fun requestRow() {
            if (manga != null) {
                manga.setDialog(MangaHistoryScreenModel.Dialog.Delete(mangaRow))
            } else {
                requireNotNull(anime).setDialog(AnimeHistoryScreenModel.Dialog.Delete(animeRow))
            }
        }
        fun requestFull() {
            if (manga != null) {
                manga.setDialog(MangaHistoryScreenModel.Dialog.DeleteAll())
            } else {
                requireNotNull(anime).setDialog(AnimeHistoryScreenModel.Dialog.DeleteAll())
            }
        }
        suspend fun awaitRowDialog(): Any = withTimeout(5000) {
            if (manga != null) {
                manga.state.first {
                    (it.dialog as? MangaHistoryScreenModel.Dialog.Delete)?.childDeletion != null
                }.dialog!!
            } else {
                requireNotNull(anime).state.first {
                    (it.dialog as? AnimeHistoryScreenModel.Dialog.Delete)?.childDeletion != null
                }.dialog!!
            }
        }
        suspend fun awaitFullDialog(): Any = withTimeout(5000) {
            if (manga != null) {
                manga.state.first {
                    (it.dialog as? MangaHistoryScreenModel.Dialog.DeleteAll)?.deletion != null
                }.dialog!!
            } else {
                requireNotNull(anime).state.first {
                    (it.dialog as? AnimeHistoryScreenModel.Dialog.DeleteAll)?.deletion != null
                }.dialog!!
            }
        }
        fun dismiss(value: Any) {
            if (manga != null) {
                manga.dismissDeletion(value as MangaHistoryScreenModel.Dialog)
            } else {
                requireNotNull(anime).dismissDeletion(value as AnimeHistoryScreenModel.Dialog)
            }
        }
        fun confirmRow(value: Any) {
            if (manga != null) {
                manga.removeFromHistory(value as MangaHistoryScreenModel.Dialog.Delete)
            } else {
                requireNotNull(anime).removeFromHistory(value as AnimeHistoryScreenModel.Dialog.Delete)
            }
        }
        fun confirmFull(value: Any) {
            if (manga != null) {
                manga.removeAllHistory(value as MangaHistoryScreenModel.Dialog.DeleteAll)
            } else {
                requireNotNull(anime).removeAllHistory(value as AnimeHistoryScreenModel.Dialog.DeleteAll)
            }
        }
        private fun snapshot(title: Long?, child: Long?): HistoryClearPreview {
            val value = current.get()
            val edition = EditionKey(scopeId.collectionId, stack, value.sourceId, value.editionUrl)
            val item = ItemKey(edition.id, requireNotNull(value.itemUrl))
            return HistoryClearPreview(
                scopeId,
                stack,
                HistoryScope(if (title != null) edition.id else null, if (child != null) item.id else null),
                emptyMap(),
                listOf(
                    HistoryClearBinding(
                        "edition",
                        edition.id,
                        1,
                        value.sourceId,
                        null,
                        ItemKey("fingerprint", value.editionUrl).urlHash,
                    ),
                    HistoryClearBinding("item", item.id, 2, null, edition.id, item.urlHash),
                ),
            )
        }
        override fun close() {
            val jobs = listOf(initializationScope.coroutineContext.job, scope.coroutineContext.job).distinct()
            ScreenModelStore.onDisposeNavigator(holderKey)
            runBlocking { jobs.joinAll() }
        }
    }
}
