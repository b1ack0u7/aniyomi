package aniyomi.data.sync.causal

import aniyomi.domain.sync.causal.ClearHistory
import aniyomi.domain.sync.causal.DeclareEdition
import aniyomi.domain.sync.causal.EditionKey
import aniyomi.domain.sync.causal.HistoryScope
import aniyomi.domain.sync.causal.Operation
import aniyomi.domain.sync.causal.PersistencePoint
import aniyomi.domain.sync.causal.SetFavorite
import aniyomi.domain.sync.causal.Stack
import aniyomi.domain.sync.causal.StoredOperation
import aniyomi.domain.sync.causal.SyncDeliveryCut
import aniyomi.domain.sync.causal.SyncDeliveryPersistence
import aniyomi.domain.sync.causal.SyncDeliveryRecord
import aniyomi.domain.sync.causal.SyncScope
import io.kotest.matchers.shouldBe
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Timeout
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource

@Timeout(30)
class DeliveryEchoFastPathTest {
    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `a committed page of own echoes advances without replaying the larger event log`(stack: Stack) =
        runBlocking<Unit> {
            SyncSqliteFixture(stack).use { fixture ->
                var rejectProjection = false
                var projections = 0
                val repository = fixture.delivery { point ->
                    if (point == PersistencePoint.PROJECTION) {
                        projections++
                        check(!rejectProjection) { "An ordinary echo must not project the event log" }
                    }
                }
                repository.activateDelivery(emptyCut()) { true }
                val operations = (1L..2_500L).map { sequence ->
                    declaration(stack, sequence, device = SCOPE.deviceId)
                }
                fixture.insertEvents(operations)
                val before = projections
                rejectProjection = true
                val page = operations.take(2048).mapIndexed { index, stored ->
                    SyncDeliveryRecord(index + 1L, stored)
                }

                repository.applyDelivery(0, 2048, page) { true } shouldBe 2048L
                repository.applyDelivery(0, 2048, page) { true } shouldBe 2048L

                projections shouldBe before
                repository.deliveryRevision { true } shouldBe 2048L
                fixture.scalar("SELECT count(*) FROM sync_delivery_inbox") shouldBe "256"
                fixture.scalar("SELECT count(*) FROM sync_event") shouldBe "2500"
                fixture.scalar("SELECT count(*) FROM sync_event WHERE status != 'applied'") shouldBe "0"
                fixture.scalar("SELECT count(*) FROM sync_outbox") shouldBe "0"
                fixture.scalar("PRAGMA integrity_check") shouldBe "ok"
                fixture.scalar("PRAGMA foreign_key_check") shouldBe null
            }
        }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `an echo page rolls back its inbox and cursor when confirmation fails`(stack: Stack) = runBlocking<Unit> {
        SyncSqliteFixture(stack).use { fixture ->
            var failCheckpoint = false
            val repository = fixture.delivery { point ->
                if (failCheckpoint && point == PersistencePoint.DELIVERY_CHECKPOINT) {
                    error("Injected checkpoint failure")
                }
            }
            repository.activateDelivery(emptyCut()) { true }
            val operation = declaration(stack, 1, SCOPE.deviceId)
            fixture.insertEvents(listOf(operation))
            val page = listOf(SyncDeliveryRecord(1, operation))
            failCheckpoint = true

            runCatching { repository.applyDelivery(0, 1, page) { true } }.isFailure shouldBe true

            repository.deliveryRevision { true } shouldBe 0L
            fixture.scalar("SELECT count(*) FROM sync_delivery_inbox") shouldBe "0"
            fixture.scalar("SELECT count(*) FROM sync_event") shouldBe "1"
            failCheckpoint = false
            repository.applyDelivery(0, 1, page) { true } shouldBe 1L
            fixture.scalar("SELECT count(*) FROM sync_delivery_inbox") shouldBe "1"
        }
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `pending rejected and new deliveries retain the reducer path`(stack: Stack) = runBlocking<Unit> {
        for (status in listOf("pending", "rejected")) {
            SyncSqliteFixture(stack).use { fixture ->
                var rejectProjection = false
                val repository = fixture.delivery { point ->
                    if (rejectProjection && point == PersistencePoint.PROJECTION) error("Expected reducer path")
                }
                repository.activateDelivery(emptyCut()) { true }
                val operation = declaration(stack, 1)
                fixture.insertEvents(listOf(operation), status)
                val page = listOf(SyncDeliveryRecord(1, operation))
                rejectProjection = true

                runCatching { repository.applyDelivery(0, 1, page) { true } }.isFailure shouldBe true

                repository.deliveryRevision { true } shouldBe 0L
                fixture.scalar("SELECT count(*) FROM sync_delivery_inbox") shouldBe "0"
                fixture.scalar("SELECT status FROM sync_event") shouldBe status
                rejectProjection = false
                if (status == "pending") {
                    repository.applyDelivery(0, 1, page) { true } shouldBe 1L
                    fixture.scalar("SELECT status FROM sync_event") shouldBe "applied"
                } else {
                    runCatching { repository.applyDelivery(0, 1, page) { true } }.isFailure shouldBe true
                    repository.deliveryRevision { true } shouldBe 0L
                }
            }
        }
        SyncSqliteFixture(stack).use { fixture ->
            var rejectProjection = false
            val repository = fixture.delivery { point ->
                if (rejectProjection && point == PersistencePoint.PROJECTION) error("Expected reducer path")
            }
            repository.activateDelivery(emptyCut()) { true }
            val declared = declaration(stack, 1)
            fixture.insertEvents(listOf(declared))
            val key = (declared.operation.payload as DeclareEdition).key
            val added = StoredOperation.create(
                declared.operation.copy(
                    sequence = 2,
                    operationId = "new-favorite",
                    payload = SetFavorite(key.id, true),
                    context = mapOf("remote" to 1L),
                ),
            )
            val page = listOf(SyncDeliveryRecord(1, declared), SyncDeliveryRecord(2, added))
            rejectProjection = true
            runCatching { repository.applyDelivery(0, 2, page) { true } }.isFailure shouldBe true
            repository.deliveryRevision { true } shouldBe 0L
            fixture.scalar("SELECT count(*) FROM sync_event") shouldBe "1"
            fixture.scalar("SELECT count(*) FROM sync_delivery_inbox") shouldBe "0"
            rejectProjection = false
            repository.applyDelivery(0, 2, page) { true } shouldBe 2L
            fixture.scalar("SELECT count(*) FROM sync_event") shouldBe "2"
            repository.state().appliedOperationIds shouldBe setOf(
                declared.operation.operationId,
                added.operation.operationId,
            )
        }
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `changed hashes dots and scope cannot be accepted as echoes`(stack: Stack) = runBlocking<Unit> {
        SyncSqliteFixture(stack).use { fixture ->
            val repository = fixture.delivery()
            repository.activateDelivery(emptyCut()) { true }
            val operation = declaration(stack, 1)
            fixture.insertEvents(listOf(operation))
            val original = operation.operation
            val key = (original.payload as DeclareEdition).key
            val altered = listOf(
                original.copy(payload = DeclareEdition(key, "Changed label", "Source")),
                original.copy(operationId = "another-id"),
                original.copy(dataEpoch = "other-epoch"),
            )
            for (changed in altered) {
                val page = listOf(SyncDeliveryRecord(1, StoredOperation.create(changed)))
                runCatching { repository.applyDelivery(0, 1, page) { true } }.isFailure shouldBe true
                repository.deliveryRevision { true } shouldBe 0L
                fixture.scalar("SELECT count(*) FROM sync_delivery_inbox") shouldBe "0"
                fixture.scalar("SELECT original_hash FROM sync_event") shouldBe operation.hash
            }
        }
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `an ordinary echo preserves an existing activity redaction and protected outbox hold`(stack: Stack) =
        runBlocking<Unit> {
            ControlledPrivacyAuthority().use { authority ->
                SyncSqliteFixture(stack).use { fixture ->
                    var rejectProjection = false
                    val persistence = fixture.controlledRepository(authority, failpoint = { point ->
                        if (rejectProjection && point == PersistencePoint.PROJECTION) {
                            error("Unexpected echo projection")
                        }
                    })
                    val delivery = persistence as SyncDeliveryPersistence
                    delivery.activateDelivery(emptyCut()) { true }
                    val keys = fixture.prepare(persistence)
                    val declarations = persistence.outbox()
                    val activity = persistence.author(keys.activity("held-history"), operationId = "held-history")
                    persistence.author(ClearHistory(HistoryScope()), operationId = "local-clear")
                    persistence.privacyHeld().single().operationId shouldBe "held-history"
                    val before = fixture.scalar(
                        "SELECT hex(projection_bytes) FROM sync_event WHERE operation_id='held-history'",
                    )
                    val page = (declarations + activity).mapIndexed { index, stored ->
                        SyncDeliveryRecord(index + 1L, stored)
                    }
                    rejectProjection = true

                    delivery.applyDelivery(0, 3, page) { true } shouldBe 3L

                    persistence.privacyHeld().single().operationId shouldBe "held-history"
                    persistence.privacyReceipts() shouldBe emptyList()
                    fixture.scalar(
                        "SELECT hex(projection_bytes) FROM sync_event WHERE operation_id='held-history'",
                    ) shouldBe before
                    fixture.scalar(
                        "SELECT length(original_bytes) FROM sync_outbox WHERE operation_id='held-history'",
                    ) shouldBe "0"
                    fixture.scalar("SELECT count(*) FROM ${fixture.historyTable}") shouldBe "0"
                }
            }
        }

    private fun SyncSqliteFixture.delivery(
        failpoint: (PersistencePoint) -> Unit = {},
    ): SyncDeliveryPersistence = when (stack) {
        Stack.MANGA -> MangaSyncRepository(requireNotNull(mangaHandler), SCOPE, failpoint, "owner")
        Stack.ANIME -> AnimeSyncRepository(requireNotNull(animeHandler), SCOPE, failpoint, "owner")
    }

    private suspend fun SyncSqliteFixture.insertEvents(
        operations: List<StoredOperation>,
        status: String = "applied",
    ) {
        val scopeIds = operations.map { it.operation.collectionId to it.operation.dataEpoch }.distinct()
            .associateWith { (c, e) -> scopeRowId(c, e) }
        val writerIds = operations.map { it.operation.deviceId }.distinct().associateWith { writerRowId(it) }
        val insert: suspend () -> Unit = {
            for (stored in operations) {
                val operation = stored.operation
                val scopeId = scopeIds.getValue(operation.collectionId to operation.dataEpoch)
                val writerId = writerIds.getValue(operation.deviceId)
                driver.execute(
                    null,
                    "INSERT INTO sync_event VALUES (?, ?, ?, ?, ?, ?, ?)",
                    7,
                ) {
                    bindLong(0, scopeId)
                    bindString(1, operation.operationId)
                    bindLong(2, writerId)
                    bindLong(3, operation.sequence)
                    bindString(4, stored.hash)
                    bindBytes(5, stored.bytes())
                    bindString(6, status)
                }.value
            }
            if (status == "applied") {
                operations.map { it.operation }.groupBy { it.deviceId }.forEach { (device, grouped) ->
                    val sequence = grouped.maxOf { it.sequence }
                    driver.execute(
                        null,
                        "INSERT OR REPLACE INTO sync_checkpoint VALUES ('collection', 'epoch', '$device', $sequence)",
                        0,
                    ).value
                    if (device == SCOPE.deviceId) {
                        driver.execute(
                            null,
                            "INSERT OR REPLACE INTO sync_scope VALUES " +
                                "('collection', 'epoch', '$device', ${sequence + 1})",
                            0,
                        ).value
                    }
                }
            }
        }
        when (stack) {
            Stack.MANGA -> requireNotNull(mangaHandler).await(inTransaction = true) { insert() }
            Stack.ANIME -> requireNotNull(animeHandler).await(inTransaction = true) { insert() }
        }
    }

    private fun declaration(stack: Stack, sequence: Long, device: String = "remote") = StoredOperation.create(
        Operation(
            SCOPE.collectionId,
            stack,
            SCOPE.dataEpoch,
            device,
            sequence,
            "declaration-$sequence",
            DeclareEdition(EditionKey(SCOPE.collectionId, stack, 1, "/title/$sequence"), "Title $sequence", "Source"),
            context = if (sequence == 1L) emptyMap() else mapOf(device to sequence - 1),
        ),
    )

    private fun emptyCut() = SyncDeliveryCut("snapshot-0", "0".repeat(64), 0, 0, emptyList(), emptyList(), emptyList())

    private companion object {
        val SCOPE = SyncScope("collection", "epoch", "writer")
    }
}
