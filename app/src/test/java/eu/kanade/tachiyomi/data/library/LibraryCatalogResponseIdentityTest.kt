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
import io.mockk.Runs
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.just
import io.mockk.mockk
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.yield
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.Arguments
import org.junit.jupiter.params.provider.MethodSource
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

class LibraryCatalogResponseIdentityTest {
    enum class Change {
        DIFFERENT_URL,
        SAME_URL_NEW_LIFE,
        BIND_EDITION,
        BIND_CHILD,
        LOSE_FAVORITE,
        REPLACE_CATEGORY,
        STOP_UPDATING,
        EDIT_PROGRESS,
        NO_CHANGE,
    }
    enum class Boundary { AFTER_FETCH, DURING_LIST_PREPARATION, BEFORE_METADATA_TRANSACTION }

    private val previousInjekt = Injekt
    private val previousProvider = ContentSessions.provider
    private val window = 1L to 99L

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

    @ParameterizedTest
    @MethodSource("cases")
    fun `late catalogue responses never write another life or erase newer personal state`(
        stack: Stack,
        boundary: Boundary,
        change: Change,
    ) = runBlocking<Unit> {
        Fixture(stack).use { fixture ->
            fixture.prepare(boundary, change)
            val result = when (stack) {
                Stack.MANGA -> runManga(fixture)
                Stack.ANIME -> runAnime(fixture)
            }
            if (change == Change.NO_CHANGE) {
                result shouldBe listOf("/new")
                fixture.scalar("SELECT remote_description FROM ${fixture.title}") shouldBe
                    if (boundary == Boundary.DURING_LIST_PREPARATION) null else "New metadata"
                fixture.scalar(
                    "SELECT GROUP_CONCAT(remote_url, ',') FROM (SELECT remote_url FROM ${fixture.item} ORDER BY remote_url)",
                ) shouldBe "/kept,/new"
                fixture.scalar("SELECT remote_name FROM ${fixture.item} WHERE remote_url = '/kept'") shouldBe
                    "Source 2"
                fixture.scalar("SELECT COUNT(*) FROM ${fixture.history}") shouldBe "0"
                fixture.scalar("SELECT COUNT(*) FROM ${fixture.title} WHERE state_last_update > 0") shouldBe "1"
            } else {
                result shouldBe null
                fixture.snapshot() shouldBe fixture.beforeCommit
            }
            fixture.scalar("SELECT COUNT(*) FROM sync_event") shouldBe "0"
            fixture.scalar("SELECT COUNT(*) FROM sync_outbox") shouldBe "0"
        }
    }

    companion object {
        @JvmStatic
        fun cases(): List<Arguments> = Stack.entries.flatMap { stack ->
            Boundary.entries.flatMap { boundary ->
                Change.entries.filter {
                    it !in setOf(Change.EDIT_PROGRESS, Change.BIND_CHILD) ||
                        boundary == Boundary.DURING_LIST_PREPARATION
                }
                    .map { Arguments.of(stack, boundary, it) }
            }
        }
    }

    private suspend fun runManga(f: Fixture): List<String>? {
        val handler = requireNotNull(f.mangaHandler)
        val entries = MangaRepositoryImpl(handler)
        val items = ChapterRepositoryImpl(handler)
        val getItems = GetChaptersByMangaId(items)
        val insertedId = checkNotNull(
            entries.insertManga(
                Manga.create().copy(
                    source = 8,
                    url = "/original",
                    title = "Fixture",
                    favorite = true,
                    initialized = true,
                ),
            ),
        )
        val edition = entries.getMangaById(insertedId)
        items.addAllChapters(
            listOf(
                Chapter.create().copy(
                    mangaId = edition.id,
                    url = "/retire",
                    name = "Old 1",
                    chapterNumber = 1.0,
                    read = true,
                    lastPageRead = 7,
                    bookmark = true,
                ),
                Chapter.create().copy(mangaId = edition.id, url = "/kept", name = "Old 2", chapterNumber = 2.0),
            ),
        )
        f.addHistory()
        f.addCategory()
        val update = UpdateManga(entries, MangaFetchInterval(getItems))
        val downloads = mockk<MangaDownloadManager> {
            every { isChapterDownloaded(any(), any(), any(), any(), any()) } returns true
            coEvery { renameChapter(any(), any(), any(), any()) } just Runs
        }
        val catalog = SyncChaptersWithSource(
            downloads,
            mockk<MangaDownloadProvider> { every { isChapterDirNameChanged(any(), any()) } returns true },
            items,
            ShouldUpdateDbChapter(),
            update,
            getItems,
            GetExcludedScanlators(handler),
            f.preferences,
        )
        val remote = SMangaUpdate(
            SManga.create().apply { description = "New metadata" },
            listOf(
                SChapter.create().apply {
                    url = "/kept"
                    name = "Source 2"
                    chapter_number = 2f
                },
                SChapter.create().apply {
                    url = "/new"
                    name = "Source 3"
                    chapter_number = 3f
                },
            ),
        )
        val source = mockk<HttpSource> {
            every { id } returns 8
            coEvery { getMangaUpdate(any(), any(), any(), true) } coAnswers {
                yield()
                f.afterFetch()
                remote
            }
            every { prepareNewChapter(any(), any()) } answers { f.prepareItem() }
        }
        f.installRequest<SMangaUpdate>()
        Injekt.addSingleton(update)
        Injekt.addSingleton(catalog)
        Injekt.addSingleton(getItems)
        Injekt.addSingleton(GetManga(entries))
        Injekt.addSingleton(mockk<MangaCoverCache>())
        Injekt.addSingleton(mockk<MangaSourceManager> { every { getOrStub(8) } returns source })
        val result = callUpdate(MangaLibraryUpdateJob(mockk<Context>(), f.parameters), "updateManga", edition)
        coVerify(exactly = if (f.change == Change.NO_CHANGE) 1 else 0) {
            downloads.renameChapter(any(), any(), any(), any())
        }
        @Suppress("UNCHECKED_CAST")
        return ((result as Pair<*, *>?)?.second as CatalogRefreshResult<Chapter>?)?.items?.map { it.url }
    }

    private suspend fun runAnime(f: Fixture): List<String>? {
        val handler = requireNotNull(f.animeHandler)
        val entries = AnimeRepositoryImpl(handler)
        val items = EpisodeRepositoryImpl(handler)
        val getItems = GetEpisodesByAnimeId(items)
        val insertedId = checkNotNull(
            entries.insertAnime(
                Anime.create().copy(
                    source = 8,
                    url = "/original",
                    title = "Fixture",
                    favorite = true,
                    initialized = true,
                ),
            ),
        )
        val edition = entries.getAnimeById(insertedId)
        items.addAllEpisodes(
            listOf(
                Episode.create().copy(
                    animeId = edition.id,
                    url = "/retire",
                    name = "Old 1",
                    episodeNumber = 1.0,
                    seen = true,
                    lastSecondSeen = 7,
                    bookmark = true,
                ),
                Episode.create().copy(animeId = edition.id, url = "/kept", name = "Old 2", episodeNumber = 2.0),
            ),
        )
        f.addHistory()
        f.addCategory()
        val update = UpdateAnime(entries, AnimeFetchInterval(getItems))
        val downloads = mockk<AnimeDownloadManager> {
            every { isEpisodeDownloaded(any(), any(), any(), any(), any()) } returns true
            coEvery { renameEpisode(any(), any(), any(), any()) } just Runs
        }
        val catalog = SyncEpisodesWithSource(
            downloads,
            mockk<AnimeDownloadProvider> { every { isEpisodeDirNameChanged(any(), any()) } returns true },
            items,
            ShouldUpdateDbEpisode(),
            update,
            getItems,
            f.preferences,
        )
        val remote = SAnimeUpdate(
            SAnime.create().apply { description = "New metadata" },
            listOf(
                SEpisode.create().apply {
                    url = "/kept"
                    name = "Source 2"
                    episode_number = 2f
                },
                SEpisode.create().apply {
                    url = "/new"
                    name = "Source 3"
                    episode_number = 3f
                },
            ),
        )
        val source = mockk<AnimeHttpSource> {
            every { id } returns 8
            coEvery { getAnimeUpdate(any(), any(), any(), true) } coAnswers {
                yield()
                f.afterFetch()
                remote
            }
            every { prepareNewEpisode(any(), any()) } answers { f.prepareItem() }
        }
        f.installRequest<SAnimeUpdate>()
        Injekt.addSingleton(update)
        Injekt.addSingleton(catalog)
        Injekt.addSingleton(getItems)
        Injekt.addSingleton(GetAnime(entries))
        Injekt.addSingleton(mockk<AnimeCoverCache>())
        Injekt.addSingleton(mockk<AnimeBackgroundCache>())
        Injekt.addSingleton(mockk<AnimeSourceManager> { every { getOrStub(8) } returns source })
        val result = callUpdate(AnimeLibraryUpdateJob(mockk<Context>(), f.parameters), "updateAnime", edition)
        coVerify(exactly = if (f.change == Change.NO_CHANGE) 1 else 0) {
            downloads.renameEpisode(any(), any(), any(), any())
        }
        @Suppress("UNCHECKED_CAST")
        return ((result as Pair<*, *>?)?.second as CatalogRefreshResult<Episode>?)?.items?.map { it.url }
    }

    private suspend fun callUpdate(worker: Any, method: String, entry: Any): Any? =
        suspendCoroutineUninterceptedOrReturn { continuation ->
            val type = worker.javaClass
            val stack = if (worker is MangaLibraryUpdateJob) Stack.MANGA else Stack.ANIME
            type.getDeclaredField("categoryReferences").apply { isAccessible = true }
                .set(worker, requireNotNull(CategoryReferenceUse.capture(stack)))
            val update = type.getDeclaredMethod(method, entry.javaClass, Pair::class.java, Continuation::class.java)
            update.isAccessible = true
            try {
                update.invoke(worker, entry, window, continuation)
            } catch (error: InvocationTargetException) {
                throw error.targetException
            }
        }

    private class Fixture(private val stack: Stack) : AutoCloseable {
        private val driver = JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY)
        var change = Change.NO_CHANGE
            private set
        private var boundary = Boundary.AFTER_FETCH
        private var beforeReady: (() -> Unit)? = null
        var beforeCommit: List<String?> = emptyList()
            private set

        val title = if (stack == Stack.MANGA) "manga" else "anime"
        val item = if (stack == Stack.MANGA) "chapter" else "episode"
        val history = if (stack == Stack.MANGA) "history" else "anime_history"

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
            AndroidMangaDatabaseHandler(db, driver, awaitReady = ::awaitReady)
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
            AndroidAnimeDatabaseHandler(db, driver, awaitReady = ::awaitReady)
        } else {
            null
        }

        val preferences = mockk<LibraryPreferences> {
            every { autoUpdateItemRestrictions().get() } returns emptySet()
            every { autoUpdateMetadata().get() } answers { boundary != Boundary.DURING_LIST_PREPARATION }
            every { mangaUpdateCategories().get() } returns emptySet()
            every { mangaUpdateCategoriesExclude().get() } returns emptySet()
            every { animeUpdateCategories().get() } returns emptySet()
            every { animeUpdateCategoriesExclude().get() } returns emptySet()
            every { markDuplicateReadChapterAsRead().get() } returns emptySet()
            every { markDuplicateSeenEpisodeAsSeen().get() } returns emptySet()
        }

        val parameters = mockk<WorkerParameters> { every { inputData } returns Data.EMPTY }

        fun prepare(at: Boundary, mutation: Change) {
            boundary = at
            change = mutation
            execute("PRAGMA foreign_keys=ON")
            mangaHandler?.let { Injekt.addSingleton<MangaDatabaseHandler>(it) }
            animeHandler?.let { Injekt.addSingleton<AnimeDatabaseHandler>(it) }
            Injekt.addSingleton(preferences)
        }

        fun addHistory() {
            when (stack) {
                Stack.MANGA -> execute(
                    "INSERT INTO history(chapter_id, last_read, time_read) SELECT id, 100, 200 FROM chapter WHERE remote_url='/retire'",
                )
                Stack.ANIME -> execute(
                    "INSERT INTO anime_history(episode_id, last_seen) SELECT id, 100 FROM episode WHERE remote_url='/retire'",
                )
            }
        }

        fun addCategory() {
            execute("INSERT INTO category(id, name, sort, flags) VALUES (11, 'Fixtures', 0, 0)")
            execute("INSERT INTO ${title}_category(${title}_id, category_id) SELECT id, 11 FROM $title")
        }

        fun <T> installRequest() {
            CategoryReferenceSafety.publishAllowed(stack, CategoryReferenceSafety.generation(stack))
            val coordinator = mockk<SourceRequestCoordinator>()
            val type = if (stack == Stack.MANGA) LibraryUpdateType.MANGA else LibraryUpdateType.ANIME
            coEvery { coordinator.withRequest<T>(type, 8, any()) } coAnswers { arg<suspend () -> T>(2)() }
            Injekt.addSingleton(coordinator)
        }

        fun afterFetch() {
            when (boundary) {
                Boundary.AFTER_FETCH -> interleave()
                Boundary.BEFORE_METADATA_TRANSACTION -> beforeReady = ::interleave
                Boundary.DURING_LIST_PREPARATION -> Unit
            }
        }

        fun prepareItem() {
            if (boundary == Boundary.DURING_LIST_PREPARATION && beforeCommit.isEmpty()) interleave()
        }

        private suspend fun awaitReady() {
            val mutation = beforeReady ?: return
            beforeReady = null
            mutation()
        }

        private fun interleave() {
            when (change) {
                Change.DIFFERENT_URL -> execute("UPDATE $title SET remote_url = '/replacement'")
                Change.SAME_URL_NEW_LIFE -> {
                    execute("CREATE TEMP TABLE old_title AS SELECT * FROM $title")
                    execute("DELETE FROM $title")
                    execute("INSERT INTO $title SELECT * FROM old_title")
                }
                Change.BIND_EDITION -> {
                    execute(
                        "INSERT INTO sync_scope_key(collection_id, data_epoch) VALUES('fixture', 'epoch') " +
                            "ON CONFLICT(collection_id, data_epoch) DO NOTHING",
                    )
                    execute(
                        "INSERT INTO sync_binding SELECT " +
                            "(SELECT id FROM sync_scope_key WHERE collection_id='fixture' AND data_epoch='epoch'), " +
                            "'edition', 'proof', id, source_id, NULL, 'hash' FROM $title",
                    )
                }
                Change.BIND_CHILD -> {
                    execute(
                        "INSERT INTO sync_scope_key(collection_id, data_epoch) VALUES('fixture', 'epoch') " +
                            "ON CONFLICT(collection_id, data_epoch) DO NOTHING",
                    )
                    execute(
                        "INSERT INTO sync_binding SELECT " +
                            "(SELECT id FROM sync_scope_key WHERE collection_id='fixture' AND data_epoch='epoch'), " +
                            "'item', 'proof', id, 8, 'parent', 'hash' " +
                            "FROM $item WHERE remote_url = '/kept'",
                    )
                }
                Change.EDIT_PROGRESS -> {
                    val progress = if (stack == Stack.MANGA) "user_last_page_read" else "user_last_second_seen"
                    execute("UPDATE $item SET $progress = 37 WHERE remote_url = '/retire'")
                }
                Change.REPLACE_CATEGORY -> {
                    execute("DELETE FROM category WHERE id = 11")
                    addCategory()
                }
                Change.STOP_UPDATING -> execute("UPDATE $title SET remote_update_strategy = 1")
                Change.LOSE_FAVORITE -> execute("UPDATE $title SET favorite = 0, date_added = 0")
                Change.NO_CHANGE -> Unit
            }
            beforeCommit = snapshot()
        }

        fun snapshot(): List<String?> {
            val progress = if (stack == Stack.MANGA) "user_last_page_read" else "user_last_second_seen"
            return listOf(
                scalar("SELECT remote_url || ':' || favorite || ':' || COALESCE(remote_description,'') FROM $title"),
                scalar("SELECT group_concat(remote_url || ':' || remote_name || ':' || user_bookmark) FROM $item"),
                scalar("SELECT COUNT(*) FROM $history"),
                scalar("SELECT $progress FROM $item WHERE remote_url = '/retire'"),
                scalar("SELECT state_last_update FROM $title"),
                scalar("SELECT state_next_update FROM $title"),
                scalar("SELECT state_fetch_interval FROM $title"),
                scalar("SELECT COUNT(*) FROM sync_binding"),
            )
        }

        fun scalar(sql: String): String? = driver.executeQuery(
            null,
            sql,
            { cursor -> QueryResult.Value(if (cursor.next().value) cursor.getString(0) else null) },
            0,
        ).value

        private fun execute(sql: String) {
            driver.execute(null, sql, 0)
        }

        override fun close() = driver.close()
    }
}
