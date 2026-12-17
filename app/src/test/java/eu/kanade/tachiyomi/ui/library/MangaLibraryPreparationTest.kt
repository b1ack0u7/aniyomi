package eu.kanade.tachiyomi.ui.library

import aniyomi.domain.sync.causal.ContentSessions
import aniyomi.domain.sync.causal.SecondaryContentIdentity
import cafe.adriel.voyager.core.annotation.InternalVoyagerApi
import cafe.adriel.voyager.core.model.ScreenModelStore
import eu.kanade.domain.base.BasePreferences
import eu.kanade.domain.source.manga.interactor.GetMangaIncognitoState
import eu.kanade.domain.sync.PrivateProgressLaunches
import eu.kanade.domain.sync.SecondaryContentRows
import eu.kanade.domain.sync.SecondaryContentSnapshotExpiredException
import eu.kanade.domain.sync.showIncognitoBlocked
import eu.kanade.domain.sync.showSecondaryRouteBlocked
import eu.kanade.domain.sync.showStaleViewBlocked
import eu.kanade.domain.sync.showSyncRouteBlocked
import eu.kanade.tachiyomi.data.download.manga.MangaDownloadCache
import eu.kanade.tachiyomi.data.download.manga.MangaDownloadManager
import eu.kanade.tachiyomi.data.track.TrackerManager
import eu.kanade.tachiyomi.source.MangaSource
import eu.kanade.tachiyomi.source.manga.getNameForMangaInfo
import eu.kanade.tachiyomi.ui.library.manga.MangaLibraryScreenModel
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
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withTimeout
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import tachiyomi.core.common.preference.InMemoryPreferenceStore.InMemoryPreference
import tachiyomi.core.common.preference.Preference
import tachiyomi.core.common.preference.PreferenceStore
import tachiyomi.domain.category.manga.interactor.GetVisibleMangaCategories
import tachiyomi.domain.category.model.Category
import tachiyomi.domain.entries.manga.interactor.GetLibraryManga
import tachiyomi.domain.entries.manga.interactor.GetManga
import tachiyomi.domain.entries.manga.model.Manga
import tachiyomi.domain.items.chapter.interactor.GetChaptersByMangaId
import tachiyomi.domain.items.chapter.model.Chapter
import tachiyomi.domain.library.manga.LibraryManga
import tachiyomi.domain.library.service.LibraryPreferences
import tachiyomi.domain.source.manga.service.MangaSourceManager
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger

@OptIn(InternalVoyagerApi::class)
class MangaLibraryPreparationTest {
    @ParameterizedTest
    @ValueSource(booleans = [false, true])
    fun `downloads and badges reuse observed rows after loading or expired-snapshot retry`(expireFirst: Boolean) =
        runBlocking<Unit> {
            Dispatchers.setMain(UnconfinedTestDispatcher())
            ContentSessions.provider = null
            mockkObject(SecondaryContentRows)
            mockkStatic("eu.kanade.domain.sync.SecondaryRouteGateKt")
            justRun { showSecondaryRouteBlocked() }
            justRun { showIncognitoBlocked() }
            justRun { showSyncRouteBlocked() }
            justRun { showStaleViewBlocked() }
            mockkStatic("eu.kanade.tachiyomi.source.manga.MangaSourceExtensionsKt")
            every { any<MangaSource>().getNameForMangaInfo() } returns "Source"
            val holder = "MangaLibraryPreparation-${UUID.randomUUID()}"
            try {
                val identityReads = AtomicInteger()
                coEvery { SecondaryContentRows.identities(any(), any()) } answers {
                    if (identityReads.incrementAndGet() == 1 && expireFirst) {
                        throw SecondaryContentSnapshotExpiredException()
                    }
                    secondArg<List<SecondaryContentIdentity>>().map { it.copy(editionGeneration = 7L) }
                }
                coEvery { SecondaryContentRows.childSetProofs(any(), any()) } returns mapOf(30L to "proof")
                coEvery { SecondaryContentRows.categoryLifetimes(any()) } returns emptyMap()
                coEvery { SecondaryContentRows.current(any(), any()) } returns true
                val parent = Manga.create().copy(id = 30, source = 1, url = "/parent", title = "Title", favorite = true)
                val getLibrary = mockk<GetLibraryManga>()
                every { getLibrary.changes() } returns flowOf(Unit)
                coEvery { getLibrary.await() } returns listOf(LibraryManga(parent, listOf(0), 1, 0, 0, 0, 0, 0))
                val categories = mockk<GetVisibleMangaCategories>()
                every { categories.subscribe() } returns flowOf(listOf(Category(0, "", -1, 0, false)))
                val privacy = mockk<GetMangaIncognitoState>()
                every { privacy.await(any()) } returns false
                every { privacy.subscribe(any()) } returns flowOf(false)
                val source = mockk<MangaSource>()
                every { source.id } returns 1
                every { source.name } returns "Source"
                every { source.lang } returns "en"
                val sources = mockk<MangaSourceManager>()
                every { sources.isInitialized } returns MutableStateFlow(true)
                every { sources.getOrStub(any()) } returns source
                val changes = MutableSharedFlow<Unit>(replay = 1).apply { tryEmit(Unit) }
                val cache = mockk<MangaDownloadCache>()
                every { cache.changes } returns changes
                val downloads = mockk<MangaDownloadManager>()
                every { downloads.getDownloadCount(any()) } returns 0
                val trackers = mockk<TrackerManager>()
                every { trackers.loggedInTrackersFlow() } returns flowOf(emptyList())
                val store = FlowPreferences()
                val preferences = LibraryPreferences(store)
                val model = ScreenModelStore.getOrPut<MangaLibraryScreenModel>(holder, "manga") {
                    MangaLibraryScreenModel(
                        getLibraryManga = getLibrary,
                        getManga = mockk(),
                        getIncognitoState = privacy,
                        getCategories = categories,
                        getTracksPerManga = mockk(),
                        getNextChapters = mockk(),
                        getChaptersByMangaId = mockk(),
                        setReadStatus = mockk(),
                        preferences = BasePreferences(mockk(), store),
                        libraryPreferences = preferences,
                        coverCache = mockk(),
                        sourceManager = sources,
                        downloadManager = downloads,
                        downloadCache = cache,
                        trackerManager = trackers,
                    )
                }
                val first = withTimeout(5000) { model.state.first { !it.isLoading } }.library.values.flatten().single()
                identityReads.get() shouldBe if (expireFirst) 2 else 1
                val reads = identityReads.get()
                changes.emit(Unit)
                val decorated = withTimeout(5000) {
                    model.state.first {
                        it.library.values.flatten().singleOrNull()?.let { item -> item !== first } ==
                            true
                    }
                }.library.values.flatten().single()
                identityReads.get() shouldBe reads
                model.toggleSelection(decorated)
                model.state.value.selection.map { it.id } shouldBe listOf(30L)
                preferences.unreadBadge().set(false)
                withTimeout(5000) {
                    model.state.first { it.library.values.flatten().singleOrNull()?.unreadCount == 0L }
                }
                identityReads.get() shouldBe reads
            } finally {
                disposeAndJoinScreenModels(holder)
                unmockkObject(SecondaryContentRows)
                unmockkStatic("eu.kanade.domain.sync.SecondaryRouteGateKt")
                unmockkStatic("eu.kanade.tachiyomi.source.manga.MangaSourceExtensionsKt")
                ContentSessions.provider = null
                Dispatchers.resetMain()
            }
        }

    @Test
    fun `untouched private titles skip chapter loading while on-demand launch and markRead update badges`() =
        runBlocking<Unit> {
            Dispatchers.setMain(UnconfinedTestDispatcher())
            ContentSessions.provider = null
            mockkObject(SecondaryContentRows)
            mockkStatic("eu.kanade.domain.sync.SecondaryRouteGateKt")
            justRun { showSecondaryRouteBlocked() }
            justRun { showIncognitoBlocked() }
            justRun { showSyncRouteBlocked() }
            justRun { showStaleViewBlocked() }
            mockkStatic("eu.kanade.tachiyomi.source.manga.MangaSourceExtensionsKt")
            every { any<MangaSource>().getNameForMangaInfo() } returns "Source"
            val holder = "MangaLibraryPrivateOnDemand-${UUID.randomUUID()}"
            try {
                coEvery { SecondaryContentRows.identities(any(), any()) } answers {
                    secondArg<List<SecondaryContentIdentity>>().map {
                        it.copy(editionGeneration = 7L, itemGeneration = if (it.itemId == -1L) null else 11L)
                    }
                }
                coEvery { SecondaryContentRows.identity(any(), any(), any(), any(), any(), any()) } answers {
                    val itemId = arg<Long>(4)
                    SecondaryContentIdentity(
                        arg(1),
                        arg(2),
                        arg(3),
                        itemId,
                        arg(5),
                        7L,
                        if (itemId == -1L) null else 11L,
                    )
                }
                coEvery { SecondaryContentRows.childSetProofs(any(), any()) } returns mapOf(30L to "proof")
                coEvery { SecondaryContentRows.categoryLifetimes(any()) } returns emptyMap()
                coEvery { SecondaryContentRows.current(any(), any()) } returns true
                coEvery { SecondaryContentRows.titleChildren(any(), any()) } returns listOf(
                    SecondaryContentIdentity(30L, 1L, "/parent", 31L, "/chapter-1", 7L, 11L),
                )
                val parent = Manga.create().copy(id = 30, source = 1, url = "/parent", title = "Title", favorite = true)
                val chapter = Chapter.create().copy(id = 31, mangaId = 30, url = "/chapter-1", read = false)
                val chapterReads = AtomicInteger()
                val getChapters = mockk<GetChaptersByMangaId>()
                coEvery { getChapters.await(30L, any()) } answers {
                    chapterReads.incrementAndGet()
                    listOf(chapter)
                }
                val getManga = mockk<GetManga>()
                coEvery { getManga.await(30L) } returns parent
                val getLibrary = mockk<GetLibraryManga>()
                every { getLibrary.changes() } returns flowOf(Unit)
                coEvery { getLibrary.await() } returns listOf(LibraryManga(parent, listOf(0), 1, 0, 0, 0, 0, 0))
                val categories = mockk<GetVisibleMangaCategories>()
                every { categories.subscribe() } returns flowOf(listOf(Category(0, "", -1, 0, false)))
                val privacy = mockk<GetMangaIncognitoState>()
                every { privacy.await(any()) } returns true
                every { privacy.subscribe(any()) } returns flowOf(true)
                val source = mockk<MangaSource>()
                every { source.id } returns 1
                every { source.name } returns "Source"
                every { source.lang } returns "en"
                val sources = mockk<MangaSourceManager>()
                every { sources.isInitialized } returns MutableStateFlow(true)
                every { sources.getOrStub(any()) } returns source
                val cache = mockk<MangaDownloadCache>()
                every { cache.changes } returns MutableSharedFlow<Unit>(replay = 1).apply { tryEmit(Unit) }
                val downloads = mockk<MangaDownloadManager>()
                every { downloads.getDownloadCount(any()) } returns 0
                val trackers = mockk<TrackerManager>()
                every { trackers.loggedInTrackersFlow() } returns flowOf(emptyList())
                val store = FlowPreferences()
                val model = ScreenModelStore.getOrPut<MangaLibraryScreenModel>(holder, "manga") {
                    MangaLibraryScreenModel(
                        getLibraryManga = getLibrary,
                        getManga = getManga,
                        getIncognitoState = privacy,
                        getCategories = categories,
                        getTracksPerManga = mockk(),
                        getNextChapters = mockk(),
                        getChaptersByMangaId = getChapters,
                        setReadStatus = mockk(),
                        preferences = BasePreferences(mockk(), store),
                        libraryPreferences = LibraryPreferences(store),
                        coverCache = mockk(),
                        sourceManager = sources,
                        downloadManager = downloads,
                        downloadCache = cache,
                        trackerManager = trackers,
                    )
                }
                val first = withTimeout(5000) { model.state.first { !it.isLoading } }.library.values.flatten().single()
                first.unreadCount shouldBe 1L
                chapterReads.get() shouldBe 0

                var staleCalls = 0
                val request = model.progressLaunch(first.libraryManga.manga, chapter) { staleCalls++ }
                (request != null) shouldBe true
                staleCalls shouldBe 0
                chapterReads.get() shouldBe 0
                PrivateProgressLaunches.cancel(requireNotNull(request))

                model.toggleSelection(first)
                model.markReadSelection(true)
                val updated = withTimeout(5000) {
                    model.state.first { it.library.values.flatten().singleOrNull()?.unreadCount == 0L }
                }.library.values.flatten().single()
                updated.unreadCount shouldBe 0L
                (chapterReads.get() > 0) shouldBe true
            } finally {
                disposeAndJoinScreenModels(holder)
                unmockkObject(SecondaryContentRows)
                unmockkStatic("eu.kanade.domain.sync.SecondaryRouteGateKt")
                unmockkStatic("eu.kanade.tachiyomi.source.manga.MangaSourceExtensionsKt")
                ContentSessions.provider = null
                Dispatchers.resetMain()
            }
        }

    private class FlowPreferences : PreferenceStore {
        private val entries = mutableMapOf<String, Preference<*>>()

        @Suppress("UNCHECKED_CAST")
        @Synchronized
        private fun <T> preference(key: String, default: T): Preference<T> = entries.getOrPut(key) {
            val backing = InMemoryPreference(key, null, default)
            val values = MutableStateFlow(default)
            object : Preference<T> by backing {
                override fun changes() = values
                override fun set(value: T) {
                    backing.set(value)
                    values.value = value
                }
            }
        } as Preference<T>

        override fun getString(key: String, defaultValue: String) = preference(key, defaultValue)
        override fun getLong(key: String, defaultValue: Long) = preference(key, defaultValue)
        override fun getInt(key: String, defaultValue: Int) = preference(key, defaultValue)
        override fun getFloat(key: String, defaultValue: Float) = preference(key, defaultValue)
        override fun getBoolean(key: String, defaultValue: Boolean) = preference(key, defaultValue)
        override fun getStringSet(key: String, defaultValue: Set<String>) = preference(key, defaultValue)
        override fun <T> getObject(
            key: String,
            defaultValue: T,
            serializer: (T) -> String,
            deserializer: (String) -> T,
        ) = preference(key, defaultValue)
        override fun getAll(): Map<String, *> = emptyMap<String, Any>()
    }
}
