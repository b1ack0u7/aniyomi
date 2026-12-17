package aniyomi.data.sync.causal

import aniyomi.domain.sync.causal.DeclareEdition
import aniyomi.domain.sync.causal.DeclareItem
import aniyomi.domain.sync.causal.EditionKey
import aniyomi.domain.sync.causal.Field
import aniyomi.domain.sync.causal.FieldRef
import aniyomi.domain.sync.causal.ImportDecision
import aniyomi.domain.sync.causal.ItemKey
import aniyomi.domain.sync.causal.MigrationChoices
import aniyomi.domain.sync.causal.MigrationPair
import aniyomi.domain.sync.causal.Stack
import aniyomi.domain.sync.causal.SyncReducer
import aniyomi.domain.sync.causal.Value
import io.kotest.matchers.shouldBe
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource

class SourceMigrationProjectedContinuityTest {
    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `indexed migration reads and transfers only its editions while retaining full reducer results`(stack: Stack) =
        runBlocking<Unit> {
            val queries = mutableListOf<String>()
            SyncSqliteFixture(stack, observeQuery = queries::add).use { f ->
                val source = f.seed("/old", "/old-child", 31)
                val destination = f.seed("/new", "/new-child", 32)
                f.execute("UPDATE ${f.itemTable} SET ${f.completionColumn}=1 WHERE id=${source.second}")
                val repository = f.repository()
                val plan = repository.planMigration(
                    repository.observeMigration(source.first, destination.first) { true },
                    MigrationChoices(true, listOf(MigrationPair(source.second, destination.second))),
                ) { true }
                repository.commitMigration(plan) { true }
                repeat(200) { index ->
                    val edition = EditionKey(repository.scope.collectionId, stack, 99, "/unrelated-$index")
                    repository.writeReviewedBackupBatch({}, edition) { batch ->
                        batch.author(listOf(DeclareEdition(edition, "Other", "Other")))
                        batch.author(
                            (0 until 5).map { child ->
                                DeclareItem(ItemKey(edition.id, "/child-$child"), "Other")
                            },
                        )
                        true
                    } shouldBe true
                }
                while (!repository.prepareReviewedBackupProjection(128) {}) { }
                val sourceKey = EditionKey(repository.scope.collectionId, stack, 31, "/old")
                val destinationKey = EditionKey(repository.scope.collectionId, stack, 32, "/new")
                val child = ItemKey(sourceKey.id, "/old-child")
                val before = repository.reviewedBackupStates(setOf(sourceKey)).getValue(sourceKey.id)
                val cycle = before.itemCycles.getValue(child.id)
                val field = FieldRef(Field.COMPLETION, sourceKey.id, child.id, cycle = cycle)
                val basis = before.registers[field]?.provenance.orEmpty()
                repository.writeReviewedBackupBatch({}, sourceKey) { batch ->
                    batch.author(
                        listOf(
                            ImportDecision("a".repeat(64), "explicit-unread", basis, field, Value.BooleanValue(false)),
                        ),
                    )
                    true
                } shouldBe true
                queries.clear()
                repository.reconcileMigrationContinuity { true }
                queries.none { query ->
                    "FROM sync_event" in query && "ORDER BY writer_rowid" in query
                } shouldBe true
                f.scalar("SELECT ${f.completionColumn} FROM ${f.itemTable} WHERE id=${destination.second}") shouldBe "0"
                val full = repository.state()
                full shouldBe SyncReducer.reduce(repository.outbox().map { it.operation })
                repository.reviewedBackupStates(setOf(sourceKey, destinationKey)).forEach { (edition, state) ->
                    state.registers shouldBe
                        full.registers.filterKeys { it.editionId == null || it.editionId == edition }
                }
                f.scalar("SELECT COUNT(*) FROM sync_event")?.toLong()?.let { it > 1200 } shouldBe true
            }
        }
}
