package aniyomi.data.sync.causal

import aniyomi.domain.sync.causal.ActivityValidation
import aniyomi.domain.sync.causal.ClearHistory
import aniyomi.domain.sync.causal.CycleRef
import aniyomi.domain.sync.causal.DeclareEdition
import aniyomi.domain.sync.causal.DeclareItem
import aniyomi.domain.sync.causal.EditionKey
import aniyomi.domain.sync.causal.HistoryScope
import aniyomi.domain.sync.causal.ItemKey
import aniyomi.domain.sync.causal.Operation
import aniyomi.domain.sync.causal.Payload
import aniyomi.domain.sync.causal.PersistencePoint
import aniyomi.domain.sync.causal.PrivacyControlOutcome
import aniyomi.domain.sync.causal.PrivacyControlReceipt
import aniyomi.domain.sync.causal.PrivacyControlRequest
import aniyomi.domain.sync.causal.PrivacyReceiptVerifier
import aniyomi.domain.sync.causal.ProgressCycles
import aniyomi.domain.sync.causal.RecordActivity
import aniyomi.domain.sync.causal.RedactedActivity
import aniyomi.domain.sync.causal.SetFavorite
import aniyomi.domain.sync.causal.Stack
import aniyomi.domain.sync.causal.StoredOperation
import aniyomi.domain.sync.causal.SyncDeliveryCut
import aniyomi.domain.sync.causal.SyncDeliveryPersistence
import aniyomi.domain.sync.causal.SyncDeliveryPrivacy
import aniyomi.domain.sync.causal.SyncReducer
import aniyomi.domain.sync.causal.SyncScope
import io.kotest.matchers.shouldBe
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.unmockkObject
import io.mockk.verify
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource

class DeliveredSnapshotMergeTest {
    private val scope = SyncScope("collection", "epoch", "receiver")

    private fun operations(stack: Stack, items: Int = 4): List<Event> {
        val key = EditionKey(scope.collectionId, stack, 1, "/remote")
        val payloads: List<Payload> = listOf(DeclareEdition(key, "Remote", "Source")) +
            (0 until items).map { DeclareItem(ItemKey(key.id, "/item/$it"), "Item $it") } +
            SetFavorite(key.id, true)
        return payloads.mapIndexed { index, payload -> event(stack, index.toLong() + 1, payload) }
    }

    private fun event(stack: Stack, sequence: Long, payload: Payload, writer: String = "remote"): Event {
        val stored = StoredOperation.create(
            Operation(
                scope.collectionId,
                stack,
                scope.dataEpoch,
                writer,
                sequence,
                "$writer-${stack.name}-$sequence",
                payload,
                if (sequence == 1L) emptyMap() else mapOf(writer to sequence - 1),
            ),
        )
        return Event(stored, stored.hash, "applied")
    }

    private class MemoryStore(initial: List<Event> = emptyList()) {
        val rows = initial.associateBy { it.decoded.operationId }.toMutableMap()
        val requests = mutableListOf<PrivacyControlRequest>()
        val receipts = mutableListOf<PrivacyControlReceipt>()
        val checkpoints = mutableMapOf<String, Long>()
        val held = mutableSetOf<String>()
        var reads = 0
        private var deferred = false
        val store = mockk<SyncStore>(relaxed = true)

        init {
            every { store.events() } answers {
                reads++
                rows.values.toList()
            }
            every { store.controlRequests() } answers { requests.toList() }
            every { store.controlReceipts() } answers { receipts.toList() }
            every { store.bindings() } returns emptyList()
            every { store.categoryBindings() } returns emptyMap()
            every { store.snapshotLocalTitles() } returns emptyList()
            every { store.snapshotLocalCategories() } returns emptyList()
            every { store.deferProjection } answers { deferred }
            every { store.deferProjection = any() } answers { deferred = firstArg() }
            every { store.projectionEditions } returns null
            every { store.checkpoints() } answers { checkpoints.toMap() }
            every { store.checkpoint(any(), any()) } answers { checkpoints[firstArg()] = secondArg() }
            every { store.insert(any(), any()) } answers {
                val operation = firstArg<StoredOperation>()
                rows[operation.operation.operationId] = Event(operation, secondArg(), "pending")
            }
            every { store.insertReviewed(any()) } answers {
                val incoming = firstArg<Event>()
                rows[incoming.decoded.operationId] = incoming
            }
            every { store.status(any(), any()) } answers {
                val id = firstArg<String>()
                rows[id] = rows.getValue(id).copy(status = secondArg())
            }
            every { store.redact(any()) } answers {
                val operation = firstArg<StoredOperation>()
                val previous = rows.getValue(operation.operation.operationId)
                rows[operation.operation.operationId] = previous.copy(operation = operation)
            }
            every { store.hold(any()) } answers {
                held += firstArg<String>()
                Unit
            }
            every { store.saveControl(any()) } answers {
                requests += firstArg<PrivacyControlRequest>()
                Unit
            }
            every { store.saveControlReceipt(any(), any()) } answers {
                receipts += secondArg<PrivacyControlReceipt>()
                Unit
            }
        }
    }

    private fun engine(stack: Stack, trusted: Boolean = true) = DurableSyncEngine(
        scope,
        stack,
        {},
        "account",
        PrivacyReceiptVerifier { _, _ -> trusted },
    )

    private fun legacy(
        engine: DurableSyncEngine,
        store: SyncStore,
        events: List<Event>,
        controls: List<Pair<PrivacyControlRequest, PrivacyControlReceipt?>> = emptyList(),
    ) {
        engine.validateSnapshotEvents(store, events, controls, true, allowDeliveredOwnSuppression = true)
        engine.validateSnapshotLocalProjection(store, engine.snapshotState(store, events, controls))
        engine.mergeSnapshot(store, events, controls, true, allowDeliveredOwnSuppression = true)
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `fresh merge reduces the large cut once and reads the event log once`(stack: Stack) {
        for (size in listOf(2, 120)) {
            val incoming = operations(stack, size)
            val data = MemoryStore()
            val reductions = mutableListOf<Int>()
            mockkObject(SyncReducer)
            try {
                every { SyncReducer.reduce(any(), any()) } answers {
                    reductions += firstArg<Collection<Operation>>().size
                    callOriginal()
                }
                engine(stack).mergeDeliveredSnapshot(data.store, incoming, emptyList())
            } finally {
                unmockkObject(SyncReducer)
            }
            reductions.filter { it > 0 } shouldBe listOf(incoming.size)
            data.reads shouldBe 1
            data.rows.values.toList() shouldBe incoming
            verify(exactly = 1) {
                data.store.bindings()
                data.store.controlRequests()
                data.store.controlReceipts()
            }
            verify(exactly = 0) { data.store.status(any(), any()) }
        }
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `reviewed merge preserves existing own decisions and matches the legacy oracle`(stack: Stack) {
        val incoming = operations(stack)
        val draft = event(stack, 1, SetFavorite(EditionKey("collection", stack, 1, "/remote").id, false), "receiver")
        val observed = StoredOperation.create(draft.decoded.copy(context = mapOf("remote" to 1L)))
        val own = Event(observed, observed.hash, "applied")
        val initial = listOf(incoming.first(), own)
        val reviewed = MemoryStore(initial)
        val reference = MemoryStore(initial)
        engine(stack).mergeDeliveredSnapshot(reviewed.store, incoming, emptyList())
        legacy(engine(stack), reference.store, incoming)
        reviewed.rows shouldBe reference.rows
        reviewed.checkpoints shouldBe reference.checkpoints
        reviewed.held shouldBe reference.held
        reviewed.rows.getValue(own.decoded.operationId) shouldBe own
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `durable rejections retain the legacy fallback result`(stack: Stack) {
        val rejected = operations(stack).first().copy(status = "rejected")
        val key = EditionKey("collection", stack, 2, "/other")
        val incoming = listOf(event(stack, 1, DeclareEdition(key, "Other", "Source"), "other"))
        val reviewed = MemoryStore(listOf(rejected))
        val reference = MemoryStore(listOf(rejected))
        engine(stack).mergeDeliveredSnapshot(reviewed.store, incoming, emptyList())
        legacy(engine(stack), reference.store, incoming)
        reviewed.rows shouldBe reference.rows
        reviewed.checkpoints shouldBe reference.checkpoints
        reviewed.rows.getValue(rejected.decoded.operationId).status shouldBe "rejected"
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `scope own-stream and forged status are rejected before persistence`(stack: Stack) {
        val valid = operations(stack)
        val wrongEpoch = valid.first().operation.let {
            StoredOperation.create(it.operation.copy(dataEpoch = "foreign"))
        }.let { Event(it, it.hash, "applied") }
        val own = event(stack, 1, valid.first().decoded.payload, "receiver")
        for (incoming in listOf(listOf(wrongEpoch), listOf(own), valid.map { it.copy(status = "pending") })) {
            val data = MemoryStore()
            runCatching { engine(stack).mergeDeliveredSnapshot(data.store, incoming, emptyList()) }
                .isFailure shouldBe true
            data.rows shouldBe emptyMap()
            data.checkpoints shouldBe emptyMap()
        }
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `private payload suppression and authenticated markers retain the legacy result`(stack: Stack) {
        val base = operations(stack, 1)
        val key = ItemKey(EditionKey("collection", stack, 1, "/remote").id, "/item/0")
        val editionCycle = ProgressCycles.editionRoot("collection", stack, key.editionId)
        val cycle = CycleRef(editionCycle, ProgressCycles.itemRoot(editionCycle, key.id))
        val activity = event(
            stack,
            4,
            RecordActivity(
                "history",
                key,
                cycle,
                1000,
                0,
                emptySet(),
                "Private",
                "Private",
            ),
        )
        val clear = event(stack, 5, ClearHistory(HistoryScope()))
        val unsafe = MemoryStore()
        runCatching {
            engine(stack).mergeDeliveredSnapshot(unsafe.store, base + activity + clear, emptyList())
        }.isFailure shouldBe true
        unsafe.rows shouldBe emptyMap()
        val payload = activity.decoded.payload as RecordActivity
        val marker = StoredOperation.create(
            activity.decoded.copy(
                payload = RedactedActivity(
                    activity.decoded.operationId,
                    activity.originalHash,
                    activity.decoded.dot,
                    payload.activityId,
                    editionId = key.editionId,
                    itemId = key.id,
                    itemUrlHash = key.urlHash,
                    validation = ActivityValidation(payload.cycle, 0, emptySet(), null),
                ),
            ),
        )
        val request = PrivacyControlRequest.create("account", marker, clear.operation)
        val receipt = PrivacyControlReceipt(
            request.digest,
            "account",
            "authority",
            PrivacyControlOutcome.SUPPRESSED,
            "fixture-proof",
        )
        val controls = listOf(request to receipt)
        val incoming = base + Event(marker, activity.originalHash, "applied") + clear
        val rejected = MemoryStore()
        runCatching { engine(stack, false).mergeDeliveredSnapshot(rejected.store, incoming, controls) }
            .isFailure shouldBe true
        rejected.rows shouldBe emptyMap()
        val reviewed = MemoryStore()
        val reference = MemoryStore()
        engine(stack).mergeDeliveredSnapshot(reviewed.store, incoming, controls)
        legacy(engine(stack), reference.store, incoming, controls)
        reviewed.rows shouldBe reference.rows
        reviewed.checkpoints shouldBe reference.checkpoints
        reviewed.requests shouldBe reference.requests
        reviewed.receipts shouldBe reference.receipts
        verify(exactly = 1) {
            reviewed.store.historyBarrierApplied()
            reference.store.historyBarrierApplied()
        }

        val previous = base + activity.copy(status = "rejected")
        val retained = MemoryStore(previous)
        val rejectedReference = MemoryStore(previous)
        engine(stack).mergeDeliveredSnapshot(retained.store, incoming, controls)
        legacy(engine(stack), rejectedReference.store, incoming, controls)
        retained.rows shouldBe rejectedReference.rows
        retained.checkpoints shouldBe rejectedReference.checkpoints
        retained.rows.getValue(activity.decoded.operationId).status shouldBe "rejected"

        runBlocking<Unit> {
            SyncSqliteFixture(stack).use { fixture ->
                val verifier = PrivacyReceiptVerifier { _, _ -> true }
                val repository: SyncDeliveryPersistence = when (stack) {
                    Stack.MANGA -> MangaSyncRepository(
                        requireNotNull(fixture.mangaHandler),
                        scope,
                        {},
                        "account",
                        verifier,
                    )
                    Stack.ANIME -> AnimeSyncRepository(
                        requireNotNull(fixture.animeHandler),
                        scope,
                        {},
                        "account",
                        verifier,
                    )
                }
                (base + activity).forEach { repository.receive(it.operation.bytes()) }
                val id = activity.decoded.operationId
                fixture.execute("UPDATE sync_event SET status='rejected' WHERE operation_id='$id'")
                fixture.execute(
                    "UPDATE sync_review_projection_event SET event_status='rejected' WHERE operation_id='$id'",
                )
                val cut = SyncDeliveryCut(
                    "rejected-marker-cut",
                    "c".repeat(64),
                    incoming.size.toLong(),
                    incoming.size.toLong(),
                    incoming.map { it.operation },
                    listOf(SyncDeliveryPrivacy(request, receipt)),
                    emptyList(),
                )
                repository.activateDelivery(cut) { true } shouldBe cut.through
                fixture.scalar("SELECT status FROM sync_event WHERE operation_id='$id'") shouldBe "rejected"
                repository.state().history.eligibleActivities shouldBe emptyMap()
                repository.outbox() shouldBe emptyList()
            }
        }
    }

    private fun SyncSqliteFixture.delivery(failpoint: (PersistencePoint) -> Unit = {}): SyncDeliveryPersistence =
        when (stack) {
            Stack.MANGA -> MangaSyncRepository(requireNotNull(mangaHandler), scope, failpoint, "account")
            Stack.ANIME -> AnimeSyncRepository(requireNotNull(animeHandler), scope, failpoint, "account")
        }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `delivery activation rolls back every stage and can retry the same cut`(stack: Stack) = runBlocking<Unit> {
        for (point in listOf(
            PersistencePoint.EVENT,
            PersistencePoint.PROJECTION,
            PersistencePoint.CHECKPOINT,
            PersistencePoint.DELIVERY_CHECKPOINT,
        )) {
            SyncSqliteFixture(stack).use { fixture ->
                val incoming = operations(stack, 12)
                val cut = SyncDeliveryCut(
                    "reviewed-cut",
                    "a".repeat(64),
                    incoming.size.toLong(),
                    incoming.size.toLong(),
                    incoming.map { it.operation },
                    emptyList(),
                    emptyList(),
                )
                val interrupted = fixture.delivery { if (it == point) error("interrupted") }
                runCatching { interrupted.activateDelivery(cut) { true } }.isFailure shouldBe true
                fixture.scalar("SELECT count(*) FROM sync_event") shouldBe "0"
                fixture.delivery().deliveryRevision { true } shouldBe null
                fixture.delivery().checkpoints() shouldBe emptyMap()
                val restored = fixture.delivery()
                restored.activateDelivery(cut) { true } shouldBe cut.through
                restored.state() shouldBe SyncReducer.reduce(incoming.map { it.decoded })
                restored.outbox() shouldBe emptyList()
                fixture.scalar("SELECT count(*) FROM sync_event WHERE status!='applied'") shouldBe "0"
                fixture.scalar("PRAGMA integrity_check") shouldBe "ok"
                fixture.scalar("PRAGMA foreign_key_check") shouldBe null
            }
        }
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `delivery context invalidation after insertion cannot commit the cut`(stack: Stack) = runBlocking<Unit> {
        SyncSqliteFixture(stack).use { fixture ->
            val incoming = operations(stack, 12)
            val cut = SyncDeliveryCut(
                "stale-cut",
                "b".repeat(64),
                incoming.size.toLong(),
                incoming.size.toLong(),
                incoming.map { it.operation },
                emptyList(),
                emptyList(),
            )
            var current = true
            val repository = fixture.delivery { if (it == PersistencePoint.EVENT) current = false }
            runCatching { repository.activateDelivery(cut) { current } }.isFailure shouldBe true
            fixture.scalar("SELECT count(*) FROM sync_event") shouldBe "0"
            fixture.delivery().deliveryRevision { true } shouldBe null
            fixture.delivery().outbox() shouldBe emptyList()
        }
    }
}
