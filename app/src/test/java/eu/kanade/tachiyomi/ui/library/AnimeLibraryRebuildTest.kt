package eu.kanade.tachiyomi.ui.library

import aniyomi.domain.sync.causal.ContentPrivacyBoundary
import aniyomi.domain.sync.causal.ContentSessions
import aniyomi.domain.sync.causal.SecondaryContentIdentity
import cafe.adriel.voyager.core.annotation.InternalVoyagerApi
import cafe.adriel.voyager.core.model.ScreenModelStore
import eu.kanade.domain.base.BasePreferences
import eu.kanade.domain.source.anime.interactor.GetAnimeIncognitoState
import eu.kanade.domain.sync.PrivateProgressLaunches
import eu.kanade.domain.sync.SecondaryContentRows
import eu.kanade.domain.sync.SecondaryContentSnapshotExpiredException
import eu.kanade.domain.sync.showIncognitoBlocked
import eu.kanade.domain.sync.showSecondaryRouteBlocked
import eu.kanade.domain.sync.showStaleViewBlocked
import eu.kanade.domain.sync.showSyncRouteBlocked
import eu.kanade.tachiyomi.animesource.AnimeSource
import eu.kanade.tachiyomi.data.download.anime.AnimeDownloadCache
import eu.kanade.tachiyomi.data.download.anime.AnimeDownloadManager
import eu.kanade.tachiyomi.data.track.TrackerManager
import eu.kanade.tachiyomi.source.anime.getNameForAnimeInfo
import eu.kanade.tachiyomi.ui.library.anime.AnimeLibraryScreenModel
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
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withTimeout
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import tachiyomi.core.common.preference.CheckboxState
import tachiyomi.core.common.preference.InMemoryPreferenceStore.InMemoryPreference
import tachiyomi.core.common.preference.Preference
import tachiyomi.core.common.preference.PreferenceStore
import tachiyomi.data.handlers.anime.AnimeDatabaseHandler
import tachiyomi.domain.category.anime.interactor.GetVisibleAnimeCategories
import tachiyomi.domain.category.model.Category
import tachiyomi.domain.entries.anime.interactor.GetAnime
import tachiyomi.domain.entries.anime.interactor.GetLibraryAnime
import tachiyomi.domain.entries.anime.model.Anime
import tachiyomi.domain.items.episode.interactor.GetEpisodesByAnimeId
import tachiyomi.domain.items.episode.model.Episode
import tachiyomi.domain.library.anime.LibraryAnime
import tachiyomi.domain.library.service.LibraryPreferences
import tachiyomi.domain.source.anime.service.AnimeSourceManager
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.InjektScope
import uy.kohesive.injekt.api.addSingleton
import uy.kohesive.injekt.registry.default.DefaultRegistrar
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

@OptIn(InternalVoyagerApi::class)
class AnimeLibraryRebuildTest {
    @Test
    fun `equal public rebuild stays selectable and stale physical rows are rejected`() = runBlocking<Unit> {
        withModel { fixture ->
            val model = fixture.model
            val cacheChanges = fixture.cacheChanges
            val lifetime = fixture.lifetime
            val first = withTimeout(5000) { model.state.first { !it.isLoading } }.library.values.flatten().single()
            first.unseenCount shouldBe 1L
            val identityReads = fixture.identityReads.get()
            cacheChanges.emit(Unit)
            LibraryPreferences(fixture.preferences).unreadBadge().set(false)
            val rebuilt = withTimeout(5000) {
                model.state.first { state ->
                    state.library.values.flatten().singleOrNull()?.let { it !== first && it.unseenCount == 0L } == true
                }
            }.library.values.flatten().single()
            fixture.identityReads.get() shouldBe identityReads
            rebuilt.libraryAnime shouldBe first.libraryAnime
            model.toggleSelection(rebuilt)
            model.state.value.selection.map { it.id } shouldBe listOf(30L)
            model.clearSelection()
            lifetime.set(101)
            fixture.rows.emit(fixture.rows.replayCache.single())
            val replacement = withTimeout(5000) {
                model.state.first { state ->
                    state.library.values.flatten().singleOrNull()?.let { item ->
                        item !== rebuilt && item.contentSelection?.identities?.singleOrNull()?.editionGeneration == 101L
                    } == true
                }
            }.library.values.flatten().single()
            model.toggleSelection(rebuilt)
            model.state.value.selection shouldBe emptyList()
            model.toggleSelection(replacement)
            model.state.value.selection.map { it.id } shouldBe listOf(30L)
        }
    }

    @Test
    fun `expired row observations retry without terminating the library collector`() = runBlocking<Unit> {
        withModel(expiredReads = 1) { fixture ->
            val first = withTimeout(5000) { fixture.model.state.first { !it.isLoading } }
            first.library.values.flatten().map { it.libraryAnime.id } shouldBe listOf(30L)
            fixture.identityReads.get() shouldBe 2
            fixture.rows.emit(fixture.rows.replayCache.single())
            withTimeout(5000) {
                fixture.model.state.first { state ->
                    state.library.values.flatten().single() !== first.library.values.flatten().single()
                }
            }
            fixture.identityReads.get() shouldBe 3
        }
    }

    @Test
    fun `stable privacy boundary refreshes fallback rows without another input pulse`() = runBlocking<Unit> {
        withModel { fixture ->
            val model = fixture.model
            val original = withTimeout(5000) { model.state.first { !it.isLoading } }
                .library.values.flatten().single()
            val originalToken = requireNotNull(original.contentSelection)
            model.toggleSelection(original)
            model.state.value.selection.map { it.id } shouldBe listOf(30L)
            model.clearSelection()
            val entered = CompletableDeferred<Unit>()
            val release = CountDownLatch(1)
            val transition = async(Dispatchers.Default) {
                ContentPrivacyBoundary.change {
                    entered.complete(Unit)
                    check(release.await(10, TimeUnit.SECONDS))
                }
            }
            try {
                entered.await()
                val before = fixture.duringChangeReads.get()
                fixture.rows.emit(fixture.rows.replayCache.single())
                fixture.duringChangeReads.get() shouldBe before
                model.toggleSelection(original)
                model.state.value.selection shouldBe emptyList()
            } finally {
                release.countDown()
                transition.await()
            }
            ContentPrivacyBoundary.isChanging shouldBe false
            fixture.duringChangeReads.get() shouldBe 0
            val fresh = withTimeout(5000) {
                model.state.first { state ->
                    state.library.values.flatten().singleOrNull()?.contentSelection?.let {
                        it.owner !== originalToken.owner
                    } == true
                }
            }.library.values.flatten().single()
            model.toggleSelection(fresh)
            model.state.value.selection.map { it.id } shouldBe listOf(30L)
            model.clearSelection()
            model.toggleSelection(original)
            model.state.value.selection shouldBe emptyList()
        }
    }

    @Test
    fun `private membership persists durably without preference writes`() = runBlocking<Unit> {
        withModel(privateMode = true, allowSql = true) { fixture ->
            val model = fixture.model
            val initial = withTimeout(5000) { model.state.first { !it.isLoading } }
                .library.values.flatten().single()
            val lifetime = fixture.categoryLifetimes
            model.setAnimeCategories(listOf(initial.libraryAnime.anime), listOf(1L), emptyList(), lifetime)
            withTimeout(5000) {
                while (fixture.sqlCalls.get() < 1) {
                    kotlinx.coroutines.delay(1)
                }
            }
            fixture.sqlCalls.get() shouldBe 1
            fixture.preferences.writes.get() shouldBe 0
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = [false, true])
    fun `dialog preselects membership across raw and referenced rows`(privateMode: Boolean) = runBlocking<Unit> {
        withModel(privateMode = privateMode, parentCategories = mapOf(30L to listOf(1L))) { fixture ->
            val model = fixture.model
            val item = withTimeout(5000) { model.state.first { !it.isLoading } }.library.values.flatten().single()
            model.toggleSelection(item)
            model.openChangeCategoryDialog()
            val dialog = withTimeout(5000) {
                model.state.first { it.dialog is AnimeLibraryScreenModel.Dialog.ChangeCategory }
            }.dialog as AnimeLibraryScreenModel.Dialog.ChangeCategory
            dialog.initialSelection.filterIsInstance<CheckboxState.State.Checked<Category>>()
                .map { it.value.id } shouldBe listOf(1L)
            dialog.initialSelection.single { it.value.id == 1L }.value.referenceIdentity shouldBe "reference-1"
            fixture.sqlCalls.get() shouldBe 0
            fixture.preferences.writes.get() shouldBe 0
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = [false, true])
    fun `mixed dialog distinguishes common membership IDs from partial membership IDs`(privateMode: Boolean) =
        runBlocking<Unit> {
            withModel(privateMode, mapOf(30L to listOf(1L), 40L to listOf(1L, 2L))) { fixture ->
                val model = fixture.model
                val state = withTimeout(5000) { model.state.first { !it.isLoading } }
                state.library.values.flatten().distinctBy { it.libraryAnime.id }.forEach(model::toggleSelection)
                model.openChangeCategoryDialog()
                val dialog = withTimeout(5000) {
                    model.state.first { it.dialog is AnimeLibraryScreenModel.Dialog.ChangeCategory }
                }.dialog as AnimeLibraryScreenModel.Dialog.ChangeCategory
                dialog.initialSelection.filterIsInstance<CheckboxState.State.Checked<Category>>()
                    .map { it.value.id } shouldBe listOf(1L)
                dialog.initialSelection.filterIsInstance<CheckboxState.TriState.Exclude<Category>>()
                    .map { it.value.id } shouldBe listOf(2L)
                dialog.anime.map { it.id }.toSet() shouldBe setOf(30L, 40L)
                fixture.sqlCalls.get() shouldBe 0
                fixture.preferences.writes.get() shouldBe 0
            }
        }

    @Test
    fun `private favorite removal persists durably while refusing combined file deletion`() = runBlocking<Unit> {
        withModel(privateMode = true, allowSql = true) { fixture ->
            val model = fixture.model
            val item = withTimeout(5000) { model.state.first { !it.isLoading } }.library.values.flatten().single()
            model.toggleSelection(item)
            model.openDeleteAnimeDialog()
            val dialog = model.state.value.dialog as AnimeLibraryScreenModel.Dialog.DeleteAnime
            dialog.anime.map { it.id } shouldBe listOf(30L)
            model.removeAnimes(dialog.anime, deleteFromLibrary = true, deleteEpisodes = true)
            model.state.value.library.values.flatten().map { it.libraryAnime.id } shouldBe listOf(30L)
            fixture.sqlCalls.get() shouldBe 0
            model.removeAnimes(dialog.anime, deleteFromLibrary = true, deleteEpisodes = false)
            withTimeout(5000) {
                while (fixture.sqlCalls.get() < 1) {
                    kotlinx.coroutines.delay(1)
                }
            }
            fixture.sqlCalls.get() shouldBe 1
            fixture.preferences.writes.get() shouldBe 0
        }
    }

    @Test
    fun `untouched private titles skip episode loading while on-demand launch and markSeen update badges`() =
        runBlocking<Unit> {
            withModel(privateMode = true) { fixture ->
                val model = fixture.model
                val item = withTimeout(5000) { model.state.first { !it.isLoading } }.library.values.flatten().single()
                item.unseenCount shouldBe 1L
                fixture.episodeReads.get() shouldBe 0

                val episode = Episode.create().copy(id = 31L, animeId = 30L, url = "/child/30")
                var staleCalls = 0
                val request = model.progressLaunch(item.libraryAnime.anime, episode) { staleCalls++ }
                (request != null) shouldBe true
                staleCalls shouldBe 0
                fixture.episodeReads.get() shouldBe 0
                PrivateProgressLaunches.cancel(requireNotNull(request))

                model.toggleSelection(item)
                model.markSeenSelection(true)
                val updated = withTimeout(5000) {
                    model.state.first { it.library.values.flatten().singleOrNull()?.unseenCount == 0L }
                }.library.values.flatten().single()
                updated.unseenCount shouldBe 0L
                (fixture.episodeReads.get() > 0) shouldBe true
                fixture.sqlCalls.get() shouldBe 0
                fixture.preferences.writes.get() shouldBe 0
            }
        }

    private data class Harness(
        val model: AnimeLibraryScreenModel,
        val cacheChanges: MutableSharedFlow<Unit>,
        val rows: MutableSharedFlow<List<LibraryAnime>>,
        val identityReads: AtomicInteger,
        val episodeReads: AtomicInteger,
        val lifetime: AtomicLong,
        val duringChangeReads: AtomicInteger,
        val sqlCalls: AtomicInteger,
        val preferences: EmittingPreferences,
        val categoryLifetimes: Map<Long, String>,
    )

    private suspend fun withModel(
        privateMode: Boolean = false,
        parentCategories: Map<Long, List<Long>> = mapOf(30L to listOf(0L)),
        expiredReads: Int = 0,
        allowSql: Boolean = false,
        action: suspend (Harness) -> Unit,
    ) {
        Dispatchers.setMain(UnconfinedTestDispatcher())
        ContentSessions.provider = null
        mockkStatic("eu.kanade.domain.sync.SecondaryRouteGateKt")
        justRun { showSecondaryRouteBlocked() }
        justRun { showIncognitoBlocked() }
        justRun { showSyncRouteBlocked() }
        justRun { showStaleViewBlocked() }
        mockkObject(SecondaryContentRows)
        mockkStatic("eu.kanade.tachiyomi.source.anime.AnimeSourceExtensionsKt")
        every { any<AnimeSource>().getNameForAnimeInfo() } returns "Public source"
        val previousInjekt = Injekt
        val holderKey = "AnimeLibraryRebuild2b14-${UUID.randomUUID()}"
        try {
            val lifetime = AtomicLong(100L)
            val duringChangeReads = AtomicInteger()
            val identityReads = AtomicInteger()
            val episodeReads = AtomicInteger()
            val remainingExpiredReads = AtomicInteger(expiredReads)
            val sqlCalls = AtomicInteger()
            val handler = mockk<AnimeDatabaseHandler>()
            coEvery { handler.await<Unit>(any(), any()) } coAnswers {
                sqlCalls.incrementAndGet()
                if (!allowSql) error("Private membership reached SQL")
            }
            Injekt = InjektScope(DefaultRegistrar())
            Injekt.addSingleton<AnimeDatabaseHandler>(handler)
            coEvery { SecondaryContentRows.current(any(), any()) } returns true
            coEvery { SecondaryContentRows.identity(any(), any(), any(), any(), any(), any()) } answers {
                val itemId = arg<Long>(4)
                SecondaryContentIdentity(
                    arg(1),
                    arg(2),
                    arg(3),
                    itemId,
                    arg(5),
                    lifetime.get(),
                    if (itemId == -1L) null else lifetime.get(),
                )
            }
            coEvery { SecondaryContentRows.identities(any(), any()) } answers {
                identityReads.incrementAndGet()
                if (remainingExpiredReads.getAndDecrement() > 0) throw SecondaryContentSnapshotExpiredException()
                if (ContentPrivacyBoundary.isChanging) duringChangeReads.incrementAndGet()
                secondArg<List<SecondaryContentIdentity>>().map {
                    it.copy(
                        editionGeneration = lifetime.get(),
                        itemGeneration = if (it.itemId == -1L) null else lifetime.get(),
                    )
                }
            }
            coEvery { SecondaryContentRows.titleChildren(any(), any()) } answers {
                val parent = secondArg<SecondaryContentIdentity>()
                listOf(
                    parent.copy(
                        itemId = parent.editionId + 1,
                        itemUrl = "/child/${parent.editionId}",
                        itemGeneration = lifetime.get(),
                    ),
                )
            }
            val categoryLifetimes = mapOf(1L to "personal-category-lifetime-1", 2L to "personal-category-lifetime-2")
            coEvery { SecondaryContentRows.categoryLifetimes(any()) } returns categoryLifetimes
            coEvery { SecondaryContentRows.childSetProofs(any(), any()) } returns
                parentCategories.keys.associateWith { "public-child-set-$it" }
            val store = EmittingPreferences()
            val parents = parentCategories.keys.associateWith { id ->
                Anime.create().copy(id = id, source = 1, url = "/parent/$id", title = "Public $id", favorite = true)
            }
            val public = parents.map { (id, parent) ->
                LibraryAnime(parent, parentCategories.getValue(id), 1, 0, 0, 0, 0, 0, 0)
            }
            val rows = MutableSharedFlow<List<LibraryAnime>>(replay = 1).apply { tryEmit(public) }
            val cacheChanges = MutableSharedFlow<Unit>(replay = 1).apply { tryEmit(Unit) }
            val getLibrary = mockk<GetLibraryAnime>()
            every { getLibrary.changes() } returns rows.map { }
            coEvery { getLibrary.await() } answers { rows.replayCache.last() }
            val categories = mockk<GetVisibleAnimeCategories>()
            val visibleCategories = listOf(
                Category(0, "", -1, 0, false),
                Category(1, "Personal", 0, 0, false, "reference-1"),
                Category(2, "Other", 1, 0, false, "reference-2"),
            )
            every { categories.subscribe() } returns flowOf(visibleCategories)
            coEvery { categories.await(any()) } answers {
                val ids = parentCategories.getValue(firstArg())
                visibleCategories.filter { it.id != 0L && it.id in ids }.map { it.copy(referenceIdentity = null) }
            }
            val privacy = mockk<GetAnimeIncognitoState>()
            every { privacy.await(any()) } returns privateMode
            every { privacy.subscribe(any()) } returns flowOf(privateMode)
            val getParent = mockk<GetAnime>()
            coEvery { getParent.await(any()) } answers { parents[firstArg<Long>()] }
            val getChildren = mockk<GetEpisodesByAnimeId>()
            coEvery { getChildren.await(any()) } answers {
                episodeReads.incrementAndGet()
                val id = firstArg<Long>()
                listOf(Episode.create().copy(id = id + 1, animeId = id, url = "/child/$id"))
            }
            val source = mockk<AnimeSource>()
            every { source.id } returns 1
            every { source.name } returns "Public source"
            every { source.lang } returns "en"
            val sources = mockk<AnimeSourceManager>()
            every { sources.isInitialized } returns MutableStateFlow(true)
            every { sources.getOrStub(any()) } returns source
            val cache = mockk<AnimeDownloadCache>()
            every { cache.changes } returns cacheChanges
            val downloads = mockk<AnimeDownloadManager>()
            every { downloads.getDownloadCount(any()) } returns 0
            val trackers = mockk<TrackerManager>()
            every { trackers.loggedInTrackersFlow() } returns flowOf(emptyList())
            val model = ScreenModelStore.getOrPut<AnimeLibraryScreenModel>(holderKey, "anime") {
                AnimeLibraryScreenModel(
                    getLibraryAnime = getLibrary,
                    getAnime = getParent,
                    getIncognitoState = privacy,
                    getCategories = categories,
                    getTracksPerAnime = mockk(),
                    getNextEpisodes = mockk(),
                    getEpisodesByAnimeId = getChildren,
                    setSeenStatus = mockk(),
                    preferences = BasePreferences(mockk(), store),
                    libraryPreferences = LibraryPreferences(store),
                    coverCache = mockk(),
                    backgroundCache = mockk(),
                    sourceManager = sources,
                    downloadManager = downloads,
                    downloadCache = cache,
                    trackerManager = trackers,
                )
            }
            action(
                Harness(
                    model,
                    cacheChanges,
                    rows,
                    identityReads,
                    episodeReads,
                    lifetime,
                    duringChangeReads,
                    sqlCalls,
                    store,
                    categoryLifetimes,
                ),
            )
        } finally {
            disposeAndJoinScreenModels(holderKey)
            unmockkObject(SecondaryContentRows)
            unmockkStatic("eu.kanade.domain.sync.SecondaryRouteGateKt")
            unmockkStatic("eu.kanade.tachiyomi.source.anime.AnimeSourceExtensionsKt")
            ContentSessions.provider = null
            Injekt = previousInjekt
            Dispatchers.resetMain()
        }
    }

    private class EmittingPreferences : PreferenceStore {
        val writes = AtomicInteger()
        private val entries = mutableMapOf<String, Preference<*>>()

        @Suppress("UNCHECKED_CAST")
        private fun <T> preference(key: String, default: T): Preference<T> = entries.getOrPut(key) {
            val backing = InMemoryPreference(key, null, default)
            val values = MutableStateFlow(default)
            object : Preference<T> by backing {
                override fun changes() = values
                override fun set(value: T) {
                    writes.incrementAndGet()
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
