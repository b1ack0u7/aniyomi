package aniyomi.data.sync.causal

import aniyomi.domain.sync.causal.ContentSessions
import aniyomi.domain.sync.causal.ContentSyncProvider
import aniyomi.domain.sync.causal.ContentSyncTarget
import aniyomi.domain.sync.causal.CreateCategory
import aniyomi.domain.sync.causal.DeclareEdition
import aniyomi.domain.sync.causal.DeleteCategory
import aniyomi.domain.sync.causal.EditionKey
import aniyomi.domain.sync.causal.SetMemberships
import aniyomi.domain.sync.causal.Stack
import io.kotest.matchers.shouldBe
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource

class MembershipCategoryIdentityTest {
    @AfterEach
    fun resetProvider() {
        ContentSessions.provider = null
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `a captured local category selection never changes global identity after its sqlite id is reused`(
        stack: Stack,
    ) = runBlocking<Unit> {
        SyncSqliteFixture(stack).use { f ->
            val repository = f.repository()
            val title = f.seed().first
            val edition = EditionKey("collection", stack, 1, "/title")
            repository.bindEdition(edition, title)
            repository.author(DeclareEdition(edition, "Public title", ""))
            repository.author(CreateCategory("category-a", "Same name"))
            val selectedLocalId = requireNotNull(repository.categoryBindings().getValue("category-a"))
            repository.author(SetMemberships(edition.id, setOf("category-a")))
            ContentSessions.provider = object : ContentSyncProvider {
                override suspend fun target(stack: Stack, editionId: Long, itemId: Long) =
                    ContentSyncTarget(repository, edition)
                override suspend fun organizationTarget(stack: Stack) = repository
            }
            val observed = ContentSessions.openEdition(stack, title, false)
            repository.author(DeleteCategory("category-a"), repository.state().appliedOperationIds)
            repository.author(CreateCategory("category-b", "Same name"))
            repository.categoryBindings().getValue("category-b") shouldBe selectedLocalId
            repository.categoryBindings().getValue("category-a") shouldBe null
            val eventsBefore = f.scalar("SELECT COUNT(*) FROM sync_event")
            val outboxBefore = repository.outbox().size
            runCatching { observed.localMemberships(setOf(selectedLocalId)) }
            f.scalar("SELECT COUNT(*) FROM sync_event") shouldBe eventsBefore
            repository.outbox().size shouldBe outboxBefore
            f.scalar("SELECT COUNT(*) FROM ${f.membershipTable} WHERE category_id=$selectedLocalId") shouldBe "0"
            repository.state().organization.categoryDeleted("category-a") shouldBe true
            observed.permitsLegacyWrites shouldBe false
        }
    }
}
