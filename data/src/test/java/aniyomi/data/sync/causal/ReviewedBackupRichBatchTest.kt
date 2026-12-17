package aniyomi.data.sync.causal

import aniyomi.domain.sync.causal.CreateCategory
import aniyomi.domain.sync.causal.DeclareEdition
import aniyomi.domain.sync.causal.DeclareItem
import aniyomi.domain.sync.causal.EditionKey
import aniyomi.domain.sync.causal.Field
import aniyomi.domain.sync.causal.FieldRef
import aniyomi.domain.sync.causal.ImportDecision
import aniyomi.domain.sync.causal.ItemKey
import aniyomi.domain.sync.causal.Operation
import aniyomi.domain.sync.causal.PersistencePoint
import aniyomi.domain.sync.causal.ProgressCycles
import aniyomi.domain.sync.causal.RecordActivity
import aniyomi.domain.sync.causal.ReviewedBackupBatchMode
import aniyomi.domain.sync.causal.ReviewedBackupBatchStats
import aniyomi.domain.sync.causal.ReviewedEditionProjectionCodec
import aniyomi.domain.sync.causal.SetMembership
import aniyomi.domain.sync.causal.SetMemberships
import aniyomi.domain.sync.causal.Stack
import aniyomi.domain.sync.causal.StoredOperation
import aniyomi.domain.sync.causal.SyncPersistence
import aniyomi.domain.sync.causal.SyncReducer
import aniyomi.domain.sync.causal.Value
import io.kotest.matchers.shouldBe
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource

class ReviewedBackupRichBatchTest {
    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `large identity lookup includes foreign decision beyond the first SQLite parameter chunk`(
        stack: Stack,
    ) = runBlocking<Unit> {
        for (collision in listOf(false, true)) {
            SyncSqliteFixture(stack).use { fixture ->
                val repository = fixture.repository()
                repository.prepareReviewedBackupProjection(128) {} shouldBe true
                val other = fixture.seed("/title/1", "/item")
                write(repository, stack, 1, other, mutableListOf(), category = false)
                val ids = fixture.seed("/title/0", "/item")
                val edition = edition(stack, 0)
                val stats = mutableListOf<ReviewedBackupBatchStats>()
                repository.writeReviewedBackupBatch({}, edition, observer = { stats += it }) { batch ->
                    batch.author(
                        listOf(DeclareEdition(edition, "Title", "Source")) + (0 until 600).map { index ->
                            ImportDecision(
                                SOURCE,
                                if (collision && index == 550) "favorite-1" else "large-$index",
                                emptySet(),
                                FieldRef(Field.FAVORITE, edition.id),
                                Value.BooleanValue(false),
                            )
                        },
                    )
                    batch.bindEdition(edition, ids.first)
                    true
                } shouldBe true
                stats.single().mode shouldBe if (collision) {
                    ReviewedBackupBatchMode.FULL_REPLAY
                } else {
                    ReviewedBackupBatchMode.INDEXED
                }
                val full = repository.state()
                full.history.importConflicts.size shouldBe if (collision) 1 else 0
                full shouldBe SyncReducer.reduce(repository.outbox().map { it.operation })
                fixture.scalar("SELECT count(*) FROM sync_event WHERE status='pending'") shouldBe "0"
                fixture.scalar(
                    "SELECT count(*) FROM sync_review_projection_event WHERE event_status='pending'",
                ) shouldBe "0"
            }
        }
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `pending remote prefix never enters the already admitted reviewed write path`(
        stack: Stack,
    ) = runBlocking<Unit> {
        SyncSqliteFixture(stack).use { fixture ->
            val repository = fixture.repository()
            val pending = StoredOperation.create(
                Operation(
                    "collection",
                    stack,
                    "epoch",
                    "remote",
                    2,
                    "remote-two",
                    DeclareEdition(edition(stack, 1), "Waiting", "Source"),
                    mapOf("remote" to 1L),
                ),
            )
            repository.receive(pending.bytes())
            repository.prepareReviewedBackupProjection(128) {} shouldBe true
            val stats = mutableListOf<ReviewedBackupBatchStats>()
            repository.writeReviewedBackupBatch<Boolean>({}, edition(stack, 0), observer = { stats += it }) {
                error("A pending prefix must leave reviewed batching")
            } shouldBe null
            stats.single().mode shouldBe ReviewedBackupBatchMode.SKIPPED_PENDING
            repository.outbox() shouldBe emptyList()
            fixture.scalar("SELECT count(*) FROM sync_event WHERE status='applied'") shouldBe "0"
            fixture.scalar("SELECT count(*) FROM sync_event WHERE status='pending'") shouldBe "1"
        }
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `coalesced writes roll back at every durable boundary and retain exact defensive wire bytes`(
        stack: Stack,
    ) = runBlocking<Unit> {
        val points = listOf(
            PersistencePoint.EVENT,
            PersistencePoint.OUTBOX,
            PersistencePoint.SEQUENCE,
            PersistencePoint.CHECKPOINT,
            PersistencePoint.PROJECTION,
        )
        for (point in points) {
            SyncSqliteFixture(stack).use { fixture ->
                val ids = fixture.seed("/title/0", "/item")
                var fail = false
                val repository = fixture.repository(failpoint = {
                    if (fail && it == point) error("Injected write failure")
                })
                repository.prepareReviewedBackupProjection(128) {} shouldBe true
                fail = true
                runCatching {
                    write(repository, stack, 0, ids, mutableListOf(), category = false)
                }.isFailure shouldBe true
                repository.outbox() shouldBe emptyList()
                repository.checkpoints() shouldBe emptyMap()
                fixture.scalar("SELECT count(*) FROM sync_event") shouldBe "0"
                fixture.scalar("SELECT count(*) FROM sync_binding") shouldBe "0"
                fixture.scalar("SELECT count(*) FROM sync_review_projection_state") shouldBe "0"
                fixture.scalar("SELECT count(*) FROM ${fixture.historyTable}") shouldBe "0"
                fail = false
                val stats = mutableListOf<ReviewedBackupBatchStats>()
                write(repository, stack, 0, ids, stats, category = false)
                stats.single().mode shouldBe ReviewedBackupBatchMode.INDEXED
                val outbox = repository.outbox()
                outbox.map { it.operation.sequence } shouldBe (1L..5L).toList()
                repository.checkpoints() shouldBe mapOf("phone" to 5L)
                for (stored in outbox) {
                    val bytes = stored.bytes()
                    StoredOperation.create(StoredOperation.decode(bytes).operation) shouldBe stored
                    bytes[0] = 0
                    StoredOperation.decode(stored.bytes()).hash shouldBe stored.hash
                }
                val last = outbox.last()
                val changed = last.operation.context as MutableMap<String, Long>
                changed["phone"] = 99L
                last.operation.context shouldBe mapOf("phone" to 4L)
                val rows = fixture.rows(
                    "SELECT hex(event.projection_bytes), hex(queued.original_bytes) FROM sync_event AS event " +
                        "JOIN sync_outbox AS queued USING(scope_rowid, operation_id)",
                    2,
                )
                rows.size shouldBe 5
                rows.forEach { it[0] shouldBe it[1] }
                repository.state() shouldBe SyncReducer.reduce(outbox.map { it.operation })
                fixture.scalar("PRAGMA integrity_check") shouldBe "ok"
            }
        }
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `binding declaration validation still rejects sensitive identities without storing events`(
        stack: Stack,
    ) = runBlocking<Unit> {
        SyncSqliteFixture(stack).use { fixture ->
            val secretUrl = "/title?token=test-only"
            val ids = fixture.seed(secretUrl, "/item")
            val repository = fixture.repository()
            runCatching {
                repository.bindEdition(EditionKey("collection", stack, 1, secretUrl), ids.first)
            }.isFailure shouldBe true
            fixture.scalar("SELECT count(*) FROM sync_binding") shouldBe "0"
            repository.outbox() shouldBe emptyList()
        }
        SyncSqliteFixture(stack).use { fixture ->
            val secretUrl = "/item?token=test-only"
            val ids = fixture.seed("/title", secretUrl)
            val repository = fixture.repository()
            val edition = EditionKey("collection", stack, 1, "/title")
            repository.bindEdition(edition, ids.first)
            runCatching {
                repository.bindItem(ItemKey(edition.id, secretUrl), ids.second)
            }.isFailure shouldBe true
            fixture.scalar("SELECT count(*) FROM sync_binding WHERE entity_kind='item'") shouldBe "0"
            repository.outbox() shouldBe emptyList()
        }
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `native membership category provenance survives indexed title batches`(stack: Stack) = runBlocking<Unit> {
        SyncSqliteFixture(stack).use { fixture ->
            val repository = fixture.repository()
            fixture.seedCategory(1, "Reading")
            repository.bindCategory(CATEGORY, 1)
            repository.author(CreateCategory(CATEGORY, "Reading"))
            val other = edition(stack, 1)
            val otherIds = fixture.seed(other.url, "/item")
            repository.author(DeclareEdition(other, "Other", "Source"))
            repository.bindEdition(other, otherIds.first)
            val single = repository.author(SetMembership(other.id, CATEGORY, true))
            val selection = repository.author(SetMemberships(other.id, setOf(CATEGORY)))
            repository.prepareReviewedBackupProjection(128) {} shouldBe true
            val deleted = FieldRef(Field.CATEGORY_DELETED, categoryId = CATEGORY)
            val fullCategory = repository.state().organization.registers.getValue(deleted)
            fullCategory.provenance.containsAll(
                setOf(single.operation.operationId, selection.operation.operationId),
            ) shouldBe true
            repository.reviewedBackupCategories().registers.getValue(deleted) shouldBe fullCategory

            val ids = fixture.seed("/title/0", "/item")
            val stats = mutableListOf<ReviewedBackupBatchStats>()
            write(repository, stack, 0, ids, stats)
            stats.single().mode shouldBe ReviewedBackupBatchMode.INDEXED
            stats.single().replayCount shouldBe 0
            val projected = repository.reviewedBackupStates(setOf(edition(stack, 0)))
                .getValue(edition(stack, 0).id)
            projected.organization.registers.getValue(deleted) shouldBe
                repository.state().organization.registers.getValue(deleted)
            repository.state() shouldBe SyncReducer.reduce(repository.outbox().map { it.operation })
            fixture.scalar("SELECT count(*) FROM ${fixture.historyTable}") shouldBe "1"
        }
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `categories and imported history project by title and survive reopening`(stack: Stack) = runBlocking<Unit> {
        SyncSqliteFixture(stack).use { fixture ->
            val repository = fixture.repository()
            fixture.seedCategory(1, "Reading")
            repository.bindCategory(CATEGORY, 1)
            repository.author(CreateCategory(CATEGORY, "Reading"))
            repository.prepareReviewedBackupProjection(128) {} shouldBe true
            val stats = mutableListOf<ReviewedBackupBatchStats>()
            for (index in 0..2) {
                val ids = fixture.seed("/title/$index", "/item")
                write(repository, stack, index, ids, stats)
            }
            stats.map { it.mode }.toSet() shouldBe setOf(ReviewedBackupBatchMode.INDEXED)
            stats.sumOf { it.replayCount } shouldBe 0
            fixture.scalar("SELECT count(*) FROM ${fixture.historyTable}") shouldBe "3"
            fixture.scalar("SELECT count(*) FROM ${fixture.membershipTable}") shouldBe "3"
            fixture.scalar("SELECT count(*) FROM sync_review_projection_state") shouldBe "3"

            val reopened = fixture.repository()
            val full = reopened.state()
            full shouldBe SyncReducer.reduce(reopened.outbox().map { it.operation })
            for (index in 0..2) {
                val edition = edition(stack, index)
                val projection = reopened.reviewedBackupStates(setOf(edition)).getValue(edition.id)
                projection.registers shouldBe full.registers.filterKeys {
                    it.editionId == null || it.editionId == edition.id
                }
                projection.history.eligibleActivities shouldBe full.history.eligibleActivities.filterValues {
                    it.item.editionId == edition.id
                }
                projection.organization.memberships(edition.id) shouldBe setOf(CATEGORY)
                ReviewedEditionProjectionCodec.decode(
                    edition.id,
                    ReviewedEditionProjectionCodec.encode(edition.id, projection),
                ) shouldBe projection
            }
            fixture.scalar("SELECT count(*) FROM sync_review_projection_state") shouldBe "3"
            val name = FieldRef(Field.CATEGORY_NAME, categoryId = CATEGORY)
            val basis = full.organization.registers.getValue(name).provenance
            reopened.renameCategory(CATEGORY, "Reading now", basis)
            fixture.scalar("SELECT count(*) FROM sync_review_projection_state") shouldBe "0"
            reopened.reviewedBackupCategories().registers.getValue(name).value shouldBe Value.TextValue("Reading now")
            val edition = edition(stack, 0)
            reopened.reviewedBackupStates(setOf(edition)).getValue(edition.id)
                .organization.registers.getValue(name).value shouldBe Value.TextValue("Reading now")
            fixture.scalar("PRAGMA integrity_check") shouldBe "ok"
            fixture.scalar("PRAGMA foreign_key_check") shouldBe null
        }
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `reused activity identity across titles falls back and removes invalid history`(
        stack: Stack,
    ) = runBlocking<Unit> {
        SyncSqliteFixture(stack).use { fixture ->
            val repository = fixture.repository()
            repository.prepareReviewedBackupProjection(128) {} shouldBe true
            val stats = mutableListOf<ReviewedBackupBatchStats>()
            for (index in 0..1) {
                val ids = fixture.seed("/title/$index", "/item")
                write(repository, stack, index, ids, stats, category = false, activity = "same-activity")
            }
            stats.map { it.mode } shouldBe listOf(
                ReviewedBackupBatchMode.INDEXED,
                ReviewedBackupBatchMode.FULL_REPLAY,
            )
            val full = repository.state()
            full.history.invalidActivities shouldBe setOf("same-activity")
            full.history.eligibleActivities shouldBe emptyMap()
            val dateColumn = if (stack == Stack.MANGA) "last_read" else "last_seen"
            fixture.scalar("SELECT count(*) FROM ${fixture.historyTable} WHERE $dateColumn > 0") shouldBe "0"
            val stored = fixture.rows("SELECT hex(projection_bytes) FROM sync_event", 1).map { row ->
                val bytes = requireNotNull(row.single()).chunked(2).map { it.toInt(16).toByte() }.toByteArray()
                StoredOperation.decode(bytes).operation
            }
            full shouldBe SyncReducer.reduce(stored)
        }
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `failed rich batch rolls back indexed histories and materialization`(stack: Stack) = runBlocking<Unit> {
        SyncSqliteFixture(stack).use { fixture ->
            val ids = fixture.seed("/title/0", "/item")
            var fail = false
            val repository = fixture.repository(failpoint = {
                if (fail && it == PersistencePoint.PROJECTION) error("Injected rich projection failure")
            })
            fixture.seedCategory(1, "Reading")
            repository.bindCategory(CATEGORY, 1)
            repository.author(CreateCategory(CATEGORY, "Reading"))
            repository.prepareReviewedBackupProjection(128) {} shouldBe true
            val before = repository.outbox()
            val checkpoint = repository.checkpoints()
            fail = true
            runCatching { write(repository, stack, 0, ids, mutableListOf()) }.isFailure shouldBe true
            repository.outbox() shouldBe before
            repository.checkpoints() shouldBe checkpoint
            fixture.scalar("SELECT count(*) FROM ${fixture.historyTable}") shouldBe "0"
            fixture.scalar("SELECT count(*) FROM ${fixture.membershipTable}") shouldBe "0"
            fixture.scalar("SELECT count(*) FROM sync_review_projection_state") shouldBe "0"
            fixture.scalar("SELECT count(*) FROM sync_review_projection_event WHERE activity_id IS NOT NULL") shouldBe
                "0"
            fail = false
            val stats = mutableListOf<ReviewedBackupBatchStats>()
            write(repository, stack, 0, ids, stats)
            stats.single().mode shouldBe ReviewedBackupBatchMode.INDEXED
            fixture.scalar("SELECT count(*) FROM ${fixture.historyTable}") shouldBe "1"
        }
    }

    private suspend fun write(
        repository: SyncPersistence,
        stack: Stack,
        index: Int,
        ids: Pair<Long, Long>,
        stats: MutableList<ReviewedBackupBatchStats>,
        category: Boolean = true,
        activity: String = "activity-$index",
    ) {
        val edition = edition(stack, index)
        val item = ItemKey(edition.id, "/item")
        val root = ProgressCycles.editionRoot("collection", stack, edition.id)
        val cycle = aniyomi.domain.sync.causal.CycleRef(root, ProgressCycles.itemRoot(root, item.id))
        repository.writeReviewedBackupBatch({}, edition, observer = { stats += it }) { batch ->
            batch.author(
                listOfNotNull(
                    DeclareEdition(edition, "Title $index", "Source"),
                    DeclareItem(item, "Item"),
                    ImportDecision(
                        SOURCE,
                        "favorite-$index",
                        emptySet(),
                        FieldRef(Field.FAVORITE, edition.id),
                        Value.BooleanValue(true),
                    ),
                    ImportDecision(
                        SOURCE,
                        "membership-$index",
                        emptySet(),
                        FieldRef(Field.MEMBERSHIP, edition.id, categoryId = CATEGORY),
                        Value.BooleanValue(true),
                    ).takeIf { category },
                    ImportDecision(
                        SOURCE,
                        "completion-$index",
                        emptySet(),
                        FieldRef(Field.COMPLETION, edition.id, item.id, cycle = cycle),
                        Value.BooleanValue(true),
                    ),
                    ImportDecision(
                        SOURCE,
                        "history-$index",
                        emptySet(),
                        activity = RecordActivity(
                            activity,
                            item,
                            cycle,
                            1_000_000L + index,
                            0,
                            emptySet(),
                            "Title",
                            "Item",
                        ),
                    ),
                ),
            )
            batch.bindEdition(edition, ids.first)
            batch.bindItem(item, ids.second)
            true
        } shouldBe true
    }

    private fun edition(stack: Stack, index: Int) = EditionKey("collection", stack, 1, "/title/$index")

    private companion object {
        val SOURCE = "a".repeat(64)
        const val CATEGORY = "00000000-0000-0000-0000-000000000001"
    }
}
