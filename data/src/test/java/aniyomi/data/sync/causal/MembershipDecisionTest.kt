package aniyomi.data.sync.causal

import aniyomi.domain.sync.causal.CategoryMembershipDecision
import aniyomi.domain.sync.causal.ContentSessions
import aniyomi.domain.sync.causal.ContentSyncProvider
import aniyomi.domain.sync.causal.ContentSyncTarget
import aniyomi.domain.sync.causal.CreateCategory
import aniyomi.domain.sync.causal.DeclareEdition
import aniyomi.domain.sync.causal.DeleteCategory
import aniyomi.domain.sync.causal.EditionKey
import aniyomi.domain.sync.causal.Field
import aniyomi.domain.sync.causal.FieldRef
import aniyomi.domain.sync.causal.SecondaryContentIdentity
import aniyomi.domain.sync.causal.SecondaryContentWriter
import aniyomi.domain.sync.causal.SetMemberships
import aniyomi.domain.sync.causal.Stack
import aniyomi.domain.sync.causal.SyncPersistence
import aniyomi.domain.sync.causal.SyncScope
import aniyomi.domain.sync.causal.Value
import io.kotest.matchers.shouldBe
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource

class MembershipDecisionTest {
    private val noLegacy = SecondaryContentWriter { _, _ -> error("Scoped decision used legacy writer") }

    @AfterEach
    fun resetProvider() {
        ContentSessions.provider = null
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `new public membership decision cannot replace selected global A by same-named B with its old local id`(
        stack: Stack,
    ) = runBlocking<Unit> {
        SyncSqliteFixture(stack).use { f ->
            val bound = f.bound()
            val view = bound.view(private = false)
            val dialog = view.decision()
            bound.replaceA()
            val before = bound.repository.outbox().size
            runCatching { dialog.commit(setOf(bound.localA), noLegacy) }
            bound.repository.outbox().size shouldBe before
            f.scalar("SELECT COUNT(*) FROM ${f.membershipTable} WHERE category_id=${bound.localA}") shouldBe "0"
            dialog.isCurrent shouldBe false
        }
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `private membership commits durably without favorite effects and closes on reused category ids`(
        stack: Stack,
    ) = runBlocking<Unit> {
        SyncSqliteFixture(stack).use { f ->
            val bound = f.bound()
            val view = bound.view(private = true)
            val dialog = view.decision()
            val beforePrivate = bound.repository.outbox().size
            dialog.commit(setOf(bound.localA), noLegacy, favorite = true) shouldBe true
            dialog.permitsFavoriteEffects shouldBe false
            bound.repository.outbox().size shouldBe beforePrivate + 2
            bound.replaceA()
            val beforeValidate = bound.repository.outbox().size
            runCatching { dialog.validate() }.isFailure shouldBe true
            dialog.isCurrent shouldBe false
            runCatching { dialog.decision() }.isFailure shouldBe true
            bound.repository.outbox().size shouldBe beforeValidate
            f.scalar("SELECT COUNT(*) FROM ${f.membershipTable} WHERE category_id=${bound.localA}") shouldBe "0"
        }
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `accepted favorite retains its own one-shot effect when the same batch has membership conflicts`(
        stack: Stack,
    ) = runBlocking<Unit> {
        SyncSqliteFixture(stack).use { f ->
            val bound = f.bound(twoCategories = true)
            val view = bound.view(private = false)
            val dialog = view.decision()
            val competitor = f.repository(SyncScope("collection", "epoch", "tablet"))
            competitor.author(SetMemberships(bound.edition.id, setOf("category-b")), setOf(bound.membershipId))
            var favoriteSinks = 0
            val first = dialog.commit(setOf(bound.localA), noLegacy, favorite = true)
            first shouldBe true
            val state = bound.repository.state()
            state.registers.getValue(FieldRef(Field.FAVORITE, bound.edition.id)).value shouldBe Value.BooleanValue(true)
            state.registers.getValue(FieldRef(Field.MEMBERSHIP, bound.edition.id, categoryId = "category-a"))
                .value shouldBe null
            dialog.requiresConflictDecision shouldBe true
            dialog.permitsFavoriteEffects shouldBe true
            if (first && dialog.permitsFavoriteEffects) favoriteSinks++
            val afterFirst = bound.repository.outbox().size
            val duplicate = dialog.commit(setOf(bound.localA), noLegacy, favorite = true)
            if (duplicate && dialog.permitsFavoriteEffects) favoriteSinks++
            duplicate shouldBe false
            favoriteSinks shouldBe 1
            bound.repository.outbox().size shouldBe afterFirst
            f.scalar("SELECT favorite FROM ${f.titleTable} WHERE id=${bound.title}") shouldBe "1"
        }
    }

    private suspend fun SyncSqliteFixture.bound(twoCategories: Boolean = false): Bound {
        val repository = repository()
        val title = seed().first
        val edition = EditionKey("collection", stack, 1, "/title")
        repository.bindEdition(edition, title)
        repository.author(DeclareEdition(edition, "Public title", ""))
        repository.author(CreateCategory("category-a", "Same name"))
        if (twoCategories) repository.author(CreateCategory("category-b", "Same name"))
        val localA = requireNotNull(repository.categoryBindings().getValue("category-a"))
        val membership = repository.author(SetMemberships(edition.id, setOf("category-a")))
        ContentSessions.provider = object : ContentSyncProvider {
            override suspend fun target(stack: Stack, editionId: Long, itemId: Long) =
                ContentSyncTarget(repository, edition)
            override suspend fun organizationTarget(stack: Stack) = repository
        }
        return Bound(stack, repository, title, edition, localA, membership.operation.operationId)
    }

    private data class Bound(
        val stack: Stack,
        val repository: SyncPersistence,
        val title: Long,
        val edition: EditionKey,
        val localA: Long,
        val membershipId: String,
    ) {
        suspend fun view(private: Boolean) = CategoryMembershipDecision(
            stack,
            SecondaryContentIdentity(title, edition.sourceId, edition.url),
            private,
        ) { true }.also { it.observe() }

        suspend fun replaceA() {
            repository.author(DeleteCategory("category-a"), repository.state().appliedOperationIds)
            repository.author(CreateCategory("category-b", "Same name"))
            repository.categoryBindings().getValue("category-b") shouldBe localA
            repository.categoryBindings().getValue("category-a") shouldBe null
        }
    }
}
