package aniyomi.data.sync.causal

import aniyomi.domain.sync.causal.AssociateCategories
import aniyomi.domain.sync.causal.CreateCategory
import aniyomi.domain.sync.causal.DeclareEdition
import aniyomi.domain.sync.causal.DeleteCategory
import aniyomi.domain.sync.causal.EditionKey
import aniyomi.domain.sync.causal.Field
import aniyomi.domain.sync.causal.FieldRef
import aniyomi.domain.sync.causal.SetMembership
import aniyomi.domain.sync.causal.SetMemberships
import aniyomi.domain.sync.causal.SimulatedReplica
import aniyomi.domain.sync.causal.Stack
import io.kotest.matchers.shouldBe
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource

class NativeMembershipProjectionTest {
    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `other titles membership writes retain global category provenance without leaking their memberships`(
        stack: Stack,
    ) = runBlocking<Unit> {
        SyncSqliteFixture(stack).use { fixture ->
            val repository = fixture.repository()
            val title = EditionKey("collection", stack, 1, "/title")
            val other = EditionKey("collection", stack, 1, "/other")
            repository.author(DeclareEdition(title, "Title", "Source"))
            repository.author(DeclareEdition(other, "Other", "Source"))
            repository.createCategory("first", "First")
            repository.createCategory("second", "Second")
            repository.author(SetMemberships(title.id, setOf("first")))
            repository.author(SetMemberships(other.id, setOf("second")))
            while (!repository.prepareReviewedBackupProjection(128) {}) { }

            suspend fun verify() {
                val full = repository.state()
                val scoped = repository.reviewedBackupStates(setOf(title)).getValue(title.id)
                scoped.registers shouldBe full.registers.filterKeys { it.editionId == null || it.editionId == title.id }
                scoped.organization shouldBe full.organization.copy(
                    registers = full.organization.registers.filterKeys {
                        it.editionId == null ||
                            it.editionId == title.id
                    },
                    membershipSelectionHeads = full.organization.membershipSelectionHeads.filterKeys {
                        it == title.id
                    },
                )
                fixture.scalar("SELECT count(*) FROM sync_review_projection_state") shouldBe "1"
                fixture.repository().reviewedBackupStates(setOf(title)).getValue(title.id) shouldBe scoped
            }

            verify()
            repository.author(DeleteCategory("first"))
            repository.author(SetMembership(other.id, "first", true))
            fixture.scalar("SELECT count(*) FROM sync_review_projection_state") shouldBe "0"
            verify()
            repository.author(SetMemberships(title.id, emptySet()))
            verify()
        }
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `category associations and later deletions preserve identical candidates in cached title view`(
        stack: Stack,
    ) = runBlocking<Unit> {
        SyncSqliteFixture(stack).use { fixture ->
            val repository = fixture.repository()
            val title = EditionKey("collection", stack, 1, "/title")
            val other = EditionKey("collection", stack, 1, "/other")
            repository.author(DeclareEdition(title, "Title", "Source"))
            repository.author(DeclareEdition(other, "Other", "Source"))
            repository.author(CreateCategory("first", "First"))
            repository.author(CreateCategory("second", "Second"))
            repository.author(SetMemberships(title.id, setOf("first", "second")))
            repository.author(SetMembership(other.id, "second", false))
            val previewBasis = repository.state().organization.registers.values.flatMap { it.provenance }.toSet()
            repository.author(AssociateCategories(setOf("first", "second"), previewBasis), previewBasis)
            repository.author(DeleteCategory("first"))
            while (!repository.prepareReviewedBackupProjection(128) {}) { }
            val full = repository.state()
            val projected = repository.reviewedBackupStates(setOf(title)).getValue(title.id)
            val categories = full.registers.filterKeys { it.kind != Field.MEMBERSHIP && it.editionId == null }
            projected.registers.filterKeys { it.editionId == null } shouldBe categories
            projected.registers[FieldRef(Field.MEMBERSHIP, title.id, categoryId = "first")] shouldBe
                full.registers[FieldRef(Field.MEMBERSHIP, title.id, categoryId = "first")]
            projected.organization.aliases shouldBe full.organization.aliases
            projected.organization.categoryConflicts shouldBe full.organization.categoryConflicts
            projected.organization.pendingCategoryIds shouldBe full.organization.pendingCategoryIds
            fixture.scalar("SELECT count(*) FROM sync_review_projection_state") shouldBe "1"
        }
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `concurrent deletion and another title membership retain category conflict in scoped cache`(
        stack: Stack,
    ) = runBlocking<Unit> {
        SyncSqliteFixture(stack).use { fixture ->
            val repository = fixture.repository()
            val title = EditionKey("collection", stack, 1, "/title")
            val other = EditionKey("collection", stack, 1, "/other")
            repository.author(DeclareEdition(title, "Title", "Source"))
            repository.author(DeclareEdition(other, "Other", "Source"))
            repository.author(CreateCategory("group", "Group"))
            repository.author(SetMembership(title.id, "group", true))
            while (!repository.prepareReviewedBackupProjection(128) {}) { }
            repository.reviewedBackupStates(setOf(title))
            fixture.scalar("SELECT count(*) FROM sync_review_projection_state") shouldBe "1"
            val peer = SimulatedReplica("collection", stack, "epoch", "tablet")
            repository.outbox().forEach(peer::receive)
            val deletion = peer.author(DeleteCategory("group"))
            repository.author(SetMembership(other.id, "group", true))
            repository.receive(deletion.bytes())
            val full = repository.state()
            val field = FieldRef(Field.CATEGORY_DELETED, categoryId = "group")
            (full.organization.registers.getValue(field).conflictId != null) shouldBe true
            val scoped = repository.reviewedBackupStates(setOf(title)).getValue(title.id)
            scoped.organization.registers.getValue(field) shouldBe full.organization.registers.getValue(field)
            scoped.organization.categoryConflicts shouldBe full.organization.categoryConflicts
            scoped.registers shouldBe full.registers.filterKeys { it.editionId == null || it.editionId == title.id }
            fixture.repository().reviewedBackupStates(setOf(title)).getValue(title.id) shouldBe scoped
        }
    }
}
