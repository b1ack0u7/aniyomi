package aniyomi.data.sync.causal

import aniyomi.domain.sync.causal.AliasItem
import aniyomi.domain.sync.causal.ContentSessions
import aniyomi.domain.sync.causal.ContentSyncProvider
import aniyomi.domain.sync.causal.DeclareItem
import aniyomi.domain.sync.causal.HistoryDeletionDecision
import aniyomi.domain.sync.causal.HistoryScope
import aniyomi.domain.sync.causal.ItemKey
import aniyomi.domain.sync.causal.Stack
import io.kotest.matchers.shouldBe
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource
import tachiyomi.data.items.chapter.ChapterRepositoryImpl
import tachiyomi.data.items.episode.EpisodeRepositoryImpl
import tachiyomi.domain.history.model.HistoryEntryIdentity
import tachiyomi.domain.items.chapter.model.Chapter
import tachiyomi.domain.items.episode.model.Episode

class HistoryAliasPhysicalReuseTest {
    @AfterEach
    fun detach() {
        ContentSessions.provider = null
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `frozen logical child clear uses live alias without retargeting a reused physical id`(stack: Stack) =
        runBlocking<Unit> {
            ControlledPrivacyAuthority().use { authority ->
                SyncSqliteFixture(stack).use { fixture ->
                    val repository = fixture.controlledRepository(authority)
                    val keys = fixture.prepare(repository)
                    val title = requireNotNull(fixture.scalar("SELECT id FROM ${fixture.titleTable}")).toLong()
                    val first = requireNotNull(fixture.scalar("SELECT id FROM ${fixture.itemTable}")).toLong()
                    repository.author(keys.activity("activity-first-alias"), operationId = "record-first-alias")
                    repository.author(keys.advance(4), operationId = "progress-first-alias")
                    val second = if (stack == Stack.MANGA) {
                        ChapterRepositoryImpl(requireNotNull(fixture.mangaHandler)).addAllChapters(
                            listOf(Chapter.create().copy(mangaId = title, url = "/alias-child", name = "Item")),
                        ).single().id
                    } else {
                        EpisodeRepositoryImpl(requireNotNull(fixture.animeHandler)).addAllEpisodes(
                            listOf(Episode.create().copy(animeId = title, url = "/alias-child", name = "Item")),
                        ).single().id
                    }
                    val item = ItemKey(keys.edition.id, "/alias-child")
                    repository.bindItem(item, second)
                    repository.author(DeclareItem(item, "Item"), operationId = "declare-second-alias")
                    val aliasKeys = PrivacyKeys(stack, keys.edition, item)
                    repository.author(aliasKeys.activity("activity-second-alias"), operationId = "record-second-alias")
                    repository.author(aliasKeys.advance(7), operationId = "progress-second-alias")
                    repository.author(AliasItem(keys.item, item, "controlled-equivalence"), operationId = "known-alias")
                    val canonical = repository.state().itemAliases[item.id] ?: item.id
                    val registers = repository.state().registers
                    ContentSessions.provider = object : ContentSyncProvider {
                        override suspend fun target(stack: Stack, editionId: Long, itemId: Long) = null
                        override suspend fun organizationTarget(stack: Stack) = repository
                        override fun historyIntentOwner(stack: Stack) = "logical-alias-owner"
                    }
                    val frozen = HistoryDeletionDecision.captureObserved(
                        stack,
                        title,
                        first,
                        HistoryEntryIdentity(1, "/title", "/item"),
                    )
                    frozen.preview?.target shouldBe HistoryScope(keys.edition.id, canonical)
                    fixture.execute("DELETE FROM ${fixture.itemTable} WHERE id=$first")
                    val columns = fixture.rows("PRAGMA table_info(${fixture.itemTable})", 6)
                        .map { requireNotNull(it[1]) }
                    val selected = columns.map { column ->
                        when (column) {
                            "id" -> first.toString()
                            "remote_url" -> "'/unrelated-child'"
                            fixture.progressColumn -> "77"
                            else -> "existing.$column"
                        }
                    }
                    fixture.execute(
                        "INSERT INTO ${fixture.itemTable} (${columns.joinToString(",")}) " +
                            "SELECT ${selected.joinToString(",")} FROM ${fixture.itemTable} existing WHERE id=$second",
                    )
                    if (stack == Stack.MANGA) {
                        fixture.execute("INSERT INTO history(chapter_id,last_read,time_read) VALUES($first,12345,0)")
                    } else {
                        fixture.execute("INSERT INTO anime_history(episode_id,last_seen) VALUES($first,12345)")
                    }
                    runCatching { repository.previewHistoryClear(title, first) { true } }.isFailure shouldBe true
                    val freshIdentity = HistoryEntryIdentity(1, "/title", "/alias-child")
                    HistoryDeletionDecision.captureObserved(stack, title, second, freshIdentity).durable shouldBe true
                    HistoryDeletionDecision.captureObserved(stack, title, null, freshIdentity).durable shouldBe true
                    frozen.confirm { false } shouldBe true
                    repository.state().history.eligibleActivities shouldBe emptyMap()
                    repository.state().registers shouldBe registers
                    fixture.scalar("SELECT count(*) FROM ${fixture.itemTable}") shouldBe "2"
                    fixture.scalar("SELECT remote_url FROM ${fixture.itemTable} WHERE id=$first") shouldBe
                        "/unrelated-child"
                    fixture.scalar(
                        "SELECT ${fixture.progressColumn} FROM ${fixture.itemTable} WHERE id=$first",
                    ) shouldBe "77"
                    fixture.scalar("SELECT count(*) FROM ${fixture.historyTable}") shouldBe "1"
                    val historyChild = if (stack == Stack.MANGA) "chapter_id" else "episode_id"
                    fixture.scalar("SELECT $historyChild FROM ${fixture.historyTable}") shouldBe first.toString()
                    fixture.scalar(
                        "SELECT ${if (stack == Stack.MANGA) "last_read" else "last_seen"} FROM ${fixture.historyTable}",
                    ) shouldBe "12345"
                    val noAnchorPreview = repository.previewHistoryClear(title, second) { true }
                    fixture.execute("UPDATE ${fixture.itemTable} SET remote_url='/other-unrelated' WHERE id=$second")
                    runCatching { repository.previewHistoryClear(title, second) { true } }.isFailure shouldBe true
                    runCatching {
                        repository.clearHistory(noAnchorPreview, "no-valid-logical-anchor") { true }
                    }.isFailure shouldBe true
                    fixture.scalar(
                        "SELECT count(*) FROM sync_event WHERE operation_id='no-valid-logical-anchor'",
                    ) shouldBe "0"
                }
            }
        }
}
