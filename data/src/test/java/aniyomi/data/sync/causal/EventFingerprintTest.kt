package aniyomi.data.sync.causal

import aniyomi.domain.sync.causal.ClearHistory
import aniyomi.domain.sync.causal.DeclareEdition
import aniyomi.domain.sync.causal.EditionKey
import aniyomi.domain.sync.causal.LocalIncorporationStatus
import aniyomi.domain.sync.causal.PrivacyControlOutcome
import aniyomi.domain.sync.causal.Stack
import aniyomi.domain.sync.causal.StoredOperation
import aniyomi.domain.sync.causal.SyncPersistence
import aniyomi.domain.sync.causal.SyncScope
import aniyomi.domain.sync.causal.identityHash
import io.kotest.matchers.shouldBe
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource

class EventFingerprintTest {
    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `metadata fingerprint equals legacy wire hash through statuses and outbox changes`(stack: Stack) =
        runBlocking<Unit> {
            SyncSqliteFixture(stack).use { fixture ->
                val repository = fixture.repository()
                val first = repository.author(
                    DeclareEdition(EditionKey("collection", stack, 1, "/unicode"), "Ánime 🌟", "Source"),
                    operationId = "z-last",
                )
                repository.author(
                    DeclareEdition(EditionKey("collection", stack, 1, "/other"), "Other", "Source"),
                    operationId = "A-first",
                )
                fixture.warm(repository)
                fixture.selectedRawProjections() shouldBe 0
                repository.fingerprint() shouldBe fixture.legacyFingerprint()
                val beforeAck = repository.fingerprint()
                repository.acknowledge(first.receipt())
                repository.fingerprint() shouldBe beforeAck
                fixture.execute("UPDATE sync_event SET status='rejected' WHERE operation_id='A-first'")
                repository.fingerprint() shouldBe fixture.legacyFingerprint()
                fixture.selectedRawProjections() shouldBe 1
                fixture.execute(
                    "UPDATE sync_review_projection_event SET event_status='rejected' WHERE operation_id='A-first'",
                )
                fixture.selectedRawProjections() shouldBe 0
                repository.fingerprint() shouldBe fixture.legacyFingerprint()
                fixture.execute("UPDATE sync_event SET status='pending' WHERE operation_id='A-first'")
                repository.fingerprint() shouldBe fixture.legacyFingerprint()
                fixture.execute("DELETE FROM sync_review_projection_event WHERE operation_id='A-first'")
                fixture.selectedRawProjections() shouldBe 1
                repository.fingerprint() shouldBe fixture.legacyFingerprint()
                fixture.execute("UPDATE sync_review_projection_migration SET projection_version=4")
                fixture.selectedRawProjections() shouldBe 2
                repository.fingerprint() shouldBe fixture.legacyFingerprint()
                fixture.execute(
                    "UPDATE sync_review_projection_migration SET projection_version=${ReviewedProjectionIndex.VERSION}, complete=0",
                )
                fixture.selectedRawProjections() shouldBe 2
                repository.fingerprint() shouldBe fixture.legacyFingerprint()
            }
        }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `unknown index classification is hashed from actual projection bytes`(stack: Stack) = runBlocking<Unit> {
        SyncSqliteFixture(stack).use { fixture ->
            val repository = fixture.repository()
            repository.author(
                DeclareEdition(EditionKey("collection", stack, 1, "/title"), "Title", "Source"),
                operationId = "unknown-index",
            )
            fixture.warm(repository)
            val original = fixture.rows(
                "SELECT hex(projection_bytes),original_hash,status FROM sync_event ORDER BY operation_id",
                3,
            )
            withContext(fixture.dispatcher) {
                val connection = fixture.driver.getConnection()
                try {
                    connection.createStatement().use { statement ->
                        statement.execute("PRAGMA ignore_check_constraints=ON")
                        try {
                            statement.executeQuery("PRAGMA ignore_check_constraints").use { value ->
                                value.next() shouldBe true
                                value.getInt(1) shouldBe 1
                            }
                            statement.executeUpdate(
                                "UPDATE sync_review_projection_event SET projection_kind='future-unknown' " +
                                    "WHERE scope_rowid=(SELECT id FROM sync_scope_key " +
                                    "WHERE collection_id='collection' AND data_epoch='epoch')",
                            )
                        } finally {
                            statement.execute("PRAGMA ignore_check_constraints=OFF")
                        }
                    }
                } finally {
                    fixture.driver.closeConnection(connection)
                }
            }
            try {
                fixture.selectedRawProjections() shouldBe 1
                repository.fingerprint() shouldBe fixture.legacyFingerprint()
                fixture.rows(
                    "SELECT hex(projection_bytes),original_hash,status FROM sync_event ORDER BY operation_id",
                    3,
                ) shouldBe original
                fixture.scalar("PRAGMA ignore_check_constraints") shouldBe "0"
            } finally {
                fixture.execute(
                    "UPDATE sync_review_projection_event SET projection_kind='primary' " +
                        "WHERE scope_rowid=(SELECT id FROM sync_scope_key " +
                        "WHERE collection_id='collection' AND data_epoch='epoch')",
                )
            }
        }
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `fingerprint remains exact for held suppressed and cancelled privacy projections`(stack: Stack) =
        runBlocking<Unit> {
            for (published in listOf(false, true)) {
                ControlledPrivacyAuthority().use { authority ->
                    SyncSqliteFixture(stack).use { fixture ->
                        val repository = fixture.controlledRepository(authority)
                        val keys = fixture.prepare(repository)
                        authority.enroll("account", SyncScope("collection", "epoch", "phone"), stack)
                        val original = repository.author(keys.activity("fingerprint-history"), operationId = "activity")
                        repository.outbox().filter {
                            published || it.operation.sequence < original.operation.sequence
                        }.forEach {
                            repository.acknowledge(requireNotNull(authority.publish("account", "phone", it.bytes())))
                        }
                        fixture.warm(repository)
                        repository.fingerprint() shouldBe fixture.legacyFingerprint()
                        repository.author(
                            ClearHistory(aniyomi.domain.sync.causal.HistoryScope()),
                            operationId = "barrier",
                        )
                        fixture.warm(repository)
                        fixture.selectedRawProjections() shouldBe 1
                        repository.fingerprint() shouldBe fixture.legacyFingerprint()
                        val projected = fixture.rows(
                            "SELECT CAST(projection_bytes AS TEXT),original_hash FROM sync_event WHERE operation_id='activity'",
                            2,
                        ).single()
                        val currentHash = StoredOperation.decode(requireNotNull(projected[0]).toByteArray()).hash
                        (currentHash == projected[1]) shouldBe false
                        repository.fingerprint().contains("$currentHash:") shouldBe true
                        if (!published) repository.privacyHeld().isNotEmpty() shouldBe true
                        val request = repository.preparePrivacyControls().single()
                        val receipt = authority.reconcile("account", "phone", request)
                        receipt.outcome shouldBe
                            if (published) PrivacyControlOutcome.SUPPRESSED else PrivacyControlOutcome.CANCELLED
                        repository.reconcilePrivacy(request, receipt)
                        repository.fingerprint() shouldBe fixture.legacyFingerprint()
                        fixture.execute("DELETE FROM sync_review_projection_event")
                        fixture.selectedRawProjections() shouldBe
                            fixture.scalar("SELECT count(*) FROM sync_event")!!.toInt()
                        repository.fingerprint() shouldBe fixture.legacyFingerprint()
                        fixture.scalar("PRAGMA integrity_check") shouldBe "ok"
                    }
                }
            }
        }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `fingerprint metadata cannot mix another collection or epoch`(stack: Stack) = runBlocking<Unit> {
        SyncSqliteFixture(stack).use { fixture ->
            val repository = fixture.repository()
            repository.author(
                DeclareEdition(EditionKey("collection", stack, 1, "/current"), "Current", "Source"),
                operationId = "shared",
            )
            fixture.warm(repository)
            val before = repository.fingerprint()
            listOf(SyncScope("foreign", "epoch", "other"), SyncScope("collection", "old", "other")).forEach { scope ->
                val foreign = fixture.repository(scope)
                foreign.author(
                    DeclareEdition(EditionKey(scope.collectionId, stack, 1, "/other"), "Other", "Source"),
                    operationId = "shared",
                )
            }
            repository.fingerprint() shouldBe before
            repository.fingerprint() shouldBe fixture.legacyFingerprint()
        }
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `pending incorporation rejects a development fingerprint after metadata warmup`(stack: Stack) =
        runBlocking<Unit> {
            SyncSqliteFixture(stack).use { fixture ->
                fixture.seed()
                fixture.execute("UPDATE ${fixture.titleTable} SET favorite=1")
                val repository = fixture.repository()
                repository.author(
                    DeclareEdition(EditionKey("collection", stack, 99, "/other"), "Other", "Source"),
                    operationId = "before-old-job",
                )
                val job = repository.startLocalIncorporation(repository.previewLocalIncorporation { true }) { true }
                fixture.scalar("SELECT count(*) FROM sync_binding") shouldBe "0"
                repository.categoryBindings() shouldBe emptyMap()
                repository.privacyControls() shouldBe emptyList()
                repository.privacyReceipts() shouldBe emptyList()
                val legacy = identityHash(
                    "aniyomi-sync/v1/local-incorporation", "collection", "epoch", "phone", stack.name,
                    requireNotNull(fixture.scalar("SELECT revision FROM sync_incorporation_clock")),
                    fixture.legacyFingerprint(), "", "{}", "", "",
                )
                fixture.scalar(
                    "SELECT expected_fingerprint FROM sync_incorporation_job WHERE job_id='${job.jobId}'",
                )?.startsWith("revision-v1:") shouldBe true
                fixture.execute("UPDATE sync_incorporation_job SET expected_fingerprint='$legacy'")
                fixture.warm(repository)
                val before = repository.state()
                val outbox = repository.outbox()
                val resumed = repository.resumeLocalIncorporation(job.jobId, 1) { true }
                resumed.jobId shouldBe job.jobId
                resumed.status shouldBe LocalIncorporationStatus.STALE
                resumed.completed shouldBe 0
                repository.state() shouldBe before
                repository.outbox() shouldBe outbox
            }
        }

    private suspend fun SyncPersistence.fingerprint(): String = when (this) {
        is MangaSyncRepository -> localIncorporationEventFingerprint()
        is AnimeSyncRepository -> localIncorporationEventFingerprint()
        else -> error("Actual SQLite store required")
    }

    private suspend fun SyncSqliteFixture.warm(repository: SyncPersistence) {
        while (!repository.prepareReviewedBackupProjection(128) {}) Unit
    }

    private suspend fun SyncSqliteFixture.legacyFingerprint(): String = rows(
        "SELECT CAST(e.projection_bytes AS TEXT),e.status FROM sync_event AS e " +
            "JOIN sync_scope_key AS k ON k.id=e.scope_rowid " +
            "WHERE k.collection_id='collection' AND k.data_epoch='epoch'",
        2,
    ).map { StoredOperation.decode(requireNotNull(it[0]).toByteArray()) to requireNotNull(it[1]) }
        .sortedBy { it.first.operation.operationId }.joinToString { "${it.first.hash}:${it.second}" }

    private suspend fun SyncSqliteFixture.selectedRawProjections(): Int = withContext(dispatcher) {
        if (stack == Stack.MANGA) {
            requireNotNull(manga).syncQueries.eventFingerprints("collection", "epoch", ReviewedProjectionIndex.VERSION)
                .executeAsList().count { it.projection_to_hash != null }
        } else {
            requireNotNull(anime).syncQueries.eventFingerprints("collection", "epoch", ReviewedProjectionIndex.VERSION)
                .executeAsList().count { it.projection_to_hash != null }
        }
    }
}
