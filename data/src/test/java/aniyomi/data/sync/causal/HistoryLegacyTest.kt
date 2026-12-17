package aniyomi.data.sync.causal

import aniyomi.domain.sync.causal.ClearHistory
import aniyomi.domain.sync.causal.ContentSessions
import aniyomi.domain.sync.causal.EditionKey
import aniyomi.domain.sync.causal.HistoryScope
import aniyomi.domain.sync.causal.Stack
import io.kotest.matchers.shouldBe
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource
import tachiyomi.data.history.anime.AnimeHistoryRepositoryImpl
import tachiyomi.data.history.manga.MangaHistoryRepositoryImpl
import tachiyomi.domain.history.anime.interactor.RemoveAnimeHistory
import tachiyomi.domain.history.anime.interactor.UpsertAnimeHistory
import tachiyomi.domain.history.anime.model.AnimeHistoryUpdate
import tachiyomi.domain.history.manga.interactor.RemoveMangaHistory
import tachiyomi.domain.history.manga.interactor.UpsertMangaHistory
import tachiyomi.domain.history.manga.model.MangaHistoryUpdate
import java.util.Date

class HistoryLegacyTest {
    @AfterEach
    fun detach() {
        ContentSessions.provider = null
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `detached provider cannot convert persisted incorporated history into legacy deletion`(stack: Stack) =
        runBlocking<Unit> {
            ControlledPrivacyAuthority().use { authority ->
                SyncSqliteFixture(stack).use { fixture ->
                    val durable = fixture.controlledRepository(authority)
                    val keys = fixture.prepare(durable)
                    durable.author(keys.activity("must-remain-without-provider"), operationId = "bound-history")
                    durable.author(keys.advance(71), operationId = "bound-progress")
                    ContentSessions.provider = null
                    val actions: List<suspend () -> Unit> = if (stack == Stack.MANGA) {
                        val legacy = MangaHistoryRepositoryImpl(requireNotNull(fixture.mangaHandler))
                        val row = requireNotNull(legacy.getLastMangaHistory())
                        val remove = RemoveMangaHistory(legacy)
                        listOf(
                            { remove.await(row) },
                            { remove.await(row.mangaId) },
                            { remove.awaitDelete(row.mangaId) },
                            {
                                remove.awaitAll()
                                Unit
                            },
                        )
                    } else {
                        val legacy = AnimeHistoryRepositoryImpl(requireNotNull(fixture.animeHandler))
                        val row = requireNotNull(legacy.getLastAnimeHistory())
                        val remove = RemoveAnimeHistory(legacy)
                        listOf(
                            { remove.await(row) },
                            { remove.await(row.animeId) },
                            { remove.awaitDelete(row.animeId) },
                            {
                                remove.awaitAll()
                                Unit
                            },
                        )
                    }
                    for (action in actions) {
                        runCatching { action() }.isFailure shouldBe true
                        fixture.scalar("SELECT count(*) FROM ${fixture.historyTable}") shouldBe "1"
                        fixture.scalar(
                            "SELECT ${if (stack == Stack.MANGA) "last_read" else "last_seen"} " +
                                "FROM ${fixture.historyTable}",
                        ) shouldBe "12345"
                    }
                    fixture.scalar("SELECT ${fixture.progressColumn} FROM ${fixture.itemTable}") shouldBe "71"
                    durable.state().history.barriers shouldBe emptyMap()
                    durable.state().history.eligibleActivities.keys shouldBe setOf("must-remain-without-provider")
                }
            }
        }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `legacy history row id reused for another child cannot receive an older delete callback`(stack: Stack) =
        runBlocking<Unit> {
            SyncSqliteFixture(stack).use { fixture ->
                ContentSessions.provider = null
                val (_, child) = fixture.seed()
                val action: suspend () -> Unit = if (stack == Stack.MANGA) {
                    fixture.execute("INSERT INTO history(chapter_id,last_read,time_read) VALUES($child,67890,0)")
                    val legacy = MangaHistoryRepositoryImpl(requireNotNull(fixture.mangaHandler))
                    val old = requireNotNull(legacy.getLastMangaHistory())
                    val (_, replacement) = fixture.seed("/replacement-title", "/replacement-child")
                    fixture.execute("DELETE FROM history WHERE id=${old.id}")
                    fixture.execute(
                        "INSERT INTO history(id,chapter_id,last_read,time_read) " +
                            "VALUES(${old.id},$replacement,89898989,0)",
                    )
                    val remove = RemoveMangaHistory(legacy)
                    suspend { remove.await(old) }
                } else {
                    fixture.execute("INSERT INTO anime_history(episode_id,last_seen) VALUES($child,67890)")
                    val legacy = AnimeHistoryRepositoryImpl(requireNotNull(fixture.animeHandler))
                    val old = requireNotNull(legacy.getLastAnimeHistory())
                    val (_, replacement) = fixture.seed("/replacement-title", "/replacement-child")
                    fixture.execute("DELETE FROM anime_history WHERE id=${old.id}")
                    fixture.execute(
                        "INSERT INTO anime_history(id,episode_id,last_seen) VALUES(${old.id},$replacement,89898989)",
                    )
                    val remove = RemoveAnimeHistory(legacy)
                    suspend { remove.await(old) }
                }
                runCatching { action() }.isFailure shouldBe true
                fixture.scalar("SELECT count(*) FROM ${fixture.historyTable}") shouldBe "1"
                fixture.scalar(
                    "SELECT ${if (stack == Stack.MANGA) "last_read" else "last_seen"} FROM ${fixture.historyTable}",
                ) shouldBe "89898989"
                fixture.scalar("SELECT count(*) FROM sync_event") shouldBe "0"
            }
        }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `legacy upsert after clear and provider detach cannot resurrect a bound historical projection`(stack: Stack) =
        runBlocking<Unit> {
            ControlledPrivacyAuthority().use { authority ->
                SyncSqliteFixture(stack).use { fixture ->
                    val durable = fixture.controlledRepository(authority)
                    val keys = fixture.prepare(durable)
                    durable.author(keys.activity("cleared-before-detach"), operationId = "before-detach")
                    val preview = durable.previewHistoryClear(1, 1) { true }
                    durable.clearHistory(preview, "clear-before-detach") { true }
                    ContentSessions.provider = null
                    val before = fixture.rows("SELECT operation_id, original_hash FROM sync_event", 2)
                    if (stack == Stack.MANGA) {
                        UpsertMangaHistory(MangaHistoryRepositoryImpl(requireNotNull(fixture.mangaHandler))).await(
                            MangaHistoryUpdate(1, Date(987654321), 1234),
                        )
                    } else {
                        UpsertAnimeHistory(AnimeHistoryRepositoryImpl(requireNotNull(fixture.animeHandler))).await(
                            AnimeHistoryUpdate(1, Date(987654321)),
                        )
                    }
                    fixture.scalar("SELECT count(*) FROM ${fixture.historyTable}") shouldBe "0"
                    fixture.rows("SELECT operation_id, original_hash FROM sync_event", 2) shouldBe before
                    durable.state().history.eligibleActivities shouldBe emptyMap()
                }
            }
        }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `legacy unbound activity still records its original UTC without inventing durable enrollment`(stack: Stack) =
        runBlocking<Unit> {
            SyncSqliteFixture(stack).use { fixture ->
                val (_, child) = fixture.seed()
                ContentSessions.provider = null
                if (stack == Stack.MANGA) {
                    UpsertMangaHistory(MangaHistoryRepositoryImpl(requireNotNull(fixture.mangaHandler))).await(
                        MangaHistoryUpdate(child, Date(987654321), 0),
                    )
                } else {
                    UpsertAnimeHistory(AnimeHistoryRepositoryImpl(requireNotNull(fixture.animeHandler))).await(
                        AnimeHistoryUpdate(child, Date(987654321)),
                    )
                }
                fixture.scalar(
                    "SELECT ${if (stack == Stack.MANGA) "last_read" else "last_seen"} FROM ${fixture.historyTable}",
                ) shouldBe "987654321"
                fixture.scalar("SELECT count(*) FROM sync_event") shouldBe "0"
                fixture.scalar("SELECT count(*) FROM sync_scope") shouldBe "0"
            }
        }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `recreated local ids do not turn a previously incorporated source identity into legacy history`(stack: Stack) =
        runBlocking<Unit> {
            ControlledPrivacyAuthority().use { authority ->
                SyncSqliteFixture(stack).use { fixture ->
                    val durable = fixture.controlledRepository(authority)
                    val keys = fixture.prepare(durable)
                    durable.author(keys.activity("cleared-identity-before-recreate"), operationId = "old-row-history")
                    val clear = durable.previewHistoryClear(1, null) { true }
                    durable.clearHistory(clear, "clear-before-recreate") { true }
                    fixture.seed("/sentinel", "/sentinel-child")
                    fixture.execute("DELETE FROM ${fixture.titleTable} WHERE id=1")
                    val (recreatedTitle, recreatedChild) = fixture.seed()
                    (recreatedTitle > 1 && recreatedChild > 1) shouldBe true
                    ContentSessions.provider = null
                    if (stack == Stack.MANGA) {
                        val legacy = MangaHistoryRepositoryImpl(requireNotNull(fixture.mangaHandler))
                        UpsertMangaHistory(legacy).await(MangaHistoryUpdate(recreatedChild, Date(56565656), 0))
                        runCatching { RemoveMangaHistory(legacy).await(recreatedTitle) }.isFailure shouldBe true
                    } else {
                        val legacy = AnimeHistoryRepositoryImpl(requireNotNull(fixture.animeHandler))
                        UpsertAnimeHistory(legacy).await(AnimeHistoryUpdate(recreatedChild, Date(56565656)))
                        runCatching { RemoveAnimeHistory(legacy).await(recreatedTitle) }.isFailure shouldBe true
                    }
                    fixture.scalar("SELECT count(*) FROM ${fixture.historyTable}") shouldBe "0"
                    fixture.scalar(
                        "SELECT count(*) FROM sync_binding WHERE entity_kind='edition' AND local_id=$recreatedTitle",
                    ) shouldBe "0"
                    durable.state().history.eligibleActivities shouldBe emptyMap()
                }
            }
        }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `full legacy deletion requires no dormant scope event or null local binding footprint`(stack: Stack) =
        runBlocking<Unit> {
            for (footprint in listOf("scope", "event", "null-binding")) {
                ControlledPrivacyAuthority().use { authority ->
                    SyncSqliteFixture(stack).use { fixture ->
                        val (title, child) = fixture.seed()
                        if (stack == Stack.MANGA) {
                            fixture.execute(
                                "INSERT INTO history(chapter_id,last_read,time_read) VALUES($child,78787878,0)",
                            )
                        } else {
                            fixture.execute("INSERT INTO anime_history(episode_id,last_seen) VALUES($child,78787878)")
                        }
                        val durable = fixture.controlledRepository(authority)
                        when (footprint) {
                            "scope" -> fixture.execute(
                                "INSERT INTO sync_scope VALUES('dormant-collection','dormant-epoch','old-device',1)",
                            )
                            "event" -> {
                                durable.author(ClearHistory(HistoryScope()), operationId = "dormant-barrier")
                                fixture.execute("DELETE FROM sync_outbox")
                                fixture.execute("DELETE FROM sync_scope")
                            }
                            "null-binding" -> {
                                durable.bindEdition(EditionKey("collection", stack, 1, "/title"), title)
                                fixture.execute("UPDATE sync_binding SET local_id=NULL")
                            }
                        }
                        val events = fixture.scalar("SELECT count(*) FROM sync_event")
                        ContentSessions.provider = null
                        runCatching {
                            if (stack == Stack.MANGA) {
                                RemoveMangaHistory(
                                    MangaHistoryRepositoryImpl(requireNotNull(fixture.mangaHandler)),
                                ).awaitAll()
                            } else {
                                RemoveAnimeHistory(
                                    AnimeHistoryRepositoryImpl(requireNotNull(fixture.animeHandler)),
                                ).awaitAll()
                            }
                        }.isFailure shouldBe true
                        fixture.scalar("SELECT count(*) FROM ${fixture.historyTable}") shouldBe "1"
                        fixture.scalar(
                            "SELECT ${if (stack == Stack.MANGA) "last_read" else "last_seen"} " +
                                "FROM ${fixture.historyTable}",
                        ) shouldBe "78787878"
                        fixture.scalar("SELECT count(*) FROM sync_event") shouldBe events
                    }
                }
            }
        }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `unbound legacy history still clears without creating a scope or durable operation`(stack: Stack) =
        runBlocking<Unit> {
            SyncSqliteFixture(stack).use { fixture ->
                val (_, child) = fixture.seed()
                ContentSessions.provider = null
                val success = if (stack == Stack.MANGA) {
                    fixture.execute("INSERT INTO history(chapter_id,last_read,time_read) VALUES($child,45678,0)")
                    RemoveMangaHistory(MangaHistoryRepositoryImpl(requireNotNull(fixture.mangaHandler))).awaitAll()
                } else {
                    fixture.execute("INSERT INTO anime_history(episode_id,last_seen) VALUES($child,45678)")
                    RemoveAnimeHistory(AnimeHistoryRepositoryImpl(requireNotNull(fixture.animeHandler))).awaitAll()
                }
                success shouldBe true
                fixture.scalar("SELECT count(*) FROM ${fixture.historyTable}") shouldBe "0"
                fixture.scalar("SELECT count(*) FROM sync_event") shouldBe "0"
                fixture.scalar("SELECT count(*) FROM sync_scope") shouldBe "0"
                fixture.scalar("SELECT count(*) FROM sync_binding") shouldBe "0"
            }
        }
}
