package aniyomi.data.sync.causal

import aniyomi.domain.sync.causal.DeclareEdition
import aniyomi.domain.sync.causal.EditionKey
import aniyomi.domain.sync.causal.Field
import aniyomi.domain.sync.causal.FieldRef
import aniyomi.domain.sync.causal.ImportDecision
import aniyomi.domain.sync.causal.Operation
import aniyomi.domain.sync.causal.Origin
import aniyomi.domain.sync.causal.Payload
import aniyomi.domain.sync.causal.PersistencePoint
import aniyomi.domain.sync.causal.SetFavorite
import aniyomi.domain.sync.causal.Stack
import aniyomi.domain.sync.causal.StoredOperation
import aniyomi.domain.sync.causal.SyncDeliveryCut
import aniyomi.domain.sync.causal.SyncDeliveryRecord
import aniyomi.domain.sync.causal.SyncReducer
import aniyomi.domain.sync.causal.SyncScope
import aniyomi.domain.sync.causal.Value
import aniyomi.domain.sync.v3.ServerDeliveryPersistence
import io.kotest.matchers.shouldBe
import io.mockk.every
import io.mockk.mockkObject
import io.mockk.unmockkObject
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Timeout
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource

@Timeout(90)
class IndexedDeliveryIntegrationTest {
    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `unrelated received titles do not grow the replay cost of later pages`(stack: Stack) = runBlocking<Unit> {
        SyncSqliteFixture(stack).use { fixture ->
            val repository = fixture.repository()
            repository.activateDelivery(emptyCut()) { true }
            val operations = mutableListOf<StoredOperation>()
            repeat(512) { index -> operations.append(DeclareEdition(key(stack, index), "Title $index", "Source")) }
            operations.chunked(128).forEachIndexed { page, events -> repository.deliver(page * 128L, events) }
            fixture.execute("DELETE FROM sync_review_projection_migration")
            fixture.execute("DELETE FROM sync_review_projection_event")
            val additions = mutableListOf<StoredOperation>()
            repeat(32) { index ->
                val edition = key(stack, index + 512)
                operations.append(DeclareEdition(edition, "New $index", "Source")).also(additions::add)
                operations.append(SetFavorite(edition.id, true)).also(additions::add)
            }
            val replays = mutableListOf<Int>()
            mockkObject(SyncReducer)
            try {
                every { SyncReducer.reduce(any(), any()) } answers {
                    replays += firstArg<Collection<Operation>>().size
                    callOriginal()
                }
                repository.deliver(512, additions) shouldBe 576L
                repository.deliver(512, additions) shouldBe 576L
                replays shouldBe emptyList()
            } finally {
                unmockkObject(SyncReducer)
            }
            repository.state() shouldBe SyncReducer.reduce(operations.map { it.operation })
            repository.deliveryRevision { true } shouldBe 576L
            fixture.scalar("SELECT count(*) FROM sync_event WHERE status != 'applied'") shouldBe "0"
            fixture.scalar("PRAGMA integrity_check") shouldBe "ok"
        }
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `interleaved titles and writers preserve global causal checkpoints and native projection`(
        stack: Stack,
    ) = runBlocking<Unit> {
        SyncSqliteFixture(stack).use { fixture ->
            val repository = fixture.repository()
            repository.activateDelivery(emptyCut()) { true }
            val first = key(stack, 0)
            val second = key(stack, 1)
            val (firstLocal) = fixture.seed(url = first.url)
            val (secondLocal) = fixture.seed(url = second.url)
            repository.bindEdition(first, firstLocal)
            repository.bindEdition(second, secondLocal)
            val operations = mutableListOf<StoredOperation>()
            operations.append(DeclareEdition(first, "First", "Source"))
            operations.append(DeclareEdition(second, "Second", "Source"))
            val firstFavorite = operations.append(SetFavorite(first.id, true))
            val secondFavorite = operations.append(SetFavorite(second.id, true), writer = "other")
            operations.append(SetFavorite(first.id, false), basis = setOf(firstFavorite.operation.operationId))
            operations.append(
                SetFavorite(second.id, false),
                writer = "other",
                basis = setOf(secondFavorite.operation.operationId),
            )
            repository.deliver(0, operations.take(4)) shouldBe 4L
            fixture.scalar("SELECT count(*) FROM ${fixture.titleTable} WHERE favorite=1") shouldBe "2"
            repository.deliver(4, operations.drop(4)) shouldBe 6L
            repository.state() shouldBe SyncReducer.reduce(operations.map { it.operation })
            repository.checkpoints() shouldBe mapOf("remote" to 4L, "other" to 2L)
            fixture.scalar("SELECT count(*) FROM ${fixture.titleTable} WHERE favorite=1") shouldBe "0"
            repository.outbox() shouldBe emptyList()
        }
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `a failure while committing an indexed page rolls back its events projections and cursor`(
        stack: Stack,
    ) = runBlocking<Unit> {
        SyncSqliteFixture(stack).use { fixture ->
            var failure: PersistencePoint? = null
            val repository = fixture.repository { if (it == failure) error("Injected failure") }
            repository.activateDelivery(emptyCut()) { true }
            val edition = key(stack, 0)
            val (local) = fixture.seed(url = edition.url)
            repository.bindEdition(edition, local)
            val operations = mutableListOf<StoredOperation>()
            operations.append(DeclareEdition(edition, "Title", "Source"))
            operations.append(SetFavorite(edition.id, true))
            for (point in listOf(PersistencePoint.EVENT, PersistencePoint.PROJECTION, PersistencePoint.CHECKPOINT)) {
                failure = point
                runCatching { repository.deliver(0, operations) }.isFailure shouldBe true
                repository.deliveryRevision { true } shouldBe 0L
                fixture.scalar("SELECT count(*) FROM sync_event") shouldBe "0"
                fixture.scalar("SELECT count(*) FROM sync_delivery_inbox") shouldBe "0"
                fixture.scalar("SELECT count(*) FROM sync_checkpoint") shouldBe "0"
                fixture.scalar("SELECT favorite FROM ${fixture.titleTable} WHERE id=$local") shouldBe "0"
            }
            failure = null
            repository.deliver(0, operations) shouldBe 2L
            fixture.scalar("SELECT favorite FROM ${fixture.titleTable} WHERE id=$local") shouldBe "1"
        }
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `a missing predecessor or cross-title import collision cannot bypass full validation`(
        stack: Stack,
    ) = runBlocking<Unit> {
        SyncSqliteFixture(stack).use { fixture ->
            val repository = fixture.repository()
            repository.activateDelivery(emptyCut()) { true }
            val first = key(stack, 0)
            val second = key(stack, 1)
            val operations = mutableListOf<StoredOperation>()
            operations.append(DeclareEdition(first, "First", "Source"))
            val missing = StoredOperation.create(
                operations.single().operation.copy(sequence = 2, context = mapOf("remote" to 1L)),
            )
            runCatching { repository.deliver(0, listOf(missing)) }.isFailure shouldBe true
            repository.deliveryRevision { true } shouldBe 0L
            operations.append(DeclareEdition(second, "Second", "Source"))
            for (edition in listOf(first, second)) {
                operations.append(
                    ImportDecision(
                        "b".repeat(64),
                        "same-decision",
                        emptySet(),
                        field = FieldRef(Field.FAVORITE, edition.id),
                        choice = Value.BooleanValue(true),
                    ),
                    origin = Origin.IMPORT,
                )
            }
            repository.deliver(0, operations) shouldBe 4L
            repository.state() shouldBe SyncReducer.reduce(operations.map { it.operation })
            repository.state().history.importConflicts.isNotEmpty() shouldBe true
            repository.deliveryRevision { true } shouldBe 4L
            fixture.scalar("SELECT count(*) FROM sync_event") shouldBe "4"
            fixture.scalar("PRAGMA foreign_key_check") shouldBe null
        }
    }

    private fun SyncSqliteFixture.repository(failpoint: (PersistencePoint) -> Unit = {}): ServerDeliveryPersistence =
        when (stack) {
            Stack.MANGA -> MangaSyncRepository(
                requireNotNull(mangaHandler),
                scope,
                failpoint,
                controlAccountId = "owner",
            )
            Stack.ANIME -> AnimeSyncRepository(
                requireNotNull(animeHandler),
                scope,
                failpoint,
                controlAccountId = "owner",
            )
        }

    private suspend fun ServerDeliveryPersistence.deliver(after: Long, events: List<StoredOperation>): Long =
        applyServerDelivery(
            after,
            after + events.size,
            events.mapIndexed { index, event -> SyncDeliveryRecord(after + index + 1, event) },
            emptyList(),
        ) { true }

    private fun MutableList<StoredOperation>.append(
        payload: Payload,
        writer: String = "remote",
        origin: Origin = Origin.LOCAL_PUBLIC,
        basis: Set<String> = emptySet(),
    ): StoredOperation {
        val checkpoint = groupBy { it.operation.deviceId }.mapValues { (_, events) -> events.last().operation.sequence }
        return StoredOperation.create(
            Operation(
                scope.collectionId, currentStack(payload), scope.dataEpoch, writer,
                (checkpoint[writer] ?: 0L) + 1, "event-${size + 1}", payload, checkpoint, basis, origin = origin,
            ),
        ).also(::add)
    }

    private fun List<StoredOperation>.currentStack(payload: Payload): Stack =
        firstOrNull()?.operation?.stack ?: (payload as DeclareEdition).key.stack

    private fun key(stack: Stack, index: Int) = EditionKey(scope.collectionId, stack, 1, "/title/$index")

    private fun emptyCut() = SyncDeliveryCut("empty", "0".repeat(64), 0, 0, emptyList(), emptyList(), emptyList())

    private val scope = SyncScope("collection", "epoch", "receiver")
}
