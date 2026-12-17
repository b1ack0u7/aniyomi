package aniyomi.data.sync.causal

import aniyomi.domain.sync.causal.AssociateCategories
import aniyomi.domain.sync.causal.CreateCategory
import aniyomi.domain.sync.causal.DeleteCategory
import aniyomi.domain.sync.causal.EditCategory
import aniyomi.domain.sync.causal.Field
import aniyomi.domain.sync.causal.FieldRef
import aniyomi.domain.sync.causal.PersistencePoint
import aniyomi.domain.sync.causal.ResolveConflict
import aniyomi.domain.sync.causal.Stack
import aniyomi.domain.sync.causal.SyncCommand
import aniyomi.domain.sync.causal.SyncScope
import aniyomi.domain.sync.causal.Value
import io.kotest.matchers.shouldBe
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource

class CategoryReferenceDecisionTest {
    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `delete preview freezes row lifetime presentation and members`(stack: Stack) = runBlocking<Unit> {
        for (change in listOf("identity", "flags", "member", "name")) {
            SyncSqliteFixture(stack).use { f ->
                val repository = f.repository()
                repository.author(CreateCategory("a", "Personal"))
                val id = requireNotNull(repository.categoryBindings()["a"])
                val preview = repository.previewCategoryDeletion(id) { true }
                val title = f.seed().first
                when (change) {
                    "identity" -> f.execute(
                        "UPDATE sync_category_local_identity SET identity='replaced' WHERE local_id=$id",
                    )
                    "flags" -> f.execute("UPDATE category SET flags=19,hidden=1 WHERE id=$id")
                    "name" -> f.execute("UPDATE category SET name='Changed' WHERE id=$id")
                    "member" -> f.execute(
                        "INSERT INTO ${f.membershipTable}(${f.titleTable}_id,category_id) VALUES($title,$id)",
                    )
                }
                val events = f.scalar("SELECT COUNT(*) FROM sync_event")
                runCatching {
                    repository.deleteCategoryPreview(
                        preview,
                        SyncCommand(DeleteCategory("a"), preview.basis, "delete"),
                    ) { true }
                }.isFailure shouldBe true
                f.scalar("SELECT COUNT(*) FROM category WHERE id=$id") shouldBe "1"
                f.scalar("SELECT COUNT(*) FROM sync_event") shouldBe events
            }
        }
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `delete commit journals in SQL and retries the exact receipt after row retirement`(stack: Stack) =
        runBlocking<Unit> {
            SyncSqliteFixture(stack).use { f ->
                val repository = f.repository()
                repository.author(CreateCategory("a", "Personal"))
                val id = requireNotNull(repository.categoryBindings()["a"])
                val references = if (stack == Stack.MANGA) {
                    MangaCategoryReferenceRepository(requireNotNull(f.mangaHandler))
                } else {
                    AnimeCategoryReferenceRepository(requireNotNull(f.animeHandler))
                }
                val before = references.categoryReferenceSnapshot()
                val identity = requireNotNull(before.identities[id])
                references.acknowledgeCategoryReferences(before.boundaries.map { it.id }.toSet()) { true }
                val preview = repository.previewCategoryDeletion(id) { true }
                val command = SyncCommand(DeleteCategory("a"), preview.basis, "delete-exact")
                val first = repository.deleteCategoryPreview(preview, command) { true }
                val after = references.categoryReferenceSnapshot()
                after.identities.containsKey(id) shouldBe false
                after.boundaries.any { it.localId == id && it.previousIdentity == identity } shouldBe true
                repository.deleteCategoryPreview(preview, command) { true } shouldBe first
                references.categoryReferenceSnapshot() shouldBe after
                f.scalar("SELECT COUNT(*) FROM sync_event") shouldBe "2"
                repository.outbox().size shouldBe 2
            }
        }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `delete SQL rollback restores lifetime journal rows and event receipt`(stack: Stack) = runBlocking<Unit> {
        SyncSqliteFixture(stack).use { f ->
            var armed = false
            val repository = f.repository(failpoint = {
                if (armed && it == PersistencePoint.PROJECTION) error("cut-after-projection")
            })
            repository.author(CreateCategory("a", "Personal"))
            val id = requireNotNull(repository.categoryBindings()["a"])
            val preview = repository.previewCategoryDeletion(id) { true }
            val identities = f.rows("SELECT * FROM sync_category_local_identity ORDER BY local_id", 2)
            val boundaries = f.rows("SELECT * FROM sync_category_reference_boundary ORDER BY id", 4)
            armed = true
            runCatching {
                repository.deleteCategoryPreview(
                    preview,
                    SyncCommand(DeleteCategory("a"), preview.basis, "rolled-back"),
                ) { true }
            }.isFailure shouldBe true
            f.rows("SELECT * FROM sync_category_local_identity ORDER BY local_id", 2) shouldBe identities
            f.rows("SELECT * FROM sync_category_reference_boundary ORDER BY id", 4) shouldBe boundaries
            f.scalar("SELECT COUNT(*) FROM category WHERE id=$id") shouldBe "1"
            f.scalar("SELECT COUNT(*) FROM sync_event") shouldBe "1"
            repository.outbox().size shouldBe 1
        }
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `association receipt retries without moving memberships or rotating lifetimes again`(stack: Stack) =
        runBlocking<Unit> {
            SyncSqliteFixture(stack).use { f ->
                val repository = f.repository()
                repository.author(CreateCategory("a", "Same"))
                repository.author(CreateCategory("b", "Same"))
                val ids = repository.categoryBindings().values.filterNotNull().toSet()
                val preview = repository.previewCategoryAssociation(ids) { true }
                val command = SyncCommand(
                    AssociateCategories(preview.categoryIds, preview.basis),
                    preview.basis,
                    "assoc",
                )
                val first = repository.associateCategoryPreview(preview, command) { true }
                val identities = f.rows("SELECT * FROM sync_category_local_identity ORDER BY local_id", 2)
                val boundaries = f.rows("SELECT * FROM sync_category_reference_boundary ORDER BY id", 4)
                repository.associateCategoryPreview(preview, command) { true } shouldBe first
                f.rows("SELECT * FROM sync_category_local_identity ORDER BY local_id", 2) shouldBe identities
                f.rows("SELECT * FROM sync_category_reference_boundary ORDER BY id", 4) shouldBe boundaries
                f.scalar("SELECT COUNT(*) FROM category WHERE id>0") shouldBe "2"
                f.scalar("SELECT COUNT(*) FROM category WHERE id=0") shouldBe "1"
                f.scalar("SELECT COUNT(*) FROM sync_event") shouldBe "3"
            }
        }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `system category and stale lifetime never authorize a delete event`(stack: Stack) = runBlocking<Unit> {
        SyncSqliteFixture(stack).use { f ->
            val repository = f.repository()
            repository.author(CreateCategory("a", "Personal"))
            val id = requireNotNull(repository.categoryBindings()["a"])
            runCatching { repository.previewCategoryDeletion(0) { true } }.isFailure shouldBe true
            val preview = repository.previewCategoryDeletion(id) { true }
            f.execute("UPDATE sync_category_local_identity SET identity='other' WHERE local_id=$id")
            runCatching {
                repository.deleteCategoryPreview(
                    preview,
                    SyncCommand(DeleteCategory("a"), preview.basis, "stale"),
                ) { true }
            }.isFailure shouldBe true
            f.scalar("SELECT COUNT(*) FROM sync_event") shouldBe "1"
        }
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `presence deletion retries its exact receipt after reopen without adopting a reused local row`(stack: Stack) =
        runBlocking<Unit> {
            val local = SyncSqliteFixture(stack)
            val repository = local.repository()
            SyncSqliteFixture(stack).use { peer ->
                val other = peer.repository(SyncScope("collection", "epoch", "tablet"))
                local.seedCategory(10, "Initial", flags = 17, hidden = true)
                repository.bindCategory("category", 10)
                val create = repository.author(CreateCategory("category", "Initial"))
                other.receive(create.bytes())
                val basis = setOf(create.operation.operationId)
                repository.author(EditCategory("category", "Edited"), basis)
                repository.receive(other.author(DeleteCategory("category"), basis).bytes())
            }
            val field = FieldRef(Field.CATEGORY_DELETED, categoryId = "category")
            val preview = repository.previewOrganizationConflict(field) { true }
            val command = SyncCommand(
                ResolveConflict(field, preview.conflictId, Value.BooleanValue(true)),
                preview.basis,
                "delete-presence-exact",
            )
            val receipt = repository.resolveOrganizationConflict(preview, command) { true }
            local.scalar("SELECT COUNT(*) FROM category WHERE id=10") shouldBe "0"
            val journal = local.rows("SELECT * FROM sync_category_reference_boundary ORDER BY id", 4)
            repository.resolveOrganizationConflict(preview, command) { true } shouldBe receipt
            local.rows("SELECT * FROM sync_category_reference_boundary ORDER BY id", 4) shouldBe journal
            val outbox = repository.outbox()
            local.closeConnection()
            SyncSqliteFixture(stack, local.directory, create = false).use { reopened ->
                reopened.seedCategory(10, "New local identity", flags = 91)
                val reloaded = reopened.repository()
                val identities = reopened.rows("SELECT * FROM sync_category_local_identity ORDER BY local_id", 2)
                reloaded.resolveOrganizationConflict(preview, command) { true } shouldBe receipt
                reloaded.outbox() shouldBe outbox
                reopened.scalar("SELECT name || ':' || flags FROM category WHERE id=10")
                    .shouldBe("New local identity:91")
                reopened.rows("SELECT * FROM sync_category_local_identity ORDER BY local_id", 2) shouldBe identities
                reopened.rows("SELECT * FROM sync_category_reference_boundary ORDER BY id", 4) shouldBe journal
                runCatching {
                    reloaded.resolveOrganizationConflict(preview, command.copy(operationId = "new-stale")) { true }
                }.isFailure shouldBe true
                reloaded.outbox() shouldBe outbox
            }
        }
}
