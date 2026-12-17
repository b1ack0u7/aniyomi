package aniyomi.data.sync.causal

import aniyomi.domain.sync.causal.AssociateCategories
import aniyomi.domain.sync.causal.CategoryAssociationPreview
import aniyomi.domain.sync.causal.CreateCategory
import aniyomi.domain.sync.causal.DeleteCategory
import aniyomi.domain.sync.causal.EditCategory
import aniyomi.domain.sync.causal.Field
import aniyomi.domain.sync.causal.FieldRef
import aniyomi.domain.sync.causal.OrganizationSessions
import aniyomi.domain.sync.causal.SimulatedReplica
import aniyomi.domain.sync.causal.Stack
import aniyomi.domain.sync.causal.SyncCommand
import aniyomi.domain.sync.causal.SyncPersistence
import io.kotest.matchers.shouldBe
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.Arguments
import org.junit.jupiter.params.provider.EnumSource
import org.junit.jupiter.params.provider.MethodSource
import java.util.stream.Stream

class CategoryAssociationBoundaryMatrixTest {
    enum class Incomplete { BIND_ONLY, EDIT_WITHOUT_CREATE }

    @ParameterizedTest
    @MethodSource("incompleteCases")
    fun `association requires complete declarations for every selected physical row`(
        stack: Stack,
        incomplete: Incomplete,
    ) = runBlocking<Unit> {
        SyncSqliteFixture(stack).use { fixture ->
            val repository = fixture.repository()
            fixture.seedCategory(10, "Shared")
            fixture.seedCategory(11, "Shared")
            repository.bindCategory("a", 10)
            repository.bindCategory("b", 11)
            repository.author(CreateCategory("a", "Shared"))
            if (incomplete == Incomplete.EDIT_WITHOUT_CREATE) repository.author(EditCategory("b", "Shared"))
            val before = fixture.categoryState()
            val outbox = repository.outbox()
            assertThrows<IllegalArgumentException> {
                repository.previewCategoryAssociation(setOf(10, 11)) { true }
            }
            fixture.categoryState() shouldBe before
            repository.outbox() shouldBe outbox
            repository.categoryBindings() shouldBe mapOf("a" to 10L, "b" to 11L)
        }
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `empty one-row system and private selections never author an association`(stack: Stack) = runBlocking<Unit> {
        SyncSqliteFixture(stack).use { fixture ->
            val repository = fixture.categories()
            val before = fixture.categoryState()
            val outbox = repository.outbox()
            for (selection in listOf(emptySet(), setOf(10L), setOf(0L, 10L))) {
                assertThrows<IllegalArgumentException> {
                    repository.previewCategoryAssociation(selection) { true }
                }
            }
            val privateSession = OrganizationSessions.open(stack, true)
            assertThrows<IllegalArgumentException> { privateSession.previewAssociation(setOf(10, 11)) }
            privateSession.close()
            fixture.categoryState() shouldBe before
            repository.outbox() shouldBe outbox
        }
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `forged empty preview basis cannot associate declared categories`(stack: Stack) = runBlocking<Unit> {
        SyncSqliteFixture(stack).use { fixture ->
            val repository = fixture.categories()
            val preview = repository.previewCategoryAssociation(setOf(10, 11)) { true }
            preview.basis.isNotEmpty() shouldBe true
            val forged = preview.copy(basis = emptySet())
            val before = fixture.categoryState()
            assertThrows<IllegalArgumentException> {
                repository.associateCategoryPreview(forged, forged.command("empty-basis")) { true }
            }
            fixture.categoryState() shouldBe before
        }
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `remote presence deletion invalidates the old preview without undoing that deletion`(
        stack: Stack,
    ) = runBlocking<Unit> {
        SyncSqliteFixture(stack).use { fixture ->
            val repository = fixture.categories()
            val preview = repository.previewCategoryAssociation(setOf(10, 11)) { true }
            val remote = SimulatedReplica("collection", stack, "epoch", "remote-presence")
            repository.outbox().forEach(remote::receive)
            val presence = FieldRef(Field.CATEGORY_DELETED, categoryId = "b")
            val deletion = remote.author(
                DeleteCategory("b"),
                repository.state().organization.registers.getValue(presence).provenance,
            )
            repository.receive(deletion.bytes())
            repository.state().organization.categoryDeleted("b") shouldBe true
            val before = fixture.categoryState()
            val state = repository.state()
            val outbox = repository.outbox()
            assertThrows<IllegalArgumentException> {
                repository.associateCategoryPreview(preview, preview.command("stale-presence")) { true }
            }
            fixture.categoryState() shouldBe before
            repository.state() shouldBe state
            repository.outbox() shouldBe outbox
        }
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `identical category row id reuse cannot reattach the deleted binding through preview`(
        stack: Stack,
    ) = runBlocking<Unit> {
        SyncSqliteFixture(stack).use { fixture ->
            val repository = fixture.categories()
            val preview = repository.previewCategoryAssociation(setOf(10, 11)) { true }
            val row = requireNotNull(preview.categories.singleOrNull { it.localId == 11L })
            fixture.execute("DELETE FROM category WHERE id = 11")
            fixture.seedCategory(11, row.name, row.order, row.flags, row.hidden)
            repository.categoryBindings()["b"] shouldBe null
            val before = fixture.categoryState()
            assertThrows<IllegalArgumentException> {
                repository.associateCategoryPreview(preview, preview.command("reused-category")) { true }
            }
            fixture.categoryState() shouldBe before
            repository.categoryBindings()["b"] shouldBe null
            fixture.rows("SELECT id,name,sort,flags,hidden FROM category WHERE id = 11", 5).single() shouldBe
                listOf("11", row.name, row.order.toString(), row.flags.toString(), if (row.hidden) "1" else "0")
        }
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `sqlite abort after member insertion rolls back membership binding and durable intent`(
        stack: Stack,
    ) = runBlocking<Unit> {
        SyncSqliteFixture(stack).use { fixture ->
            val repository = fixture.categories()
            val (first, _) = fixture.seed()
            val (second, _) = fixture.seed("/other-title", "/other-item")
            fixture.execute(
                "INSERT INTO ${fixture.membershipTable} (${fixture.titleTable}_id,category_id) VALUES ($first,10)",
            )
            fixture.execute(
                "INSERT INTO ${fixture.membershipTable} (${fixture.titleTable}_id,category_id) VALUES ($second,11)",
            )
            val preview = repository.previewCategoryAssociation(setOf(10, 11)) { true }
            val command = preview.command("member-projection-abort")
            val before = fixture.categoryState()
            val state = repository.state()
            val outbox = repository.outbox()
            val checkpoints = repository.checkpoints()
            fixture.scalar("PRAGMA journal_mode") shouldBe "wal"
            fixture.execute(
                "CREATE TRIGGER association_member_abort BEFORE DELETE ON ${fixture.membershipTable} " +
                    "WHEN OLD.category_id = 11 AND EXISTS (SELECT 1 FROM ${fixture.membershipTable} " +
                    "WHERE ${fixture.titleTable}_id = OLD.${fixture.titleTable}_id AND category_id = 10) " +
                    "BEGIN SELECT RAISE(ABORT, 'association-after-insert-stop'); END",
            )
            val failure = assertThrows<Exception> {
                repository.associateCategoryPreview(preview, command) { true }
            }
            generateSequence<Throwable>(failure) { it.cause }
                .any { it.message.orEmpty().contains("association-after-insert-stop") } shouldBe true
            fixture.categoryState() shouldBe before
            repository.state() shouldBe state
            repository.outbox() shouldBe outbox
            repository.checkpoints() shouldBe checkpoints
            fixture.execute("DROP TRIGGER association_member_abort")
            repository.associateCategoryPreview(preview, command) { true }
            fixture.scalar("SELECT COUNT(*) FROM ${fixture.membershipTable} WHERE category_id = 10") shouldBe "2"
            fixture.scalar("SELECT COUNT(*) FROM ${fixture.membershipTable} WHERE category_id = 11") shouldBe "0"
            fixture.scalar("SELECT flags || ':' || hidden FROM category WHERE id = 11") shouldBe "29:1"
            repository.outbox().size shouldBe outbox.size + 1
        }
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `duplicate delivery and exact receipt retry do not duplicate a durable association after reopening`(
        stack: Stack,
    ) = runBlocking<Unit> {
        val fixture = SyncSqliteFixture(stack)
        val repository = fixture.categories()
        val preview = repository.previewCategoryAssociation(setOf(10, 11)) { true }
        val command = preview.command("one-association")
        val stored = repository.associateCategoryPreview(preview, command) { true }
        val state = repository.state()
        val outbox = repository.outbox()
        repository.receive(stored.bytes())
        repository.receive(stored.bytes())
        repository.associateCategoryPreview(preview, command) { true } shouldBe stored
        assertThrows<IllegalArgumentException> {
            repository.associateCategoryPreview(preview, command.copy(operationId = "stale-new-intention")) { true }
        }
        repository.state() shouldBe state
        repository.outbox() shouldBe outbox
        val categories = fixture.rows("SELECT id,name,sort,flags,hidden FROM category ORDER BY id", 5)
        fixture.closeConnection()
        SyncSqliteFixture(stack, fixture.directory, create = false).use { reopened ->
            val reloaded = reopened.repository()
            reloaded.associateCategoryPreview(preview, command) { true } shouldBe stored
            reloaded.state() shouldBe state
            reloaded.outbox() shouldBe outbox
            reloaded.categoryBindings() shouldBe mapOf("a" to 10L, "b" to 10L)
            reopened.rows("SELECT id,name,sort,flags,hidden FROM category ORDER BY id", 5) shouldBe categories
            reopened.scalar("SELECT flags || ':' || hidden FROM category WHERE id = 11") shouldBe "29:1"
        }
    }

    private suspend fun SyncSqliteFixture.categories(): SyncPersistence {
        seedCategory(10, "Shared", order = 14, flags = 17)
        seedCategory(11, "Shared", order = 29, flags = 29, hidden = true)
        return repository().also { repository ->
            repository.bindCategory("a", 10)
            repository.bindCategory("b", 11)
            repository.author(CreateCategory("a", "Shared"))
            repository.author(CreateCategory("b", "Shared"))
        }
    }

    private fun CategoryAssociationPreview.command(id: String) =
        SyncCommand(AssociateCategories(categoryIds, basis), basis, id)

    private suspend fun SyncSqliteFixture.categoryState() = listOf(
        rows("SELECT id,name,sort,flags,hidden FROM category ORDER BY id", 5),
        rows("SELECT id,${titleTable}_id,category_id FROM $membershipTable ORDER BY category_id,${titleTable}_id", 3),
        rows("SELECT id,version FROM $titleTable ORDER BY id", 2),
        rows("SELECT collection_id,data_epoch,stable_id,local_id FROM sync_category_binding ORDER BY stable_id", 4),
        rows("SELECT operation_id,status,original_hash,hex(projection_bytes) FROM sync_event ORDER BY operation_id", 4),
        rows("SELECT operation_id,original_hash,hex(original_bytes) FROM sync_outbox ORDER BY operation_id", 3),
        rows("SELECT collection_id,data_epoch,device_id,next_sequence FROM sync_scope ORDER BY device_id", 4),
        rows(
            "SELECT collection_id,data_epoch,device_id,contiguous_sequence FROM sync_checkpoint ORDER BY device_id",
            4,
        ),
        rows("SELECT collection_id,data_epoch,stable_id,name,sort,flags,hidden FROM sync_category_archive", 7),
        rows(
            "SELECT collection_id,data_epoch,stable_id,local_id,source_id,remote_url " +
                "FROM sync_category_member_archive ORDER BY stable_id,local_id",
            6,
        ),
    )

    companion object {
        @JvmStatic
        fun incompleteCases(): Stream<Arguments> = Stack.entries.flatMap { stack ->
            Incomplete.entries.map { Arguments.of(stack, it) }
        }.stream()
    }
}
