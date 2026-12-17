package aniyomi.data.sync.causal

import aniyomi.domain.sync.causal.AliasEdition
import aniyomi.domain.sync.causal.AliasItem
import aniyomi.domain.sync.causal.ClearHistory
import aniyomi.domain.sync.causal.DeclareEdition
import aniyomi.domain.sync.causal.DeclareItem
import aniyomi.domain.sync.causal.EditionKey
import aniyomi.domain.sync.causal.HistoryScope
import aniyomi.domain.sync.causal.ImportDecision
import aniyomi.domain.sync.causal.ItemKey
import aniyomi.domain.sync.causal.Operation
import aniyomi.domain.sync.causal.Origin
import aniyomi.domain.sync.causal.PersistencePoint
import aniyomi.domain.sync.causal.PrivacyControlOutcome
import aniyomi.domain.sync.causal.RedactedActivity
import aniyomi.domain.sync.causal.SetFavorite
import aniyomi.domain.sync.causal.Stack
import aniyomi.domain.sync.causal.StoredOperation
import aniyomi.domain.sync.causal.SyncDeliveryCut
import aniyomi.domain.sync.causal.SyncDeliveryPersistence
import aniyomi.domain.sync.causal.SyncDeliveryPrivacy
import aniyomi.domain.sync.causal.SyncDeliveryRecord
import aniyomi.domain.sync.causal.SyncReducer
import aniyomi.domain.sync.causal.SyncScope
import io.kotest.matchers.shouldBe
import io.mockk.every
import io.mockk.mockkObject
import io.mockk.unmockkObject
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Timeout
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource

@Timeout(90)
class DeliveryBatchTest {
    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `ordinary reception and identical retry avoid replaying the global log`(
        stack: Stack,
    ) = runBlocking<Unit> {
        for (size in listOf(8, 256)) {
            SyncSqliteFixture(stack).use { fixture ->
                val repository = fixture.delivery()
                repository.activateDelivery(emptyCut()) { true }
                val first = (1L..128L).map { declaration(stack, it) }
                repository.applyDelivery(0, first.size.toLong(), first.records()) { true }
                val page = (129L until 129L + size).map { declaration(stack, it) }.records(128)
                val reductions = mutableListOf<Int>()
                mockkObject(SyncReducer)
                try {
                    every { SyncReducer.reduce(any(), any()) } answers {
                        reductions += firstArg<Collection<Operation>>().size
                        callOriginal()
                    }
                    repository.applyDelivery(128, 128L + size, page) { true } shouldBe 128L + size
                    reductions shouldBe emptyList()
                    val beforeRetry = reductions.toList()
                    repository.applyDelivery(128, 128L + size, page) { true } shouldBe 128L + size
                    reductions shouldBe beforeRetry
                } finally {
                    unmockkObject(SyncReducer)
                }
                fixture.scalar("SELECT count(*) FROM sync_event") shouldBe (128 + size).toString()
                fixture.scalar("SELECT count(*) FROM sync_event WHERE status != 'applied'") shouldBe "0"
                repository.checkpoints() shouldBe mapOf("remote" to 128L + size)
                repository.outbox() shouldBe emptyList()
                fixture.scalar("PRAGMA integrity_check") shouldBe "ok"
                fixture.scalar("PRAGMA foreign_key_check") shouldBe null
            }
        }
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `existing events and repeated pages preserve exact receipts without adopting own stream`(
        stack: Stack,
    ) = runBlocking<Unit> {
        SyncSqliteFixture(stack).use { fixture ->
            val repository = fixture.delivery()
            repository.activateDelivery(emptyCut()) { true }
            val first = declaration(stack, 1)
            val second = declaration(stack, 2)
            repository.receive(first.bytes())
            val page = listOf(first, second).records()
            repository.applyDelivery(0, 2, page) { true } shouldBe 2L
            repository.applyDelivery(0, 2, page) { true } shouldBe 2L
            runCatching { repository.applyDelivery(2, 3, listOf(first).records(2)) { true } }.isFailure shouldBe true
            repository.deliveryRevision { true } shouldBe 2L
            repository.checkpoints() shouldBe mapOf("remote" to 2L)
            fixture.scalar("SELECT count(*) FROM sync_event") shouldBe "2"
            fixture.scalar("SELECT original_hash FROM sync_event WHERE operation_id='remote-1'") shouldBe first.hash
            fixture.scalar("SELECT hex(projection_bytes) FROM sync_event WHERE operation_id='remote-1'") shouldBe
                first.bytes().joinToString("") { "%02X".format(it) }
            val own = declaration(stack, 1, device = scope.deviceId)
            runCatching { repository.applyDelivery(2, 3, listOf(own).records(2)) { true } }.isFailure shouldBe true
            repository.deliveryRevision { true } shouldBe 2L
            fixture.scalar("SELECT count(*) FROM sync_event") shouldBe "2"
        }
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `changed bytes reused dots private operations and foreign scopes roll back the whole page`(
        stack: Stack,
    ) = runBlocking<Unit> {
        val first = declaration(stack, 1)
        val key = (first.operation.payload as DeclareEdition).key
        val rejected = listOf(
            first.operation.copy(payload = DeclareEdition(key, "Changed", "Source")),
            first.operation.copy(operationId = "different-id"),
            declaration(stack, 2).operation.copy(origin = Origin.INCOGNITO),
            declaration(stack, 2).operation.copy(dataEpoch = "foreign"),
        )
        for (operation in rejected) {
            SyncSqliteFixture(stack).use { fixture ->
                val repository = fixture.delivery()
                repository.activateDelivery(emptyCut()) { true }
                val page = listOf(first, StoredOperation.create(operation)).records()
                runCatching { repository.applyDelivery(0, 2, page) { true } }.isFailure shouldBe true
                repository.deliveryRevision { true } shouldBe 0L
                fixture.scalar("SELECT count(*) FROM sync_event") shouldBe "0"
                fixture.scalar("SELECT count(*) FROM sync_delivery_inbox") shouldBe "0"
                fixture.scalar("SELECT count(*) FROM sync_checkpoint") shouldBe "0"
            }
        }
        for (operation in rejected.take(2)) {
            SyncSqliteFixture(stack).use { fixture ->
                val repository = fixture.delivery()
                repository.activateDelivery(emptyCut()) { true }
                repository.receive(first.bytes())
                runCatching {
                    repository.applyDelivery(0, 1, listOf(StoredOperation.create(operation)).records()) { true }
                }.isFailure shouldBe true
                repository.deliveryRevision { true } shouldBe 0L
                fixture.scalar("SELECT count(*) FROM sync_event") shouldBe "1"
                fixture.scalar("SELECT original_hash FROM sync_event") shouldBe first.hash
            }
        }
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `event projection and checkpoint failures roll back received rows inbox and native projection`(
        stack: Stack,
    ) = runBlocking<Unit> {
        for (failure in listOf(
            PersistencePoint.EVENT,
            PersistencePoint.CHECKPOINT,
            PersistencePoint.PROJECTION,
            PersistencePoint.DELIVERY_CHECKPOINT,
        )) {
            SyncSqliteFixture(stack).use { fixture ->
                var enabled = false
                var events = 0
                val repository = fixture.delivery { point ->
                    if (point == PersistencePoint.EVENT) events++
                    if (enabled && point == failure && (failure != PersistencePoint.EVENT || events == 2)) {
                        error("Injected delivery batch failure")
                    }
                }
                repository.activateDelivery(emptyCut()) { true }
                val (localId) = fixture.seed()
                val key = EditionKey(scope.collectionId, stack, 1, "/title")
                repository.bindEdition(key, localId)
                val incoming = listOf(
                    StoredOperation.create(
                        declaration(stack, 1).operation.copy(payload = DeclareEdition(key, "Title", "Source")),
                    ),
                    StoredOperation.create(
                        declaration(stack, 2).operation.copy(payload = SetFavorite(key.id, true)),
                    ),
                ).records()
                enabled = true
                runCatching { repository.applyDelivery(0, 2, incoming) { true } }.isFailure shouldBe true
                repository.deliveryRevision { true } shouldBe 0L
                fixture.scalar("SELECT count(*) FROM sync_event") shouldBe "0"
                fixture.scalar("SELECT count(*) FROM sync_delivery_inbox") shouldBe "0"
                fixture.scalar("SELECT count(*) FROM sync_checkpoint") shouldBe "0"
                fixture.scalar("SELECT favorite FROM ${fixture.titleTable} WHERE id=$localId") shouldBe "0"
                enabled = false
                repository.applyDelivery(0, 2, incoming) { true } shouldBe 2L
                fixture.scalar("SELECT favorite FROM ${fixture.titleTable} WHERE id=$localId") shouldBe "1"
                fixture.scalar("SELECT count(*) FROM sync_event") shouldBe "2"
                fixture.scalar("PRAGMA integrity_check") shouldBe "ok"
            }
        }
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `a batch missing a causal predecessor cannot advance its durable cursor`(stack: Stack) = runBlocking<Unit> {
        SyncSqliteFixture(stack).use { fixture ->
            val repository = fixture.delivery()
            repository.activateDelivery(emptyCut()) { true }
            runCatching {
                repository.applyDelivery(0, 1, listOf(declaration(stack, 2)).records()) { true }
            }.isFailure shouldBe true
            repository.deliveryRevision { true } shouldBe 0L
            fixture.scalar("SELECT count(*) FROM sync_event") shouldBe "0"
            fixture.scalar("SELECT count(*) FROM sync_checkpoint") shouldBe "0"
        }
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `mixed pages retain authenticated privacy reconciliation and never persist the suppressed history payload`(
        stack: Stack,
    ) = runBlocking<Unit> {
        ControlledPrivacyAuthority().use { authority ->
            SyncSqliteFixture(stack).use { sender ->
                SyncSqliteFixture(stack).use { receiver ->
                    val source = sender.controlledRepository(authority)
                    val destination = receiver.controlledRepository(authority, "tablet") as SyncDeliveryPersistence
                    destination.activateDelivery(emptyCut()) { true }
                    val keys = sender.prepare(source)
                    val declarations = source.outbox()
                    authority.enroll("account", SyncScope("collection", "epoch", "phone"), stack)
                    declarations.forEach {
                        source.acknowledge(requireNotNull(authority.publish("account", "phone", it.bytes())))
                    }
                    val activity = source.author(keys.activity("suppressed-batch-history"), operationId = "private")
                    val barrier = source.author(ClearHistory(HistoryScope()), operationId = "barrier")
                    val request = source.preparePrivacyControls().single()
                    val receipt = authority.reconcile("account", "phone", request)
                    receipt.outcome shouldBe PrivacyControlOutcome.CANCELLED
                    val privacy = SyncDeliveryPrivacy(request, receipt)
                    val records = declarations.records() +
                        SyncDeliveryRecord(3, request.marker, activity.hash, privacy) +
                        SyncDeliveryRecord(4, barrier)
                    destination.applyDelivery(0, 4, records) { true } shouldBe 4L
                    destination.applyDelivery(0, 4, records) { true } shouldBe 4L
                    destination.checkpoints() shouldBe mapOf("phone" to 4L)
                    destination.privacyReceipts().single() shouldBe receipt
                    destination.state().history.eligibleActivities shouldBe emptyMap()
                    destination.state().appliedOperationIds shouldBe setOf(
                        declarations[0].operation.operationId,
                        declarations[1].operation.operationId,
                        activity.operation.operationId,
                        barrier.operation.operationId,
                    )
                    val bytes = receiver.scalar(
                        "SELECT CAST(projection_bytes AS TEXT) FROM sync_event WHERE operation_id='private'",
                    )!!
                    (StoredOperation.decode(bytes.toByteArray()).operation.payload is RedactedActivity) shouldBe true
                    bytes.contains("Secret activity") shouldBe false
                    receiver.scalar("SELECT count(*) FROM ${receiver.historyTable}") shouldBe "0"
                    receiver.scalar("PRAGMA integrity_check") shouldBe "ok"
                    receiver.scalar("PRAGMA foreign_key_check") shouldBe null
                }
            }
        }
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `only fresh imported activity may batch among history sensitive families`(
        stack: Stack,
    ) = runBlocking<Unit> {
        for (kind in listOf("activity", "barrier", "edition-alias", "item-alias", "imported-activity")) {
            SyncSqliteFixture(stack).use { sender ->
                SyncSqliteFixture(stack).use { receiver ->
                    val source = sender.repository()
                    val keys = sender.prepare(source)
                    when (kind) {
                        "activity" -> source.author(keys.activity("guarded-history"))
                        "barrier" -> source.author(ClearHistory(HistoryScope()))
                        "edition-alias" -> {
                            val other = EditionKey(scope.collectionId, stack, 1, "/other")
                            source.author(DeclareEdition(other, "Other", "Source"))
                            source.author(AliasEdition(keys.edition, other, "verified-redirect"))
                        }
                        "item-alias" -> {
                            val other = ItemKey(keys.edition.id, "/other-item")
                            source.author(DeclareItem(other, "Other item"))
                            source.author(AliasItem(keys.item, other, "verified-redirect"))
                        }
                        else -> source.author(
                            ImportDecision(
                                "b".repeat(64),
                                "reviewed-decision",
                                emptySet(),
                                activity = keys.activity("imported"),
                            ),
                            origin = Origin.IMPORT,
                        )
                    }
                    val page = source.outbox().records()
                    val destination = receiver.delivery()
                    destination.activateDelivery(emptyCut()) { true }
                    var reductions = 0
                    mockkObject(SyncReducer)
                    try {
                        every { SyncReducer.reduce(any(), any()) } answers {
                            reductions++
                            callOriginal()
                        }
                        destination.applyDelivery(0, page.size.toLong(), page) { true } shouldBe page.size.toLong()
                        if (kind == "imported-activity" || kind == "activity") {
                            reductions shouldBe 0
                        } else {
                            (reductions in 1..2) shouldBe true
                        }
                    } finally {
                        unmockkObject(SyncReducer)
                    }
                    destination.state() shouldBe source.state()
                    destination.deliveryRevision { true } shouldBe page.size.toLong()
                    destination.outbox() shouldBe emptyList()
                    receiver.scalar("PRAGMA integrity_check") shouldBe "ok"
                }
            }
        }
    }

    private fun SyncSqliteFixture.delivery(failpoint: (PersistencePoint) -> Unit = {}): SyncDeliveryPersistence =
        when (stack) {
            Stack.MANGA -> MangaSyncRepository(requireNotNull(mangaHandler), scope, failpoint, "owner")
            Stack.ANIME -> AnimeSyncRepository(requireNotNull(animeHandler), scope, failpoint, "owner")
        }

    private fun declaration(stack: Stack, sequence: Long, device: String = "remote") = StoredOperation.create(
        Operation(
            scope.collectionId,
            stack,
            scope.dataEpoch,
            device,
            sequence,
            "$device-$sequence",
            DeclareEdition(EditionKey(scope.collectionId, stack, 1, "/title/$sequence"), "Title $sequence", "Source"),
            context = if (sequence == 1L) emptyMap() else mapOf(device to sequence - 1),
        ),
    )

    private fun List<StoredOperation>.records(after: Long = 0) = mapIndexed { index, stored ->
        SyncDeliveryRecord(after + index + 1, stored)
    }

    private fun emptyCut() = SyncDeliveryCut("snapshot-0", "0".repeat(64), 0, 0, emptyList(), emptyList(), emptyList())

    private companion object {
        val scope = SyncScope("collection", "epoch", "writer")
    }
}
