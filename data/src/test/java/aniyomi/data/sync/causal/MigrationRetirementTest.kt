package aniyomi.data.sync.causal

import aniyomi.domain.sync.causal.ConfirmedMigrationTransfer
import aniyomi.domain.sync.causal.MigrationChoices
import aniyomi.domain.sync.causal.MigrationPair
import aniyomi.domain.sync.causal.MigrationTransferPersistence
import aniyomi.domain.sync.causal.Stack
import aniyomi.domain.sync.causal.SyncPersistence
import io.kotest.matchers.shouldBe
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource

class MigrationRetirementTest {
    private suspend fun prepare(f: SyncSqliteFixture): SyncPersistence {
        val source = f.seed("/old", "/old-child", 31)
        val destination = f.seed("/new", "/new-child", 32)
        f.execute("UPDATE ${f.itemTable} SET user_bookmark=1 WHERE id=${source.second}")
        return f.repository().also { repository ->
            val plan = repository.planMigration(
                repository.observeMigration(source.first, destination.first) { true },
                MigrationChoices(true, listOf(MigrationPair(source.second, destination.second))),
            ) { true }
            repository.commitMigration(plan) { true }
        }
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `offline stop survives restart and retires only after its original publication is confirmed`(stack: Stack) =
        runBlocking<Unit> {
            SyncSqliteFixture(stack).use { f ->
                val repository = prepare(f)
                val transfer = repository as MigrationTransferPersistence
                val original = transfer.pendingMigrationTransfers(1) { true }.single()
                val frozen = f.scalar("SELECT payload FROM sync_migration_transport")
                val native = f.rows("SELECT id, user_bookmark FROM ${f.itemTable} ORDER BY id", 2)
                val outbox = repository.outbox().map { it.operation.operationId to it.hash }
                transfer.isMigrationTransferPublicationEnabled(original.migrationId) { true } shouldBe true
                repository.stopFollowingMigration(original.migrationId) { true }
                transfer.isMigrationTransferPublicationEnabled(original.migrationId) { true } shouldBe false
                transfer.prepareMigrationTransferContext("a".repeat(64)) { true }
                repository.pendingMigrationContinuity().single().followingDisabled shouldBe true
                repository.resolveMigrationContinuity(original.source).destination shouldBe original.source
                transfer.pendingMigrationRetirements(4) { true } shouldBe emptyList()
                transfer.pendingMigrationTransfers(1) { true } shouldBe emptyList()
                f.closeConnection()
                SyncSqliteFixture(stack, f.directory, create = false).use { reopened ->
                    val restored = reopened.repository()
                    val transport = restored as MigrationTransferPersistence
                    restored.pendingMigrationContinuity().single().followingDisabled shouldBe true
                    transport.pendingMigrationTransfers(1) { true } shouldBe emptyList()
                    val confirmed = ConfirmedMigrationTransfer(original, 1, "d".repeat(64))
                    transport.applyMigrationTransfers(0, 1, listOf(confirmed)) { true }
                    transport.pendingMigrationRetirements(4) { true } shouldBe listOf(confirmed)
                    transport.confirmMigrationRetirement(
                        confirmed.copy(revision = 2, retired = true, statusRevision = 2),
                    ) { true }
                    transport.pendingMigrationRetirements(4) { true } shouldBe emptyList()
                    val stopped = restored.pendingMigrationContinuity().single()
                    stopped.serverRetired shouldBe true
                    stopped.followingDisabled shouldBe true
                    stopped.serverRevision shouldBe 1L
                    reopened.scalar("SELECT payload FROM sync_migration_transport") shouldBe frozen
                    reopened.rows("SELECT id, user_bookmark FROM ${reopened.itemTable} ORDER BY id", 2) shouldBe native
                    restored.outbox().map { it.operation.operationId to it.hash } shouldBe outbox
                }
            }
        }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `registry pages stay inactive until their full status cut and tombstones never reactivate`(stack: Stack) =
        runBlocking<Unit> {
            SyncSqliteFixture(stack).use { source ->
                val local = prepare(source)
                val original = (local as MigrationTransferPersistence).pendingMigrationTransfers(1) { true }.single()
                val committed = ConfirmedMigrationTransfer(original, 1, "d".repeat(64))
                SyncSqliteFixture(stack).use { target ->
                    val repository = target.repository()
                    val transport = repository as MigrationTransferPersistence
                    transport.prepareMigrationTransferContext("a".repeat(64)) { true }
                    transport.applyMigrationTransfers(0, 1, listOf(committed)) { true }
                    repository.pendingMigrationContinuity().single().serverValidated shouldBe false
                    repository.resolveMigrationContinuity(original.source).destination shouldBe original.source
                    target.closeConnection()
                    SyncSqliteFixture(stack, target.directory, create = false).use { reopened ->
                        val restored = reopened.repository()
                        val remote = restored as MigrationTransferPersistence
                        restored.pendingMigrationContinuity().single().serverValidated shouldBe false
                        remote.applyMigrationTransfers(
                            1,
                            2,
                            listOf(committed.copy(revision = 2, retired = true, statusRevision = 2)),
                        ) { true }
                        remote.completeMigrationTransferContext { true }
                        restored.pendingMigrationContinuity().single().serverRetired shouldBe true
                        remote.prepareMigrationTransferContext("b".repeat(64)) { true }
                        remote.migrationTransferRevision { true } shouldBe 0L
                        remote.applyMigrationTransfers(0, 1, listOf(committed)) { true }
                        remote.completeMigrationTransferContext { true }
                        restored.pendingMigrationContinuity().single().serverRetired shouldBe true
                        remote.pendingMigrationRetirements(1) { true } shouldBe listOf(committed)
                        remote.confirmMigrationRetirement(
                            committed.copy(revision = 2, retired = true, statusRevision = 2),
                        ) { true }
                        remote.pendingMigrationRetirements(1) { true } shouldBe emptyList()
                        restored.resolveMigrationContinuity(original.source).destination shouldBe original.source
                        remote.pendingMigrationTransfers(1) { true } shouldBe emptyList()
                    }
                }
            }
        }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `changed server context does not republish an acknowledged route missing after rollback`(stack: Stack) =
        runBlocking<Unit> {
            SyncSqliteFixture(stack).use { f ->
                val repository = prepare(f)
                val transfer = repository as MigrationTransferPersistence
                transfer.prepareMigrationTransferContext("a".repeat(64)) { true }
                val original = transfer.pendingMigrationTransfers(1) { true }.single()
                val committed = ConfirmedMigrationTransfer(original, 1, "d".repeat(64))
                transfer.confirmMigrationTransfer(committed) { true }
                transfer.applyMigrationTransfers(0, 1, listOf(committed)) { true }
                transfer.completeMigrationTransferContext { true }
                transfer.migrationTransferRevision { true } shouldBe 1L
                transfer.prepareMigrationTransferContext("a".repeat(64)) { true }
                transfer.migrationTransferRevision { true } shouldBe 1L
                transfer.prepareMigrationTransferContext("b".repeat(64)) { true }
                transfer.migrationTransferRevision { true } shouldBe 0L
                transfer.completeMigrationTransferContext { true }
                val missing = repository.pendingMigrationContinuity().single()
                missing.serverValidated shouldBe false
                missing.serverRevision shouldBe 1L
                repository.resolveMigrationContinuity(original.source).destination shouldBe original.source
                transfer.pendingMigrationTransfers(1) { true } shouldBe emptyList()
                f.scalar("SELECT remote_digest FROM sync_migration_transport") shouldBe "d".repeat(64)
            }
        }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `quiet complete cut does not reload migration graph pairs or event history`(stack: Stack) = runBlocking<Unit> {
        val queries = mutableListOf<String>()
        SyncSqliteFixture(stack, observeQuery = { queries += it }).use { f ->
            val transfer = f.repository() as MigrationTransferPersistence
            transfer.prepareMigrationTransferContext("a".repeat(64)) { true }
            transfer.completeMigrationTransferContext { true }
            queries.clear()
            transfer.completeMigrationTransferContext { true }
            queries.any { it.contains("FROM sync_migration_link", ignoreCase = true) } shouldBe false
            queries.any { it.contains("sync_migration_link_item", ignoreCase = true) } shouldBe false
            queries.any { it.contains("FROM sync_event", ignoreCase = true) } shouldBe false
            f.scalar("SELECT activated_revision FROM sync_migration_cursor") shouldBe "0"
        }
    }
}
