package aniyomi.data.sync.causal

import aniyomi.domain.sync.causal.CycleRef
import aniyomi.domain.sync.causal.DeclareEdition
import aniyomi.domain.sync.causal.DeclareItem
import aniyomi.domain.sync.causal.EditionKey
import aniyomi.domain.sync.causal.Field
import aniyomi.domain.sync.causal.FieldRef
import aniyomi.domain.sync.causal.ImportDecision
import aniyomi.domain.sync.causal.ItemKey
import aniyomi.domain.sync.causal.Operation
import aniyomi.domain.sync.causal.Origin
import aniyomi.domain.sync.causal.Payload
import aniyomi.domain.sync.causal.PersistencePoint
import aniyomi.domain.sync.causal.Position
import aniyomi.domain.sync.causal.ProgressCycles
import aniyomi.domain.sync.causal.ResetProgress
import aniyomi.domain.sync.causal.ResolveConflict
import aniyomi.domain.sync.causal.Stack
import aniyomi.domain.sync.causal.StoredOperation
import aniyomi.domain.sync.causal.SyncDeliveryCut
import aniyomi.domain.sync.causal.SyncDeliveryPersistence
import aniyomi.domain.sync.causal.SyncDeliveryRecord
import aniyomi.domain.sync.causal.SyncReducer
import aniyomi.domain.sync.causal.SyncScope
import aniyomi.domain.sync.causal.Value
import io.kotest.matchers.shouldBe
import io.mockk.every
import io.mockk.mockkObject
import io.mockk.unmockkObject
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Timeout
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource

@Timeout(90)
class DeliveryContinuationBatchTest {
    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `imported progress pages avoid global replay as unrelated title history grows`(
        stack: Stack,
    ) = runBlocking<Unit> {
        SyncSqliteFixture(stack).use { fixture ->
            val repository = fixture.delivery()
            repository.activateDelivery(emptyCut()) { true }
            val stream = Stream(stack)
            var cursor = 0L
            for (size in listOf(8, 128)) {
                val unrelated = (0 until size).map { index ->
                    val key = stream.edition("unrelated-$size-$index")
                    stream.append(DeclareEdition(key, "Unrelated", "Source"))
                }
                repository.applyDelivery(cursor, cursor + size, unrelated.records(cursor)) { true }
                cursor += size
                val title = stream.edition("title-$size")
                val first = ItemKey(title.id, "/first")
                val second = ItemKey(title.id, "/second")
                val before = stream.operations.size
                stream.append(DeclareEdition(title, "Title", "Source"))
                stream.append(DeclareItem(first, "First"))
                stream.append(DeclareItem(second, "Second"))
                for (item in listOf(first, second)) {
                    val cycle = stream.cycle(item)
                    stream.importField(
                        FieldRef(Field.COMPLETION, title.id, item.id, cycle = cycle),
                        Value.BooleanValue(false),
                    )
                    stream.importField(FieldRef(Field.BOOKMARK, title.id, item.id), Value.BooleanValue(true))
                    stream.importField(stream.continuation(title), Value.NullableIdValue(item.id))
                    val position = if (stack == Stack.MANGA) Position.Pages(3) else Position.Milliseconds(3000)
                    stream.importField(
                        FieldRef(Field.POSITION, title.id, item.id, cycle = cycle),
                        Value.PositionValue(
                            position,
                            ProgressCycles.importBranch(source, "decision-${stream.operations.size}"),
                        ),
                    )
                }
                val page = stream.operations.drop(before)
                val calls = mutableListOf<Int>()
                mockkObject(SyncReducer)
                try {
                    every { SyncReducer.reduce(any(), any()) } answers {
                        calls += firstArg<Collection<Operation>>().size
                        callOriginal()
                    }
                    repository.applyDelivery(cursor, cursor + page.size, page.records(cursor)) { true }
                    repository.applyDelivery(cursor, cursor + page.size, page.records(cursor)) { true }
                    calls shouldBe emptyList()
                } finally {
                    unmockkObject(SyncReducer)
                }
                cursor += page.size
                val expected = SyncReducer.reduce(stream.operations.map { it.operation })
                expected.rejected shouldBe emptyMap()
                expected.pendingOperationIds shouldBe emptySet()
                repository.state() shouldBe expected
                expected.registers.getValue(stream.continuation(title)).candidates.size shouldBe 2
                repository.deliveryRevision { true } shouldBe cursor
                repository.checkpoints() shouldBe mapOf("remote" to cursor)
                repository.outbox() shouldBe emptyList()
            }
            fixture.scalar("PRAGMA integrity_check") shouldBe "ok"
            fixture.scalar("PRAGMA foreign_key_check") shouldBe null
        }
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `continuation conflicts resolution and progress resets match full replay`(stack: Stack) = runBlocking<Unit> {
        SyncSqliteFixture(stack).use { fixture ->
            val repository = fixture.delivery()
            repository.activateDelivery(emptyCut()) { true }
            val stream = Stream(stack)
            val title = stream.edition("title")
            val first = ItemKey(title.id, "/first")
            val second = ItemKey(title.id, "/second")
            stream.append(DeclareEdition(title, "Title", "Source"))
            stream.append(DeclareItem(first, "First"))
            stream.append(DeclareItem(second, "Second"))
            val field = stream.continuation(title)
            stream.importField(field, Value.NullableIdValue(first.id))
            stream.importField(field, Value.NullableIdValue(second.id))
            val conflict = SyncReducer.reduce(stream.operations.map { it.operation }).registers.getValue(field)
            stream.append(
                ResolveConflict(field, requireNotNull(conflict.conflictId), Value.NullableIdValue(second.id)),
                conflict.provenance,
            )
            val beforeReset = stream.operations.size
            repository.applyDelivery(0, beforeReset.toLong(), stream.operations.records()) { true }
            repository.state() shouldBe SyncReducer.reduce(stream.operations.map { it.operation })
            repository.state().registers.getValue(field).value shouldBe Value.NullableIdValue(second.id)

            val editionCycle = requireNotNull(field.cycle).editionCycleId
            stream.append(ResetProgress(title.id, base = CycleRef(editionCycle, "title")))
            val nextField = field.copy(
                cycle = CycleRef(
                    ProgressCycles.editionSuccessor(scope.collectionId, stack, title.id, editionCycle),
                    "continue",
                ),
            )
            stream.importField(nextField, Value.NullableIdValue(first.id))
            val page = stream.operations.drop(beforeReset)
            mockkObject(SyncReducer)
            try {
                every { SyncReducer.reduce(any(), any()) } answers { error("Unexpected global replay") }
                repository.applyDelivery(
                    beforeReset.toLong(),
                    stream.operations.size.toLong(),
                    page.records(beforeReset.toLong()),
                ) { true }
            } finally {
                unmockkObject(SyncReducer)
            }
            val expected = SyncReducer.reduce(stream.operations.map { it.operation })
            expected.rejected shouldBe emptyMap()
            repository.state() shouldBe expected
            repository.state().registers[field] shouldBe null
            repository.state().registers.getValue(nextField).value shouldBe Value.NullableIdValue(first.id)
        }
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `continuation page failures roll back inbox checkpoint and indexed state`(stack: Stack) = runBlocking<Unit> {
        for (failure in listOf(
            PersistencePoint.EVENT,
            PersistencePoint.CHECKPOINT,
            PersistencePoint.PROJECTION,
            PersistencePoint.DELIVERY_CHECKPOINT,
        )) {
            SyncSqliteFixture(stack).use { fixture ->
                var enabled = false
                val repository = fixture.delivery { if (enabled && it == failure) error("Injected failure") }
                repository.activateDelivery(emptyCut()) { true }
                val stream = Stream(stack)
                val title = stream.edition("title")
                val item = ItemKey(title.id, "/item")
                stream.append(DeclareEdition(title, "Title", "Source"))
                stream.append(DeclareItem(item, "Item"))
                repository.applyDelivery(0, 2, stream.operations.records()) { true }
                val before = fixture.rows("SELECT operation_id, status FROM sync_event ORDER BY operation_id", 2)
                stream.importField(stream.continuation(title), Value.NullableIdValue(item.id))
                val page = stream.operations.drop(2).records(2)
                enabled = true
                runCatching { repository.applyDelivery(2, 3, page) { true } }.isFailure shouldBe true
                repository.deliveryRevision { true } shouldBe 2L
                repository.checkpoints() shouldBe mapOf("remote" to 2L)
                fixture.scalar("SELECT count(*) FROM sync_delivery_inbox") shouldBe "2"
                fixture.rows("SELECT operation_id, status FROM sync_event ORDER BY operation_id", 2) shouldBe before
                enabled = false
                repository.applyDelivery(2, 3, page) { true } shouldBe 3L
                repository.state() shouldBe SyncReducer.reduce(stream.operations.map { it.operation })
                fixture.scalar("PRAGMA integrity_check") shouldBe "ok"
                fixture.scalar("PRAGMA foreign_key_check") shouldBe null
            }
        }
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `continuation cannot point to an item of another title`(stack: Stack) = runBlocking<Unit> {
        SyncSqliteFixture(stack).use { fixture ->
            val repository = fixture.delivery()
            repository.activateDelivery(emptyCut()) { true }
            val stream = Stream(stack)
            val title = stream.edition("title")
            val other = stream.edition("other")
            val item = ItemKey(other.id, "/item")
            stream.append(DeclareEdition(title, "Title", "Source"))
            stream.append(DeclareEdition(other, "Other", "Source"))
            stream.append(DeclareItem(item, "Item"))
            repository.applyDelivery(0, 3, stream.operations.records()) { true }
            stream.importField(stream.continuation(title), Value.NullableIdValue(item.id))
            runCatching {
                repository.applyDelivery(3, 4, stream.operations.drop(3).records(3)) { true }
            }.isFailure shouldBe true
            repository.deliveryRevision { true } shouldBe 3L
            repository.checkpoints() shouldBe mapOf("remote" to 3L)
            fixture.scalar("SELECT count(*) FROM sync_event") shouldBe "3"
            fixture.scalar("SELECT count(*) FROM sync_delivery_inbox") shouldBe "3"
        }
    }

    private class Stream(val stack: Stack) {
        val operations = mutableListOf<StoredOperation>()

        fun edition(name: String) = EditionKey(scope.collectionId, stack, 1, "/$name")

        fun cycle(item: ItemKey): CycleRef {
            val root = ProgressCycles.editionRoot(scope.collectionId, stack, item.editionId)
            return CycleRef(root, ProgressCycles.itemRoot(root, item.id))
        }

        fun continuation(title: EditionKey) = FieldRef(
            Field.CONTINUE,
            title.id,
            cycle = CycleRef(ProgressCycles.editionRoot(scope.collectionId, stack, title.id), "continue"),
        )

        fun importField(field: FieldRef, value: Value) = append(
            ImportDecision(source, "decision-${operations.size}", emptySet(), field, value),
        )

        fun append(payload: Payload, basis: Set<String> = emptySet()): StoredOperation {
            val sequence = operations.size + 1L
            return StoredOperation.create(
                Operation(
                    scope.collectionId,
                    stack,
                    scope.dataEpoch,
                    "remote",
                    sequence,
                    "remote-$sequence",
                    payload,
                    if (sequence == 1L) emptyMap() else mapOf("remote" to sequence - 1),
                    basis,
                    origin = if (payload is ImportDecision) Origin.IMPORT else Origin.LOCAL_PUBLIC,
                ),
            ).also(operations::add)
        }
    }

    private fun SyncSqliteFixture.delivery(failpoint: (PersistencePoint) -> Unit = {}): SyncDeliveryPersistence =
        when (stack) {
            Stack.MANGA -> MangaSyncRepository(requireNotNull(mangaHandler), scope, failpoint, "owner")
            Stack.ANIME -> AnimeSyncRepository(requireNotNull(animeHandler), scope, failpoint, "owner")
        }

    private fun List<StoredOperation>.records(after: Long = 0) = mapIndexed { index, stored ->
        SyncDeliveryRecord(after + index + 1, stored)
    }

    private fun emptyCut() = SyncDeliveryCut("snapshot-0", "0".repeat(64), 0, 0, emptyList(), emptyList(), emptyList())

    private companion object {
        val scope = SyncScope("collection", "epoch", "tablet")
        val source = "b".repeat(64)
    }
}
