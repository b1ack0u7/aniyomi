package aniyomi.data.sync.causal

import aniyomi.domain.sync.causal.AliasEdition
import aniyomi.domain.sync.causal.ClearHistory
import aniyomi.domain.sync.causal.CycleRef
import aniyomi.domain.sync.causal.DeclareEdition
import aniyomi.domain.sync.causal.EditionKey
import aniyomi.domain.sync.causal.Field
import aniyomi.domain.sync.causal.FieldRef
import aniyomi.domain.sync.causal.HistoryScope
import aniyomi.domain.sync.causal.ImportDecision
import aniyomi.domain.sync.causal.Operation
import aniyomi.domain.sync.causal.Origin
import aniyomi.domain.sync.causal.PersistencePoint
import aniyomi.domain.sync.causal.PrivacyControlOutcome
import aniyomi.domain.sync.causal.PrivacyReceiptVerifier
import aniyomi.domain.sync.causal.RedactedActivity
import aniyomi.domain.sync.causal.ResetProgress
import aniyomi.domain.sync.causal.SetCompletion
import aniyomi.domain.sync.causal.SetFavorite
import aniyomi.domain.sync.causal.Stack
import aniyomi.domain.sync.causal.StoredOperation
import aniyomi.domain.sync.causal.SyncDeliveryCut
import aniyomi.domain.sync.causal.SyncDeliveryPersistence
import aniyomi.domain.sync.causal.SyncDeliveryPrivacy
import aniyomi.domain.sync.causal.SyncDeliveryRecord
import aniyomi.domain.sync.causal.SyncReducer
import aniyomi.domain.sync.causal.SyncScope
import aniyomi.domain.sync.causal.Value
import io.kotest.matchers.shouldBe
import io.mockk.every
import io.mockk.mockkConstructor
import io.mockk.mockkObject
import io.mockk.unmockkConstructor
import io.mockk.unmockkObject
import io.mockk.verify
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Timeout
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource

@Timeout(90)
class DeliveryHistoryBatchTest {
    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `fresh imported history and field decisions reduce per page without authoring a local stream`(
        stack: Stack,
    ) = runBlocking<Unit> {
        SyncSqliteFixture(stack).use { sender ->
            SyncSqliteFixture(stack).use { receiver ->
                val source = sender.repository()
                val keys = sender.prepare(source)
                val baseline = source.outbox()
                val incoming = (0..31).map { index ->
                    source.author(
                        ImportDecision(
                            "b".repeat(64),
                            "history-decision-$index",
                            emptySet(),
                            activity = keys.activity("imported-$index").copy(occurredAtUtcMs = 40_000L + index),
                        ),
                        origin = Origin.IMPORT,
                    )
                } + source.author(
                    ImportDecision(
                        "b".repeat(64),
                        "field-decision",
                        emptySet(),
                        field = FieldRef(Field.FAVORITE, keys.edition.id),
                        choice = Value.BooleanValue(true),
                    ),
                    origin = Origin.IMPORT,
                )
                val target = receiver.delivery()
                receiver.prepareReceiver(target, keys)
                target.applyDelivery(0, 2, baseline.records()) { true }
                val sizes = mutableListOf<Int>()
                mockkObject(SyncReducer)
                try {
                    every { SyncReducer.reduce(any(), any()) } answers {
                        sizes += firstArg<Collection<Operation>>().size
                        callOriginal()
                    }
                    target.applyDelivery(2, 35, incoming.records(2)) { true } shouldBe 35L
                    sizes shouldBe emptyList()
                    val beforeRetry = sizes.toList()
                    target.applyDelivery(2, 35, incoming.records(2)) { true } shouldBe 35L
                    sizes shouldBe beforeRetry
                } finally {
                    unmockkObject(SyncReducer)
                }
                target.state() shouldBe source.state()
                target.checkpoints() shouldBe mapOf("phone" to 35L)
                target.outbox() shouldBe emptyList()
                receiver.scalar("SELECT count(*) FROM sync_outbox") shouldBe "0"
                receiver.scalar("SELECT favorite FROM ${receiver.titleTable}") shouldBe "1"
                receiver.scalar("PRAGMA integrity_check") shouldBe "ok"
            }
        }
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `activity pages match sequential delivery across static barriers imports and progress resets`(
        stack: Stack,
    ) = runBlocking<Unit> {
        for (mode in listOf(
            "activity",
            "imported",
            "barrier-aware",
            "barrier-unaware",
            "reset",
            "imported-barrier-aware",
            "imported-barrier-unaware",
        )) {
            SyncSqliteFixture(stack).use { sender ->
                val source = sender.repository()
                val keys = sender.prepare(source)
                val baseline = source.outbox().toMutableList()
                val barrier = if (mode.contains("barrier")) {
                    source.author(ClearHistory(HistoryScope()), operationId = "preceding-barrier")
                        .also { baseline += it }
                } else {
                    null
                }
                val page = buildList {
                    repeat(4) { index ->
                        if (mode == "reset" && index == 2) {
                            add(source.author(ResetProgress(keys.edition.id, keys.item.id, keys.cycle)))
                        }
                        val cycle = if (mode == "reset" && index >= 2) {
                            source.state().itemCycles.getValue(keys.item.id)
                        } else {
                            keys.cycle
                        }
                        val activity = keys.activity("history-$index").copy(
                            cycle = cycle,
                            occurredAtUtcMs = 20_000L + index,
                            observedBarriers = if (mode.endsWith("barrier-aware")) {
                                setOf(requireNotNull(barrier).operation.operationId)
                            } else {
                                emptySet()
                            },
                        )
                        val stored = if (mode.startsWith("imported")) {
                            source.author(
                                ImportDecision("b".repeat(64), "decision-$index", emptySet(), activity = activity),
                                origin = Origin.IMPORT,
                            )
                        } else {
                            source.author(activity)
                        }
                        add(stored)
                    }
                    add(source.author(SetFavorite(keys.edition.id, true)))
                }
                compareWithSequential(stack, keys, baseline.records(), page.records(baseline.size.toLong()))
            }
        }
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `activity after a confirmed cancellation preserves proof and physical erasure on both delivery paths`(
        stack: Stack,
    ) = runBlocking<Unit> {
        ControlledPrivacyAuthority().use { authority ->
            SyncSqliteFixture(stack).use { sender ->
                val source = sender.controlledRepository(authority)
                val keys = sender.prepare(source)
                val declarations = source.outbox()
                authority.enroll("account", SyncScope("collection", "epoch", "phone"), stack)
                declarations.forEach {
                    source.acknowledge(requireNotNull(authority.publish("account", "phone", it.bytes())))
                }
                val cancelled = source.author(keys.activity("cancelled"), operationId = "cancelled-original")
                val barrier = source.author(ClearHistory(HistoryScope()), operationId = "confirmed-barrier")
                val request = source.preparePrivacyControls().single()
                val receipt = authority.reconcile("account", "phone", request)
                receipt.outcome shouldBe PrivacyControlOutcome.CANCELLED
                source.reconcilePrivacy(request, receipt)
                val baseline = declarations.records() +
                    SyncDeliveryRecord(3, request.marker, cancelled.hash, SyncDeliveryPrivacy(request, receipt)) +
                    SyncDeliveryRecord(4, barrier)
                val incoming = (0..3).map { index ->
                    source.author(
                        keys.activity("after-cancellation-$index").copy(
                            occurredAtUtcMs = 30_000L + index,
                            observedBarriers = setOf(barrier.operation.operationId),
                        ),
                    )
                }
                compareWithSequential(
                    stack,
                    keys,
                    baseline,
                    incoming.records(4),
                    verifier = authority.verifier("account"),
                )
            }
        }
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `a late failure rolls back activity bytes redaction native state and delivery checkpoint`(
        stack: Stack,
    ) = runBlocking<Unit> {
        for (point in listOf(
            PersistencePoint.EVENT,
            PersistencePoint.CHECKPOINT,
            PersistencePoint.PROJECTION,
            PersistencePoint.DELIVERY_CHECKPOINT,
        )) {
            SyncSqliteFixture(stack).use { sender ->
                SyncSqliteFixture(stack).use { receiver ->
                    val source = sender.repository()
                    val keys = sender.prepare(source)
                    val baseline = source.outbox() + source.author(ClearHistory(HistoryScope()), operationId = "clear")
                    val hidden = source.author(
                        ImportDecision("b".repeat(64), "hidden", emptySet(), activity = keys.activity("hidden")),
                        origin = Origin.IMPORT,
                        operationId = "hidden-original",
                    )
                    val changed = source.author(SetFavorite(keys.edition.id, true))
                    var fail = false
                    var events = 0
                    val destination = receiver.delivery(failpoint = { current ->
                        if (fail && current == PersistencePoint.EVENT) events++
                        if (fail && current == point && (point != PersistencePoint.EVENT || events == 2)) {
                            error("Injected history delivery failure")
                        }
                    })
                    receiver.prepareReceiver(destination, keys)
                    destination.applyDelivery(0, 3, baseline.records()) { true }
                    val beforeEvents = receiver.eventRows()
                    val beforeNative = receiver.nativeRows()
                    val beforeState = destination.state()
                    val page = listOf(hidden, changed).records(3)
                    fail = true
                    runCatching { destination.applyDelivery(3, 5, page) { true } }.isFailure shouldBe true
                    receiver.eventRows() shouldBe beforeEvents
                    receiver.nativeRows() shouldBe beforeNative
                    destination.state() shouldBe beforeState
                    destination.deliveryRevision { true } shouldBe 3L
                    destination.checkpoints() shouldBe mapOf("phone" to 3L)
                    fail = false
                    destination.applyDelivery(3, 5, page) { true } shouldBe 5L
                    val hiddenProjection = receiver.scalar(
                        "SELECT CAST(projection_bytes AS TEXT) FROM sync_event WHERE operation_id='hidden-original'",
                    )!!
                    (StoredOperation.decode(hiddenProjection.toByteArray()).operation.payload is RedactedActivity)
                        .shouldBe(true)
                    hiddenProjection.contains("Secret activity") shouldBe false
                    receiver.scalar("SELECT count(*) FROM ${receiver.historyTable}") shouldBe "0"
                    receiver.scalar("SELECT favorite FROM ${receiver.titleTable}") shouldBe "1"
                    receiver.scalar("PRAGMA integrity_check") shouldBe "ok"
                }
            }
        }
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `an invalid progress cycle cannot become applicable merely by joining an activity page`(
        stack: Stack,
    ) = runBlocking<Unit> {
        SyncSqliteFixture(stack).use { sender ->
            val source = sender.repository()
            val keys = sender.prepare(source)
            val baseline = source.outbox()
            val first = source.author(
                ImportDecision("b".repeat(64), "first", emptySet(), activity = keys.activity("valid")),
                origin = Origin.IMPORT,
                operationId = "first-activity",
            )
            val second = StoredOperation.create(
                first.operation.copy(
                    sequence = first.operation.sequence + 1,
                    operationId = "invalid-progress",
                    origin = Origin.LOCAL_PUBLIC,
                    payload = SetCompletion(
                        keys.edition.id,
                        keys.item.id,
                        CycleRef("unknown-cycle", "unknown-item-cycle"),
                        value = true,
                        manual = true,
                    ),
                    context = mapOf("phone" to first.operation.sequence),
                ),
            )
            SyncSqliteFixture(stack).use { candidate ->
                SyncSqliteFixture(stack).use { reference ->
                    val target = candidate.delivery()
                    val sequential = reference.delivery()
                    candidate.prepareReceiver(target, keys)
                    reference.prepareReceiver(sequential, keys)
                    target.applyDelivery(0, 2, baseline.records()) { true }
                    sequential.applyDelivery(0, 2, baseline.records()) { true }
                    val before = candidate.eventRows()
                    val page = listOf(first, second).records(2)
                    runCatching { target.applyDelivery(2, 4, page) { true } }.isFailure shouldBe true
                    sequential.applyDelivery(2, 3, listOf(page[0])) { true }
                    runCatching { sequential.applyDelivery(3, 4, listOf(page[1])) { true } }.isFailure shouldBe true
                    candidate.eventRows() shouldBe before
                    target.deliveryRevision { true } shouldBe 2L
                    candidate.scalar("SELECT count(*) FROM ${candidate.historyTable}") shouldBe "0"
                    candidate.scalar("SELECT count(*) FROM sync_delivery_inbox") shouldBe "2"
                }
            }
        }
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `a later unique checkpoint cannot resurrect bytes quarantined by an intermediate conflict`(
        stack: Stack,
    ) = runBlocking<Unit> {
        SyncSqliteFixture(stack).use { sender ->
            val source = sender.repository()
            val keys = sender.prepare(source)
            val start = source.author(keys.activity("ambiguous"), operationId = "activity-start")
            val baseline = source.outbox()
            fun continuation(
                writer: String,
                sequence: Long,
                id: String,
                checkpoint: Long,
                time: Long,
                context: Map<String, Long>,
            ) = StoredOperation.create(
                start.operation.copy(
                    deviceId = writer,
                    sequence = sequence,
                    operationId = id,
                    context = context,
                    payload = keys.activity("ambiguous").copy(
                        checkpoint = checkpoint,
                        occurredAtUtcMs = time,
                        startOperationId = start.operation.operationId,
                    ),
                ),
            )
            val incoming = listOf(
                continuation("left", 1, "checkpoint-left", 1, 20_000, mapOf("phone" to 3L)),
                continuation("right", 1, "checkpoint-right", 1, 21_000, mapOf("phone" to 3L)),
                continuation(
                    "left",
                    2,
                    "later-unique-checkpoint",
                    2,
                    22_000,
                    mapOf("phone" to 3L, "left" to 1L, "right" to 1L),
                ),
            )
            compareWithSequential(
                stack,
                keys,
                baseline.records(),
                incoming.records(3),
                invalid = setOf("ambiguous"),
                expectOrdered = true,
            )
        }
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `explicit history recovery cannot retain bytes suppressed earlier in the same page`(
        stack: Stack,
    ) = runBlocking<Unit> {
        SyncSqliteFixture(stack).use { sender ->
            val source = sender.repository()
            val keys = sender.prepare(source)
            val barrier = source.author(ClearHistory(HistoryScope()), operationId = "prior-clear")
            val baseline = source.outbox()
            val first = source.author(
                ImportDecision("b".repeat(64), "unreviewed", emptySet(), activity = keys.activity("same-history")),
                origin = Origin.IMPORT,
                operationId = "suppressed-import",
            )
            val basis = setOf(barrier.operation.operationId)
            val recovered = source.author(
                ImportDecision(
                    "b".repeat(64),
                    "explicitly-reviewed",
                    basis,
                    recoverHistory = true,
                    activity = keys.activity("same-history"),
                ),
                basis = basis,
                origin = Origin.IMPORT,
                operationId = "reviewed-import",
            )
            compareWithSequential(
                stack,
                keys,
                baseline.records(),
                listOf(first, recovered).records(3),
                expectOrdered = true,
            )
        }
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `pending privacy boundaries activated by a page keep the ordered fallback`(stack: Stack) = runBlocking<Unit> {
        for (kind in listOf("barrier", "alias")) {
            SyncSqliteFixture(stack).use { sender ->
                val source = sender.repository()
                val keys = sender.prepare(source)
                val baseline = source.outbox()
                val other = EditionKey(scope.collectionId, stack, 1, "/other")
                val queued = StoredOperation.create(
                    baseline.last().operation.copy(
                        deviceId = "deferred",
                        sequence = 1,
                        operationId = "pending-boundary",
                        context = mapOf("phone" to 3L),
                        payload = if (kind == "barrier") {
                            ClearHistory(HistoryScope())
                        } else {
                            AliasEdition(keys.edition, other, "verified-redirect")
                        },
                    ),
                )
                val first = source.author(
                    if (kind == "barrier") {
                        SetFavorite(keys.edition.id, true)
                    } else {
                        DeclareEdition(other, "Other", "Source")
                    },
                )
                val activity = source.author(
                    ImportDecision("b".repeat(64), "fresh", emptySet(), activity = keys.activity("new-import")),
                    origin = Origin.IMPORT,
                )
                compareWithSequential(
                    stack,
                    keys,
                    baseline.records(),
                    listOf(first, activity).records(2),
                    queued = queued,
                    expectOrdered = true,
                )
            }
        }
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `activity and decision identity collisions including field only imports keep the ordered fallback`(
        stack: Stack,
    ) = runBlocking<Unit> {
        for (mode in listOf("old-activity", "old-decision", "page-decision", "page-activity")) {
            SyncSqliteFixture(stack).use { sender ->
                val source = sender.repository()
                val keys = sender.prepare(source)
                val baseline = source.outbox().toMutableList()
                val incoming = mutableListOf<StoredOperation>()
                fun fieldDecision() = ImportDecision(
                    "b".repeat(64),
                    "shared-decision",
                    emptySet(),
                    field = FieldRef(Field.FAVORITE, keys.edition.id),
                    choice = Value.BooleanValue(true),
                )
                when (mode) {
                    "old-activity" -> baseline += source.author(keys.activity("shared-activity"))
                    "old-decision" -> baseline += source.author(fieldDecision(), origin = Origin.IMPORT)
                    "page-decision" -> incoming += source.author(fieldDecision(), origin = Origin.IMPORT)
                    "page-activity" -> incoming += source.author(
                        ImportDecision(
                            "b".repeat(64),
                            "first-decision",
                            emptySet(),
                            activity = keys.activity("shared-activity").copy(occurredAtUtcMs = 15_000),
                        ),
                        origin = Origin.IMPORT,
                    )
                }
                incoming += source.author(
                    ImportDecision(
                        "b".repeat(64),
                        "shared-decision",
                        emptySet(),
                        activity = keys.activity("shared-activity"),
                    ),
                    origin = Origin.IMPORT,
                )
                incoming += source.author(SetFavorite(keys.edition.id, false))
                compareWithSequential(
                    stack,
                    keys,
                    baseline.records(),
                    incoming.records(baseline.size.toLong()),
                    expectOrdered = true,
                )
            }
        }
    }

    private suspend fun compareWithSequential(
        stack: Stack,
        keys: PrivacyKeys,
        baseline: List<SyncDeliveryRecord>,
        page: List<SyncDeliveryRecord>,
        verifier: PrivacyReceiptVerifier = PrivacyReceiptVerifier.Reject,
        invalid: Set<String> = emptySet(),
        queued: StoredOperation? = null,
        expectOrdered: Boolean = false,
    ) {
        SyncSqliteFixture(stack).use { candidate ->
            val target = candidate.delivery(verifier)
            candidate.prepareReceiver(target, keys)
            val baselineThrough = baseline.last().revision
            target.applyDelivery(0, baselineThrough, baseline) { true }
            queued?.let { target.receive(it.bytes()) }
            mockkConstructor(DurableSyncEngine::class)
            try {
                every { anyConstructed<DurableSyncEngine>().tryReceiveIndexedDelivery(any(), any()) } returns false
                every { anyConstructed<DurableSyncEngine>().tryReceiveDeliveryBatch(any(), any()) } returns false
                SyncSqliteFixture(stack).use { reference ->
                    val sequential = reference.delivery(verifier)
                    reference.prepareReceiver(sequential, keys)
                    sequential.applyDelivery(0, baselineThrough, baseline) { true }
                    queued?.let { sequential.receive(it.bytes()) }
                    val through = page.last().revision
                    if (expectOrdered) {
                        var reductions = 0
                        mockkObject(SyncReducer)
                        try {
                            every { SyncReducer.reduce(any(), any()) } answers {
                                reductions++
                                callOriginal()
                            }
                            target.applyDelivery(baselineThrough, through, page) { true } shouldBe through
                            (reductions >= page.size + 1) shouldBe true
                        } finally {
                            unmockkObject(SyncReducer)
                        }
                    } else {
                        target.applyDelivery(baselineThrough, through, page) { true } shouldBe through
                    }
                    sequential.applyDelivery(baselineThrough, through, page) { true } shouldBe through
                    verify(atLeast = 1) {
                        anyConstructed<DurableSyncEngine>().tryReceiveDeliveryBatch(any(), any())
                    }
                    target.state() shouldBe sequential.state()
                    if (invalid.isNotEmpty()) {
                        target.state().history.invalidActivities shouldBe invalid
                        target.state().history.eligibleActivities shouldBe emptyMap()
                        candidate.scalar("SELECT count(*) FROM ${candidate.historyTable}") shouldBe "0"
                    }
                    target.checkpoints() shouldBe sequential.checkpoints()
                    target.privacyReceipts() shouldBe sequential.privacyReceipts()
                    candidate.eventRows() shouldBe reference.eventRows()
                    candidate.nativeRows() shouldBe reference.nativeRows()
                    target.deliveryRevision { true } shouldBe through
                    target.outbox() shouldBe emptyList()
                    val beforeRetry = candidate.eventRows()
                    target.applyDelivery(baselineThrough, through, page) { true } shouldBe through
                    candidate.eventRows() shouldBe beforeRetry
                    candidate.scalar("PRAGMA integrity_check") shouldBe "ok"
                    candidate.scalar("PRAGMA foreign_key_check") shouldBe null
                }
            } finally {
                unmockkConstructor(DurableSyncEngine::class)
            }
        }
    }

    private suspend fun SyncSqliteFixture.prepareReceiver(repository: SyncDeliveryPersistence, keys: PrivacyKeys) {
        repository.activateDelivery(emptyCut()) { true }
        val (title, item) = seed()
        repository.bindEdition(keys.edition, title)
        repository.bindItem(keys.item, item)
    }

    private suspend fun SyncSqliteFixture.eventRows() = rows(
        "SELECT e.operation_id, w.writer_id, e.sequence, e.original_hash, hex(e.projection_bytes), e.status " +
            "FROM sync_event AS e JOIN sync_writer_key AS w ON w.id = e.writer_rowid ORDER BY e.operation_id",
        6,
    )

    private suspend fun SyncSqliteFixture.nativeRows(): List<List<String?>> {
        val timestamp = if (stack == Stack.MANGA) "last_read" else "last_seen"
        return rows("SELECT favorite FROM $titleTable ORDER BY id", 1) +
            rows("SELECT $progressColumn, $completionColumn FROM $itemTable ORDER BY id", 2) +
            rows("SELECT $timestamp FROM $historyTable ORDER BY id", 1)
    }

    private fun SyncSqliteFixture.delivery(
        verifier: PrivacyReceiptVerifier = PrivacyReceiptVerifier.Reject,
        failpoint: (PersistencePoint) -> Unit = {},
    ): SyncDeliveryPersistence = when (stack) {
        Stack.MANGA -> MangaSyncRepository(requireNotNull(mangaHandler), scope, failpoint, "account", verifier)
        Stack.ANIME -> AnimeSyncRepository(requireNotNull(animeHandler), scope, failpoint, "account", verifier)
    }

    private fun List<StoredOperation>.records(after: Long = 0) = mapIndexed { index, stored ->
        SyncDeliveryRecord(after + index + 1, stored)
    }

    private fun emptyCut() = SyncDeliveryCut("snapshot-0", "0".repeat(64), 0, 0, emptyList(), emptyList(), emptyList())

    private companion object {
        val scope = SyncScope("collection", "epoch", "tablet")
    }
}
