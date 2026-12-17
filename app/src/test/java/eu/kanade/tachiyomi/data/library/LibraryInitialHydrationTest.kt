package eu.kanade.tachiyomi.data.library

import android.content.Context
import androidx.work.Data
import androidx.work.WorkerParameters
import aniyomi.domain.sync.causal.CategoryReferenceSafety
import aniyomi.domain.sync.causal.ContentSessions
import aniyomi.domain.sync.causal.Stack
import app.cash.sqldelight.db.QueryResult
import app.cash.sqldelight.driver.jdbc.sqlite.JdbcSqliteDriver
import eu.kanade.domain.entries.anime.interactor.UpdateAnime
import eu.kanade.domain.entries.manga.interactor.GetExcludedScanlators
import eu.kanade.domain.entries.manga.interactor.UpdateManga
import eu.kanade.domain.items.chapter.interactor.SyncChaptersWithSource
import eu.kanade.domain.items.episode.interactor.SyncEpisodesWithSource
import eu.kanade.domain.sync.CatalogRefreshResult
import eu.kanade.domain.sync.CatalogUpdateRestrictions
import eu.kanade.domain.sync.CategoryReferenceUse
import eu.kanade.tachiyomi.animesource.model.SAnime
import eu.kanade.tachiyomi.animesource.model.SAnimeUpdate
import eu.kanade.tachiyomi.animesource.model.SEpisode
import eu.kanade.tachiyomi.animesource.online.AnimeHttpSource
import eu.kanade.tachiyomi.data.cache.AnimeBackgroundCache
import eu.kanade.tachiyomi.data.cache.AnimeCoverCache
import eu.kanade.tachiyomi.data.cache.MangaCoverCache
import eu.kanade.tachiyomi.data.download.anime.AnimeDownloadManager
import eu.kanade.tachiyomi.data.download.anime.AnimeDownloadProvider
import eu.kanade.tachiyomi.data.download.manga.MangaDownloadManager
import eu.kanade.tachiyomi.data.download.manga.MangaDownloadProvider
import eu.kanade.tachiyomi.data.library.anime.AnimeLibraryUpdateJob
import eu.kanade.tachiyomi.data.library.manga.MangaLibraryUpdateJob
import eu.kanade.tachiyomi.network.SourceRequestCoordinator
import eu.kanade.tachiyomi.source.model.SChapter
import eu.kanade.tachiyomi.source.model.SManga
import eu.kanade.tachiyomi.source.model.SMangaUpdate
import eu.kanade.tachiyomi.source.online.HttpSource
import io.kotest.matchers.shouldBe
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource
import tachiyomi.data.AnimeUpdateStrategyColumnAdapter
import tachiyomi.data.Database
import tachiyomi.data.DateColumnAdapter
import tachiyomi.data.FetchTypeColumnAdapter
import tachiyomi.data.MangaUpdateStrategyColumnAdapter
import tachiyomi.data.MemoColumnAdapter
import tachiyomi.data.StringListColumnAdapter
import tachiyomi.data.entries.anime.AnimeRepositoryImpl
import tachiyomi.data.entries.manga.MangaRepositoryImpl
import tachiyomi.data.handlers.anime.AndroidAnimeDatabaseHandler
import tachiyomi.data.handlers.anime.AnimeDatabaseHandler
import tachiyomi.data.handlers.manga.AndroidMangaDatabaseHandler
import tachiyomi.data.handlers.manga.MangaDatabaseHandler
import tachiyomi.data.items.chapter.ChapterRepositoryImpl
import tachiyomi.data.items.episode.EpisodeRepositoryImpl
import tachiyomi.domain.entries.anime.interactor.AnimeFetchInterval
import tachiyomi.domain.entries.anime.interactor.GetAnime
import tachiyomi.domain.entries.anime.model.Anime
import tachiyomi.domain.entries.manga.interactor.GetManga
import tachiyomi.domain.entries.manga.interactor.MangaFetchInterval
import tachiyomi.domain.entries.manga.model.Manga
import tachiyomi.domain.items.chapter.interactor.GetChaptersByMangaId
import tachiyomi.domain.items.chapter.interactor.ShouldUpdateDbChapter
import tachiyomi.domain.items.chapter.model.Chapter
import tachiyomi.domain.items.episode.interactor.GetEpisodesByAnimeId
import tachiyomi.domain.items.episode.interactor.ShouldUpdateDbEpisode
import tachiyomi.domain.items.episode.model.Episode
import tachiyomi.domain.library.service.LibraryPreferences
import tachiyomi.domain.library.service.LibraryPreferences.Companion.ENTRY_HAS_UNVIEWED
import tachiyomi.domain.library.service.LibraryPreferences.Companion.ENTRY_NON_COMPLETED
import tachiyomi.domain.library.service.LibraryPreferences.Companion.ENTRY_NON_VIEWED
import tachiyomi.domain.library.service.LibraryPreferences.Companion.ENTRY_OUTSIDE_RELEASE_PERIOD
import tachiyomi.domain.source.anime.service.AnimeSourceManager
import tachiyomi.domain.source.manga.service.MangaSourceManager
import tachiyomi.mi.data.AnimeDatabase
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.InjektScope
import uy.kohesive.injekt.api.addSingleton
import uy.kohesive.injekt.registry.default.DefaultRegistrar
import java.lang.reflect.InvocationTargetException
import kotlin.coroutines.Continuation
import kotlin.coroutines.intrinsics.suspendCoroutineUninterceptedOrReturn
import data.Chapter as SqlChapter
import data.History as SqlHistory
import data.Manga as SqlManga
import dataanime.Anime as SqlAnime
import dataanime.Anime_history as SqlAnimeHistory

class LibraryInitialHydrationTest {
    private val previousInjekt = Injekt
    private val previousProvider = ContentSessions.provider
    private val window = 1L to 99L
    private val nextReleaseWindow = 1L to (System.currentTimeMillis() + 365L * 24 * 60 * 60 * 1000)
    private val defaultRestrictions = setOf(
        ENTRY_HAS_UNVIEWED,
        ENTRY_NON_COMPLETED,
        ENTRY_NON_VIEWED,
        ENTRY_OUTSIDE_RELEASE_PERIOD,
    )

    @BeforeEach
    fun prepare() {
        Injekt = InjektScope(DefaultRegistrar())
        ContentSessions.provider = null
    }

    @AfterEach
    fun cleanup() {
        ContentSessions.provider = previousProvider
        Stack.entries.forEach(CategoryReferenceSafety::invalidate)
        Injekt = previousInjekt
    }

    @Test
    fun `uninitialized entries bypass item restrictions while initialized entries enforce them`() {
        val rules = CatalogUpdateRestrictions(defaultRestrictions, windowUpperBound = 100L)

        rules.state(
            alwaysUpdate = true,
            initialized = false,
            completed = true,
            nextUpdate = 500L,
            loadCompletion = { listOf(false) },
        ).allowed shouldBe true

        rules.state(
            alwaysUpdate = false,
            initialized = false,
            completed = false,
            nextUpdate = 0L,
            loadCompletion = { emptyList() },
        ).allowed shouldBe false

        rules.state(
            alwaysUpdate = true,
            initialized = true,
            completed = false,
            nextUpdate = 0L,
            loadCompletion = { listOf(false) },
        ).allowed shouldBe false
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `library update hydrates uninitialized stubs quietly and reports only subsequent releases`(
        stack: Stack,
    ) = runBlocking<Unit> {
        Fixture(stack, defaultRestrictions).use { fixture ->
            when (stack) {
                Stack.MANGA -> verifyManga(fixture)
                Stack.ANIME -> verifyAnime(fixture)
            }
            fixture.scalar("SELECT COUNT(*) FROM sync_event") shouldBe "0"
            fixture.scalar("SELECT COUNT(*) FROM sync_outbox") shouldBe "0"
        }
    }

    private suspend fun verifyManga(f: Fixture) {
        val handler = requireNotNull(f.mangaHandler)
        val entries = MangaRepositoryImpl(handler)
        val items = ChapterRepositoryImpl(handler)
        val getItems = GetChaptersByMangaId(items)
        val insertedId = checkNotNull(
            entries.insertManga(
                Manga.create().copy(
                    source = 8,
                    url = "/synced",
                    title = "Synced Manga",
                    favorite = true,
                    initialized = false,
                    dateAdded = 0L,
                    lastUpdate = 0L,
                ),
            ),
        )
        items.addAllChapters(
            listOf(
                Chapter.create().copy(
                    mangaId = insertedId,
                    url = "/sparse",
                    name = "Chapter 1",
                    chapterNumber = -1.0,
                    read = false,
                    lastPageRead = 4,
                    dateFetch = 0L,
                    dateUpload = 0L,
                ),
            ),
        )
        val update = UpdateManga(entries, MangaFetchInterval(getItems))
        val catalog = SyncChaptersWithSource(
            mockk<MangaDownloadManager>(relaxed = true),
            mockk<MangaDownloadProvider>(relaxed = true),
            items,
            ShouldUpdateDbChapter(),
            update,
            getItems,
            GetExcludedScanlators(handler),
            f.preferences,
        )
        val requestedDetails = mutableListOf<Boolean>()
        var remoteChapters = listOf(
            SChapter.create().apply {
                url = "/historical"
                name = "Chapter 2"
                chapter_number = 2f
                date_upload = System.currentTimeMillis()
            },
            SChapter.create().apply {
                url = "/sparse"
                name = "Chapter 1"
                chapter_number = 1f
                date_upload = System.currentTimeMillis() - 10_000L
            },
        )
        val source = mockk<HttpSource> {
            every { id } returns 8
            coEvery { getMangaUpdate(any(), any(), any(), true) } coAnswers {
                val fetchDetails = arg<Boolean>(2)
                requestedDetails += fetchDetails
                val details = if (fetchDetails) {
                    SManga.create().apply {
                        description = "Hydrated metadata"
                        thumbnail_url = "https://example.invalid/cover.jpg"
                    }
                } else {
                    arg(0)
                }
                SMangaUpdate(details, remoteChapters)
            }
            every { prepareNewChapter(any(), any()) } returns Unit
        }
        f.installRequest<SMangaUpdate>()
        Injekt.addSingleton(update)
        Injekt.addSingleton(catalog)
        Injekt.addSingleton(getItems)
        Injekt.addSingleton(GetManga(entries))
        Injekt.addSingleton(mockk<MangaCoverCache>(relaxed = true))
        Injekt.addSingleton(mockk<MangaSourceManager> { every { getOrStub(8) } returns source })

        val stub = entries.getMangaById(insertedId)
        val first = callUpdate(MangaLibraryUpdateJob(mockk<Context>(), f.parameters), "updateManga", stub)
        requestedDetails shouldBe listOf(true)
        first shouldBe emptyList()
        f.scalar("SELECT state_initialized FROM manga WHERE id = $insertedId") shouldBe "1"
        f.scalar("SELECT remote_description FROM manga WHERE id = $insertedId") shouldBe "Hydrated metadata"
        f.scalar("SELECT date_added FROM manga WHERE id = $insertedId") shouldBe "0"
        f.scalar("SELECT state_date_fetch FROM chapter WHERE remote_url = '/historical'") shouldBe "0"
        f.scalar("SELECT COUNT(*) FROM updatesView") shouldBe "0"

        // Mark existing items read so default restrictions allow the next normal Library Update.
        f.execute("UPDATE chapter SET user_read = 1 WHERE manga_id = $insertedId")
        remoteChapters = listOf(
            SChapter.create().apply {
                url = "/new-release"
                name = "Chapter 3"
                chapter_number = 3f
                date_upload = System.currentTimeMillis()
            },
        ) + remoteChapters
        val hydrated = entries.getMangaById(insertedId)
        val second = callUpdate(
            MangaLibraryUpdateJob(mockk<Context>(), f.parameters),
            "updateManga",
            hydrated,
            nextReleaseWindow,
        )
        requestedDetails shouldBe listOf(true, false)
        second shouldBe listOf("/new-release")
        f.scalar("SELECT COUNT(*) FROM updatesView") shouldBe "1"
        f.scalar("SELECT chapterName FROM updatesView") shouldBe "Chapter 3"
    }

    private suspend fun verifyAnime(f: Fixture) {
        val handler = requireNotNull(f.animeHandler)
        val entries = AnimeRepositoryImpl(handler)
        val items = EpisodeRepositoryImpl(handler)
        val getItems = GetEpisodesByAnimeId(items)
        val insertedId = checkNotNull(
            entries.insertAnime(
                Anime.create().copy(
                    source = 8,
                    url = "/synced",
                    title = "Synced Anime",
                    favorite = true,
                    initialized = false,
                    dateAdded = 0L,
                    lastUpdate = 0L,
                ),
            ),
        )
        items.addAllEpisodes(
            listOf(
                Episode.create().copy(
                    animeId = insertedId,
                    url = "/sparse",
                    name = "Episode 1",
                    episodeNumber = -1.0,
                    seen = false,
                    lastSecondSeen = 4000L,
                    dateFetch = 0L,
                    dateUpload = 0L,
                ),
            ),
        )
        val update = UpdateAnime(entries, AnimeFetchInterval(getItems))
        val catalog = SyncEpisodesWithSource(
            mockk<AnimeDownloadManager>(relaxed = true),
            mockk<AnimeDownloadProvider>(relaxed = true),
            items,
            ShouldUpdateDbEpisode(),
            update,
            getItems,
            f.preferences,
        )
        val requestedDetails = mutableListOf<Boolean>()
        var remoteEpisodes = listOf(
            SEpisode.create().apply {
                url = "/historical"
                name = "Episode 2"
                episode_number = 2f
                date_upload = System.currentTimeMillis()
            },
            SEpisode.create().apply {
                url = "/sparse"
                name = "Episode 1"
                episode_number = 1f
                date_upload = System.currentTimeMillis() - 10_000L
            },
        )
        val source = mockk<AnimeHttpSource> {
            every { id } returns 8
            coEvery { getAnimeUpdate(any(), any(), any(), true) } coAnswers {
                val fetchDetails = arg<Boolean>(2)
                requestedDetails += fetchDetails
                val details = if (fetchDetails) {
                    SAnime.create().apply {
                        description = "Hydrated metadata"
                        thumbnail_url = "https://example.invalid/cover.jpg"
                    }
                } else {
                    arg(0)
                }
                SAnimeUpdate(details, remoteEpisodes)
            }
            every { prepareNewEpisode(any(), any()) } returns Unit
        }
        f.installRequest<SAnimeUpdate>()
        Injekt.addSingleton(update)
        Injekt.addSingleton(catalog)
        Injekt.addSingleton(getItems)
        Injekt.addSingleton(GetAnime(entries))
        Injekt.addSingleton(mockk<AnimeCoverCache>(relaxed = true))
        Injekt.addSingleton(mockk<AnimeBackgroundCache>(relaxed = true))
        Injekt.addSingleton(mockk<AnimeSourceManager> { every { getOrStub(8) } returns source })

        val stub = entries.getAnimeById(insertedId)
        val first = callUpdate(AnimeLibraryUpdateJob(mockk<Context>(), f.parameters), "updateAnime", stub)
        requestedDetails shouldBe listOf(true)
        first shouldBe emptyList()
        f.scalar("SELECT state_initialized FROM anime WHERE id = $insertedId") shouldBe "1"
        f.scalar("SELECT remote_description FROM anime WHERE id = $insertedId") shouldBe "Hydrated metadata"
        f.scalar("SELECT date_added FROM anime WHERE id = $insertedId") shouldBe "0"
        f.scalar("SELECT state_date_fetch FROM episode WHERE remote_url = '/historical'") shouldBe "0"
        f.scalar("SELECT COUNT(*) FROM animeupdatesView") shouldBe "0"

        f.execute("UPDATE episode SET user_seen = 1 WHERE anime_id = $insertedId")
        remoteEpisodes = listOf(
            SEpisode.create().apply {
                url = "/new-release"
                name = "Episode 3"
                episode_number = 3f
                date_upload = System.currentTimeMillis()
            },
        ) + remoteEpisodes
        val hydrated = entries.getAnimeById(insertedId)
        val second = callUpdate(
            AnimeLibraryUpdateJob(mockk<Context>(), f.parameters),
            "updateAnime",
            hydrated,
            nextReleaseWindow,
        )
        requestedDetails shouldBe listOf(true, false)
        second shouldBe listOf("/new-release")
        f.scalar("SELECT COUNT(*) FROM animeupdatesView") shouldBe "1"
        f.scalar("SELECT episodeName FROM animeupdatesView") shouldBe "Episode 3"
    }

    private suspend fun callUpdate(
        worker: Any,
        method: String,
        entry: Any,
        fetchWindow: Pair<Long, Long> = window,
    ): List<String>? {
        val raw = suspendCoroutineUninterceptedOrReturn<Any?> { continuation ->
            val type = worker.javaClass
            val stack = if (worker is MangaLibraryUpdateJob) Stack.MANGA else Stack.ANIME
            type.getDeclaredField("categoryReferences").apply { isAccessible = true }
                .set(worker, requireNotNull(CategoryReferenceUse.capture(stack)))
            val update = type.getDeclaredMethod(method, entry.javaClass, Pair::class.java, Continuation::class.java)
            update.isAccessible = true
            try {
                update.invoke(worker, entry, fetchWindow, continuation)
            } catch (error: InvocationTargetException) {
                throw error.targetException
            }
        }
        val result = (raw as Pair<*, *>?)?.second as CatalogRefreshResult<*>? ?: return null
        return result.items.map { item ->
            when (item) {
                is Chapter -> item.url
                is Episode -> item.url
                else -> error("Unexpected catalog item: $item")
            }
        }
    }

    private class Fixture(
        private val stack: Stack,
        restrictions: Set<String>,
    ) : AutoCloseable {
        private val driver = JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY)

        val mangaHandler = if (stack == Stack.MANGA) {
            val db = Database(
                driver,
                chapterAdapter = SqlChapter.Adapter(MemoColumnAdapter),
                historyAdapter = SqlHistory.Adapter(DateColumnAdapter),
                mangaAdapter = SqlManga.Adapter(
                    StringListColumnAdapter,
                    MangaUpdateStrategyColumnAdapter,
                    MemoColumnAdapter,
                ),
            )
            Database.Schema.create(driver)
            AndroidMangaDatabaseHandler(db, driver)
        } else {
            null
        }

        val animeHandler = if (stack == Stack.ANIME) {
            val db = AnimeDatabase(
                driver,
                anime_historyAdapter = SqlAnimeHistory.Adapter(DateColumnAdapter),
                animeAdapter = SqlAnime.Adapter(
                    StringListColumnAdapter,
                    AnimeUpdateStrategyColumnAdapter,
                    FetchTypeColumnAdapter,
                ),
            )
            AnimeDatabase.Schema.create(driver)
            AndroidAnimeDatabaseHandler(db, driver)
        } else {
            null
        }

        val preferences = mockk<LibraryPreferences> {
            every { autoUpdateItemRestrictions().get() } returns restrictions
            every { autoUpdateMetadata().get() } returns false
            every { mangaUpdateCategories().get() } returns emptySet()
            every { mangaUpdateCategoriesExclude().get() } returns emptySet()
            every { animeUpdateCategories().get() } returns emptySet()
            every { animeUpdateCategoriesExclude().get() } returns emptySet()
            every { markDuplicateReadChapterAsRead().get() } returns emptySet()
            every { markDuplicateSeenEpisodeAsSeen().get() } returns emptySet()
            every { updateSeasonOnLibraryUpdate().get() } returns false
        }

        val parameters = mockk<WorkerParameters> { every { inputData } returns Data.EMPTY }

        init {
            execute("PRAGMA foreign_keys=ON")
            mangaHandler?.let { Injekt.addSingleton<MangaDatabaseHandler>(it) }
            animeHandler?.let { Injekt.addSingleton<AnimeDatabaseHandler>(it) }
            Injekt.addSingleton(preferences)
        }

        fun <T> installRequest() {
            CategoryReferenceSafety.publishAllowed(stack, CategoryReferenceSafety.generation(stack))
            val coordinator = mockk<SourceRequestCoordinator>()
            val type = if (stack == Stack.MANGA) LibraryUpdateType.MANGA else LibraryUpdateType.ANIME
            coEvery { coordinator.withRequest<T>(type, 8, any()) } coAnswers { arg<suspend () -> T>(2)() }
            Injekt.addSingleton(coordinator)
        }

        fun scalar(sql: String): String? = driver.executeQuery(
            null,
            sql,
            { cursor -> QueryResult.Value(if (cursor.next().value) cursor.getString(0) else null) },
            0,
        ).value

        fun execute(sql: String) {
            driver.execute(null, sql, 0)
        }

        override fun close() = driver.close()
    }
}
