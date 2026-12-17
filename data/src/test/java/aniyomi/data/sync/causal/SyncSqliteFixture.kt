package aniyomi.data.sync.causal

import aniyomi.domain.sync.causal.Stack
import app.cash.sqldelight.db.QueryResult
import app.cash.sqldelight.db.SqlCursor
import app.cash.sqldelight.db.SqlDriver
import app.cash.sqldelight.db.SqlPreparedStatement
import app.cash.sqldelight.driver.jdbc.sqlite.JdbcSqliteDriver
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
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
import tachiyomi.data.handlers.manga.AndroidMangaDatabaseHandler
import tachiyomi.data.items.chapter.ChapterRepositoryImpl
import tachiyomi.data.items.episode.EpisodeRepositoryImpl
import tachiyomi.domain.entries.anime.model.Anime
import tachiyomi.domain.entries.manga.model.Manga
import tachiyomi.domain.items.chapter.model.Chapter
import tachiyomi.domain.items.episode.model.Episode
import tachiyomi.mi.data.AnimeDatabase
import java.nio.file.Files
import java.nio.file.Path
import java.util.Properties
import java.util.concurrent.Executors
import data.Chapter as DbChapter
import data.History as DbHistory
import data.Manga as DbManga
import dataanime.Anime as DbAnime
import dataanime.Anime_history as DbAnimeHistory

internal class SyncSqliteFixture(
    val stack: Stack,
    val directory: Path = Files.createTempDirectory("sync-v1-sqlite"),
    create: Boolean = true,
    observeQuery: ((String) -> Unit)? = null,
    maxCursorValueBytes: Int? = null,
) : AutoCloseable {
    val driver = JdbcSqliteDriver(
        "jdbc:sqlite:${directory.resolve("${stack.name.lowercase()}.db")}",
        Properties().apply {
            setProperty("foreign_keys", "true")
            setProperty("journal_mode", "WAL")
            setProperty("synchronous", "FULL")
            setProperty("busy_timeout", "5000")
        },
    )
    private val queryDriver = if (observeQuery == null && maxCursorValueBytes == null) {
        driver
    } else {
        object : SqlDriver by driver {
            override fun <R> executeQuery(
                identifier: Int?,
                sql: String,
                mapper: (SqlCursor) -> QueryResult<R>,
                parameters: Int,
                binders: (SqlPreparedStatement.() -> Unit)?,
            ): QueryResult<R> {
                observeQuery?.invoke(sql)
                return driver.executeQuery(
                    identifier,
                    sql,
                    { cursor ->
                        val limited = maxCursorValueBytes?.let { limit ->
                            object : SqlCursor by cursor {
                                override fun getString(index: Int) = cursor.getString(index)?.also {
                                    check(it.encodeToByteArray().size <= limit) { "Cursor value too large" }
                                }
                                override fun getBytes(index: Int) = cursor.getBytes(index)?.also {
                                    check(it.size <= limit) { "Cursor value too large" }
                                }
                            }
                        } ?: cursor
                        mapper(limited)
                    },
                    parameters,
                    binders,
                )
            }
        }
    }
    val dispatcher = Executors.newSingleThreadExecutor().asCoroutineDispatcher()
    val manga = if (stack == Stack.MANGA) {
        Database(
            driver = queryDriver,
            chapterAdapter = DbChapter.Adapter(MemoColumnAdapter),
            historyAdapter = DbHistory.Adapter(DateColumnAdapter),
            mangaAdapter = DbManga.Adapter(
                StringListColumnAdapter,
                MangaUpdateStrategyColumnAdapter,
                MemoColumnAdapter,
            ),
        )
    } else {
        null
    }
    val anime = if (stack == Stack.ANIME) {
        AnimeDatabase(
            driver = queryDriver,
            animeAdapter = DbAnime.Adapter(
                StringListColumnAdapter,
                AnimeUpdateStrategyColumnAdapter,
                FetchTypeColumnAdapter,
            ),
            anime_historyAdapter = DbAnimeHistory.Adapter(DateColumnAdapter),
        )
    } else {
        null
    }
    val mangaHandler = manga?.let { AndroidMangaDatabaseHandler(it, driver, dispatcher, dispatcher) }
    val animeHandler = anime?.let { AndroidAnimeDatabaseHandler(it, driver, dispatcher, dispatcher) }
    val titleTable = if (stack == Stack.MANGA) "manga" else "anime"
    val itemTable = if (stack == Stack.MANGA) "chapter" else "episode"
    val progressColumn = if (stack == Stack.MANGA) "user_last_page_read" else "user_last_second_seen"
    val completionColumn = if (stack == Stack.MANGA) "user_read" else "user_seen"
    val historyTable = if (stack == Stack.MANGA) "history" else "anime_history"
    val membershipTable = "${titleTable}_category"
    val libraryView = if (stack == Stack.MANGA) "libraryView" else "animelibView"

    init {
        if (create) {
            if (stack == Stack.MANGA) Database.Schema.create(driver) else AnimeDatabase.Schema.create(driver)
        }
    }

    suspend fun seed(url: String = "/title", itemUrl: String = "/item", source: Long = 1): Pair<Long, Long> =
        if (stack == Stack.MANGA) {
            val handler = requireNotNull(mangaHandler)
            val title = requireNotNull(
                MangaRepositoryImpl(handler).insertManga(
                    Manga.create().copy(source = source, url = url, title = "Title", favorite = false),
                ),
            )
            val item = ChapterRepositoryImpl(handler).addAllChapters(
                listOf(Chapter.create().copy(mangaId = title, url = itemUrl, name = "Item")),
            ).single().id
            title to item
        } else {
            val handler = requireNotNull(animeHandler)
            val title = requireNotNull(
                AnimeRepositoryImpl(handler).insertAnime(
                    Anime.create().copy(source = source, url = url, title = "Title", favorite = false),
                ),
            )
            val item = EpisodeRepositoryImpl(handler).addAllEpisodes(
                listOf(Episode.create().copy(animeId = title, url = itemUrl, name = "Item")),
            ).single().id
            title to item
        }

    suspend fun scalar(sql: String): String? = withContext(dispatcher) {
        driver.executeQuery(null, sql, { cursor ->
            QueryResult.Value(if (cursor.next().value) cursor.getString(0) else null)
        }, 0).value
    }

    suspend fun rows(sql: String, columns: Int): List<List<String?>> = withContext(dispatcher) {
        driver.executeQuery(null, sql, { cursor ->
            val result = mutableListOf<List<String?>>()
            while (cursor.next().value) result += (0 until columns).map(cursor::getString)
            QueryResult.Value(result)
        }, 0).value
    }

    suspend fun seedCategory(id: Long, name: String, order: Long = 0, flags: Long = 0, hidden: Boolean = false) {
        val escaped = name.replace("'", "''")
        execute(
            "INSERT INTO category(id, name, sort, flags, hidden) " +
                "VALUES ($id, '$escaped', $order, $flags, ${if (hidden) 1 else 0})",
        )
    }

    suspend fun execute(sql: String) = withContext(dispatcher) { driver.execute(null, sql, 0).value }

    fun clearSharedCaches(scope: aniyomi.domain.sync.causal.SyncScope) {
        val handler: Any = requireNotNull(if (stack == Stack.MANGA) mangaHandler else animeHandler)
        val state = HistoryBarrierRegistry.state(handler, scope, stack)
        state.stateCache.clear()
        state.conflictSummaryCache.clear()
        state.eventDecodings.clear()
    }

    suspend fun scopeRowId(collectionId: String, dataEpoch: String): Long {
        val c = collectionId.replace("'", "''")
        val e = dataEpoch.replace("'", "''")
        execute(
            "INSERT INTO sync_scope_key(collection_id, data_epoch) VALUES ('$c', '$e') " +
                "ON CONFLICT(collection_id, data_epoch) DO NOTHING",
        )
        return requireNotNull(
            scalar("SELECT id FROM sync_scope_key WHERE collection_id = '$c' AND data_epoch = '$e'"),
        ).toLong()
    }

    suspend fun writerRowId(writerId: String): Long {
        val w = writerId.replace("'", "''")
        execute("INSERT INTO sync_writer_key(writer_id) VALUES ('$w') ON CONFLICT(writer_id) DO NOTHING")
        return requireNotNull(scalar("SELECT id FROM sync_writer_key WHERE writer_id = '$w'")).toLong()
    }

    private var connectionClosed = false

    fun closeConnection() = runBlocking {
        if (connectionClosed) return@runBlocking
        connectionClosed = true
        withContext(dispatcher) { driver.closeConnection(driver.getConnection()) }
        driver.close()
        dispatcher.close()
    }

    override fun close() {
        closeConnection()
        directory.toFile().deleteRecursively()
    }
}
