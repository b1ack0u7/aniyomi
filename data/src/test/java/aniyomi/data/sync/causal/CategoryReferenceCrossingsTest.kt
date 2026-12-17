package aniyomi.data.sync.causal

import aniyomi.domain.sync.causal.AssociateCategories
import aniyomi.domain.sync.causal.BackupImportCategory
import aniyomi.domain.sync.causal.BackupImportSource
import aniyomi.domain.sync.causal.CategoryReferencePersistence
import aniyomi.domain.sync.causal.CreateCategory
import aniyomi.domain.sync.causal.DeleteCategory
import aniyomi.domain.sync.causal.LocalIncorporationJob
import aniyomi.domain.sync.causal.LocalIncorporationStatus
import aniyomi.domain.sync.causal.Stack
import aniyomi.domain.sync.causal.SyncPersistence
import aniyomi.domain.sync.causal.SyncScope
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource

class CategoryReferenceCrossingsTest {
    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `incorporation rotates preexisting category witness and retains review journal through reopen and retry`(
        stack: Stack,
    ) = runBlocking<Unit> {
        val f = SyncSqliteFixture(stack)
        f.seedCategory(42, "Local", flags = 91, hidden = true)
        val before = f.references().categoryReferenceSnapshot()
        val originalWitness = requireNotNull(before.identities[42])
        val repository = f.repository()
        val preview = repository.previewLocalIncorporation { true }
        var job = repository.startLocalIncorporation(preview) { true }
        repeat(100) {
            if (job.status == LocalIncorporationStatus.RUNNING) {
                job = repository.resumeLocalIncorporation(job.jobId, 1) { true }
            }
        }
        job.status shouldBe LocalIncorporationStatus.COMPLETE
        val after = f.references().categoryReferenceSnapshot()
        after.identities[42] shouldNotBe originalWitness
        after.boundaries.any { it.localId == 42L && it.previousIdentity == originalWitness } shouldBe true
        f.scalar("SELECT flags || ':' || hidden FROM category WHERE id=42") shouldBe "91:1"
        val outbox = repository.outbox()
        repository.resumeLocalIncorporation(job.jobId, 1) { true } shouldBe job
        f.references().categoryReferenceSnapshot() shouldBe after
        repository.outbox() shouldBe outbox
        f.closeConnection()
        SyncSqliteFixture(stack, f.directory, create = false).use { reopened ->
            reopened.references().categoryReferenceSnapshot() shouldBe after
            val reloaded = reopened.repository()
            reloaded.resumeLocalIncorporation(job.jobId, 1) { true } shouldBe job
            reloaded.outbox() shouldBe outbox
            reopened.references().categoryReferenceSnapshot() shouldBe after
        }
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `backup materialization keeps same named local category distinct and journals its incorporation binding`(
        stack: Stack,
    ) = runBlocking<Unit> {
        val f = SyncSqliteFixture(stack)
        f.seedCategory(42, "Same", flags = 91, hidden = true)
        val originalWitness = requireNotNull(f.references().categoryReferenceSnapshot().identities[42])
        val repository = f.repository()
        val source = BackupImportSource(
            "a".repeat(64),
            stack,
            emptyList(),
            listOf(BackupImportCategory(1, "Same", 0)),
        )
        val preview = repository.previewBackupImport(source) { true }
        val job = repository.completeImport(repository.startBackupImport(preview) { true })
        job.status shouldBe LocalIncorporationStatus.COMPLETE
        val bindings = repository.categoryBindings().values.filterNotNull().toSet()
        (42L in bindings) shouldBe true
        bindings.size shouldBe 2
        f.scalar("SELECT COUNT(*) FROM category WHERE id>0 AND name='Same'") shouldBe "2"
        f.scalar("SELECT flags || ':' || hidden FROM category WHERE id=42") shouldBe "91:1"
        val after = f.references().categoryReferenceSnapshot()
        after.identities[42] shouldNotBe originalWitness
        after.boundaries.any { it.localId == 42L && it.previousIdentity == originalWitness } shouldBe true
        (after.boundaries.isNotEmpty()) shouldBe true
        val outbox = repository.outbox()
        repository.resumeBackupImport(job.jobId, 1) { true } shouldBe job
        f.references().categoryReferenceSnapshot() shouldBe after
        repository.outbox() shouldBe outbox
        f.closeConnection()
        SyncSqliteFixture(stack, f.directory, create = false).use { reopened ->
            val reloaded = reopened.repository()
            reopened.references().categoryReferenceSnapshot() shouldBe after
            reloaded.resumeBackupImport(job.jobId, 1) { true } shouldBe job
            val repeatPreview = reloaded.previewBackupImport(source) { true }
            reloaded.completeImport(reloaded.startBackupImport(repeatPreview) { true }).total shouldBe 0
            reloaded.outbox() shouldBe outbox
            reopened.references().categoryReferenceSnapshot() shouldBe after
        }
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `controlled remote deletion applies and retains local review without preference or outbox events`(
        stack: Stack,
    ) =
        runBlocking<Unit> {
            val local = SyncSqliteFixture(stack)
            val repository = local.repository()
            local.seedCategory(42, "Local", flags = 91)
            repository.bindCategory("a", 42)
            val before = local.references().categoryReferenceSnapshot()
            SyncSqliteFixture(stack).use { peer ->
                val sender = peer.repository(SyncScope("collection", "epoch", "tablet"))
                val create = sender.author(CreateCategory("a", "Local"))
                repository.receive(create.bytes())
                val delete = sender.author(DeleteCategory("a"), setOf(create.operation.operationId))
                repository.receive(delete.bytes())
                local.scalar("SELECT COUNT(*) FROM category WHERE id=42") shouldBe "0"
                val after = local.references().categoryReferenceSnapshot()
                after.identities.containsKey(42) shouldBe false
                after.boundaries.any {
                    it.localId == 42L && it.previousIdentity == before.identities[42]
                } shouldBe true
                repository.outbox() shouldBe emptyList()
                repository.receive(delete.bytes())
                local.references().categoryReferenceSnapshot() shouldBe after
                local.closeConnection()
                SyncSqliteFixture(stack, local.directory, create = false).use { reopened ->
                    reopened.references().categoryReferenceSnapshot() shouldBe after
                    reopened.repository().receive(delete.bytes())
                    reopened.references().categoryReferenceSnapshot() shouldBe after
                    reopened.repository().outbox() shouldBe emptyList()
                }
            }
        }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `controlled remote association preserves detached local row and journals both changed meanings`(stack: Stack) =
        runBlocking<Unit> {
            SyncSqliteFixture(stack).use { local ->
                local.seedCategory(42, "Same", flags = 17)
                local.seedCategory(43, "Same", flags = 91, hidden = true)
                val repository = local.repository()
                repository.bindCategory("a", 42)
                repository.bindCategory("b", 43)
                SyncSqliteFixture(stack).use { peer ->
                    val sender = peer.repository(SyncScope("collection", "epoch", "tablet"))
                    val a = sender.author(CreateCategory("a", "Same"))
                    val b = sender.author(CreateCategory("b", "Same"))
                    repository.receive(a.bytes())
                    repository.receive(b.bytes())
                    val before = local.references().categoryReferenceSnapshot()
                    val basis = setOf(a.operation.operationId, b.operation.operationId)
                    val association = sender.author(AssociateCategories(setOf("a", "b"), basis), basis)
                    repository.receive(association.bytes())
                    val after = local.references().categoryReferenceSnapshot()
                    for (id in listOf(42L, 43L)) {
                        after.identities[id] shouldNotBe before.identities[id]
                        after.boundaries.any {
                            it.localId == id && it.previousIdentity == before.identities[id]
                        } shouldBe true
                    }
                    repository.categoryBindings().values.toSet() shouldBe setOf(42L)
                    local.scalar("SELECT flags || ':' || hidden FROM category WHERE id=43") shouldBe "91:1"
                    repository.outbox() shouldBe emptyList()
                    repository.receive(association.bytes())
                    local.references().categoryReferenceSnapshot() shouldBe after
                    repository.outbox() shouldBe emptyList()
                }
            }
        }

    private fun SyncSqliteFixture.references(): CategoryReferencePersistence = when (stack) {
        Stack.MANGA -> MangaCategoryReferenceRepository(requireNotNull(mangaHandler))
        Stack.ANIME -> AnimeCategoryReferenceRepository(requireNotNull(animeHandler))
    }

    private suspend fun SyncPersistence.completeImport(initial: LocalIncorporationJob): LocalIncorporationJob {
        var job = initial
        repeat(100) {
            if (job.status == LocalIncorporationStatus.RUNNING) {
                job = resumeBackupImport(job.jobId, 1) { true }
            }
        }
        return job
    }
}
