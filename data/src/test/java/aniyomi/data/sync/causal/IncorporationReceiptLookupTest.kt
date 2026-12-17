package aniyomi.data.sync.causal

import aniyomi.domain.sync.causal.Stack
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

class IncorporationReceiptLookupTest {
    private val scope = SyncScope("collection", "epoch", "phone")
    private data class Probe(
        val store: IncorporationStore,
        val pointReads: AtomicInteger,
        val generationReads: AtomicInteger,
        val bulkReads: AtomicInteger,
    )

    private fun probe(fixture: SyncSqliteFixture): Probe {
        val points = AtomicInteger()
        val generations = AtomicInteger()
        val bulk = AtomicInteger()
        val database = if (fixture.stack == Stack.MANGA) {
            val queries = spyk(requireNotNull(fixture.manga).syncIncorporationQueries)
            every { queries.receipt(any(), any(), any(), any()) } answers {
                points.incrementAndGet()
                callOriginal()
            }
            every { queries.generation(any(), any()) } answers {
                generations.incrementAndGet()
                callOriginal()
            }
            every { queries.receipts(any(), any()) } answers {
                bulk.incrementAndGet()
                error("Bulk receipt read")
            }
            mockk<Database>().also { every { it.syncIncorporationQueries } returns queries }
        } else {
            val queries = spyk(requireNotNull(fixture.anime).syncIncorporationQueries)
            every { queries.receipt(any(), any(), any(), any()) } answers {
                points.incrementAndGet()
                callOriginal()
            }
            every { queries.generation(any(), any()) } answers {
                generations.incrementAndGet()
                callOriginal()
            }
            every { queries.receipts(any(), any()) } answers {
                bulk.incrementAndGet()
                error("Bulk receipt read")
            }
            mockk<AnimeDatabase>().also { every { it.syncIncorporationQueries } returns queries }
        }
        val name = if (fixture.stack == Stack.MANGA) "MangaIncorporationStore" else "AnimeIncorporationStore"
        val constructor = Class.forName("aniyomi.data.sync.causal.$name").declaredConstructors.single {
            it.parameterCount == 2
        }.apply { isAccessible = true }
        return Probe(constructor.newInstance(database, scope) as IncorporationStore, points, generations, bulk)
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `point receipt predicate matches legacy scan without loading unrelated receipts`(
        stack: Stack,
    ) = runBlocking<Unit> {
        SyncSqliteFixture(stack).use { fixture ->
            val (_, child) = fixture.seed()
            val generation = requireNotNull(
                fixture.scalar(
                    "SELECT generation FROM sync_incorporation_row WHERE entity_kind='item' AND local_id=$child",
                ),
            ).toLong()
            val mainScope = fixture.scopeRowId("collection", "epoch")
            val otherCollectionScope = fixture.scopeRowId("another", "epoch")
            val otherEpochScope = fixture.scopeRowId("collection", "another")
            fixture.execute(
                "WITH RECURSIVE n(value) AS (VALUES(1) UNION ALL SELECT value+1 FROM n WHERE value<5000) " +
                    "INSERT INTO sync_incorporation_receipt SELECT $mainScope," +
                    "'unrelated-'||value,-10000-value,0 FROM n",
            )
            fixture.execute(
                "INSERT INTO sync_incorporation_receipt VALUES " +
                    "($mainScope,'match',$child,$generation)," +
                    "($mainScope,'stale',$child,${generation - 1})," +
                    "($otherCollectionScope,'cross-collection',$child,$generation)," +
                    "($otherEpochScope,'cross-epoch',$child,$generation)," +
                    "($mainScope,'wrong-local',${child + 1},$generation)," +
                    "($mainScope,'deleted',999999,0)," +
                    "($mainScope,'work',-1,0)," +
                    "($mainScope,'wrong-work-generation',-1,1)",
            )
            val legacy = fixture.rows(
                "SELECT stable_id,local_id,generation FROM sync_incorporation_receipt " +
                    "WHERE scope_rowid=$mainScope",
                3,
            )
            val probe = probe(fixture)
            val cases = listOf(
                Triple("match", child, "item"), Triple("stale", child, "item"),
                Triple("cross-collection", child, "item"), Triple("cross-epoch", child, "item"),
                Triple("wrong-local", child, "item"), Triple("missing", child, "item"),
                Triple("deleted", 999999L, "item"), Triple("work", -1L, "work"),
                Triple("wrong-work-generation", -1L, "work"), Triple("work", -2L, "work"),
                Triple("match", child, "unknown-kind"),
            )
            for ((stableId, localId, kind) in cases) {
                val current = if (kind == "work") {
                    0L
                } else {
                    fixture.scalar(
                        "SELECT generation FROM sync_incorporation_row WHERE entity_kind='$kind' AND local_id=$localId",
                    )?.toLong()
                }
                val matching = legacy.filter { it[0] == stableId && it[1]?.toLong() == localId }
                val expected = matching.any { it[2]?.toLong() == current }
                val beforePoints = probe.pointReads.get()
                val beforeGenerations = probe.generationReads.get()
                withContext(fixture.dispatcher) { probe.store.incorporated(stableId, localId, kind) } shouldBe expected
                probe.pointReads.get() - beforePoints shouldBe 1
                probe.generationReads.get() - beforeGenerations shouldBe
                    if (matching.isNotEmpty() && kind != "work") 1 else 0
            }
            probe.bulkReads.get() shouldBe 0
        }
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `point receipt lookup observes deletion and same id reinsert without stale generation caching`(stack: Stack) =
        runBlocking<Unit> {
            SyncSqliteFixture(stack).use { fixture ->
                val (_, child) = fixture.seed()
                val probe = probe(fixture)
                withContext(fixture.dispatcher) { probe.store.complete("match", child, "item") }
                withContext(fixture.dispatcher) { probe.store.incorporated("match", child, "item") } shouldBe true
                fixture.execute("CREATE TABLE saved_child AS SELECT * FROM ${fixture.itemTable} WHERE id=$child")
                fixture.execute("DELETE FROM ${fixture.itemTable} WHERE id=$child")
                withContext(fixture.dispatcher) { probe.store.incorporated("match", child, "item") } shouldBe false
                fixture.execute("INSERT INTO ${fixture.itemTable} SELECT * FROM saved_child")
                withContext(fixture.dispatcher) { probe.store.incorporated("match", child, "item") } shouldBe false
                withContext(fixture.dispatcher) { probe.store.complete("match", child, "item") }
                withContext(fixture.dispatcher) { probe.store.incorporated("match", child, "item") } shouldBe true
                probe.pointReads.get() shouldBe 4
                probe.bulkReads.get() shouldBe 0
                fixture.scalar("PRAGMA integrity_check") shouldBe "ok"
                fixture.scalar("PRAGMA foreign_key_check") shouldBe null
            }
        }
}
