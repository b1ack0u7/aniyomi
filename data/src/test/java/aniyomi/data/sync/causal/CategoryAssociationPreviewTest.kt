package aniyomi.data.sync.causal

import aniyomi.domain.sync.causal.AssociateCategories
import aniyomi.domain.sync.causal.ContentSessions
import aniyomi.domain.sync.causal.ContentSyncProvider
import aniyomi.domain.sync.causal.ContentSyncTarget
import aniyomi.domain.sync.causal.CreateCategory
import aniyomi.domain.sync.causal.EditCategory
import aniyomi.domain.sync.causal.OrganizationSessions
import aniyomi.domain.sync.causal.Stack
import aniyomi.domain.sync.causal.SyncCommand
import aniyomi.domain.sync.causal.SyncPersistence
import io.kotest.matchers.shouldBe
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource

class CategoryAssociationPreviewTest {
    @AfterEach
    fun detach() {
        ContentSessions.provider = null
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `association reports unresolved names instead of claiming a projected decision`(stack: Stack) =
        runBlocking<Unit> {
            for (conflicting in listOf(false, true)) {
                SyncSqliteFixture(stack).use { fixture ->
                    val repository = fixture.repository()
                    fixture.seedCategory(10, "First")
                    fixture.seedCategory(11, if (conflicting) "Second" else "First")
                    repository.bindCategory("a", 10)
                    repository.bindCategory("b", 11)
                    repository.author(CreateCategory("a", "First"))
                    repository.author(CreateCategory("b", if (conflicting) "Second" else "First"))
                    ContentSessions.provider = object : ContentSyncProvider {
                        override suspend fun target(
                            stack: Stack,
                            editionId: Long,
                            itemId: Long,
                        ): ContentSyncTarget? = null
                        override suspend fun organizationTarget(stack: Stack): SyncPersistence = repository
                    }
                    val session = OrganizationSessions.open(stack, false)
                    val preview = session.previewAssociation(setOf(10, 11))
                    session.associate(preview) { true } shouldBe true
                    session.requiresConflictDecision shouldBe conflicting
                    session.close()
                    ContentSessions.provider = null
                }
            }
        }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `preview freezes local rows and members and association preserves detached presentation`(stack: Stack) =
        runBlocking<Unit> {
            SyncSqliteFixture(stack).use { fixture ->
                val repository = fixture.repository()
                val (first, _) = fixture.seed()
                val (second, _) = fixture.seed("/second", "/second-item")
                fixture.seedCategory(10, "First", flags = 17, hidden = true)
                fixture.seedCategory(11, "Second", flags = 29)
                repository.bindCategory("a", 10)
                repository.bindCategory("b", 11)
                repository.author(CreateCategory("a", "First"))
                repository.author(CreateCategory("b", "Second"))
                fixture.execute(
                    "INSERT INTO ${fixture.membershipTable} (${fixture.titleTable}_id, category_id) VALUES ($first, 10)",
                )
                fixture.execute(
                    "INSERT INTO ${fixture.membershipTable} (${fixture.titleTable}_id, category_id) VALUES ($second, 11)",
                )
                val preview = repository.previewCategoryAssociation(setOf(10, 11)) { true }
                preview.retainedLocalId shouldBe 10L
                preview.categories.map { it.members.size }.sorted() shouldBe listOf(1, 1)
                val command =
                    SyncCommand(AssociateCategories(preview.categoryIds, preview.basis), preview.basis, "assoc")
                repository.associateCategoryPreview(preview, command) { true }
                repository.categoryBindings().values.toSet() shouldBe setOf(10L)
                fixture.scalar("SELECT COUNT(*) FROM ${fixture.membershipTable} WHERE category_id = 10") shouldBe "2"
                fixture.scalar("SELECT COUNT(*) FROM ${fixture.membershipTable} WHERE category_id = 11") shouldBe "0"
                fixture.scalar("SELECT flags || ':' || hidden FROM category WHERE id = 11") shouldBe "29:0"
            }
        }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `stale preview and system category reject without writing outbox`(stack: Stack) = runBlocking<Unit> {
        SyncSqliteFixture(stack).use { fixture ->
            val repository = fixture.repository()
            fixture.seedCategory(10, "First")
            fixture.seedCategory(11, "Second")
            repository.bindCategory("a", 10)
            repository.bindCategory("b", 11)
            repository.author(CreateCategory("a", "First"))
            repository.author(CreateCategory("b", "Second"))
            runCatching { repository.previewCategoryAssociation(setOf(0, 10)) { true } }.isFailure shouldBe true
            val preview = repository.previewCategoryAssociation(setOf(10, 11)) { true }
            repository.author(EditCategory("a", "Changed"), preview.basis)
            val count = repository.outbox().size
            val command = SyncCommand(AssociateCategories(preview.categoryIds, preview.basis), preview.basis, "assoc")
            runCatching { repository.associateCategoryPreview(preview, command) { true } }.isFailure shouldBe true
            repository.outbox().size shouldBe count
            repository.categoryBindings().values.toSet() shouldBe setOf(10L, 11L)
        }
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `sqlite abort during projection rolls back association and outbox`(stack: Stack) = runBlocking<Unit> {
        SyncSqliteFixture(stack).use { fixture ->
            val repository = fixture.repository()
            fixture.seedCategory(10, "First")
            fixture.seedCategory(11, "Second")
            repository.bindCategory("a", 10)
            repository.bindCategory("b", 11)
            repository.author(CreateCategory("a", "First"))
            repository.author(CreateCategory("b", "Second"))
            val preview = repository.previewCategoryAssociation(setOf(10, 11)) { true }
            val before = repository.outbox().size
            fixture.execute(
                "CREATE TRIGGER fail_association BEFORE UPDATE ON sync_category_binding " +
                    "BEGIN SELECT RAISE(ABORT, 'projection failure'); END",
            )
            val command = SyncCommand(AssociateCategories(preview.categoryIds, preview.basis), preview.basis, "assoc")
            runCatching { repository.associateCategoryPreview(preview, command) { true } }.isFailure shouldBe true
            repository.outbox().size shouldBe before
            repository.categoryBindings().values.toSet() shouldBe setOf(10L, 11L)
        }
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `local membership and binding changes invalidate preview`(stack: Stack) = runBlocking<Unit> {
        SyncSqliteFixture(stack).use { fixture ->
            val repository = fixture.repository()
            val (title, _) = fixture.seed()
            fixture.seedCategory(10, "First")
            fixture.seedCategory(11, "Second")
            fixture.seedCategory(12, "Other")
            repository.bindCategory("a", 10)
            repository.bindCategory("b", 11)
            repository.author(CreateCategory("a", "First"))
            repository.author(CreateCategory("b", "Second"))
            val original = repository.previewCategoryAssociation(setOf(10, 11)) { true }
            val command =
                SyncCommand(AssociateCategories(original.categoryIds, original.basis), original.basis, "assoc")
            val before = repository.outbox().size
            fixture.execute(
                "INSERT INTO ${fixture.membershipTable} (${fixture.titleTable}_id, category_id) VALUES ($title, 10)",
            )
            runCatching { repository.associateCategoryPreview(original, command) { true } }.isFailure shouldBe true
            val afterMembership = repository.previewCategoryAssociation(setOf(10, 11)) { true }
            fixture.execute("UPDATE sync_category_binding SET local_id = 12 WHERE stable_id = 'b'")
            runCatching { repository.associateCategoryPreview(afterMembership, command) { true } }.isFailure shouldBe
                true
            repository.outbox().size shouldBe before
        }
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `new alias and revoked reference permission invalidate preview`(stack: Stack) = runBlocking<Unit> {
        SyncSqliteFixture(stack).use { fixture ->
            val repository = fixture.repository()
            fixture.seedCategory(10, "First")
            fixture.seedCategory(11, "Second")
            fixture.seedCategory(12, "Third")
            listOf("a" to 10L, "b" to 11L, "c" to 12L).forEach { (id, local) ->
                repository.bindCategory(id, local)
                repository.author(CreateCategory(id, id))
            }
            val preview = repository.previewCategoryAssociation(setOf(10, 11)) { true }
            val command = SyncCommand(AssociateCategories(preview.categoryIds, preview.basis), preview.basis, "assoc")
            val before = repository.outbox().size
            runCatching { repository.associateCategoryPreview(preview, command) { false } }.isFailure shouldBe true
            repository.outbox().size shouldBe before
            val basis = repository.state().appliedOperationIds
            repository.author(AssociateCategories(setOf("a", "c"), basis), basis)
            val afterAlias = repository.outbox().size
            runCatching { repository.associateCategoryPreview(preview, command) { true } }.isFailure shouldBe true
            repository.outbox().size shouldBe afterAlias
        }
    }
}
