package aniyomi.data.sync.causal

import aniyomi.domain.sync.causal.ClearHistory
import aniyomi.domain.sync.causal.CycleRef
import aniyomi.domain.sync.causal.DeclareEdition
import aniyomi.domain.sync.causal.DeclareItem
import aniyomi.domain.sync.causal.EditionKey
import aniyomi.domain.sync.causal.HistoryScope
import aniyomi.domain.sync.causal.ItemKey
import aniyomi.domain.sync.causal.LocalIncorporationStatus
import aniyomi.domain.sync.causal.Operation
import aniyomi.domain.sync.causal.Payload
import aniyomi.domain.sync.causal.PersistencePoint
import aniyomi.domain.sync.causal.ProgressCycles
import aniyomi.domain.sync.causal.RecordActivity
import aniyomi.domain.sync.causal.SetCompletion
import aniyomi.domain.sync.causal.SetFavorite
import aniyomi.domain.sync.causal.Stack
import aniyomi.domain.sync.causal.StoredOperation
import aniyomi.domain.sync.causal.SyncPersistence
import aniyomi.domain.sync.causal.SyncReducer
import aniyomi.domain.sync.causal.SyncScope
import io.kotest.matchers.shouldBe
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource

class RemoteOnlyIncorporationTest {
    private fun operations(stack: Stack, items: Int = 8): List<StoredOperation> {
        val payloads = buildList<Payload> {
            repeat(2) { title ->
                val edition = EditionKey("collection", stack, 1, "/remote/$title")
                add(DeclareEdition(edition, "Remote $title", "Source"))
                repeat(items) { item ->
                    add(DeclareItem(ItemKey(edition.id, "/item/$item"), "Item $item"))
                }
                add(SetFavorite(edition.id, true))
                val item = ItemKey(edition.id, "/item/0")
                val cycle = ProgressCycles.editionRoot("collection", stack, edition.id)
                add(
                    SetCompletion(
                        edition.id,
                        item.id,
                        CycleRef(cycle, ProgressCycles.itemRoot(cycle, item.id)),
                        true,
                        true,
                    ),
                )
            }
        }
        return payloads.mapIndexed { index, payload ->
            val sequence = index.toLong() + 1
            StoredOperation.create(
                Operation(
                    "collection",
                    stack,
                    "epoch",
                    "remote",
                    sequence,
                    "remote-${stack.name.lowercase()}-$sequence",
                    payload,
                    if (sequence == 1L) emptyMap() else mapOf("remote" to sequence - 1),
                ),
            )
        }
    }

    private suspend fun SyncPersistence.index() {
        while (!prepareReviewedBackupProjection(128) {}) Unit
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `remote-only binding projects and checkpoints once per edition without authoring`(stack: Stack) =
        runBlocking<Unit> {
            SyncSqliteFixture(stack).use { fixture ->
                var projections = 0
                var checkpoints = 0
                var count = false
                val repository = fixture.repository(failpoint = {
                    if (count && it == PersistencePoint.PROJECTION) projections++
                    if (count && it == PersistencePoint.CHECKPOINT) checkpoints++
                })
                val incoming = operations(stack, items = 120)
                incoming.forEach { repository.receive(it.bytes()) }
                repository.index()
                val preview = repository.previewLocalIncorporation { true }
                preview.canRestoreAutomatically shouldBe true
                preview.entries.size shouldBe 2
                val job = repository.startLocalIncorporation(preview) { true }
                job.automaticRestore shouldBe true
                count = true
                val complete = repository.resumeLocalIncorporation(job.jobId, 32) { true }
                complete.status shouldBe LocalIncorporationStatus.COMPLETE
                complete.completed shouldBe 2
                projections shouldBe 2
                checkpoints shouldBe 2
                repository.outbox() shouldBe emptyList()
                repository.state() shouldBe SyncReducer.reduce(incoming.map { it.operation })
                fixture.scalar("SELECT count(*) FROM ${fixture.titleTable}") shouldBe "2"
                fixture.scalar("SELECT count(*) FROM ${fixture.itemTable}") shouldBe "2"
                fixture.scalar("SELECT count(*) FROM ${fixture.titleTable} WHERE favorite=1") shouldBe "2"
                fixture.scalar(
                    "SELECT count(*) FROM ${fixture.itemTable} WHERE ${fixture.completionColumn}=1",
                ) shouldBe "2"
                fixture.scalar("SELECT count(*) FROM sync_event") shouldBe incoming.size.toString()
                repository.resumeLocalIncorporation(job.jobId, 32) { true } shouldBe complete
                projections shouldBe 2
                fixture.scalar("PRAGMA integrity_check") shouldBe "ok"
                fixture.scalar("PRAGMA foreign_key_check") shouldBe null
            }
        }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `remote-only projection failure rolls back materialization bindings and job progress`(stack: Stack) =
        runBlocking<Unit> {
            SyncSqliteFixture(stack).use { fixture ->
                val repository = fixture.repository()
                operations(stack).forEach { repository.receive(it.bytes()) }
                repository.index()
                val job = repository.startLocalIncorporation(repository.previewLocalIncorporation { true }) { true }
                val failing = fixture.repository(failpoint = {
                    if (it == PersistencePoint.PROJECTION) error("projection failure")
                })
                runCatching { failing.resumeLocalIncorporation(job.jobId, 32) { true } }.isFailure shouldBe true
                fixture.scalar("SELECT count(*) FROM ${fixture.titleTable}") shouldBe "0"
                fixture.scalar("SELECT count(*) FROM ${fixture.itemTable}") shouldBe "0"
                fixture.scalar("SELECT count(*) FROM sync_binding") shouldBe "0"
                val reopened = fixture.repository()
                reopened.localIncorporationJobs().single().apply {
                    completed shouldBe 0
                    status shouldBe LocalIncorporationStatus.RUNNING
                    automaticRestore shouldBe true
                }
                reopened.resumeLocalIncorporation(job.jobId, 32) { true }.status shouldBe
                    LocalIncorporationStatus.COMPLETE
                reopened.outbox() shouldBe emptyList()
            }
        }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `expired remote context rolls back the current edition and retains the committed prefix`(stack: Stack) =
        runBlocking<Unit> {
            SyncSqliteFixture(stack).use { fixture ->
                val repository = fixture.repository()
                operations(stack).forEach { repository.receive(it.bytes()) }
                repository.index()
                val job = repository.startLocalIncorporation(repository.previewLocalIncorporation { true }) { true }
                repository.resumeLocalIncorporation(job.jobId, 1) { true }.completed shouldBe 1
                var current = true
                val interrupted = fixture.repository(failpoint = {
                    if (it == PersistencePoint.PROJECTION) current = false
                })
                runCatching { interrupted.resumeLocalIncorporation(job.jobId, 32) { current } }.isFailure shouldBe true
                fixture.scalar("SELECT count(*) FROM ${fixture.titleTable}") shouldBe "1"
                val reopened = fixture.repository()
                reopened.localIncorporationJobs().single().completed shouldBe 1
                reopened.resumeLocalIncorporation(job.jobId, 32) { true }.status shouldBe
                    LocalIncorporationStatus.COMPLETE
                reopened.outbox() shouldBe emptyList()
            }
        }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `legacy jobs default to manual and local mutations make automatic jobs stale`(stack: Stack) =
        runBlocking<Unit> {
            SyncSqliteFixture(stack).use { fixture ->
                val repository = fixture.repository()
                operations(stack).forEach { repository.receive(it.bytes()) }
                repository.index()
                val job = repository.startLocalIncorporation(repository.previewLocalIncorporation { true }) { true }
                fixture.execute(
                    "UPDATE sync_incorporation_job SET plan=replace(plan, ',\"automaticRestore\":true', '')",
                )
                fixture.repository().localIncorporationJobs().single().automaticRestore shouldBe false
                fixture.seed("/new-local")
                fixture.repository().resumeLocalIncorporation(job.jobId, 32) { true }.status shouldBe
                    LocalIncorporationStatus.STALE
                fixture.scalar("SELECT count(*) FROM sync_binding") shouldBe "0"
                repository.outbox() shouldBe emptyList()
            }
        }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `remote materialization cannot be resumed through a foreign owner`(stack: Stack) = runBlocking<Unit> {
        SyncSqliteFixture(stack).use { fixture ->
            val repository = fixture.repository()
            operations(stack).forEach { repository.receive(it.bytes()) }
            repository.index()
            val job = repository.startLocalIncorporation(repository.previewLocalIncorporation { true }) { true }
            repository.resumeLocalIncorporation(job.jobId, 1) { true }
            val other = fixture.repository(SyncScope("foreign", "epoch", "phone"))
            runCatching { other.resumeLocalIncorporation(job.jobId, 32) { true } }.isFailure shouldBe true
            fixture.scalar("SELECT count(*) FROM ${fixture.titleTable}") shouldBe "1"
            fixture.repository().resumeLocalIncorporation(job.jobId, 32) { true }.status shouldBe
                LocalIncorporationStatus.COMPLETE
            repository.outbox() shouldBe emptyList()
        }
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `remote history barriers retain safe fallback and never author restored activity`(stack: Stack) =
        runBlocking<Unit> {
            SyncSqliteFixture(stack).use { fixture ->
                var count = false
                var projections = 0
                var checkpoints = 0
                val points: (PersistencePoint) -> Unit = {
                    if (count && it == PersistencePoint.PROJECTION) projections++
                    if (count && it == PersistencePoint.CHECKPOINT) checkpoints++
                }
                val repository = fixture.repository(failpoint = points)
                val incoming = operations(stack, items = 120)
                incoming.forEach { repository.receive(it.bytes()) }
                val edition = EditionKey("collection", stack, 1, "/remote/0")
                val item = ItemKey(edition.id, "/item/0")
                val cycle = ProgressCycles.editionRoot("collection", stack, edition.id)
                val sequence = incoming.last().operation.sequence + 1
                val activity = StoredOperation.create(
                    Operation(
                        "collection",
                        stack,
                        "epoch",
                        "remote",
                        sequence,
                        "remote-activity",
                        RecordActivity(
                            "history",
                            item,
                            CycleRef(cycle, ProgressCycles.itemRoot(cycle, item.id)),
                            1_790_000_000_000,
                            0,
                            emptySet(),
                            "Private title",
                            "Private item",
                        ),
                        mapOf("remote" to sequence - 1),
                    ),
                )
                repository.receive(activity.bytes())
                val clear = StoredOperation.create(
                    Operation(
                        "collection",
                        stack,
                        "epoch",
                        "remote",
                        sequence + 1,
                        "remote-clear",
                        ClearHistory(HistoryScope(editionId = edition.id)),
                        mapOf("remote" to sequence),
                    ),
                )
                repository.receive(clear.bytes())
                repository.index()
                val preview = repository.previewLocalIncorporation { true }
                preview.canRestoreAutomatically shouldBe true
                val started = repository.startLocalIncorporation(preview) { true }
                val failing = fixture.repository(failpoint = {
                    if (it == PersistencePoint.CHECKPOINT) error("checkpoint failure")
                })
                runCatching { failing.resumeLocalIncorporation(started.jobId, 32) { true } }.isFailure shouldBe true
                fixture.scalar("SELECT count(*) FROM ${fixture.titleTable}") shouldBe "0"
                fixture.repository().localIncorporationJobs().single().completed shouldBe 0
                count = true
                var job = repository.resumeLocalIncorporation(started.jobId, 1) { true }
                job.completed shouldBe 1
                job.status shouldBe LocalIncorporationStatus.RUNNING
                while (job.status == LocalIncorporationStatus.RUNNING) {
                    job = fixture.repository(failpoint = points).resumeLocalIncorporation(job.jobId, 1) { true }
                }
                job.status shouldBe LocalIncorporationStatus.COMPLETE
                projections shouldBe 2
                checkpoints shouldBe 2
                repository.state().history.barriers.keys shouldBe setOf(clear.operation.operationId)
                repository.state().history.eligibleActivities shouldBe emptyMap()
                repository.outbox() shouldBe emptyList()
                fixture.scalar("SELECT count(*) FROM ${fixture.historyTable}") shouldBe "0"
                fixture.scalar("SELECT count(*) FROM sync_event") shouldBe (incoming.size + 2).toString()
            }
        }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `bind-only batch rejects authoring before any event persistence`(stack: Stack) {
        val store = mockk<SyncStore>(relaxed = true)
        every { store.reviewedProjection } returns mockk(relaxed = true)
        every { store.events() } returns emptyList()
        every { store.controlRequests() } returns emptyList()
        every { store.controlReceipts() } returns emptyList()
        val engine = DurableSyncEngine(SyncScope("collection", "epoch", "phone"), stack, {})
        val failure = runCatching {
            engine.bindReviewedRemoteBatch(store, {}, null) { batch ->
                batch.author(listOf(DeclareEdition(EditionKey("collection", stack, 1, "/forbidden"), "No", "Source")))
                true
            }
        }.exceptionOrNull()
        failure?.message shouldBe "Remote binding batch cannot author operations"
        verify(exactly = 0) {
            store.insertReviewed(any())
            store.enqueueReviewed(any())
            store.sequence(any())
            store.bind(any())
        }
    }
}
