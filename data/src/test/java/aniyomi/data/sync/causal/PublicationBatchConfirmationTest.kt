package aniyomi.data.sync.causal

import aniyomi.domain.sync.causal.DeclareEdition
import aniyomi.domain.sync.causal.DeclareItem
import aniyomi.domain.sync.causal.EditionKey
import aniyomi.domain.sync.causal.ItemKey
import aniyomi.domain.sync.causal.PersistencePoint
import aniyomi.domain.sync.causal.Stack
import aniyomi.domain.sync.causal.StoredOperation
import aniyomi.domain.sync.causal.SyncDeliveryCut
import aniyomi.domain.sync.causal.SyncDeliveryRecord
import aniyomi.domain.sync.causal.SyncScope
import aniyomi.domain.sync.v3.AuthenticatedServerChannel
import aniyomi.domain.sync.v3.ServerConfirmation
import aniyomi.domain.sync.v3.ServerDeliveryPersistence
import aniyomi.domain.sync.v3.ServerScope
import io.kotest.matchers.shouldBe
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource

class PublicationBatchConfirmationTest {
    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `receipts and repeated operations remain exact across the bounded chunk boundary`(stack: Stack) =
        runBlocking<Unit> {
            SyncSqliteFixture(stack).use { fixture ->
                val repository = fixture.repository()
                val initial = fixture.operations(repository)
                val edition = (initial.first().operation.payload as DeclareEdition).key
                val operations = initial + (3..130).map { index ->
                    repository.author(
                        DeclareItem(ItemKey(edition.id, "/child-$index"), "Child $index"),
                        operationId = "child-$index",
                    )
                }
                val proofs = confirmations(stack, operations)
                repository.confirmServerPublications(proofs.take(1)) { true }
                val duplicateAtBoundary = proofs.take(128) + proofs[127] + proofs.drop(128)
                repository.confirmServerPublications(duplicateAtBoundary) { true }
                repository.outbox() shouldBe emptyList()
                fixture.scalar("SELECT COUNT(*) FROM sync_delivery_receipt") shouldBe operations.size.toString()
                repository.confirmServerPublications(proofs) { true }
                repository.publicationsConfirmedThrough(operations.last().operation.sequence) { true } shouldBe true
            }
        }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `mixed committed prefix and duplicate confirmations survive reopening`(stack: Stack) = runBlocking<Unit> {
        val fixture = SyncSqliteFixture(stack)
        val repository = fixture.repository()
        val operations = fixture.operations(repository)
        val proofs = confirmations(stack, operations)
        repository.confirmServerPublications(proofs.take(1)) { true }
        repository.confirmServerPublications(listOf(proofs[0], proofs[0]) + proofs.drop(1)) { true }
        repository.outbox() shouldBe emptyList()
        fixture.scalar("SELECT COUNT(*) FROM sync_delivery_receipt") shouldBe "3"
        fixture.closeConnection()
        SyncSqliteFixture(stack, fixture.directory, create = false).use { reopened ->
            val restored = reopened.repository()
            restored.confirmServerPublications(proofs) { true }
            restored.outbox() shouldBe emptyList()
            restored.publicationsConfirmedThrough(3) { true } shouldBe true
            restored.deliveryRevision { true } shouldBe 0L
            reopened.scalar("PRAGMA integrity_check") shouldBe "ok"
            reopened.scalar("PRAGMA foreign_key_check") shouldBe null
        }
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `a skipped pending operation rolls back the whole confirmation batch`(stack: Stack) = runBlocking<Unit> {
        SyncSqliteFixture(stack).use { fixture ->
            val repository = fixture.repository()
            val operations = fixture.operations(repository)
            val proofs = confirmations(stack, operations)
            runCatching {
                repository.confirmServerPublications(listOf(proofs[0], proofs[2])) { true }
            }.isFailure shouldBe true
            repository.outbox() shouldBe operations
            fixture.scalar("SELECT COUNT(*) FROM sync_delivery_receipt") shouldBe "0"
            repository.confirmServerPublications(proofs.take(2)) { true }
            repository.outbox() shouldBe operations.drop(2)
        }
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `a changed duplicate receipt rolls back prior inserts in the same batch`(stack: Stack) = runBlocking<Unit> {
        SyncSqliteFixture(stack).use { fixture ->
            val repository = fixture.repository()
            val operations = fixture.operations(repository)
            val first = confirmations(stack, operations).first()
            val changed = confirmations(stack, operations, commitPrefix = "changed").first()
            runCatching {
                repository.confirmServerPublications(listOf(first, changed)) { true }
            }.isFailure shouldBe true
            repository.outbox() shouldBe operations
            fixture.scalar("SELECT COUNT(*) FROM sync_delivery_receipt") shouldBe "0"
        }
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `suppressed and unapplied publications cannot be confirmed from a prefetched prefix`(stack: Stack) =
        runBlocking<Unit> {
            for (mutation in listOf(
                "UPDATE sync_outbox SET suppressed = 1 WHERE sequence = 2",
                "UPDATE sync_event SET status = 'rejected' WHERE sequence = 2",
            )) {
                SyncSqliteFixture(stack).use { fixture ->
                    val repository = fixture.repository()
                    val operations = fixture.operations(repository)
                    val proofs = confirmations(stack, operations)
                    fixture.execute(mutation)
                    runCatching {
                        repository.confirmServerPublications(proofs) { true }
                    }.isFailure shouldBe true
                    fixture.scalar("SELECT COUNT(*) FROM sync_delivery_receipt") shouldBe "0"
                    fixture.scalar("SELECT COUNT(*) FROM sync_outbox") shouldBe "3"
                }
            }
        }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `different canonical bytes cannot acknowledge the pending operation`(stack: Stack) = runBlocking<Unit> {
        SyncSqliteFixture(stack).use { fixture ->
            val repository = fixture.repository()
            val operations = fixture.operations(repository)
            val original = operations.first()
            val payload = original.operation.payload as DeclareEdition
            val changed = StoredOperation.create(original.operation.copy(payload = payload.copy(name = "Different")))
            runCatching {
                repository.confirmServerPublications(confirmations(stack, listOf(changed))) { true }
            }.isFailure shouldBe true
            repository.outbox() shouldBe operations
            fixture.scalar("SELECT COUNT(*) FROM sync_delivery_receipt") shouldBe "0"
        }
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `channel revocation between rows rolls back earlier confirmations`(stack: Stack) = runBlocking<Unit> {
        SyncSqliteFixture(stack).use { fixture ->
            var current = true
            val repository = fixture.repository { if (it == PersistencePoint.ACK) current = false }
            val operations = fixture.operations(repository)
            val proofs = confirmations(stack, operations, current = { current })
            runCatching {
                repository.confirmServerPublications(proofs) { true }
            }.isFailure shouldBe true
            repository.outbox() shouldBe operations
            fixture.scalar("SELECT COUNT(*) FROM sync_delivery_receipt") shouldBe "0"
        }
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `cancellation after a prefix was written rolls back outbox and receipts`(stack: Stack) = runBlocking<Unit> {
        SyncSqliteFixture(stack).use { fixture ->
            var current = true
            val repository = fixture.repository { if (it == PersistencePoint.ACK) current = false }
            val operations = fixture.operations(repository)
            val proofs = confirmations(stack, operations)
            runCatching {
                repository.confirmServerPublications(proofs) { current }
            }.isFailure shouldBe true
            repository.outbox() shouldBe operations
            fixture.scalar("SELECT COUNT(*) FROM sync_delivery_receipt") shouldBe "0"
        }
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `atomic confirm and self-ack delivery rolls back both on late checkpoint failure and commits together on retry`(
        stack: Stack,
    ) = runBlocking<Unit> {
        SyncSqliteFixture(stack).use { fixture ->
            var failCheckpoint = false
            val repository = fixture.repository { point ->
                if (failCheckpoint && point == PersistencePoint.DELIVERY_CHECKPOINT) {
                    error("Simulated crash before delivery checkpoint commit")
                }
            }
            val operations = fixture.operations(repository)
            val proofs = confirmations(stack, operations)
            val records = proofs.map { (stored, confirmation) ->
                SyncDeliveryRecord(confirmation.revision, stored, stored.hash, null)
            }

            failCheckpoint = true
            runCatching {
                repository.confirmServerPublicationsAndApplyDelivery(
                    proofs,
                    fromExclusive = 0L,
                    through = 3L,
                    records = records,
                    controls = emptyList(),
                ) { true }
            }.isFailure shouldBe true

            // Both publication confirmation AND delivery advance must roll back atomically.
            repository.outbox() shouldBe operations
            fixture.scalar("SELECT COUNT(*) FROM sync_delivery_receipt") shouldBe "0"
            fixture.scalar("SELECT COUNT(*) FROM sync_delivery_inbox") shouldBe "0"
            repository.deliveryRevision { true } shouldBe 0L

            // Retry without failure commits both atomically.
            failCheckpoint = false
            repository.confirmServerPublicationsAndApplyDelivery(
                proofs,
                fromExclusive = 0L,
                through = 3L,
                records = records,
                controls = emptyList(),
            ) { true } shouldBe 3L
            repository.outbox() shouldBe emptyList()
            fixture.scalar("SELECT COUNT(*) FROM sync_delivery_receipt") shouldBe "3"
            fixture.scalar("SELECT COUNT(*) FROM sync_delivery_inbox") shouldBe "3"
            repository.deliveryRevision { true } shouldBe 3L
            fixture.scalar("PRAGMA integrity_check") shouldBe "ok"
        }
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `atomic confirm with empty delivery range confirms publications without advancing cursor`(stack: Stack) =
        runBlocking<Unit> {
            SyncSqliteFixture(stack).use { fixture ->
                val repository = fixture.repository()
                val operations = fixture.operations(repository)
                val proofs = confirmations(stack, operations)

                repository.confirmServerPublicationsAndApplyDelivery(
                    proofs,
                    fromExclusive = 0L,
                    through = 0L,
                    records = emptyList(),
                    controls = emptyList(),
                ) { true } shouldBe 0L

                repository.outbox() shouldBe emptyList()
                fixture.scalar("SELECT COUNT(*) FROM sync_delivery_receipt") shouldBe "3"
                repository.deliveryRevision { true } shouldBe 0L
            }
        }

    private fun SyncSqliteFixture.repository(failpoint: (PersistencePoint) -> Unit = {}): ServerDeliveryPersistence {
        val scope = SyncScope("collection", "epoch", "phone")
        return when (stack) {
            Stack.MANGA -> MangaSyncRepository(requireNotNull(mangaHandler), scope, failpoint, "owner")
            Stack.ANIME -> AnimeSyncRepository(requireNotNull(animeHandler), scope, failpoint, "owner")
        }
    }

    private suspend fun SyncSqliteFixture.operations(repository: ServerDeliveryPersistence): List<StoredOperation> {
        repository.activateDelivery(
            SyncDeliveryCut("empty", "0".repeat(64), 0, 0, emptyList(), emptyList(), emptyList()),
        ) {
            true
        }
        val edition = EditionKey(repository.scope.collectionId, stack, 1, "/title")
        return listOf(
            repository.author(DeclareEdition(edition, "Title", "Source"), operationId = "title"),
            repository.author(DeclareItem(ItemKey(edition.id, "/one"), "One"), operationId = "one"),
            repository.author(DeclareItem(ItemKey(edition.id, "/two"), "Two"), operationId = "two"),
        )
    }

    private fun confirmations(
        stack: Stack,
        operations: List<StoredOperation>,
        commitPrefix: String = "commit",
        current: () -> Boolean = { true },
    ): List<Pair<StoredOperation, ServerConfirmation>> {
        val scope = ServerScope("production", "recovery-1", "scope", "epoch", stack, 0, "collection")
        val channel =
            AuthenticatedServerChannel("https://sync.example.org", "production", "recovery-1", "owner", current)
        return operations.map { stored ->
            val operation = stored.operation
            stored to channel.accept(
                scope, scope, stored, operation.operationId, operation.deviceId, operation.sequence, stored.hash,
                operation.sequence, "$commitPrefix-${operation.sequence}",
            )
        }
    }
}
