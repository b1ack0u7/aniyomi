package eu.kanade.domain.sync

import aniyomi.data.sync.causal.AnimeSecondaryContentWriter
import aniyomi.data.sync.causal.MangaSecondaryContentWriter
import aniyomi.domain.sync.causal.ContentSessions
import aniyomi.domain.sync.causal.SecondaryContentIdentity
import aniyomi.domain.sync.causal.SecondaryContentMutation
import aniyomi.domain.sync.causal.Stack
import app.cash.sqldelight.driver.jdbc.sqlite.JdbcSqliteDriver
import eu.kanade.tachiyomi.animesource.model.FetchType
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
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
import tachiyomi.domain.entries.anime.model.Anime
import tachiyomi.domain.entries.manga.model.Manga
import tachiyomi.domain.items.chapter.model.Chapter
import tachiyomi.domain.items.episode.model.Episode
import tachiyomi.domain.library.anime.LibraryAnime
import tachiyomi.domain.library.manga.LibraryManga
import tachiyomi.mi.data.AnimeDatabase
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.InjektScope
import uy.kohesive.injekt.api.addSingleton
import uy.kohesive.injekt.registry.default.DefaultRegistrar
import data.Chapter as SqlChapter
import data.History as SqlHistory
import data.Manga as SqlManga
import dataanime.Anime as SqlAnime
import dataanime.Anime_history as SqlAnimeHistory

class ListPhysicalProofTest {
    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `missing lifetime metadata on an existing row is an invariant failure rather than retryable expiry`(
        stack: Stack,
    ) = runBlocking<Unit> {
        Fixture(stack).use { f ->
            f.populate()
            f.execute("DELETE FROM sync_incorporation_row WHERE entity_kind = 'item' AND local_id = ${f.child}")
            val error = assertThrows<IllegalStateException> {
                SecondaryContentRows.identity(stack, f.parent, 1, "/parent", f.child, "/child")
            }
            (error is SecondaryContentSnapshotExpiredException) shouldBe false
            error.message shouldBe "Existing item has no physical lifetime"
            f.execute("DELETE FROM sync_incorporation_row WHERE entity_kind = 'edition' AND local_id = ${f.parent}")
            val parentError = assertThrows<IllegalStateException> { f.proof() }
            (parentError is SecondaryContentSnapshotExpiredException) shouldBe false
            parentError.message shouldBe "Existing title has no physical lifetime"
        }
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `missing child revision on an existing parent is not a retry loop`(stack: Stack) = runBlocking<Unit> {
        Fixture(stack).use { f ->
            f.populate()
            f.execute("DELETE FROM sync_secondary_revision WHERE parent_id = ${f.parent}")
            val error = assertThrows<IllegalStateException> { f.proof() }
            (error is SecondaryContentSnapshotExpiredException) shouldBe false
            error.message shouldBe "Existing title has no child revision"
        }
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `many observed children share one identity transaction and retain their bindings`(stack: Stack) =
        runBlocking<Unit> {
            Fixture(stack).use { f ->
                f.populate()
                val parent = SecondaryContentIdentity(f.parent, 1, "/parent")
                val child = parent.copy(itemId = f.child, itemUrl = "/child")
                f.execute(
                    "INSERT INTO sync_scope_key(collection_id, data_epoch) VALUES('collection', 'epoch') " +
                        "ON CONFLICT(collection_id, data_epoch) DO NOTHING",
                )
                f.execute(
                    "INSERT INTO sync_binding VALUES " +
                        "((SELECT id FROM sync_scope_key WHERE collection_id='collection' AND data_epoch='epoch'), " +
                        "'item', 'item', ${f.child}, NULL, 'title', 'url')",
                )
                val before = f.observationTransactions
                val observed = SecondaryContentRows.identities(stack, listOf(parent) + List(1800) { child })
                f.observationTransactions shouldBe before + 1
                observed.size shouldBe 1801
                observed.first().itemGeneration shouldBe null
                observed.drop(1).distinct().size shouldBe 1
                observed.last().itemGeneration shouldNotBe null
                observed.last().itemBindings!!.size shouldBe 1
                SecondaryContentRows.current(stack, observed.takeLast(1)) shouldBe true
            }
        }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `batched current validates over nine hundred distinct items in one transaction and detects stale rows`(
        stack: Stack,
    ) = runBlocking<Unit> {
        Fixture(stack).use { f ->
            f.populate()
            val extraIds = f.addChildren(950)
            val candidates = extraIds.mapIndexed { index, id ->
                SecondaryContentIdentity(f.parent, 1, "/parent", id, "/batch-$index")
            }
            val observed = SecondaryContentRows.identities(stack, candidates)
            val before = f.observationTransactions
            SecondaryContentRows.current(stack, observed) shouldBe true
            f.observationTransactions shouldBe before + 1

            f.execute("UPDATE ${f.item} SET remote_url = '/mutated' WHERE id = ${extraIds.last()}")
            SecondaryContentRows.current(stack, observed) shouldBe false
            SecondaryContentRows.current(stack, observed.dropLast(1)) shouldBe true

            f.execute(
                "INSERT INTO sync_scope_key(collection_id, data_epoch) VALUES('collection', 'epoch') " +
                    "ON CONFLICT(collection_id, data_epoch) DO NOTHING",
            )
            f.execute(
                "INSERT INTO sync_binding VALUES " +
                    "((SELECT id FROM sync_scope_key WHERE collection_id='collection' AND data_epoch='epoch'), " +
                    "'item', 'item-bound', ${extraIds.first()}, NULL, 'title', 'url')",
            )
            SecondaryContentRows.current(stack, listOf(observed.first())) shouldBe false
            SecondaryContentRows.current(stack, observed.drop(1).dropLast(1)) shouldBe true
        }
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `batched update row loader fetches parents and children in one transaction`(stack: Stack) =
        runBlocking<Unit> {
            Fixture(stack).use { f ->
                f.populate()
                val extraIds = f.addChildren(10)
                val before = f.observationTransactions
                when (stack) {
                    Stack.MANGA -> {
                        val (parents, chapters) = SecondaryContentRows.mangaUpdateRows(
                            parentIds = listOf(f.parent, f.parent),
                            chapterIds = listOf(f.child) + extraIds + extraIds.first(),
                        )
                        f.observationTransactions shouldBe before + 1
                        parents.size shouldBe 1
                        parents.getValue(f.parent) shouldBe SecondaryContentRows.UpdateParent(f.parent, 1, "/parent")
                        chapters.size shouldBe 11
                        chapters.getValue(extraIds.last()).url shouldBe "/batch-9"
                    }
                    Stack.ANIME -> {
                        val (parents, episodes) = SecondaryContentRows.animeUpdateRows(
                            parentIds = listOf(f.parent, f.parent),
                            episodeIds = listOf(f.child) + extraIds + extraIds.first(),
                        )
                        f.observationTransactions shouldBe before + 1
                        parents.size shouldBe 1
                        parents.getValue(f.parent) shouldBe SecondaryContentRows.UpdateParent(f.parent, 1, "/parent")
                        episodes.size shouldBe 11
                        episodes.getValue(extraIds.last()).url shouldBe "/batch-9"
                    }
                }
            }
        }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `a child removed after the list read expires the observation and a fresh read succeeds`(stack: Stack) =
        runBlocking<Unit> {
            Fixture(stack).use { f ->
                f.populate()
                val stale = SecondaryContentIdentity(f.parent, 1, "/parent", f.child, "/child")
                f.execute("DELETE FROM ${f.item} WHERE id = ${f.child}")
                assertThrows<SecondaryContentSnapshotExpiredException> {
                    SecondaryContentRows.identities(stack, listOf(stale))
                }
                val replacement = f.addChild("/replacement")
                val current = stale.copy(itemId = replacement, itemUrl = "/replacement")
                val observed = SecondaryContentRows.identities(stack, listOf(current)).single()
                observed.itemGeneration shouldNotBe null
                SecondaryContentRows.current(stack, listOf(observed)) shouldBe true
            }
        }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `rendered public child set detects additions removals and identical row reincarnation`(stack: Stack) =
        runBlocking<Unit> {
            Fixture(stack).use { f ->
                f.populate()
                val original = f.proof()
                f.execute("CREATE TEMP TABLE preserved_child AS SELECT * FROM ${f.item} WHERE id = ${f.child}")
                f.execute("DELETE FROM ${f.item} WHERE id = ${f.child}")
                f.proof() shouldNotBe original
                f.execute("INSERT INTO ${f.item} SELECT * FROM preserved_child")
                f.proof() shouldNotBe original
                val replacement = f.proof()
                f.addChild("/second")
                f.proof() shouldNotBe replacement
                f.proof() shouldBe f.proof()
            }
        }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `legitimate public marks and metadata do not invalidate the captured child set`(
        stack: Stack,
    ) = runBlocking<Unit> {
        Fixture(stack).use { f ->
            f.populate()
            val original = f.proof()
            val completed = if (stack == Stack.MANGA) "user_read" else "user_seen"
            f.execute("UPDATE ${f.item} SET $completed = 1, user_bookmark = 1, remote_name = 'Current public metadata'")
            f.proof() shouldBe original
            f.execute("UPDATE ${f.title} SET remote_title = 'New public title', favorite = 0")
            f.proof() shouldBe original
            f.execute("UPDATE ${f.item} SET remote_url = '/changed-identity' WHERE id = ${f.child}")
            f.proof() shouldNotBe original
        }
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `category binding roundtrip changes physical proof even after owners return to their original value`(
        stack: Stack,
    ) = runBlocking<Unit> {
        Fixture(stack).use { f ->
            f.execute("INSERT INTO category(id, name, sort, flags, hidden) VALUES(50, 'Public category', 0, 0, 0)")
            val original = SecondaryContentRows.categoryLifetimes(stack).getValue(50)
            f.execute(
                "INSERT INTO sync_category_binding(collection_id, data_epoch, stable_id, local_id) VALUES('c', 'e', 'a', 50)",
            )
            SecondaryContentRows.categoryLifetimes(stack).getValue(50) shouldNotBe original
            f.execute("DELETE FROM sync_category_binding WHERE stable_id = 'a'")
            SecondaryContentRows.categoryLifetimes(stack).getValue(50) shouldNotBe original
            val detached = SecondaryContentRows.categoryLifetimes(stack).getValue(50)
            f.execute("DELETE FROM category WHERE id = 50")
            f.execute("INSERT INTO category(id, name, sort, flags, hidden) VALUES(50, 'Public category', 0, 0, 0)")
            SecondaryContentRows.categoryLifetimes(stack).getValue(50) shouldNotBe detached
        }
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `missing private favorites reload current public fields and reject identical title reincarnation`(
        stack: Stack,
    ) = runBlocking<Unit> {
        Fixture(stack).use { f ->
            f.populate()
            val identity = SecondaryContentRows.identity(stack, f.parent, 1, "/parent")
            val completion = if (stack == Stack.MANGA) "user_read" else "user_seen"
            val filler = if (stack == Stack.ANIME) ", user_fillermark = 1" else ""
            f.execute(
                "UPDATE ${f.item} SET $completion = 1, user_bookmark = 1, remote_date_upload = 70, state_date_fetch = 80$filler",
            )
            f.execute(
                "INSERT INTO category(id, name, sort, flags, hidden) VALUES(50, 'A', 5, 0, 0), (51, 'B', 1, 0, 0)",
            )
            f.execute(
                "INSERT INTO ${f.title}_category(${f.title}_id, category_id) VALUES(${f.parent}, 50), (${f.parent}, 51)",
            )
            f.execute(
                "UPDATE ${f.title} SET favorite = 0, remote_title = 'Current public title' WHERE id = ${f.parent}",
            )
            val projected = f.missing(identity).single()
            projected.name shouldBe "Current public title"
            projected.favorite shouldBe false
            projected.counts.take(3) shouldBe listOf(1L, 1L, 1L)
            projected.categories shouldBe listOf(51L, 50L)
            f.execute("UPDATE ${f.title} SET favorite = 1 WHERE id = ${f.parent}")
            projected shouldBe f.publicSummary().copy(favorite = false)
            f.execute("CREATE TEMP TABLE preserved_title AS SELECT * FROM ${f.title} WHERE id = ${f.parent}")
            f.execute("DELETE FROM ${f.title} WHERE id = ${f.parent}")
            f.execute("INSERT INTO ${f.title} SELECT * FROM preserved_title")
            f.missing(identity) shouldBe emptyList()
        }
    }

    @Test
    fun `manga missing favorite aggregates match public view with excluded scanlators`() = runBlocking<Unit> {
        Fixture(Stack.MANGA).use { f ->
            f.populate()
            val hidden = f.addChild("/excluded")
            f.execute("UPDATE chapter SET remote_date_upload = 50, state_date_fetch = 40 WHERE id = ${f.child}")
            f.execute(
                "UPDATE chapter SET remote_scanlator = 'hidden', user_read = 1, user_bookmark = 1, remote_date_upload = 999, state_date_fetch = 888 WHERE id = $hidden",
            )
            f.execute("INSERT INTO excluded_scanlator(manga_id, scanlator) VALUES(${f.parent}, 'hidden')")
            f.execute(
                "INSERT INTO history(chapter_id, last_read, time_read) VALUES(${f.child}, 1234, 0), ($hidden, 99999, 0)",
            )
            val public = f.publicSummary()
            public.counts shouldBe listOf(1L, 0L, 0L, 0L, 50L, 40L, 1234L)
            val identity = SecondaryContentRows.identity(Stack.MANGA, f.parent, 1, "/parent")
            f.execute("UPDATE manga SET favorite = 0 WHERE id = ${f.parent}")
            f.missing(identity).single() shouldBe public.copy(favorite = false)
        }
    }

    @Test
    fun `anime missing season favorite aggregates match public view including empty and nested season rows`() =
        runBlocking<Unit> {
            Fixture(Stack.ANIME).use { f ->
                f.populate()
                f.execute("UPDATE anime SET remote_fetch_type = 0 WHERE id = ${f.parent}")
                val season = f.addSeason("/season-a", FetchType.Episodes)
                f.addSeason("/empty-season", FetchType.Episodes)
                val nested = f.addSeason("/nested-season", FetchType.Seasons)
                val first = f.addEpisode(season, "/first", true, true, true, 70, 80)
                f.addEpisode(season, "/second", false, false, false, 60, 90)
                val nestedEpisode = f.addEpisode(nested, "/nested-direct", true, true, true, 55, 65)
                f.execute(
                    "UPDATE episode SET user_bookmark = 1, user_fillermark = 1, remote_date_upload = 999 WHERE id = ${f.child}",
                )
                f.execute(
                    "INSERT INTO anime_history(episode_id, last_seen) VALUES($first, 4000), ($nestedEpisode, 9000), (${f.child}, 50000)",
                )
                val public = f.publicSummary()
                public.counts shouldBe listOf(3L, 1L, 2L, 2L, 70L, 90L, 9000L)
                val identity = SecondaryContentRows.identity(Stack.ANIME, f.parent, 1, "/parent")
                f.execute("UPDATE anime SET favorite = 0 WHERE id = ${f.parent}")
                f.missing(identity).single() shouldBe public.copy(favorite = false)
            }
        }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `list native offer rejects a new physical row with the same identity`(stack: Stack) = runBlocking<Unit> {
        Fixture(stack).use { f ->
            f.populate()
            ContentSessions.provider = null
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
            val context = SecondaryContentContext(stack, scope, { true }, { flowOf(true) }, onBlocked = {})
            val freshContext = SecondaryContentContext(stack, scope, { true }, { flowOf(true) }, onBlocked = {})
            var offered: PrivateProgressLaunches.Request? = null
            try {
                val parent = SecondaryContentRows.identity(stack, f.parent, 1, "/parent")
                val child = SecondaryContentRows.identity(stack, f.parent, 1, "/parent", f.child, "/child")
                context.observe(listOf(parent, child)) shouldBe true
                val selected = context.capture(listOf(parent))!!
                val progress = context.progress(selected, parent)!!
                val item = PrivateProgressSession.Item(f.child, f.parent, "/child")
                val cycle = progress.cycle(item)
                progress.checkpoint(cycle, 17, completed = true) shouldBe true
                progress.validateSelected(item) shouldBe true
                f.execute("UPDATE ${f.item} SET remote_name = 'Current public metadata' WHERE id = ${f.child}")
                progress.validateSelected(item) shouldBe true
                val request = PrivateProgressLaunches.offer(progress, item)
                offered = request
                f.execute("CREATE TEMP TABLE native_child AS SELECT * FROM ${f.item} WHERE id = ${f.child}")
                f.execute("DELETE FROM ${f.item} WHERE id = ${f.child}")
                f.execute("INSERT INTO ${f.item} SELECT * FROM native_child")
                request.validateSelected(item) shouldBe false
                progress.isCurrent shouldBe false
                progress.project(item, 0, false) shouldBe PrivateProgressSession.Progress(0, false)
                PrivateProgressLaunches.consume(stack) shouldBe null
                val currentChild = SecondaryContentRows.identity(stack, f.parent, 1, "/parent", f.child, "/child")
                currentChild.itemGeneration shouldNotBe child.itemGeneration
                freshContext.observe(listOf(parent, currentChild)) shouldBe true
                val fresh = freshContext.capture(listOf(parent))!!
                val newProgress = freshContext.progress(fresh, parent)!!
                newProgress.validateSelected(item) shouldBe true
                newProgress.project(item, 0, false) shouldBe PrivateProgressSession.Progress(0, false)
                val newOffer = PrivateProgressLaunches.offer(newProgress, item)
                (PrivateProgressLaunches.consume(stack) === newOffer) shouldBe true
            } finally {
                offered?.let(PrivateProgressLaunches::cancel)
                context.close()
                freshContext.close()
                scope.coroutineContext[Job]!!.cancelAndJoin()
                ContentSessions.provider = null
            }
        }
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `native offer cannot adopt an item first learned after its original playlist identity was replaced`(
        stack: Stack,
    ) = runBlocking<Unit> {
        Fixture(stack).use { f ->
            f.populate()
            ContentSessions.provider = null
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
            val context = SecondaryContentContext(stack, scope, { true }, { flowOf(true) }, onBlocked = {})
            val requests = mutableListOf<PrivateProgressLaunches.Request>()
            try {
                val parent = SecondaryContentRows.identity(stack, f.parent, 1, "/parent")
                val initial = SecondaryContentRows.identity(stack, f.parent, 1, "/parent", f.child, "/child")
                context.observe(listOf(parent, initial)) shouldBe true
                val selected = context.capture(listOf(parent))!!
                val progress = context.progress(selected, parent)!!
                val first = PrivateProgressSession.Item(f.child, f.parent, "/child")
                progress.checkpoint(progress.cycle(first), 17, completed = true) shouldBe true
                val originalOffer = PrivateProgressLaunches.offer(progress, first).also { requests += it }
                val laterId = f.addChild("/postlaunch")
                val later = PrivateProgressSession.Item(laterId, f.parent, "/postlaunch")
                val originalLater = SecondaryContentRows.identity(stack, f.parent, 1, "/parent", laterId, later.url)
                progress.cycle(later)
                f.execute("CREATE TEMP TABLE later_child AS SELECT * FROM ${f.item} WHERE id = $laterId")
                f.execute("DELETE FROM ${f.item} WHERE id = $laterId")
                f.execute("INSERT INTO ${f.item} SELECT * FROM later_child")
                val replacement = SecondaryContentRows.identity(stack, f.parent, 1, "/parent", laterId, later.url)
                replacement.itemGeneration shouldNotBe originalLater.itemGeneration
                context.observeFor(selected, listOf(replacement)) shouldBe true
                progress.validateSelected(later) shouldBe true
                originalOffer.validateSelected(later) shouldBe false
                originalOffer.isCurrent shouldBe false
                progress.isCurrent shouldBe true
                progress.project(first, 0, false) shouldBe PrivateProgressSession.Progress(17, true)
                PrivateProgressLaunches.consume(stack) shouldBe null
                val fresh = PrivateProgressLaunches.offer(progress, later).also { requests += it }
                fresh.validateSelected(later) shouldBe true
                (PrivateProgressLaunches.consume(stack) === fresh) shouldBe true
            } finally {
                requests.forEach(PrivateProgressLaunches::cancel)
                context.close()
                scope.coroutineContext[Job]!!.cancelAndJoin()
                ContentSessions.provider = null
            }
        }
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `legacy membership writes keep default virtual and preserve the system category`(stack: Stack) =
        runBlocking<Unit> {
            Fixture(stack).use { f ->
                f.populate()
                f.execute("INSERT INTO category(id, name, sort, flags, hidden) VALUES(1, 'Personal category', 0, 0, 0)")
                val system = f.systemCategory()
                val categories = SecondaryContentRows.categoryLifetimes(stack)
                f.associationIds() shouldBe emptyList()
                f.publicSummary().categories shouldBe listOf(0L)
                f.writeMemberships(setOf(0L, 1L))
                f.associationIds() shouldBe listOf(1L)
                f.publicSummary().categories shouldBe listOf(1L)
                f.systemCategory() shouldBe system
                SecondaryContentRows.categoryLifetimes(stack) shouldBe categories
                f.writeMemberships(setOf(0L))
                f.associationIds() shouldBe emptyList()
                f.publicSummary().categories shouldBe listOf(0L)
                f.systemCategory() shouldBe system
                SecondaryContentRows.categoryLifetimes(stack) shouldBe categories
            }
        }

    private data class Summary(
        val id: Long,
        val name: String,
        val favorite: Boolean,
        val counts: List<Long>,
        val categories: List<Long>,
    )

    private fun LibraryManga.summary() = Summary(
        manga.id,
        manga.title,
        manga.favorite,
        listOf(totalChapters, readCount, bookmarkCount, 0L, latestUpload, chapterFetchedAt, lastRead),
        categories,
    )

    private fun LibraryAnime.summary() = Summary(
        anime.id,
        anime.title,
        anime.favorite,
        listOf(totalCount, seenCount, bookmarkCount, fillermarkCount, latestUpload, episodeFetchedAt, lastSeen),
        categories,
    )

    private inner class Fixture(private val stack: Stack) : AutoCloseable {
        private val previousInjekt = Injekt
        private val driver = JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY)
        private val manga = if (stack == Stack.MANGA) {
            Database(
                driver,
                chapterAdapter = SqlChapter.Adapter(MemoColumnAdapter),
                historyAdapter = SqlHistory.Adapter(DateColumnAdapter),
                mangaAdapter = SqlManga.Adapter(
                    StringListColumnAdapter,
                    MangaUpdateStrategyColumnAdapter,
                    MemoColumnAdapter,
                ),
            )
        } else {
            null
        }
        private val anime = if (stack == Stack.ANIME) {
            AnimeDatabase(
                driver,
                anime_historyAdapter = SqlAnimeHistory.Adapter(DateColumnAdapter),
                animeAdapter = SqlAnime.Adapter(
                    StringListColumnAdapter,
                    AnimeUpdateStrategyColumnAdapter,
                    FetchTypeColumnAdapter,
                ),
            )
        } else {
            null
        }
        private val mangaHandler = manga?.let { AndroidMangaDatabaseHandler(it, driver) }
        private val animeHandler = anime?.let { AndroidAnimeDatabaseHandler(it, driver) }
        val title = if (stack == Stack.MANGA) "manga" else "anime"
        val item = if (stack == Stack.MANGA) "chapter" else "episode"
        var observationTransactions = 0
            private set
        var parent = -1L
            private set
        var child = -1L
            private set

        init {
            if (stack == Stack.MANGA) Database.Schema.create(driver) else AnimeDatabase.Schema.create(driver)
            Injekt = InjektScope(DefaultRegistrar())
            mangaHandler?.let { handler ->
                Injekt.addSingleton<MangaDatabaseHandler>(object : MangaDatabaseHandler by handler {
                    override suspend fun <T> await(inTransaction: Boolean, block: suspend Database.() -> T): T {
                        observationTransactions++
                        return handler.await(inTransaction, block)
                    }
                })
            }
            animeHandler?.let { handler ->
                Injekt.addSingleton<AnimeDatabaseHandler>(object : AnimeDatabaseHandler by handler {
                    override suspend fun <T> await(inTransaction: Boolean, block: suspend AnimeDatabase.() -> T): T {
                        observationTransactions++
                        return handler.await(inTransaction, block)
                    }
                })
            }
        }

        suspend fun populate() {
            parent = when (stack) {
                Stack.MANGA -> MangaRepositoryImpl(requireNotNull(mangaHandler)).insertManga(
                    Manga.create().copy(source = 1, url = "/parent", title = "Public", favorite = true),
                )!!
                Stack.ANIME -> AnimeRepositoryImpl(requireNotNull(animeHandler)).insertAnime(
                    Anime.create().copy(source = 1, url = "/parent", title = "Public", favorite = true),
                )!!
            }
            child = addChild("/child")
        }

        suspend fun addChild(url: String): Long = when (stack) {
            Stack.MANGA -> ChapterRepositoryImpl(requireNotNull(mangaHandler)).addAllChapters(
                listOf(Chapter.create().copy(mangaId = parent, url = url, name = "Public child")),
            ).single().id
            Stack.ANIME -> EpisodeRepositoryImpl(requireNotNull(animeHandler)).addAllEpisodes(
                listOf(Episode.create().copy(animeId = parent, url = url, name = "Public child")),
            ).single().id
        }

        suspend fun addChildren(count: Int): List<Long> = when (stack) {
            Stack.MANGA -> ChapterRepositoryImpl(requireNotNull(mangaHandler)).addAllChapters(
                List(count) { index ->
                    Chapter.create().copy(mangaId = parent, url = "/batch-$index", name = "Public child $index")
                },
            ).map { it.id }
            Stack.ANIME -> EpisodeRepositoryImpl(requireNotNull(animeHandler)).addAllEpisodes(
                List(count) { index ->
                    Episode.create().copy(animeId = parent, url = "/batch-$index", name = "Public child $index")
                },
            ).map { it.id }
        }

        suspend fun associationIds(): List<Long> = when (stack) {
            Stack.MANGA -> requireNotNull(mangaHandler).await {
                categoryQueries.getCategoriesByMangaId(parent).executeAsList().map { it.id }.sorted()
            }
            Stack.ANIME -> requireNotNull(animeHandler).await {
                categoryQueries.getCategoriesByAnimeId(parent).executeAsList().map { it.id }.sorted()
            }
        }

        suspend fun systemCategory(): String = when (stack) {
            Stack.MANGA -> requireNotNull(mangaHandler).await {
                categoryQueries.getCategory(0).executeAsOneOrNull().toString()
            }
            Stack.ANIME -> requireNotNull(animeHandler).await {
                categoryQueries.getCategory(0).executeAsOneOrNull().toString()
            }
        }

        suspend fun writeMemberships(ids: Set<Long>) {
            val identity = SecondaryContentRows.identity(stack, parent, 1, "/parent")
            val writer = when (stack) {
                Stack.MANGA -> MangaSecondaryContentWriter(requireNotNull(mangaHandler))
                Stack.ANIME -> AnimeSecondaryContentWriter(requireNotNull(animeHandler))
            }
            writer.write(listOf(SecondaryContentMutation(identity, memberships = ids))) { true }
        }

        suspend fun publicSummary(): Summary = when (stack) {
            Stack.MANGA -> MangaRepositoryImpl(requireNotNull(mangaHandler)).getLibraryManga().single().summary()
            Stack.ANIME -> AnimeRepositoryImpl(requireNotNull(animeHandler)).getLibraryAnime().single().summary()
        }

        suspend fun missing(identity: SecondaryContentIdentity): List<Summary> = when (stack) {
            Stack.MANGA -> SecondaryContentRows.missingMangaFavorites(listOf(identity)).map { it.summary() }
            Stack.ANIME -> SecondaryContentRows.missingAnimeFavorites(listOf(identity)).map { it.summary() }
        }

        suspend fun addSeason(url: String, type: FetchType): Long = AnimeRepositoryImpl(requireNotNull(animeHandler))
            .insertAnime(
                Anime.create().copy(
                    source = 1,
                    url = url,
                    title = "Public season",
                    parentId = parent,
                    fetchType = type,
                ),
            )!!

        suspend fun addEpisode(
            parentId: Long,
            url: String,
            seen: Boolean,
            bookmark: Boolean,
            filler: Boolean,
            upload: Long,
            fetch: Long,
        ): Long = EpisodeRepositoryImpl(requireNotNull(animeHandler)).addAllEpisodes(
            listOf(
                Episode.create().copy(
                    animeId = parentId,
                    url = url,
                    name = "Public episode",
                    seen = seen,
                    bookmark = bookmark,
                    fillermark = filler,
                    dateUpload = upload,
                    dateFetch = fetch,
                ),
            ),
        ).single().id

        suspend fun proof(): String = SecondaryContentRows.childSetProofs(stack, listOf(parent)).getValue(parent)

        fun execute(sql: String) {
            driver.execute(null, sql, 0)
        }

        override fun close() {
            Injekt = previousInjekt
            driver.close()
        }
    }
}
