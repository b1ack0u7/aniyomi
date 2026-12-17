package eu.kanade.tachiyomi.ui.updates

import aniyomi.domain.sync.causal.ContentPrivacyBoundary
import aniyomi.domain.sync.causal.ContentSessions
import aniyomi.domain.sync.causal.SecondaryContentIdentity
import aniyomi.domain.sync.causal.Stack
import cafe.adriel.voyager.core.annotation.InternalVoyagerApi
import cafe.adriel.voyager.core.model.ScreenModelStore
import eu.kanade.domain.source.anime.interactor.GetAnimeIncognitoState
import eu.kanade.domain.source.manga.interactor.GetMangaIncognitoState
import eu.kanade.domain.sync.SecondaryContentContext
import eu.kanade.domain.sync.SecondaryContentRows
import eu.kanade.domain.sync.showIncognitoBlocked
import eu.kanade.domain.sync.showSecondaryRouteBlocked
import eu.kanade.domain.sync.showStaleViewBlocked
import eu.kanade.domain.sync.showSyncRouteBlocked
import eu.kanade.tachiyomi.data.download.anime.AnimeDownloadCache
import eu.kanade.tachiyomi.data.download.anime.AnimeDownloadManager
import eu.kanade.tachiyomi.data.download.anime.model.AnimeDownload
import eu.kanade.tachiyomi.data.download.manga.MangaDownloadCache
import eu.kanade.tachiyomi.data.download.manga.MangaDownloadManager
import eu.kanade.tachiyomi.data.download.manga.model.MangaDownload
import eu.kanade.tachiyomi.ui.updates.anime.AnimeUpdatesItem
import eu.kanade.tachiyomi.ui.updates.anime.AnimeUpdatesScreenModel
import eu.kanade.tachiyomi.ui.updates.manga.MangaUpdatesItem
import eu.kanade.tachiyomi.ui.updates.manga.MangaUpdatesScreenModel
import eu.kanade.test.disposeAndJoinScreenModels
import io.kotest.matchers.shouldBe
import io.mockk.coEvery
import io.mockk.every
import io.mockk.justRun
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.mockkStatic
import io.mockk.unmockkObject
import io.mockk.unmockkStatic
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withTimeout
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource
import tachiyomi.domain.download.service.DownloadPreferences
import tachiyomi.domain.entries.anime.interactor.GetAnime
import tachiyomi.domain.entries.anime.model.Anime
import tachiyomi.domain.entries.anime.model.asAnimeCover
import tachiyomi.domain.entries.manga.interactor.GetManga
import tachiyomi.domain.entries.manga.model.Manga
import tachiyomi.domain.entries.manga.model.asMangaCover
import tachiyomi.domain.items.chapter.interactor.GetChapter
import tachiyomi.domain.items.chapter.model.Chapter
import tachiyomi.domain.items.episode.interactor.GetEpisode
import tachiyomi.domain.items.episode.model.Episode
import tachiyomi.domain.library.service.LibraryPreferences
import tachiyomi.domain.updates.anime.interactor.GetAnimeUpdates
import tachiyomi.domain.updates.anime.model.AnimeUpdatesWithRelations
import tachiyomi.domain.updates.manga.interactor.GetMangaUpdates
import tachiyomi.domain.updates.manga.model.MangaUpdatesWithRelations
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

@OptIn(InternalVoyagerApi::class)
class UpdatesSelectionTest {
    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `equal rebuild accepts an original valid row while physical replacement rejects it`(stack: Stack) =
        runBlocking<Unit> {
            withModel(stack) { fixture ->
                val first = fixture.await { it.size == 3 && it.all { row -> row.token != null } }.target()
                fixture.cache.emit(Unit)
                val rebuilt = fixture.await { rows ->
                    rows.targetOrNull()?.let { it.raw !== first.raw } == true
                }.target()
                rebuilt.identity shouldBe first.identity
                (rebuilt.token!!.owner === first.token!!.owner) shouldBe true
                fixture.select(first)
                fixture.snapshot().filter { it.selected }.map { it.id } shouldBe listOf(18L)
                fixture.clear()
                fixture.itemLifetime.incrementAndGet()
                fixture.cache.emit(Unit)
                val replacement = fixture.await { rows ->
                    rows.targetOrNull()?.let { it.identity?.itemGeneration == 2L && it.token != null } == true
                }.target()
                fixture.select(rebuilt)
                fixture.snapshot().filter { it.selected } shouldBe emptyList()
                fixture.select(replacement)
                fixture.snapshot().filter { it.selected }.map { it.id } shouldBe listOf(18L)
            }
        }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `source transition publishes one fresh selectable cohort without an external recovery pulse`(stack: Stack) =
        runBlocking<Unit> {
            withModel(stack) { fixture ->
                val original = fixture.await { it.size == 3 && it.all { row -> row.token != null } }.target()
                val oldOwner = original.token!!.owner
                val entered = CompletableDeferred<Unit>()
                val release = CountDownLatch(1)
                val transition = async(Dispatchers.Default) {
                    ContentPrivacyBoundary.change {
                        fixture.privateSource.value = true
                        entered.complete(Unit)
                        check(release.await(10, TimeUnit.SECONDS))
                    }
                }
                try {
                    entered.await()
                    val before = fixture.readsDuringChange.get()
                    fixture.cache.emit(Unit)
                    withTimeout(5000) {
                        while (fixture.readsDuringChange.get() <= before) delay(1)
                    }
                    fixture.select(original)
                    fixture.snapshot().filter { it.selected } shouldBe emptyList()
                } finally {
                    release.countDown()
                    transition.await()
                }
                val fresh = fixture.await { rows ->
                    rows.size == 3 &&
                        rows.all { it.token != null && it.token.owner !== oldOwner } &&
                        rows.map { it.token!!.owner }.distinct().size == 1 &&
                        rows.target().token!!.isPrivate
                }
                fresh.single { it.id == 8L }.token!!.isPrivate shouldBe false
                fixture.select(fresh.target())
                fixture.snapshot().filter { it.selected }.map { it.id } shouldBe listOf(18L)
                fixture.clear()
                fixture.select(original)
                fixture.snapshot().filter { it.selected } shouldBe emptyList()
            }
        }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `unobserved updates pass does not publish null contentSelection rows`(stack: Stack) =
        runBlocking<Unit> {
            withModel(stack) { fixture ->
                val original = fixture.await { it.size == 3 && it.all { row -> row.token != null } }
                val entered = CompletableDeferred<Unit>()
                val release = CountDownLatch(1)
                val transition = async(Dispatchers.Default) {
                    ContentPrivacyBoundary.change {
                        fixture.privateSource.value = true
                        entered.complete(Unit)
                        check(release.await(10, TimeUnit.SECONDS))
                    }
                }
                try {
                    entered.await()
                    val before = fixture.readsDuringChange.get()
                    fixture.cache.emit(Unit)
                    withTimeout(5000) {
                        while (fixture.readsDuringChange.get() <= before) delay(1)
                    }
                    delay(50)
                    val during = fixture.snapshot()
                    during.size shouldBe 3
                    during.all { it.token != null } shouldBe true
                    during.map { it.raw } shouldBe original.map { it.raw }
                } finally {
                    release.countDown()
                    transition.await()
                }
            }
        }

    private data class Row(
        val raw: Any,
        val id: Long,
        val identity: SecondaryContentIdentity?,
        val token: SecondaryContentContext.Selection?,
        val selected: Boolean,
    )

    private data class Fixture(
        val rows: Flow<List<Row>>,
        val snapshot: () -> List<Row>,
        val select: (Row) -> Unit,
        val clear: () -> Unit,
        val cache: MutableSharedFlow<Unit>,
        val privateSource: MutableStateFlow<Boolean>,
        val itemLifetime: AtomicLong,
        val readsDuringChange: AtomicInteger,
    ) {
        suspend fun await(predicate: (List<Row>) -> Boolean): List<Row> = withTimeout(5000) { rows.first(predicate) }
    }

    private fun List<Row>.target() = single { it.id == 18L }
    private fun List<Row>.targetOrNull() = singleOrNull { it.id == 18L }
    private fun MangaUpdatesItem.row() = Row(this, update.chapterId, contentIdentity, contentSelection, selected)
    private fun AnimeUpdatesItem.row() = Row(this, update.episodeId, contentIdentity, contentSelection, selected)

    private suspend fun withModel(stack: Stack, action: suspend (Fixture) -> Unit) {
        Dispatchers.setMain(UnconfinedTestDispatcher())
        ContentSessions.provider = null
        mockkStatic("eu.kanade.domain.sync.SecondaryRouteGateKt")
        justRun { showSecondaryRouteBlocked() }
        justRun { showIncognitoBlocked() }
        justRun { showSyncRouteBlocked() }
        justRun { showStaleViewBlocked() }
        mockkObject(SecondaryContentRows)
        val holderKey = "UpdatesSelection2b14-${UUID.randomUUID()}"
        try {
            val global = MutableStateFlow(false)
            val privateSource = MutableStateFlow(false)
            val itemLifetime = AtomicLong(1)
            val during = AtomicInteger()
            fun privateNow(id: Long?) = global.value || id == 1L && privateSource.value
            fun privateChanges(id: Long?) = combine(global, privateSource) { all, source -> all || id == 1L && source }
            coEvery { SecondaryContentRows.identity(any(), any(), any(), any(), any(), any()) } answers {
                if (ContentPrivacyBoundary.isChanging) during.incrementAndGet()
                val itemId = arg<Long>(4)
                SecondaryContentIdentity(
                    arg(1), arg(2), arg(3), itemId, arg(5), 1,
                    if (itemId == -1L) {
                        null
                    } else if (itemId == 18L) {
                        itemLifetime.get()
                    } else {
                        1
                    },
                    emptySet(), if (itemId == -1L) null else emptySet(),
                )
            }
            coEvery { SecondaryContentRows.identities(any(), any()) } answers {
                if (ContentPrivacyBoundary.isChanging) during.incrementAndGet()
                secondArg<List<SecondaryContentIdentity>>().map { value ->
                    value.copy(
                        editionGeneration = 1,
                        itemGeneration = when (value.itemId) {
                            -1L -> null
                            18L -> itemLifetime.get()
                            else -> 1
                        },
                        editionBindings = emptySet(),
                        itemBindings = if (value.itemId == -1L) null else emptySet(),
                    )
                }
            }
            coEvery { SecondaryContentRows.current(any(), any()) } answers {
                secondArg<List<SecondaryContentIdentity>>().all { identity ->
                    identity.editionGeneration == 1L &&
                        identity.itemGeneration == when (identity.itemId) {
                            -1L -> null
                            18L -> itemLifetime.get()
                            else -> 1L
                        }
                }
            }
            val cache = MutableSharedFlow<Unit>(replay = 1).apply { tryEmit(Unit) }
            val library = mockk<LibraryPreferences>()
            every { library.mangaLastUpdatedTimestamp().get() } returns 0L
            every { library.mangaLastUpdatedTimestamp().changes() } returns flowOf(0L)
            every { library.animeLastUpdatedTimestamp().get() } returns 0L
            every { library.animeLastUpdatedTimestamp().changes() } returns flowOf(0L)
            if (stack == Stack.MANGA) {
                val parents = listOf(
                    Manga.create().copy(id = 7, source = 0, url = "/public", favorite = true),
                    Manga.create().copy(id = 17, source = 1, url = "/private", favorite = true),
                ).associateBy { it.id }
                val children = listOf(
                    Chapter.create().copy(id = 8, mangaId = 7, url = "/public-item"),
                    Chapter.create().copy(id = 18, mangaId = 17, url = "/private-item-1"),
                    Chapter.create().copy(id = 19, mangaId = 17, url = "/private-item-2"),
                ).associateBy { it.id }
                val getParent = mockk<GetManga>()
                val getChild = mockk<GetChapter>()
                coEvery { getParent.await(any()) } answers { parents[firstArg<Long>()] }
                coEvery { getChild.await(any()) } answers { children[firstArg<Long>()] }
                val privacy = mockk<GetMangaIncognitoState>()
                every { privacy.await(any()) } answers { privateNow(firstArg()) }
                every { privacy.subscribe(any()) } answers { privateChanges(firstArg()) }
                val downloads = mockk<MangaDownloadManager>()
                every { downloads.queueState } returns MutableStateFlow<List<MangaDownload>>(emptyList())
                every { downloads.getQueuedDownloadsByChapterId() } returns emptyMap()
                every { downloads.isChapterDownloaded(any(), any(), any(), any()) } returns false
                every { downloads.statusFlow() } returns emptyFlow()
                every { downloads.progressFlow() } returns emptyFlow()
                val downloadCache = mockk<MangaDownloadCache>()
                every { downloadCache.changes } returns cache
                val updates = mockk<GetMangaUpdates>()
                every { updates.subscribe(any()) } returns flowOf(
                    children.values.map { child ->
                        val parent = parents.getValue(child.mangaId)
                        MangaUpdatesWithRelations(
                            parent.id, "Public", child.id, "Public", null, false, false, 0,
                            parent.source, 1, parent.asMangaCover(),
                        )
                    },
                )
                val model = ScreenModelStore.getOrPut<MangaUpdatesScreenModel>(holderKey, "manga") {
                    MangaUpdatesScreenModel(
                        mockk(), privacy, downloads, downloadCache, mockk(), updates,
                        getParent, getChild, library,
                    )
                }
                action(
                    Fixture(
                        model.state.map { it.items.map { item -> item.row() } },
                        { model.state.value.items.map { it.row() } },
                        { model.toggleSelection(it.raw as MangaUpdatesItem, true, true, true) },
                        { model.toggleAllSelection(false) },
                        cache,
                        privateSource,
                        itemLifetime,
                        during,
                    ),
                )
            } else {
                val parents = listOf(
                    Anime.create().copy(id = 7, source = 0, url = "/public", favorite = true),
                    Anime.create().copy(id = 17, source = 1, url = "/private", favorite = true),
                ).associateBy { it.id }
                val children = listOf(
                    Episode.create().copy(id = 8, animeId = 7, url = "/public-item"),
                    Episode.create().copy(id = 18, animeId = 17, url = "/private-item-1"),
                    Episode.create().copy(id = 19, animeId = 17, url = "/private-item-2"),
                ).associateBy { it.id }
                val getParent = mockk<GetAnime>()
                val getChild = mockk<GetEpisode>()
                coEvery { getParent.await(any()) } answers { parents[firstArg<Long>()] }
                coEvery { getChild.await(any()) } answers { children[firstArg<Long>()] }
                val privacy = mockk<GetAnimeIncognitoState>()
                every { privacy.await(any()) } answers { privateNow(firstArg()) }
                every { privacy.subscribe(any()) } answers { privateChanges(firstArg()) }
                val downloads = mockk<AnimeDownloadManager>()
                every { downloads.queueState } returns MutableStateFlow<List<AnimeDownload>>(emptyList())
                every { downloads.getQueuedDownloadsByEpisodeId() } returns emptyMap()
                every { downloads.isEpisodeDownloaded(any(), any(), any(), any()) } returns false
                every { downloads.statusFlow() } returns emptyFlow()
                every { downloads.progressFlow() } returns emptyFlow()
                val downloadCache = mockk<AnimeDownloadCache>()
                every { downloadCache.changes } returns cache
                val updates = mockk<GetAnimeUpdates>()
                every { updates.subscribe(any()) } returns flowOf(
                    children.values.map { child ->
                        val parent = parents.getValue(child.animeId)
                        AnimeUpdatesWithRelations(
                            parent.id, "Public", child.id, "Public", null, false, false, false,
                            0, 0, parent.source, 1, parent.asAnimeCover(),
                        )
                    },
                )
                val preferences = mockk<DownloadPreferences>()
                every { preferences.useExternalDownloader().get() } returns false
                val model = ScreenModelStore.getOrPut<AnimeUpdatesScreenModel>(holderKey, "anime") {
                    AnimeUpdatesScreenModel(
                        mockk(), privacy, downloads, downloadCache, mockk(), updates,
                        getParent, getChild, library, downloadPreferences = preferences,
                    )
                }
                action(
                    Fixture(
                        model.state.map { it.items.map { item -> item.row() } },
                        { model.state.value.items.map { it.row() } },
                        { model.toggleSelection(it.raw as AnimeUpdatesItem, true, true, true) },
                        { model.toggleAllSelection(false) },
                        cache,
                        privateSource,
                        itemLifetime,
                        during,
                    ),
                )
            }
        } finally {
            disposeAndJoinScreenModels(holderKey)
            unmockkObject(SecondaryContentRows)
            unmockkStatic("eu.kanade.domain.sync.SecondaryRouteGateKt")
            ContentSessions.provider = null
            Dispatchers.resetMain()
        }
    }
}
