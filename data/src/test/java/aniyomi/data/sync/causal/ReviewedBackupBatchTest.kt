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
import aniyomi.domain.sync.causal.Origin
import aniyomi.domain.sync.causal.PersistencePoint
import aniyomi.domain.sync.causal.Position
import aniyomi.domain.sync.causal.ProgressCycles
import aniyomi.domain.sync.causal.RecordActivity
import aniyomi.domain.sync.causal.ReviewedBackupBatch
import aniyomi.domain.sync.causal.ReviewedBackupBatchMode
import aniyomi.domain.sync.causal.ReviewedBackupBatchStats
import aniyomi.domain.sync.causal.Stack
import aniyomi.domain.sync.causal.SyncReducer
import aniyomi.domain.sync.causal.Value
import io.kotest.matchers.shouldBe
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource

class ReviewedBackupBatchTest {
    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `title projection resumes indexing and matches replay`(stack: Stack) = runBlocking<Unit> {
        SyncSqliteFixture(stack).use { fixture ->
            val (title, item) = fixture.seed()
            val repository = fixture.repository()
            val unrelated = EditionKey("collection", stack, 1, "/unrelated")
            val unrelatedChild = ItemKey(unrelated.id, "/unrelated-child")
            repository.author(DeclareEdition(unrelated, "Other title", "Source"))
            repository.author(DeclareItem(unrelatedChild, "Other item"))
            fixture.execute("DELETE FROM sync_review_projection_event")

            repository.prepareReviewedBackupProjection(1) {} shouldBe false
            fixture.scalar("SELECT count(*) FROM sync_review_projection_event") shouldBe "1"
            val reopened = fixture.repository()
            reopened.prepareReviewedBackupProjection(1) {} shouldBe false
            reopened.prepareReviewedBackupProjection(1) {} shouldBe true

            val edition = EditionKey("collection", stack, 1, "/title")
            val itemKey = ItemKey(edition.id, "/item")
            val stats = mutableListOf<ReviewedBackupBatchStats>()
            reopened.writeReviewedBackupBatch({}, edition, observer = { stats += it }) { batch ->
                batch.state.appliedOperationIds.isEmpty() shouldBe true
                restore(batch, stack, title, item, history = false)
                if (stack == Stack.ANIME) detachSeason(batch, edition)
                true
            } shouldBe true
            stats.single().apply {
                mode shouldBe ReviewedBackupBatchMode.INDEXED
                replayCount shouldBe 0
                lastReplayEvents shouldBe 0
                operations shouldBe if (stack == Stack.ANIME) 6 else 5
            }
            fixture.scalar("SELECT count(*) FROM sync_review_projection_state") shouldBe "1"
            if (stack == Stack.ANIME) {
                fixture.scalar("SELECT projection_status FROM sync_season_projection") shouldBe "applied"
                fixture.scalar("SELECT descriptive_number FROM sync_season_projection") shouldBe "0"
            }

            reopened.writeReviewedBackupBatch({}, edition) { batch ->
                batch.state.editions.keys shouldBe setOf(edition.id)
                if (stack == Stack.ANIME) {
                    val season = FieldRef(Field.SEASON_PARENT, edition.id)
                    batch.state.organization.registers.getValue(season).value shouldBe
                        Value.SeasonParentValue(null, "0")
                }
                val cycle = batch.state.itemCycles.getValue(itemKey.id)
                val completion = FieldRef(Field.COMPLETION, edition.id, itemKey.id, cycle = cycle)
                val position = FieldRef(Field.POSITION, edition.id, itemKey.id, cycle = cycle)
                val source = "a".repeat(64)
                val reset = if (stack == Stack.ANIME) Position.Milliseconds(0) else Position.Pages(0)
                batch.author(
                    listOf(
                        ImportDecision(
                            source,
                            "unread",
                            batch.state.registers.getValue(completion).provenance,
                            completion,
                            Value.BooleanValue(false),
                        ),
                        ImportDecision(
                            source,
                            "zero",
                            batch.state.registers.getValue(position).provenance,
                            position,
                            Value.PositionValue(reset, ProgressCycles.importBranch(source, "zero")),
                        ),
                    ),
                )
                true
            } shouldBe true
            reopened.state() shouldBe SyncReducer.reduce(reopened.outbox().map { it.operation })
            fixture.scalar("SELECT ${fixture.progressColumn} FROM ${fixture.itemTable} WHERE id = $item") shouldBe "0"
            fixture.scalar("SELECT ${fixture.completionColumn} FROM ${fixture.itemTable} WHERE id = $item") shouldBe "0"
        }
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `reviewed title projects once and persists a replayable causal stream`(stack: Stack) = runBlocking<Unit> {
        SyncSqliteFixture(stack).use { fixture ->
            val (title, item) = fixture.seed()
            var projections = 0
            val repository = fixture.repository(failpoint = { if (it == PersistencePoint.PROJECTION) projections++ })

            val stats = mutableListOf<ReviewedBackupBatchStats>()
            repository.writeReviewedBackupBatch({}, observer = { stats += it }) { batch ->
                restore(batch, stack, title, item)
            } shouldBe true
            stats.single().apply {
                mode shouldBe ReviewedBackupBatchMode.FULL_REPLAY
                replayCount shouldBe 3
                lastReplayEvents shouldBe 6
                operations shouldBe 6
            }

            projections shouldBe 1
            val operations = repository.outbox().map { it.operation }
            operations.map { it.origin }.toSet() shouldBe setOf(Origin.IMPORT)
            operations.map { it.sequence } shouldBe (1L..6L).toList()
            operations.drop(1).forEach { it.context["phone"] shouldBe it.sequence - 1 }
            repository.checkpoints() shouldBe mapOf("phone" to 6L)
            repository.state() shouldBe SyncReducer.reduce(operations)
            fixture.scalar("SELECT favorite FROM ${fixture.titleTable} WHERE id = $title") shouldBe "1"
            fixture.scalar("SELECT ${fixture.progressColumn} FROM ${fixture.itemTable} WHERE id = $item") shouldBe "50"
            fixture.scalar("SELECT ${fixture.completionColumn} FROM ${fixture.itemTable} WHERE id = $item") shouldBe "1"
            fixture.scalar("SELECT count(*) FROM ${fixture.historyTable}") shouldBe "1"
        }
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `projection failure rolls back declarations outbox bindings and sequence`(stack: Stack) = runBlocking<Unit> {
        SyncSqliteFixture(stack).use { fixture ->
            val (title, item) = fixture.seed()
            var fail = true
            val repository = fixture.repository(failpoint = {
                if (fail && it == PersistencePoint.PROJECTION) error("Injected projection failure")
            })

            runCatching {
                repository.writeReviewedBackupBatch({}) { batch -> restore(batch, stack, title, item) }
            }.isFailure shouldBe true
            repository.outbox().size shouldBe 0
            repository.checkpoints().size shouldBe 0
            repository.state().appliedOperationIds.size shouldBe 0
            fixture.scalar("SELECT favorite FROM ${fixture.titleTable} WHERE id = $title") shouldBe "0"

            fail = false
            repository.writeReviewedBackupBatch({}) { batch -> restore(batch, stack, title, item) } shouldBe true
            repository.outbox().first().operation.sequence shouldBe 1L
        }
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `history barriers stay on indexed batched path without resurrecting pre-barrier history`(stack: Stack) =
        runBlocking<Unit> {
            SyncSqliteFixture(stack).use { fixture ->
                val (title, item) = fixture.seed()
                val repository = fixture.repository()
                val clear = repository.author(ClearHistory(HistoryScope()))
                repository.prepareReviewedBackupProjection(128) {} shouldBe true
                val edition = EditionKey("collection", stack, 1, "/title")
                val stats = mutableListOf<ReviewedBackupBatchStats>()
                repository.writeReviewedBackupBatch({}, edition, observer = { stats += it }) { batch ->
                    batch.state.history.barriers.keys shouldBe setOf(clear.operation.operationId)
                    restore(batch, stack, title, item, history = false)
                } shouldBe true
                stats.single().apply {
                    mode shouldBe ReviewedBackupBatchMode.INDEXED
                    replayCount shouldBe 0
                    operations shouldBe 5
                }
                fixture.scalar("SELECT favorite FROM ${fixture.titleTable} WHERE id = $title") shouldBe "1"
                fixture.scalar("SELECT ${fixture.progressColumn} FROM ${fixture.itemTable} WHERE id = $item") shouldBe
                    "50"
                fixture.scalar("SELECT count(*) FROM ${fixture.historyTable}") shouldBe "0"
            }
        }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `edition-scoped history barrier preserves post-barrier history and allows uncovered titles in indexed mode`(
        stack: Stack,
    ) = runBlocking<Unit> {
        SyncSqliteFixture(stack).use { fixture ->
            val (titleA, itemA1) = fixture.seed("/title-a", "/item-1")
            val itemA2 = if (stack == Stack.MANGA) {
                fixture.execute(
                    "INSERT INTO chapter(manga_id, remote_url, remote_name, user_read, user_bookmark, " +
                        "user_last_page_read, remote_chapter_number, remote_source_order, state_date_fetch, " +
                        "remote_date_upload) VALUES ($titleA, '/item-2', 'Item 2', 0, 0, 0, 2, 1, 0, 0)",
                )
                fixture.scalar("SELECT id FROM chapter WHERE manga_id = $titleA AND remote_url = '/item-2'")!!.toLong()
            } else {
                fixture.execute(
                    "INSERT INTO episode(anime_id, remote_url, remote_name, user_seen, user_bookmark, " +
                        "user_last_second_seen, remote_episode_number, remote_source_order, state_date_fetch, " +
                        "remote_date_upload, remote_total_seconds, user_fillermark) " +
                        "VALUES ($titleA, '/item-2', 'Item 2', 0, 0, 0, 2, 1, 0, 0, 0, 0)",
                )
                fixture.scalar("SELECT id FROM episode WHERE anime_id = $titleA AND remote_url = '/item-2'")!!.toLong()
            }
            val (titleB, itemB) = fixture.seed("/title-b", "/item-b")

            val repository = fixture.repository()
            val editionA = EditionKey("collection", stack, 1, "/title-a")
            val keyA1 = ItemKey(editionA.id, "/item-1")
            val keyA2 = ItemKey(editionA.id, "/item-2")
            val editionB = EditionKey("collection", stack, 1, "/title-b")
            val keyB = ItemKey(editionB.id, "/item-b")

            repository.author(DeclareEdition(editionA, "Title A", "Source"))
            repository.author(DeclareItem(keyA1, "Item 1"))
            repository.bindEdition(editionA, titleA)
            repository.bindItem(keyA1, itemA1)
            val clearA = repository.author(ClearHistory(HistoryScope(editionId = editionA.id)))
            val cycleA1 = repository.state().itemCycles.getValue(keyA1.id)
            repository.author(
                RecordActivity(
                    "post-barrier-a1",
                    keyA1,
                    cycleA1,
                    900L,
                    0,
                    setOf(clearA.operation.operationId),
                    "Title A",
                    "Item 1",
                ),
            )
            repository.prepareReviewedBackupProjection(128) {} shouldBe true

            // Restoring another item on editionA stays indexed and preserves itemA1's post-barrier history.
            val statsA = mutableListOf<ReviewedBackupBatchStats>()
            repository.writeReviewedBackupBatch({}, editionA, observer = { statsA += it }) { batch ->
                batch.state.history.barriers.keys shouldBe setOf(clearA.operation.operationId)
                batch.author(listOf(DeclareItem(keyA2, "Item 2")))
                batch.bindItem(keyA2, itemA2)
                val cycleA2 = batch.state.itemCycles.getValue(keyA2.id)
                batch.author(
                    listOf(
                        ImportDecision(
                            "a".repeat(64),
                            "comp-a2",
                            emptySet(),
                            FieldRef(Field.COMPLETION, editionA.id, keyA2.id, cycle = cycleA2),
                            Value.BooleanValue(true),
                        ),
                    ),
                )
                true
            } shouldBe true
            statsA.single().mode shouldBe ReviewedBackupBatchMode.INDEXED
            statsA.single().replayCount shouldBe 0
            fixture.scalar("SELECT count(*) FROM ${fixture.historyTable}") shouldBe "1"

            // Restoring uncovered editionB stays indexed and authors its history.
            val statsB = mutableListOf<ReviewedBackupBatchStats>()
            repository.writeReviewedBackupBatch({}, editionB, observer = { statsB += it }) { batch ->
                batch.state.history.barriers shouldBe emptyMap()
                batch.author(listOf(DeclareEdition(editionB, "Title B", "Source"), DeclareItem(keyB, "Item B")))
                batch.bindEdition(editionB, titleB)
                batch.bindItem(keyB, itemB)
                val cycleB = batch.state.itemCycles.getValue(keyB.id)
                batch.author(
                    listOf(
                        ImportDecision(
                            "a".repeat(64),
                            "hist-b",
                            emptySet(),
                            activity = RecordActivity(
                                "activity-b",
                                keyB,
                                cycleB,
                                500L,
                                0,
                                emptySet(),
                                "Title B",
                                "Item B",
                            ),
                        ),
                    ),
                )
                true
            } shouldBe true
            statsB.single().mode shouldBe ReviewedBackupBatchMode.INDEXED
            statsB.single().replayCount shouldBe 0
            fixture.scalar("SELECT count(*) FROM ${fixture.historyTable}") shouldBe "2"
        }
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `forced suppressed history inside batch falls back to redaction without leaking to sqlite`(stack: Stack) =
        runBlocking<Unit> {
            SyncSqliteFixture(stack).use { fixture ->
                val (title, item) = fixture.seed()
                val repository = fixture.repository()
                repository.author(ClearHistory(HistoryScope()))
                repository.prepareReviewedBackupProjection(128) {} shouldBe true
                val edition = EditionKey("collection", stack, 1, "/title")
                val stats = mutableListOf<ReviewedBackupBatchStats>()
                repository.writeReviewedBackupBatch({}, edition, observer = { stats += it }) { batch ->
                    restore(batch, stack, title, item, history = true)
                } shouldBe true
                stats.single().mode shouldBe ReviewedBackupBatchMode.FULL_REPLAY
                fixture.scalar("SELECT count(*) FROM ${fixture.historyTable}") shouldBe "0"
                fixture.scalar("SELECT count(*) FROM sync_outbox WHERE suppressed = 1") shouldBe "1"
            }
        }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `materialized projection rolls back its indexed events and local rows`(stack: Stack) = runBlocking<Unit> {
        SyncSqliteFixture(stack).use { fixture ->
            val (title, item) = fixture.seed()
            val edition = EditionKey("collection", stack, 1, "/title")
            val repository = fixture.repository(failpoint = {
                if (it == PersistencePoint.PROJECTION) error("Rollback materialized projection")
            })
            repository.prepareReviewedBackupProjection(10) {} shouldBe true
            val before = repository.reviewedBackupStates(setOf(edition)).getValue(edition.id)
            runCatching {
                repository.writeReviewedBackupBatch({}, edition) {
                    restore(it, stack, title, item, history = false)
                    if (stack == Stack.ANIME) detachSeason(it, edition)
                    true
                }
            }.isFailure shouldBe true

            fixture.scalar("SELECT count(*) FROM sync_review_projection_event") shouldBe "0"
            fixture.scalar("SELECT favorite FROM ${fixture.titleTable} WHERE id = $title") shouldBe "0"
            if (stack == Stack.ANIME) {
                fixture.scalar("SELECT count(*) FROM sync_season_projection") shouldBe "0"
            }
            repository.reviewedBackupStates(setOf(edition)).getValue(edition.id) shouldBe before
            repository.outbox() shouldBe emptyList()
        }
    }

    private fun detachSeason(batch: ReviewedBackupBatch, edition: EditionKey) {
        batch.author(
            listOf(
                ImportDecision(
                    "a".repeat(64),
                    "detach",
                    emptySet(),
                    FieldRef(Field.SEASON_PARENT, edition.id),
                    Value.SeasonParentValue(null, "0"),
                ),
            ),
        )
    }

    private fun restore(
        batch: ReviewedBackupBatch,
        stack: Stack,
        titleId: Long,
        itemId: Long,
        history: Boolean = true,
    ): Boolean {
        val edition = EditionKey("collection", stack, 1L, "/title")
        val item = ItemKey(edition.id, "/item")
        batch.author(listOf(DeclareEdition(edition, "Title", "Source"), DeclareItem(item, "Item")))
        batch.bindEdition(edition, titleId)
        batch.bindItem(item, itemId)
        val cycle = batch.state.itemCycles.getValue(item.id)
        val position = if (stack == Stack.ANIME) Position.Milliseconds(50) else Position.Pages(50)
        val source = "a".repeat(64)
        batch.author(
            listOfNotNull(
                ImportDecision(
                    source,
                    "favorite",
                    emptySet(),
                    FieldRef(Field.FAVORITE, edition.id),
                    Value.BooleanValue(true),
                ),
                ImportDecision(
                    source,
                    "completion",
                    emptySet(),
                    FieldRef(Field.COMPLETION, edition.id, item.id, cycle = cycle),
                    Value.BooleanValue(true),
                ),
                ImportDecision(
                    source,
                    "position",
                    emptySet(),
                    FieldRef(Field.POSITION, edition.id, item.id, cycle = cycle),
                    Value.PositionValue(position, ProgressCycles.importBranch(source, "position")),
                ),
                ImportDecision(
                    source,
                    "history",
                    emptySet(),
                    activity = RecordActivity(
                        "reviewed-history",
                        item,
                        cycle,
                        100L,
                        0,
                        emptySet(),
                        "Title",
                        "Item",
                    ),
                ).takeIf { history },
            ),
        )
        return true
    }
}
