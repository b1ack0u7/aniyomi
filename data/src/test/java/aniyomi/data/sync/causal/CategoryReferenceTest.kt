package aniyomi.data.sync.causal

import aniyomi.domain.sync.causal.AssociateCategories
import aniyomi.domain.sync.causal.CategoryReferencePersistence
import aniyomi.domain.sync.causal.CategoryReferenceSafety
import aniyomi.domain.sync.causal.CreateCategory
import aniyomi.domain.sync.causal.DeleteCategory
import aniyomi.domain.sync.causal.Stack
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource

class CategoryReferenceTest {
    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `row reuse after deletion never inherits lifetime and rollback restores both sidecars`(stack: Stack) =
        runBlocking<Unit> {
            SyncSqliteFixture(stack).use { f ->
                f.seedCategory(72, "Original")
                val identity = f.identity(72)
                val cut = runCatching {
                    f.transaction {
                        f.driver.execute(null, "DELETE FROM category WHERE id=72", 0).value
                        f.driver.execute(
                            null,
                            "INSERT INTO category(id,name,sort,flags,hidden) VALUES(72,'Replacement',0,0,0)",
                            0,
                        ).value
                        val replacement = when (stack) {
                            Stack.MANGA -> requireNotNull(f.manga).syncCategoryReferencesQueries
                                .categoryReferenceIdentity(72).executeAsOne().identity
                            Stack.ANIME -> requireNotNull(f.anime).syncCategoryReferencesQueries
                                .categoryReferenceIdentity(72).executeAsOne().identity
                        }
                        replacement shouldNotBe identity
                        error("cut-after-row-replacement")
                    }
                }.exceptionOrNull()
                cut?.message shouldBe "cut-after-row-replacement"
                f.identity(72) shouldBe identity
                f.scalar("SELECT count(*) FROM sync_category_reference_boundary") shouldBe "0"
                f.scalar("SELECT name FROM category WHERE id=72") shouldBe "Original"
                f.execute("DELETE FROM category WHERE id=72")
                f.seedCategory(72, "Replacement")
                f.identity(72) shouldNotBe identity
                f.scalar("SELECT previous_identity FROM sync_category_reference_boundary") shouldBe identity
            }
        }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `binding ABA rotates lifetime and identical binding replay does not`(stack: Stack) = runBlocking<Unit> {
        SyncSqliteFixture(stack).use { f ->
            f.seedCategory(73, "Local")
            val original = f.identity(73)
            val insert = "INSERT INTO sync_category_binding VALUES('collection','epoch','one',73)"
            f.execute(insert)
            val first = f.identity(73)
            first shouldNotBe original
            f.execute("UPDATE sync_category_binding SET local_id=73 WHERE stable_id='one'")
            f.identity(73) shouldBe first
            f.scalar("SELECT count(*) FROM sync_category_reference_boundary") shouldBe "1"
            f.execute("DELETE FROM sync_category_binding WHERE stable_id='one'")
            f.execute(insert)
            f.identity(73) shouldNotBe first
            f.scalar("SELECT count(*) FROM sync_category_reference_boundary") shouldBe "3"
            f.scalar("SELECT count(*) FROM sync_category_binding WHERE local_id=73") shouldBe "1"
        }
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `system category has no personal lifetime while moved personal rows lose old authorization`(stack: Stack) =
        runBlocking<Unit> {
            SyncSqliteFixture(stack).use { f ->
                f.scalar("SELECT count(*) FROM sync_category_local_identity WHERE local_id=0") shouldBe "0"
                f.seedCategory(74, "Movable")
                val original = f.identity(74)
                f.execute("UPDATE category SET id=75 WHERE id=74")
                f.identity(74) shouldBe null
                f.identity(75) shouldNotBe original
                f.scalar("SELECT previous_identity FROM sync_category_reference_boundary WHERE local_id=74") shouldBe
                    original
                f.scalar("SELECT count(*) FROM sync_category_local_identity WHERE local_id=0") shouldBe "0"
            }
        }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `shared association retains detached presentation and journals its changed local meaning`(stack: Stack) =
        runBlocking<Unit> {
            SyncSqliteFixture(stack).use { f ->
                val repository = f.repository()
                val a = repository.author(CreateCategory("a", "Same"))
                val b = repository.author(CreateCategory("b", "Same"))
                val bindings = repository.categoryBindings()
                val retained = requireNotNull(bindings["a"])
                val detached = requireNotNull(bindings["b"])
                f.execute("UPDATE category SET flags=17,hidden=1 WHERE id=$detached")
                val retainedIdentity = f.identity(retained)
                val detachedIdentity = f.identity(detached)
                f.execute("DELETE FROM sync_category_reference_boundary")
                val operation = repository.author(
                    AssociateCategories(setOf("a", "b"), setOf(a.operation.operationId, b.operation.operationId)),
                    setOf(a.operation.operationId, b.operation.operationId),
                )
                repository.categoryBindings().values.toSet() shouldBe setOf(retained)
                f.scalar("SELECT flags || ':' || hidden FROM category WHERE id=$detached") shouldBe "17:1"
                f.identity(retained) shouldNotBe retainedIdentity
                f.identity(detached) shouldNotBe detachedIdentity
                f.scalar("SELECT count(*) FROM sync_category_reference_boundary") shouldBe "2"
                val before = f.rows("SELECT local_id,identity FROM sync_category_local_identity ORDER BY local_id", 2)
                repository.author(CreateCategory("c", "Unrelated"))
                f.rows(
                    "SELECT local_id,identity FROM sync_category_local_identity " +
                        "WHERE local_id IN ($retained,$detached) " +
                        "ORDER BY local_id",
                    2,
                ) shouldBe before
                repository.outbox().count { it.operation.operationId == operation.operation.operationId } shouldBe 1
            }
        }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `committed deletion boundary survives connection death without recreating a shared event`(stack: Stack) =
        runBlocking<Unit> {
            val initial = SyncSqliteFixture(stack)
            val path = initial.directory
            val repository = initial.repository()
            val creation = repository.author(CreateCategory("gone", "Gone"))
            val local = requireNotNull(repository.categoryBindings()["gone"])
            val identity = initial.identity(local)
            val deletion = repository.author(DeleteCategory("gone"), setOf(creation.operation.operationId))
            val outboxBefore = repository.outbox().size
            initial.closeConnection()
            SyncSqliteFixture(stack, path, create = false).use { reopened ->
                reopened.identity(local) shouldBe null
                reopened.scalar("SELECT previous_identity FROM sync_category_reference_boundary WHERE reason='delete'")
                    .shouldBe(identity)
                reopened.repository().outbox().size shouldBe outboxBefore
                reopened.repository().outbox().count {
                    it.operation.operationId == deletion.operation.operationId
                } shouldBe 1
            }
        }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `generated writes invalidate safety after listener registration even without a provider`(stack: Stack) =
        runBlocking<Unit> {
            SyncSqliteFixture(stack).use { f ->
                val bridge: CategoryReferencePersistence = when (stack) {
                    Stack.MANGA -> MangaCategoryReferenceRepository(requireNotNull(f.mangaHandler))
                    Stack.ANIME -> AnimeCategoryReferenceRepository(requireNotNull(f.animeHandler))
                }
                bridge.categoryReferenceSnapshot()
                val generation = CategoryReferenceSafety.generation(stack)
                CategoryReferenceSafety.publishAllowed(stack, generation) shouldBe true
                CategoryReferenceSafety.allowed(stack) shouldBe true
                val creation = f.repository().author(CreateCategory("notify", "New"))
                CategoryReferenceSafety.allowed(stack) shouldBe false
                CategoryReferenceSafety.publishAllowed(stack, generation) shouldBe false
                val current = bridge.categoryReferenceSnapshot()
                current.identities.size shouldBe 1
                CategoryReferenceSafety.publishAllowed(stack, CategoryReferenceSafety.generation(stack)) shouldBe true
                f.repository().author(DeleteCategory("notify"), setOf(creation.operation.operationId))
                CategoryReferenceSafety.allowed(stack) shouldBe false
                bridge.categoryReferenceSnapshot().boundaries.any { it.reason == "delete" } shouldBe true
            }
            CategoryReferenceSafety.invalidate(stack)
        }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `replace without recursive delete triggers still journals the prior row lifetime`(stack: Stack) =
        runBlocking<Unit> {
            SyncSqliteFixture(stack).use { f ->
                f.execute("PRAGMA recursive_triggers=OFF")
                f.seedCategory(80, "Before")
                val original = f.identity(80)
                f.execute("INSERT OR REPLACE INTO category(id,name,sort,flags,hidden) VALUES(80,'After',0,0,0)")
                f.identity(80) shouldNotBe original
                f.rows(
                    "SELECT previous_identity FROM sync_category_reference_boundary WHERE local_id=80",
                    1,
                ).any { it.single() == original } shouldBe true
                f.scalar("SELECT name FROM category WHERE id=80") shouldBe "After"
            }
        }

    private suspend fun SyncSqliteFixture.transaction(block: suspend () -> Unit) {
        when (stack) {
            Stack.MANGA -> requireNotNull(mangaHandler).await(inTransaction = true) { block() }
            Stack.ANIME -> requireNotNull(animeHandler).await(inTransaction = true) { block() }
        }
    }

    private suspend fun SyncSqliteFixture.identity(localId: Long): String? =
        scalar("SELECT identity FROM sync_category_local_identity WHERE local_id=$localId")
}
