package aniyomi.data.sync.causal

import aniyomi.domain.sync.causal.LocalIncorporationStatus
import aniyomi.domain.sync.causal.PersistencePoint
import aniyomi.domain.sync.causal.Stack
import aniyomi.domain.sync.causal.identityHash
import io.kotest.matchers.shouldBe
import io.mockk.every
import io.mockk.mockkStatic
import io.mockk.unmockkStatic
import io.mockk.verify
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource

class IncorporationRevisionTest {
    private data class Mutation(val table: String, val insert: String, val update: String)

    private val mutations = listOf(
        Mutation(
            "sync_event",
            "INSERT INTO sync_event VALUES(" +
                "(SELECT id FROM sync_scope_key WHERE collection_id='collection' AND data_epoch='epoch')," +
                "'op',(SELECT id FROM sync_writer_key WHERE writer_id='phone'),1,'hash',X'01','pending')",
            "UPDATE sync_event SET status='rejected'",
        ),
        Mutation(
            "sync_binding",
            "INSERT INTO sync_binding VALUES(" +
                "(SELECT id FROM sync_scope_key WHERE collection_id='collection' AND data_epoch='epoch')," +
                "'edition','edition',NULL,NULL,NULL,'url')",
            "UPDATE sync_binding SET url_fingerprint='changed'",
        ),
        Mutation(
            "sync_category_binding",
            "INSERT INTO sync_category_binding VALUES('collection','epoch','category',NULL)",
            "UPDATE sync_category_binding SET stable_id='changed'",
        ),
        Mutation(
            "sync_control",
            "INSERT INTO sync_control VALUES('collection','epoch','digest','op','phone',1,'hash',X'01',NULL)",
            "UPDATE sync_control SET receipt_bytes=X'02'",
        ),
    )

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `every fingerprint table invalidates on insert update delete and preserves other scopes`(stack: Stack) =
        runBlocking<Unit> {
            for (mutation in mutations) {
                SyncSqliteFixture(stack).use { fixture ->
                    fixture.scopeRowId("collection", "epoch")
                    fixture.writerRowId("phone")
                    var revision = fixture.syncRevision()
                    val replacement = mutation.insert.replace("INSERT INTO", "INSERT OR REPLACE INTO")
                    val statements =
                        listOf(mutation.insert, replacement, mutation.update, "DELETE FROM ${mutation.table}")
                    for (sql in statements) {
                        fixture.execute(sql)
                        val changed = fixture.syncRevision()
                        (changed > revision) shouldBe true
                        fixture.syncRevision("other") shouldBe 0L
                        revision = changed
                    }
                }
            }
        }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `moving a binding invalidates both its old and new scope`(stack: Stack) = runBlocking<Unit> {
        for (mutation in mutations.filter { it.table != "sync_event" && it.table != "sync_control" }) {
            SyncSqliteFixture(stack).use { fixture ->
                fixture.scopeRowId("collection", "epoch")
                fixture.writerRowId("phone")
                fixture.execute(mutation.insert)
                val before = fixture.syncRevision()
                if (mutation.table == "sync_binding") {
                    val otherScope = fixture.scopeRowId("other", "new-epoch")
                    fixture.execute("UPDATE sync_binding SET scope_rowid=$otherScope")
                } else {
                    fixture.execute("UPDATE ${mutation.table} SET collection_id='other',data_epoch='new-epoch'")
                }
                (fixture.syncRevision() > before) shouldBe true
                fixture.syncRevision("other", "new-epoch") shouldBe 1L
            }
        }
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `revision jobs reject unseen native or causal mutations before authoring`(stack: Stack) = runBlocking<Unit> {
        val changes = mutations.map { it.insert } +
            "UPDATE ${if (stack == Stack.MANGA) "manga" else "anime"} SET remote_title='Unobserved'"
        for (sql in changes) {
            SyncSqliteFixture(stack).use { fixture ->
                fixture.scopeRowId("collection", "epoch")
                fixture.writerRowId("phone")
                fixture.seed()
                fixture.execute("UPDATE ${fixture.titleTable} SET favorite=1")
                val repository = fixture.repository()
                val job = repository.startLocalIncorporation(repository.previewLocalIncorporation { true }) { true }
                fixture.execute(sql)
                repository.resumeLocalIncorporation(job.jobId, 1) { true }.status shouldBe
                    LocalIncorporationStatus.STALE
                fixture.scalar("SELECT count(*) FROM sync_outbox") shouldBe "0"
                fixture.scalar("SELECT completed FROM sync_incorporation_job") shouldBe "0"
            }
        }
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `unsupported job fingerprints are stale and cannot author operations`(stack: Stack) = runBlocking<Unit> {
        for (changed in listOf(false, true)) {
            SyncSqliteFixture(stack).use { fixture ->
                fixture.seed()
                fixture.execute("UPDATE ${fixture.titleTable} SET favorite=1")
                val repository = fixture.repository()
                val job = repository.startLocalIncorporation(repository.previewLocalIncorporation { true }) { true }
                val legacy = identityHash(
                    "aniyomi-sync/v1/local-incorporation", "collection", "epoch", "phone", stack.name,
                    requireNotNull(fixture.scalar("SELECT revision FROM sync_incorporation_clock")),
                    "", "", "{}", "", "",
                )
                fixture.execute("UPDATE sync_incorporation_job SET expected_fingerprint='$legacy'")
                if (changed) fixture.execute("UPDATE ${fixture.titleTable} SET remote_title='Changed'")
                val resumed = repository.resumeLocalIncorporation(job.jobId, 1) { true }
                resumed.status shouldBe LocalIncorporationStatus.STALE
                fixture.scalar("SELECT count(*) FROM sync_outbox") shouldBe "0"
                fixture.scalar("SELECT count(*) FROM sync_event") shouldBe "0"
                fixture.scalar("SELECT completed FROM sync_incorporation_job") shouldBe "0"
                val expected = fixture.scalar("SELECT expected_fingerprint FROM sync_incorporation_job")
                expected shouldBe legacy
            }
        }
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `plan revisions detect changes ABA and replacement without changing on progress`(stack: Stack) =
        runBlocking<Unit> {
            SyncSqliteFixture(stack).use { fixture ->
                fixture.execute(
                    "INSERT INTO sync_incorporation_job(collection_id,data_epoch,device_id,job_id,plan," +
                        "expected_fingerprint,completed,total,status) " +
                        "VALUES('collection','epoch','phone','job','A','expected',0,2,'RUNNING')",
                )
                var revision = fixture.planRevision()
                fixture.execute("UPDATE sync_incorporation_job SET completed=1,expected_fingerprint='next'")
                fixture.planRevision() shouldBe revision
                for (plan in listOf("B", "A")) {
                    fixture.execute("UPDATE sync_incorporation_job SET plan='$plan'")
                    val changed = fixture.planRevision()
                    (changed > revision) shouldBe true
                    revision = changed
                }
                fixture.execute(
                    "INSERT OR REPLACE INTO sync_incorporation_job(collection_id,data_epoch,device_id,job_id,plan," +
                        "expected_fingerprint,completed,total,status) " +
                        "SELECT collection_id,data_epoch,device_id,job_id,plan,expected_fingerprint," +
                        "completed,total,status FROM sync_incorporation_job",
                )
                (fixture.planRevision() > revision) shouldBe true
                fixture.scalar("SELECT plan FROM sync_incorporation_job") shouldBe "A"
            }
        }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `one resume reads one frozen plan and no global event fingerprint for multiple titles`(stack: Stack) =
        runBlocking<Unit> {
            SyncSqliteFixture(stack).use { fixture ->
                repeat(3) { fixture.seed("/title/$it") }
                fixture.execute("UPDATE ${fixture.titleTable} SET favorite=1")
                val repository = fixture.repository()
                val job = repository.startLocalIncorporation(repository.previewLocalIncorporation { true }) { true }
                mockkStatic(::readIncorporationPlan, ::eventFingerprint)
                try {
                    every { readIncorporationPlan(any(), any()) } answers { callOriginal() }
                    every { eventFingerprint(any()) } answers { error("Unexpected global fingerprint") }
                    repository.resumeLocalIncorporation(job.jobId, 3) { true }.status shouldBe
                        LocalIncorporationStatus.COMPLETE
                    verify(exactly = 1) { readIncorporationPlan(any(), any()) }
                    verify(exactly = 0) { eventFingerprint(any()) }
                } finally {
                    unmockkStatic(::readIncorporationPlan, ::eventFingerprint)
                }
            }
        }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `rollback preserves revision tokens and the persisted job reopens safely`(stack: Stack) = runBlocking<Unit> {
        val fixture = SyncSqliteFixture(stack)
        var closed = false
        try {
            fixture.seed()
            fixture.execute("UPDATE ${fixture.titleTable} SET favorite=1")
            val repository = fixture.repository()
            val job = repository.startLocalIncorporation(repository.previewLocalIncorporation { true }) { true }
            val before = fixture.syncRevision()
            val planBefore = fixture.planRevision()
            val expectedBefore = fixture.scalar("SELECT expected_fingerprint FROM sync_incorporation_job")
            val writer = fixture.repository(failpoint = {
                if (it == PersistencePoint.OUTBOX) error("Injected rollback")
            })
            runCatching { writer.resumeLocalIncorporation(job.jobId, 1) { true } }.isFailure shouldBe true
            fixture.syncRevision() shouldBe before
            fixture.planRevision() shouldBe planBefore
            fixture.scalar("SELECT expected_fingerprint FROM sync_incorporation_job") shouldBe expectedBefore
            fixture.scalar("SELECT count(*) FROM sync_event") shouldBe "0"
            fixture.closeConnection()
            closed = true
            SyncSqliteFixture(stack, fixture.directory, create = false).use { reopened ->
                reopened.syncRevision() shouldBe before
                reopened.planRevision() shouldBe planBefore
                reopened.repository().resumeLocalIncorporation(job.jobId, 1) { true }.status shouldBe
                    LocalIncorporationStatus.COMPLETE
                reopened.scalar("PRAGMA integrity_check") shouldBe "ok"
                reopened.scalar("PRAGMA foreign_key_check") shouldBe null
            }
        } finally {
            if (!closed) fixture.closeConnection()
            fixture.directory.toFile().deleteRecursively()
        }
    }

    private suspend fun SyncSqliteFixture.syncRevision(
        collection: String = "collection",
        epoch: String = "epoch",
    ): Long = requireNotNull(
        scalar(
            "SELECT COALESCE((SELECT revision FROM sync_incorporation_revision " +
                "WHERE collection_id='$collection' AND data_epoch='$epoch'),0)",
        ),
    ).toLong()

    private suspend fun SyncSqliteFixture.planRevision(): Long = requireNotNull(
        scalar("SELECT plan_revision FROM sync_incorporation_job"),
    ).toLong()
}
