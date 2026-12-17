package aniyomi.data.sync.causal

import aniyomi.domain.sync.causal.BackupImportItem
import aniyomi.domain.sync.causal.BackupImportSource
import aniyomi.domain.sync.causal.BackupImportTitle
import aniyomi.domain.sync.causal.ClearHistory
import aniyomi.domain.sync.causal.DeclareEdition
import aniyomi.domain.sync.causal.EditionKey
import aniyomi.domain.sync.causal.Field
import aniyomi.domain.sync.causal.FieldRef
import aniyomi.domain.sync.causal.HistoryScope
import aniyomi.domain.sync.causal.LocalIncorporationStatus
import aniyomi.domain.sync.causal.Operation
import aniyomi.domain.sync.causal.PersistencePoint
import aniyomi.domain.sync.causal.PrivacyControlOutcome
import aniyomi.domain.sync.causal.RedactedActivity
import aniyomi.domain.sync.causal.SetFavorite
import aniyomi.domain.sync.causal.Stack
import aniyomi.domain.sync.causal.StoredOperation
import aniyomi.domain.sync.causal.SyncScope
import aniyomi.domain.sync.causal.Value
import io.kotest.matchers.shouldBe
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource

class DecodedEventConsistencyTest {
    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `receipt without new events refreshes cancellation proof and cannot replay original history`(stack: Stack) =
        runBlocking<Unit> {
            ControlledPrivacyAuthority().use { authority ->
                SyncSqliteFixture(stack).use { f ->
                    val repository = f.controlledRepository(authority)
                    val keys = f.prepare(repository)
                    authority.enroll("account", SyncScope("collection", "epoch", "phone"), stack)
                    val activity = repository.author(keys.activity("reused-token"), operationId = "original-activity")
                    repository.state().history.eligibleActivities.keys shouldBe setOf("reused-token")
                    repository.author(ClearHistory(HistoryScope()), operationId = "current-barrier")
                    val beforeReceipt = repository.state()
                    beforeReceipt.history.eligibleActivities shouldBe emptyMap()
                    val projection = f.scalar(
                        "SELECT CAST(projection_bytes AS TEXT) FROM sync_event WHERE operation_id='original-activity'",
                    )!!
                    val marker = StoredOperation.decode(projection.toByteArray()).operation.payload as RedactedActivity
                    marker.originalHash shouldBe activity.hash
                    projection.contains("Secret activity") shouldBe false
                    repository.outbox().any { it.hash == activity.hash } shouldBe false
                    repository.outbox().filter { it.operation.sequence < activity.operation.sequence }.forEach {
                        repository.acknowledge(requireNotNull(authority.publish("account", "phone", it.bytes())))
                    }
                    val request = repository.preparePrivacyControls().single()
                    val receipt = authority.reconcile("account", "phone", request)
                    receipt.outcome shouldBe PrivacyControlOutcome.CANCELLED
                    val eventCount = f.scalar("SELECT COUNT(*) FROM sync_event")
                    val recovered = keys.activity("reused-token").copy(observedBarriers = setOf("current-barrier"))
                    runCatching {
                        repository.author(recovered, operationId = "too-early-reuse")
                    }.isFailure shouldBe true
                    repository.state() shouldBe beforeReceipt
                    repository.reconcilePrivacy(request, receipt)
                    f.scalar("SELECT COUNT(*) FROM sync_event") shouldBe eventCount
                    repository.privacyReceipts() shouldBe listOf(receipt)
                    repository.privacyHeld() shouldBe emptyList()
                    repository.author(recovered, operationId = "post-receipt-reuse")
                    repository.state().history.eligibleActivities.getValue("reused-token").observedBarriers shouldBe
                        setOf("current-barrier")
                    val committed = repository.state()
                    val committedSql = f.allTableValues()
                    repository.receive(activity.bytes())
                    repository.state() shouldBe committed
                    f.allTableValues() shouldBe committedSql
                    f.scalar("SELECT COUNT(*) FROM sync_event WHERE operation_id='original-activity'") shouldBe "1"
                    f.scalar("PRAGMA integrity_check") shouldBe "ok"
                }
            }
        }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `failed arrival of a dependency leaves the same repository pending until a real commit`(stack: Stack) =
        runBlocking<Unit> {
            SyncSqliteFixture(stack).use { f ->
                var fail = false
                val repository = f.repository(failpoint = {
                    if (fail && it == PersistencePoint.PROJECTION) error("controlled projection failure")
                })
                val (title, _) = f.seed()
                val key = EditionKey("collection", stack, 1, "/title")
                repository.bindEdition(key, title)
                val declaration = StoredOperation.create(
                    Operation("collection", stack, "epoch", "remote", 1, "remote-title", DeclareEdition(key, "", "")),
                )
                val favorite = StoredOperation.create(
                    Operation(
                        "collection",
                        stack,
                        "epoch",
                        "remote",
                        2,
                        "remote-favorite",
                        SetFavorite(key.id, true),
                        mapOf("remote" to 1L),
                    ),
                )
                repository.receive(favorite.bytes())
                val pending = repository.state()
                pending.pendingOperationIds shouldBe setOf("remote-favorite")
                val before = f.allTableValues()
                fail = true
                runCatching { repository.receive(declaration.bytes()) }.isFailure shouldBe true
                f.allTableValues() shouldBe before
                repository.state() shouldBe pending
                fail = false
                repository.receive(declaration.bytes())
                val current = repository.state()
                current.pendingOperationIds shouldBe emptySet()
                current.rejected shouldBe emptyMap()
                current.appliedOperationIds shouldBe setOf("remote-title", "remote-favorite")
                current.registers.getValue(FieldRef(Field.FAVORITE, key.id)).value shouldBe Value.BooleanValue(true)
                repository.checkpoints() shouldBe mapOf("remote" to 2L)
                repository.outbox() shouldBe emptyList()
                f.scalar("SELECT favorite FROM ${f.titleTable} WHERE id=$title") shouldBe "1"
                val committed = f.allTableValues()
                repository.receive(favorite.bytes())
                f.allTableValues() shouldBe committed
                repository.state() shouldBe current
            }
        }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `backup batch rollback and terminal retry preserve every table and causal state in one repository`(
        stack: Stack,
    ) = runBlocking<Unit> {
        SyncSqliteFixture(stack).use { f ->
            var fail = false
            val repository = f.repository(failpoint = {
                if (fail && it == PersistencePoint.OUTBOX) error("controlled outbox failure")
            })
            val keys = f.prepare(repository)
            repository.author(keys.advance(3), operationId = "local-position")
            val source = BackupImportSource(
                "b".repeat(64),
                stack,
                listOf(
                    BackupImportTitle(
                        31,
                        "/archive",
                        "Archive",
                        true,
                        listOf(BackupImportItem("/archive-child", "Child", true, true, 11)),
                        emptyList(),
                    ),
                ),
                emptyList(),
                categoriesPresent = false,
                seasonsPresent = false,
            )
            val preview = repository.previewBackupImport(source) { true }
            var job = repository.startBackupImport(preview) { true }
            val beforeState = repository.state()
            val beforeWire = repository.outbox()
            val beforeSql = f.allTableValues()
            fail = true
            runCatching { repository.resumeBackupImport(job.jobId, 2) { true } }.isFailure shouldBe true
            f.allTableValues() shouldBe beforeSql
            repository.state() shouldBe beforeState
            repository.outbox() shouldBe beforeWire
            fail = false
            repeat(20) {
                if (job.status == LocalIncorporationStatus.RUNNING) {
                    job = repository.resumeBackupImport(job.jobId, 2) { true }
                }
            }
            job.status shouldBe LocalIncorporationStatus.COMPLETE
            val committedState = repository.state()
            val committedWire = repository.outbox()
            val committedSql = f.allTableValues()
            repository.resumeBackupImport(job.jobId, 2) { true } shouldBe job
            f.allTableValues() shouldBe committedSql
            repository.state() shouldBe committedState
            repository.outbox() shouldBe committedWire
            f.scalar("PRAGMA integrity_check") shouldBe "ok"
            f.scalar("PRAGMA foreign_key_check") shouldBe null
        }
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `mutating a caller decoded envelope does not change durable bytes or a later repository state`(stack: Stack) =
        runBlocking<Unit> {
            SyncSqliteFixture(stack).use { f ->
                val repository = f.repository()
                val keys = f.prepare(repository)
                val stored = repository.author(keys.advance(17), operationId = "immutable-wire")
                val expected = repository.state()
                val sql = f.allTableValues()
                val bytes = stored.bytes()
                val decoded = stored.operation
                @Suppress("UNCHECKED_CAST")
                (decoded.context as MutableMap<String, Long>)["forged"] = 999L
                stored.bytes().contentEquals(bytes) shouldBe true
                stored.operation.context.containsKey("forged") shouldBe false
                repository.state() shouldBe expected
                f.allTableValues() shouldBe sql
                repository.outbox().last().bytes().contentEquals(bytes) shouldBe true
            }
        }

    private suspend fun SyncSqliteFixture.allTableValues(): Map<String, List<List<String?>>> {
        val names = rows(
            "SELECT name FROM sqlite_master WHERE type='table' AND name NOT LIKE 'sqlite_%' ORDER BY name",
            1,
        ).map { requireNotNull(it.single()) }
        return names.associateWith { table ->
            val columns = rows("PRAGMA table_info(\"$table\")", 6).map { requireNotNull(it[1]) }
            val projection = columns.joinToString(",") { "quote(\"$it\")" }
            rows("SELECT $projection FROM \"$table\"", columns.size).sortedBy { it.toString() }
        }
    }
}
