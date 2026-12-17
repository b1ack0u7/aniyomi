package aniyomi.data.sync.causal

import aniyomi.domain.sync.causal.DeclareEdition
import aniyomi.domain.sync.causal.EditionKey
import aniyomi.domain.sync.causal.Operation
import aniyomi.domain.sync.causal.Stack
import aniyomi.domain.sync.causal.StoredOperation
import aniyomi.domain.sync.causal.SyncScope
import io.kotest.matchers.shouldBe
import io.mockk.every
import io.mockk.mockk
import io.mockk.spyk
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource
import tachiyomi.data.Database
import tachiyomi.mi.data.AnimeDatabase
import java.util.concurrent.atomic.AtomicInteger

class AppliedDeliveryMetadataTest {
    private val scope = SyncScope("collection", "epoch", "writer")
    private data class Probe(val store: SyncStore, val singles: AtomicInteger, val batches: AtomicInteger)

    private fun probe(fixture: SyncSqliteFixture): Probe {
        val singles = AtomicInteger()
        val batches = AtomicInteger()
        val database = if (fixture.stack == Stack.MANGA) {
            val queries = spyk(requireNotNull(fixture.manga).syncQueries)
            every { queries.matchesAppliedDelivery(any(), any(), any(), any(), any(), any()) } answers {
                singles.incrementAndGet()
                callOriginal()
            }
            every {
                queries.appliedDeliveryMetadata(
                    any(),
                    any(),
                    any(),
                    any<(String, String, Long, String, String) -> AppliedDeliveryMetadata>(),
                )
            } answers {
                batches.incrementAndGet()
                callOriginal()
            }
            mockk<Database>().also { every { it.syncQueries } returns queries }
        } else {
            val queries = spyk(requireNotNull(fixture.anime).syncQueries)
            every { queries.matchesAppliedDelivery(any(), any(), any(), any(), any(), any()) } answers {
                singles.incrementAndGet()
                callOriginal()
            }
            every {
                queries.appliedDeliveryMetadata(
                    any(),
                    any(),
                    any(),
                    any<(String, String, Long, String, String) -> AppliedDeliveryMetadata>(),
                )
            } answers {
                batches.incrementAndGet()
                callOriginal()
            }
            mockk<AnimeDatabase>().also { every { it.syncQueries } returns queries }
        }
        return Probe(store(fixture, database), singles, batches)
    }

    private fun store(fixture: SyncSqliteFixture, database: Any): SyncStore {
        val name = if (fixture.stack == Stack.MANGA) "MangaSyncStore" else "AnimeSyncStore"
        val constructor = Class.forName("aniyomi.data.sync.causal.$name").declaredConstructors.single {
            it.parameterCount == 6
        }.apply { isAccessible = true }
        val engine = DurableSyncEngine(scope, fixture.stack, {})
        return constructor.newInstance(
            database,
            scope,
            BackupImportEngine(scope, fixture.stack, engine),
            EventDecodings(),
            null,
            {},
        ) as SyncStore
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `bounded metadata reads match point predicates with 128 and 2048 real SQLite events`(stack: Stack) =
        runBlocking<Unit> {
            SyncSqliteFixture(stack).use { fixture ->
                val operations = List(2048) { declaration(stack, it + 1L) }
                fixture.insert(operations)
                val probe = probe(fixture)
                for (size in listOf(128, 2048)) {
                    val page = operations.take(size)
                    probe.singles.set(0)
                    probe.batches.set(0)
                    withContext(fixture.dispatcher) {
                        page.all(probe.store::matchesAppliedDelivery) shouldBe true
                        probe.store.matchesAppliedDeliveries(page) shouldBe true
                    }
                    probe.singles.get() shouldBe size
                    probe.batches.get() shouldBe (size + 511) / 512
                }
                withContext(fixture.dispatcher) {
                    probe.store.matchesAppliedDeliveries(emptyList()) shouldBe true
                    probe.store.matchesAppliedDeliveries(listOf(operations[0], operations[0])) shouldBe true
                }
            }
        }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `one missing scoped hash dot or unapplied row rejects the whole metadata match`(stack: Stack) =
        runBlocking<Unit> {
            SyncSqliteFixture(stack).use { fixture ->
                val operations = List(513) { declaration(stack, it + 1L) }
                fixture.insert(operations)
                val probe = probe(fixture)
                val last = operations.last()
                val operation = last.operation
                val otherWriter = fixture.writerRowId("another-writer")
                val otherCollectionScope = fixture.scopeRowId("another-collection", scope.dataEpoch)
                val otherEpochScope = fixture.scopeRowId(scope.collectionId, "another-epoch")
                val mutations = listOf(
                    "original_hash='${"0".repeat(64)}'",
                    "writer_rowid=$otherWriter",
                    "sequence=99999",
                    "status='pending'",
                    "status='rejected'",
                    "scope_rowid=$otherCollectionScope",
                    "scope_rowid=$otherEpochScope",
                    "operation_id='another-id'",
                )
                fixture.execute("CREATE TABLE saved_event AS SELECT * FROM sync_event")
                for (mutation in mutations) {
                    fixture.execute("CREATE TABLE candidate_event AS SELECT * FROM saved_event")
                    fixture.execute(
                        "UPDATE candidate_event SET $mutation WHERE operation_id='${operation.operationId}'",
                    )
                    fixture.execute("DELETE FROM sync_event")
                    fixture.execute("INSERT INTO sync_event SELECT * FROM candidate_event")
                    fixture.execute("DROP TABLE candidate_event")
                    withContext(fixture.dispatcher) {
                        operations.all(probe.store::matchesAppliedDelivery) shouldBe false
                        probe.store.matchesAppliedDeliveries(operations) shouldBe false
                    }
                }
                fixture.execute("DELETE FROM sync_event")
                fixture.execute("INSERT INTO sync_event SELECT * FROM saved_event")
                fixture.execute("DROP TABLE saved_event")
                withContext(fixture.dispatcher) {
                    probe.store.matchesAppliedDeliveries(operations) shouldBe true
                    val changed = StoredOperation.create(
                        operation.copy(
                            deviceId = "forged-writer",
                            context = mapOf("forged-writer" to operation.sequence - 1),
                        ),
                    )
                    probe.store.matchesAppliedDeliveries(operations.dropLast(1) + changed) shouldBe false
                }
                fixture.scalar("PRAGMA integrity_check") shouldBe "ok"
                fixture.scalar("PRAGMA foreign_key_check") shouldBe null
            }
        }

    private fun declaration(stack: Stack, sequence: Long) = StoredOperation.create(
        Operation(
            scope.collectionId,
            stack,
            scope.dataEpoch,
            scope.deviceId,
            sequence,
            "event-$sequence",
            DeclareEdition(EditionKey(scope.collectionId, stack, 1, "/title/$sequence"), "Title", "Source"),
            context = if (sequence == 1L) emptyMap() else mapOf(scope.deviceId to sequence - 1),
        ),
    )

    private suspend fun SyncSqliteFixture.insert(operations: List<StoredOperation>) {
        val scopeIds = operations.map { it.operation.collectionId to it.operation.dataEpoch }.distinct()
            .associateWith { (c, e) -> scopeRowId(c, e) }
        val writerIds = operations.map { it.operation.deviceId }.distinct().associateWith { writerRowId(it) }
        val insert: () -> Unit = {
            operations.forEach { stored ->
                val operation = stored.operation
                val scopeId = scopeIds.getValue(operation.collectionId to operation.dataEpoch)
                val writerId = writerIds.getValue(operation.deviceId)
                driver.execute(null, "INSERT INTO sync_event VALUES (?, ?, ?, ?, ?, ?, ?)", 7) {
                    bindLong(0, scopeId)
                    bindString(1, operation.operationId)
                    bindLong(2, writerId)
                    bindLong(3, operation.sequence)
                    bindString(4, stored.hash)
                    bindBytes(5, stored.bytes())
                    bindString(6, "applied")
                }.value
            }
        }
        when (stack) {
            Stack.MANGA -> requireNotNull(mangaHandler).await(inTransaction = true) { insert() }
            Stack.ANIME -> requireNotNull(animeHandler).await(inTransaction = true) { insert() }
        }
    }
}
