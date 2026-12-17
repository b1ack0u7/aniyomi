package aniyomi.data.sync.causal

import aniyomi.domain.sync.causal.ClearHistory
import aniyomi.domain.sync.causal.DeclareEdition
import aniyomi.domain.sync.causal.DeclareItem
import aniyomi.domain.sync.causal.EditionKey
import aniyomi.domain.sync.causal.Field
import aniyomi.domain.sync.causal.FieldRef
import aniyomi.domain.sync.causal.HistoryScope
import aniyomi.domain.sync.causal.ImportDecision
import aniyomi.domain.sync.causal.ItemKey
import aniyomi.domain.sync.causal.ReviewedBackupBatchMode
import aniyomi.domain.sync.causal.ReviewedBackupBatchStats
import aniyomi.domain.sync.causal.Stack
import aniyomi.domain.sync.causal.SyncReducer
import aniyomi.domain.sync.causal.Value
import io.kotest.matchers.shouldBe
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Test

class ReviewedBackupScalingTest {
    @Test
    fun `indexed title streams avoid full replay while preserving batch results`() = runBlocking<Unit> {
        for (stack in Stack.entries) {
            for (size in listOf(20, 119)) {
                for (indexed in listOf(true, false)) {
                    SyncSqliteFixture(stack).use { fixture ->
                        val localIds = (0 until size).map { index -> fixture.seed("/title/$index", "/item") }
                        val repository = fixture.repository()
                        repository.prepareReviewedBackupProjection(128) {} shouldBe true
                        val stats = mutableListOf<ReviewedBackupBatchStats>()
                        for ((index, ids) in localIds.withIndex()) {
                            val edition = EditionKey("collection", stack, 1, "/title/$index")
                            val item = ItemKey(edition.id, "/item")
                            repository.writeReviewedBackupBatch(
                                checkCurrent = {},
                                edition = edition.takeIf { indexed },
                                observer = { stats += it },
                            ) { batch ->
                                batch.author(
                                    listOf(
                                        DeclareEdition(edition, "Title $index", "Source"),
                                        DeclareItem(item, "Item"),
                                        ImportDecision(
                                            "a".repeat(64),
                                            "favorite-$index",
                                            emptySet(),
                                            FieldRef(Field.FAVORITE, edition.id),
                                            Value.BooleanValue(true),
                                        ),
                                        ImportDecision(
                                            "a".repeat(64),
                                            "bookmark-$index",
                                            emptySet(),
                                            FieldRef(Field.BOOKMARK, edition.id, item.id),
                                            Value.BooleanValue(true),
                                        ),
                                    ),
                                )
                                batch.bindEdition(edition, ids.first)
                                batch.bindItem(item, ids.second)
                                true
                            } shouldBe true
                        }
                        val expectedMode = if (indexed) {
                            ReviewedBackupBatchMode.INDEXED
                        } else {
                            ReviewedBackupBatchMode.FULL_REPLAY
                        }
                        stats.size shouldBe size
                        stats.forEach {
                            it.mode shouldBe expectedMode
                            it.replayCount shouldBe if (indexed) 0 else 2
                            it.operations shouldBe 4
                        }
                        repository.state() shouldBe SyncReducer.reduce(repository.outbox().map { it.operation })
                        fixture.scalar("PRAGMA integrity_check") shouldBe "ok"
                        fixture.scalar("PRAGMA foreign_key_check") shouldBe null
                        stats.sumOf { it.operations } shouldBe size * 4
                        stats.last().lastReplayEvents shouldBe if (indexed) 0 else size * 4
                    }
                }
            }
        }
    }

    @Test
    fun `indexed title streams stay linear after ClearHistory for 300 titles`() = runBlocking<Unit> {
        val titleCount = 300
        for (stack in Stack.entries) {
            SyncSqliteFixture(stack).use { fixture ->
                val localIds = (0 until titleCount).map { index -> fixture.seed("/cleared/$index", "/item") }
                val repository = fixture.repository()
                val clear = repository.author(ClearHistory(HistoryScope()))
                repository.prepareReviewedBackupProjection(128) {} shouldBe true
                val stats = mutableListOf<ReviewedBackupBatchStats>()
                for ((index, ids) in localIds.withIndex()) {
                    val edition = EditionKey("collection", stack, 1, "/cleared/$index")
                    val item = ItemKey(edition.id, "/item")
                    repository.writeReviewedBackupBatch(
                        checkCurrent = {},
                        edition = edition,
                        observer = { stats += it },
                    ) { batch ->
                        batch.state.history.barriers.keys shouldBe setOf(clear.operation.operationId)
                        batch.author(
                            listOf(
                                DeclareEdition(edition, "Title $index", "Source"),
                                DeclareItem(item, "Item"),
                                ImportDecision(
                                    "a".repeat(64),
                                    "favorite-$index",
                                    emptySet(),
                                    FieldRef(Field.FAVORITE, edition.id),
                                    Value.BooleanValue(true),
                                ),
                                ImportDecision(
                                    "a".repeat(64),
                                    "bookmark-$index",
                                    emptySet(),
                                    FieldRef(Field.BOOKMARK, edition.id, item.id),
                                    Value.BooleanValue(true),
                                ),
                            ),
                        )
                        batch.bindEdition(edition, ids.first)
                        batch.bindItem(item, ids.second)
                        true
                    } shouldBe true
                }
                stats.size shouldBe titleCount
                stats.forEach {
                    it.mode shouldBe ReviewedBackupBatchMode.INDEXED
                    it.replayCount shouldBe 0
                    it.operations shouldBe 4
                }
                fixture.scalar("SELECT count(*) FROM ${fixture.historyTable}") shouldBe "0"
                fixture.scalar("PRAGMA integrity_check") shouldBe "ok"
                fixture.scalar("PRAGMA foreign_key_check") shouldBe null
            }
        }
    }
}
