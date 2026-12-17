package aniyomi.data.sync.causal

import aniyomi.domain.sync.causal.ClearHistory
import aniyomi.domain.sync.causal.CreateCategory
import aniyomi.domain.sync.causal.HistoryScope
import aniyomi.domain.sync.causal.Operation
import aniyomi.domain.sync.causal.SetFavorite
import aniyomi.domain.sync.causal.SnapshotAdmission
import aniyomi.domain.sync.causal.SnapshotJob
import aniyomi.domain.sync.causal.SnapshotPhase
import aniyomi.domain.sync.causal.Stack
import aniyomi.domain.sync.causal.StoredOperation
import aniyomi.domain.sync.causal.SyncPersistence
import io.kotest.matchers.shouldBe
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource

class DurableSnapshotTest {
    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `cut replay preserves wire identity pending outbox basis and later public writes`(stack: Stack) =
        runBlocking<Unit> {
            SyncSqliteFixture(stack).use { fixture ->
                val repo = fixture.repository()
                val keys = fixture.prepare(repo)
                val beforeCut = repo.author(keys.advance(11), operationId = "advance-at-cut")
                val job = repo.prepareSnapshot { true }
                val afterCut = repo.author(
                    keys.advance(41),
                    setOf(beforeCut.operation.operationId),
                    operationId = "advance-after-cut",
                )
                val wire = repo.outbox().map { it.bytes().toList() }
                val state = repo.state()
                val checkpoints = repo.checkpoints()
                val sequence = fixture.scalar("SELECT next_sequence FROM sync_scope")
                complete(repo, job)
                val preview = repo.previewSnapshot(job.snapshotId) { true }
                repo.activateSnapshot(preview) { true }.phase shouldBe SnapshotPhase.ACTIVE
                repo.state() shouldBe state
                repo.checkpoints() shouldBe checkpoints
                repo.outbox().map { it.bytes().toList() } shouldBe wire
                repo.outbox().single { it.operation.operationId == "advance-after-cut" }.bytes().toList() shouldBe
                    afterCut.bytes().toList()
                fixture.scalar("SELECT next_sequence FROM sync_scope") shouldBe sequence
                fixture.scalar("SELECT ${fixture.progressColumn} FROM ${fixture.itemTable}") shouldBe "41"
            }
        }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `stale preview cannot silently include a later local decision`(stack: Stack) = runBlocking<Unit> {
        SyncSqliteFixture(stack).use { fixture ->
            val repo = fixture.repository()
            val keys = fixture.prepare(repo)
            val job = repo.prepareSnapshot { true }
            complete(repo, job)
            val preview = repo.previewSnapshot(job.snapshotId) { true }
            repo.author(SetFavorite(keys.edition.id, true), operationId = "new-unreviewed-favorite")
            val state = repo.state()
            val wire = repo.outbox().map { it.bytes().toList() }
            runCatching { repo.activateSnapshot(preview) { true } }.isFailure shouldBe true
            repo.state() shouldBe state
            repo.outbox().map { it.bytes().toList() } shouldBe wire
        }
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `preexisting legacy discrepancy cannot disappear through snapshot activation`(stack: Stack) =
        runBlocking<Unit> {
            SyncSqliteFixture(stack).use { fixture ->
                val repo = fixture.repository()
                val keys = fixture.prepare(repo)
                repo.author(keys.advance(12), operationId = "known-progress-before-discrepancy")
                fixture.execute("UPDATE ${fixture.itemTable} SET ${fixture.progressColumn}=77")
                val wire = repo.outbox().map { it.bytes().toList() }
                val job = repo.prepareSnapshot { true }
                complete(repo, job)
                runCatching {
                    val preview = repo.previewSnapshot(job.snapshotId) { true }
                    repo.activateSnapshot(preview) { true }
                }.isFailure shouldBe true
                fixture.scalar("SELECT ${fixture.progressColumn} FROM ${fixture.itemTable}") shouldBe "77"
                repo.outbox().map { it.bytes().toList() } shouldBe wire
            }
        }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `preexisting local category rename must be reviewed before snapshot can project organization`(stack: Stack) =
        runBlocking<Unit> {
            SyncSqliteFixture(stack).use { fixture ->
                val repo = fixture.repository()
                fixture.prepare(repo)
                repo.author(CreateCategory("snapshot-category", "Shared name"), operationId = "shared-category-create")
                fixture.execute("UPDATE category SET name='Local unseen rename' WHERE name='Shared name'")
                val wire = repo.outbox().map { it.bytes().toList() }
                runCatching {
                    val job = repo.prepareSnapshot { true }
                    complete(repo, job)
                    val preview = repo.previewSnapshot(job.snapshotId) { true }
                    repo.activateSnapshot(preview) { true }
                }.isFailure shouldBe true
                fixture.scalar("SELECT name FROM category WHERE name='Local unseen rename'") shouldBe
                    "Local unseen rename"
                repo.outbox().map { it.bytes().toList() } shouldBe wire
            }
        }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `legacy SQL change after preview requires review rather than overwriting progress`(stack: Stack) =
        runBlocking<Unit> {
            SyncSqliteFixture(stack).use { fixture ->
                val repo = fixture.repository()
                val keys = fixture.prepare(repo)
                repo.author(keys.advance(12), operationId = "known-progress")
                val job = repo.prepareSnapshot { true }
                complete(repo, job)
                val preview = repo.previewSnapshot(job.snapshotId) { true }
                fixture.execute("UPDATE ${fixture.itemTable} SET ${fixture.progressColumn}=77")
                val wire = repo.outbox().map { it.bytes().toList() }
                runCatching { repo.activateSnapshot(preview) { true } }.isFailure shouldBe true
                fixture.scalar("SELECT ${fixture.progressColumn} FROM ${fixture.itemTable}") shouldBe "77"
                repo.outbox().map { it.bytes().toList() } shouldBe wire
            }
        }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `clear after verified cut removes logical artifact access and rejects old preview`(stack: Stack) =
        runBlocking<Unit> {
            SyncSqliteFixture(stack).use { fixture ->
                val repo = fixture.repository()
                val keys = fixture.prepare(repo)
                repo.author(keys.activity("snapshot-history"), operationId = "snapshot-history-start")
                val job = repo.prepareSnapshot { true }
                complete(repo, job)
                val preview = repo.previewSnapshot(job.snapshotId) { true }
                repo.author(ClearHistory(HistoryScope()), operationId = "late-snapshot-clear")
                runCatching { repo.exportSnapshot(job.snapshotId) { true } }.isFailure shouldBe true
                runCatching { repo.previewSnapshot(job.snapshotId) { true } }.isFailure shouldBe true
                runCatching { repo.activateSnapshot(preview) { true } }.isFailure shouldBe true
                repo.state().history.eligibleActivities shouldBe emptyMap()
                fixture.scalar("SELECT count(*) FROM ${fixture.historyTable}") shouldBe "0"
                repo.outbox().any { it.operation.operationId == "late-snapshot-clear" } shouldBe true
            }
        }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `snapshot output buffers cannot mutate persisted immutable chunks or manifest`(stack: Stack) =
        runBlocking<Unit> {
            SyncSqliteFixture(stack).use { fixture ->
                val repo = fixture.repository()
                fixture.prepare(repo)
                val job = repo.prepareSnapshot { true }
                complete(repo, job)
                val original = repo.exportSnapshot(job.snapshotId) { true }
                val manifest = original.manifest.toList()
                val chunks = original.chunks.map { it.toList() }
                original.manifest.fill(0)
                original.chunks.forEach { it.fill(0) }
                val reread = repo.exportSnapshot(job.snapshotId) { true }
                reread.manifest.toList() shouldBe manifest
                reread.chunks.map { it.toList() } shouldBe chunks
            }
        }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `correct digest and self asserted authority do not admit an external artifact by default`(stack: Stack) =
        runBlocking<Unit> {
            SyncSqliteFixture(stack).use { source ->
                val sender = source.repository()
                source.prepare(sender)
                val job = sender.prepareSnapshot { true }
                complete(sender, job)
                val artifact = sender.exportSnapshot(job.snapshotId) { true }
                SyncSqliteFixture(stack).use { target ->
                    val receiver = target.repository()
                    val state = receiver.state()
                    runCatching {
                        receiver.importSnapshot(artifact, SnapshotAdmission("self-asserted", "valid-digest")) { true }
                    }.isFailure shouldBe true
                    receiver.state() shouldBe state
                    receiver.checkpoints() shouldBe emptyMap()
                    receiver.outbox() shouldBe emptyList()
                }
            }
        }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `durable unapplied dependency receipt survives local snapshot activation`(stack: Stack) = runBlocking<Unit> {
        SyncSqliteFixture(stack).use { fixture ->
            val repo = fixture.repository()
            val keys = fixture.prepare(repo)
            val pending = StoredOperation.create(
                Operation(
                    "collection",
                    stack,
                    "epoch",
                    "missing-peer",
                    2,
                    "waiting-for-peer-one",
                    SetFavorite(keys.edition.id, true),
                    mapOf("missing-peer" to 1),
                ),
            )
            repo.receive(pending.bytes())
            repo.state().pendingOperationIds.contains("waiting-for-peer-one") shouldBe true
            val state = repo.state()
            val receipts = fixture.rows(
                "SELECT operation_id,original_hash,hex(projection_bytes),status " +
                    "FROM sync_event ORDER BY operation_id",
                4,
            )
            val job = repo.prepareSnapshot { true }
            complete(repo, job)
            val preview = repo.previewSnapshot(job.snapshotId) { true }
            repo.activateSnapshot(preview) { true }
            repo.state() shouldBe state
            fixture.rows(
                "SELECT operation_id,original_hash,hex(projection_bytes),status " +
                    "FROM sync_event ORDER BY operation_id",
                4,
            ) shouldBe receipts
            repo.checkpoints()["missing-peer"] shouldBe null
        }
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `pending clear cannot attest a publishable privacy frontier until its missing prefix arrives`(stack: Stack) =
        runBlocking<Unit> {
            SyncSqliteFixture(stack).use { fixture ->
                val repo = fixture.repository()
                val keys = fixture.prepare(repo)
                repo.author(keys.activity("history-before-pending-clear"), operationId = "before-pending-clear")
                val context = repo.checkpoints()
                val lateClear = StoredOperation.create(
                    Operation(
                        "collection",
                        stack,
                        "epoch",
                        "late-clearer",
                        2,
                        "clear-waits-for-one",
                        ClearHistory(HistoryScope()),
                        context + ("late-clearer" to 1L),
                    ),
                )
                repo.receive(lateClear.bytes())
                repo.state().pendingOperationIds.contains("clear-waits-for-one") shouldBe true
                runCatching {
                    val job = repo.prepareSnapshot { true }
                    complete(repo, job)
                    repo.exportSnapshot(job.snapshotId) { true }
                    repo.previewSnapshot(job.snapshotId) { true }
                }.isFailure shouldBe true
                repo.checkpoints()["late-clearer"] shouldBe null
                repo.outbox().any { it.operation.operationId == "before-pending-clear" } shouldBe true
                val prefix = StoredOperation.create(
                    Operation(
                        "collection",
                        stack,
                        "epoch",
                        "late-clearer",
                        1,
                        "missing-prefix-one",
                        SetFavorite(keys.edition.id, true),
                        context,
                    ),
                )
                repo.receive(prefix.bytes())
                repo.state().history.eligibleActivities shouldBe emptyMap()
                repo.checkpoints()["late-clearer"] shouldBe 2L
                repo.privacyHeld().map { it.operationId }.contains("before-pending-clear") shouldBe true
                val fresh = repo.prepareSnapshot { true }
                complete(repo, fresh)
                repo.exportSnapshot(fresh.snapshotId) { true }.chunks.isNotEmpty() shouldBe true
            }
        }

    private suspend fun complete(repo: SyncPersistence, initial: SnapshotJob): SnapshotJob {
        var job = initial
        repeat(64) {
            if (job.phase == SnapshotPhase.VERIFIED || job.phase == SnapshotPhase.REVIEW) return job
            job = repo.resumeSnapshot(job.snapshotId) { true }
        }
        error("Snapshot did not finish within controlled fixture bound")
    }
}
