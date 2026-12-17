package aniyomi.data.sync.causal

import aniyomi.domain.sync.causal.CategoryMembershipDecision
import aniyomi.domain.sync.causal.ContentSessions
import aniyomi.domain.sync.causal.ContentSyncProvider
import aniyomi.domain.sync.causal.ContentSyncTarget
import aniyomi.domain.sync.causal.CreateCategory
import aniyomi.domain.sync.causal.DeclareEdition
import aniyomi.domain.sync.causal.EditionKey
import aniyomi.domain.sync.causal.Field
import aniyomi.domain.sync.causal.FieldRef
import aniyomi.domain.sync.causal.SecondaryContentIdentity
import aniyomi.domain.sync.causal.SecondaryContentWriter
import aniyomi.domain.sync.causal.SetFavorite
import aniyomi.domain.sync.causal.Stack
import aniyomi.domain.sync.causal.SyncScope
import aniyomi.domain.sync.causal.Value
import io.kotest.matchers.shouldBe
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource

class CompatibleOwnMembershipHeadsTest {
    @AfterEach
    fun resetProvider() {
        ContentSessions.provider = null
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `two precommit own forks remain reversible without consuming an unseen compatible remote head`(
        stack: Stack,
    ) = runBlocking<Unit> {
        SyncSqliteFixture(stack).use { f ->
            val repository = f.repository()
            val title = f.seed().first
            val edition = EditionKey("collection", stack, 1, "/title")
            repository.bindEdition(edition, title)
            repository.author(DeclareEdition(edition, "Title", "Source"))
            repository.author(CreateCategory("category", "Personal"))
            val local = requireNotNull(repository.categoryBindings().getValue("category"))
            ContentSessions.provider = object : ContentSyncProvider {
                override suspend fun target(stack: Stack, editionId: Long, itemId: Long) =
                    ContentSyncTarget(repository, edition)
                override suspend fun organizationTarget(stack: Stack) = repository
            }
            val parent = ContentSessions.openEdition(stack, title, false)
            val view = CategoryMembershipDecision(
                stack,
                SecondaryContentIdentity(title, 1, "/title"),
                false,
            ) { true }.also { it.observe() }
            val noLegacy = SecondaryContentWriter { _, _ -> error("Scoped decision used legacy writer") }
            val first = view.decision()
            val second = view.decision()
            first.commit(setOf(local), noLegacy, favorite = true) shouldBe true
            second.commit(setOf(local), noLegacy, favorite = true) shouldBe true
            val favoriteField = FieldRef(Field.FAVORITE, edition.id)
            repository.state().registers.getValue(favoriteField).provenance.size shouldBe 2
            parent.adoptFavoriteDecision(first) shouldBe true
            parent.adoptFavoriteDecision(second) shouldBe true
            parent.favorite(false) shouldBe true
            val removed = repository.state().registers.getValue(favoriteField)
            removed.value shouldBe Value.BooleanValue(false)
            removed.conflictId shouldBe null
            f.scalar("SELECT favorite FROM ${f.titleTable} WHERE id=$title") shouldBe "0"
            view.synchronizeFavoriteBasis(parent)
            val clear = view.decision()
            clear.commit(emptySet(), noLegacy) shouldBe true
            clear.requiresConflictDecision shouldBe false
            f.scalar("SELECT COUNT(*) FROM ${f.membershipTable}") shouldBe "0"
            repository.state().registers.getValue(
                FieldRef(Field.MEMBERSHIP, edition.id, categoryId = "category"),
            ).value shouldBe Value.BooleanValue(false)
            val third = view.decision()
            val fourth = view.decision()
            val beforeRemote = repository.state().registers.getValue(favoriteField).provenance
            val competitor = f.repository(SyncScope("collection", "epoch", "tablet"))
            val remote = competitor.author(SetFavorite(edition.id, true), beforeRemote)
            third.commit(emptySet(), noLegacy, favorite = true) shouldBe true
            fourth.commit(emptySet(), noLegacy, favorite = true) shouldBe true
            parent.adoptFavoriteDecision(third) shouldBe true
            parent.adoptFavoriteDecision(fourth) shouldBe true
            parent.favorite(false) shouldBe true
            val conflicted = repository.state().registers.getValue(favoriteField)
            conflicted.value shouldBe null
            (conflicted.conflictId != null) shouldBe true
            conflicted.candidates.any {
                it.value == Value.BooleanValue(true) && remote.operation.operationId in it.provenance
            } shouldBe true
            parent.permitsEffects(Field.FAVORITE, false) shouldBe false
        }
    }
}
