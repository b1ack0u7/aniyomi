package aniyomi.data.sync.causal

import aniyomi.domain.sync.causal.ConfirmedMigrationTransfer
import aniyomi.domain.sync.causal.DeclareEdition
import aniyomi.domain.sync.causal.DeclareItem
import aniyomi.domain.sync.causal.EditionKey
import aniyomi.domain.sync.causal.ItemKey
import aniyomi.domain.sync.causal.MigrationChoices
import aniyomi.domain.sync.causal.MigrationContinuityStatus
import aniyomi.domain.sync.causal.MigrationLocator
import aniyomi.domain.sync.causal.MigrationPair
import aniyomi.domain.sync.causal.MigrationTransferManifest
import aniyomi.domain.sync.causal.MigrationTransferPersistence
import aniyomi.domain.sync.causal.Stack
import aniyomi.domain.sync.causal.SyncPersistence
import io.kotest.assertions.throwables.shouldThrowAny
import io.kotest.matchers.shouldBe
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource

class RejectedMigrationTransferTest {
    private suspend fun prepare(f: SyncSqliteFixture): Pair<SyncPersistence, MigrationTransferManifest> {
        val source = f.seed("/old", "/old-child", 31)
        val destination = f.seed("/local", "/local-child", 32)
        f.execute("UPDATE ${f.itemTable} SET user_bookmark=1 WHERE id=${source.second}")
        val repository = f.repository()
        val plan = repository.planMigration(
            repository.observeMigration(source.first, destination.first) { true },
            MigrationChoices(true, listOf(MigrationPair(source.second, destination.second))),
        ) { true }
        repository.commitMigration(plan) { true }
        for ((sourceId, url, childUrl) in listOf(
            Triple(31L, "/old", "/old-child"),
            Triple(32L, "/local", "/local-child"),
        )) {
            val edition = EditionKey(repository.scope.collectionId, f.stack, sourceId, url)
            val child = ItemKey(edition.id, childUrl)
            val state = repository.state()
            if (state.editions.values.flatten().none { it.value.key == edition }) {
                repository.author(DeclareEdition(edition, "Title", "Source"))
            }
            if (state.items.values.flatten().none { it.value.key == child }) {
                repository.author(DeclareItem(child, "Item"))
            }
            val ids = if (sourceId == 31L) source else destination
            repository.bindEdition(edition, ids.first)
            repository.bindItem(child, ids.second)
        }
        val transfer = repository as MigrationTransferPersistence
        return repository to transfer.pendingMigrationTransfers(1) { true }.single()
    }

    private fun nativeQuery(f: SyncSqliteFixture): String {
        val filler = if (f.stack == Stack.ANIME) "user_fillermark" else "0"
        return "SELECT id, ${f.titleTable}_id, remote_url, ${f.completionColumn}, user_bookmark, " +
            "${f.progressColumn}, $filler FROM ${f.itemTable} ORDER BY id"
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `rejected publication survives restart without acknowledgement or changes to native content`(stack: Stack) =
        runBlocking<Unit> {
            SyncSqliteFixture(stack).use { f ->
                val (repository, frozen) = prepare(f)
                val transfer = repository as MigrationTransferPersistence
                val payload = f.scalar("SELECT payload FROM sync_migration_transport")
                val native = f.rows(nativeQuery(f), 7)
                val favorites = f.rows("SELECT id, favorite FROM ${f.titleTable} ORDER BY id", 2)
                val outbox = repository.outbox().map { it.operation.operationId to it.hash }
                transfer.rejectMigrationTransfer(frozen.migrationId, "migration-conflict") { true }
                transfer.pendingMigrationTransfers(4) { true } shouldBe emptyList()
                transfer.migrationTransferRevision { true } shouldBe 0L
                f.scalar("SELECT payload FROM sync_migration_transport") shouldBe payload
                f.scalar("SELECT remote_revision FROM sync_migration_transport") shouldBe null
                f.scalar("SELECT remote_digest FROM sync_migration_transport") shouldBe null
                f.rows(nativeQuery(f), 7) shouldBe native
                f.rows("SELECT id, favorite FROM ${f.titleTable} ORDER BY id", 2) shouldBe favorites
                repository.outbox().map { it.operation.operationId to it.hash } shouldBe outbox
                shouldThrowAny {
                    transfer.confirmMigrationTransfer(ConfirmedMigrationTransfer(frozen, 1, "d".repeat(64))) { true }
                }
                f.closeConnection()
                SyncSqliteFixture(stack, f.directory, create = false).use { reopened ->
                    val restored = reopened.repository()
                    val restoredTransfer = restored as MigrationTransferPersistence
                    restoredTransfer.pendingMigrationTransfers(4) { true } shouldBe emptyList()
                    val review = restored.pendingMigrationContinuity().single()
                    review.serverRejection shouldBe "migration-conflict"
                    review.status shouldBe MigrationContinuityStatus.NEEDS_REVIEW
                    restored.resolveMigrationContinuity(frozen.source).destination shouldBe frozen.source
                    val winner = frozen.copy(
                        migrationId = "server-winner",
                        destination = MigrationLocator(33, "/shared"),
                        pairs = frozen.pairs.map { it.copy(destinationItemUrl = "/shared-child") },
                    )
                    restoredTransfer.applyMigrationTransfers(
                        0,
                        1,
                        listOf(ConfirmedMigrationTransfer(winner, 1, "e".repeat(64))),
                    ) { true }
                    restored.resolveMigrationContinuity(frozen.source).destination shouldBe winner.destination
                    restored.resolveMigrationContinuity(frozen.destination).destination shouldBe frozen.destination
                    restored.outbox().map { it.operation.operationId to it.hash } shouldBe outbox
                    reopened.scalar(
                        "SELECT payload FROM sync_migration_transport WHERE migration_id='${frozen.migrationId}'",
                    ) shouldBe payload
                    reopened.rows(nativeQuery(reopened), 7) shouldBe native
                    reopened.rows("SELECT id, favorite FROM ${reopened.titleTable} ORDER BY id", 2) shouldBe favorites
                    restoredTransfer.migrationTransferRevision { true } shouldBe 1L
                }
            }
        }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `stale authority and unsupported rejection codes roll back the parking transaction`(stack: Stack) =
        runBlocking<Unit> {
            SyncSqliteFixture(stack).use { f ->
                val (repository, frozen) = prepare(f)
                val transfer = repository as MigrationTransferPersistence
                for (code in listOf("forbidden", "privacy-changed", "retry-later", "operation-conflict")) {
                    shouldThrowAny { transfer.rejectMigrationTransfer(frozen.migrationId, code) { true } }
                }
                var calls = 0
                shouldThrowAny {
                    transfer.rejectMigrationTransfer(frozen.migrationId, "migration-cycle") { ++calls < 2 }
                }
                calls shouldBe 2
                f.scalar("SELECT rejection_code FROM sync_migration_transport") shouldBe null
                transfer.pendingMigrationTransfers(4) { true } shouldBe listOf(frozen)
                transfer.migrationTransferRevision { true } shouldBe 0L
            }
        }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `manual retry retains frozen bytes pending work and local stop`(stack: Stack) =
        runBlocking<Unit> {
            for (disabled in listOf(false, true)) {
                SyncSqliteFixture(stack).use { f ->
                    val (repository, original) = prepare(f)
                    val transfer = repository as MigrationTransferPersistence
                    val frozen = f.scalar("SELECT payload FROM sync_migration_transport")
                    val native = f.rows(nativeQuery(f), 7)
                    val outbox = repository.outbox().map { it.operation.operationId to it.hash }
                    transfer.rejectMigrationTransfer(original.migrationId, "migration-conflict") { true }
                    if (disabled) repository.stopFollowingMigration(original.migrationId) { true }
                    shouldThrowAny { transfer.retryRejectedMigrationTransfer(original.migrationId) { false } }
                    f.scalar("SELECT rejection_code FROM sync_migration_transport") shouldBe "migration-conflict"
                    transfer.retryRejectedMigrationTransfer(original.migrationId) { true }
                    f.scalar("SELECT rejection_code FROM sync_migration_transport") shouldBe null
                    f.scalar("SELECT payload FROM sync_migration_transport") shouldBe frozen
                    f.scalar("SELECT remote_revision FROM sync_migration_transport") shouldBe null
                    f.scalar("SELECT remote_digest FROM sync_migration_transport") shouldBe null
                    repository.pendingMigrationContinuity().single().followingDisabled shouldBe disabled
                    transfer.pendingMigrationTransfers(1) { true } shouldBe
                        if (disabled) emptyList() else listOf(original)
                    repository.outbox().map { it.operation.operationId to it.hash } shouldBe outbox
                    f.rows(nativeQuery(f), 7) shouldBe native
                    shouldThrowAny { transfer.retryRejectedMigrationTransfer(original.migrationId) { true } }
                }
            }
        }
}
