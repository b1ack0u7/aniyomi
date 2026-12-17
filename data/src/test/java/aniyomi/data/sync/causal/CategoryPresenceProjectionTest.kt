package aniyomi.data.sync.causal

import aniyomi.domain.sync.causal.ContentSessions
import aniyomi.domain.sync.causal.ContentSyncProvider
import aniyomi.domain.sync.causal.ContentSyncTarget
import aniyomi.domain.sync.causal.CreateCategory
import aniyomi.domain.sync.causal.DeleteCategory
import aniyomi.domain.sync.causal.Field
import aniyomi.domain.sync.causal.FieldRef
import aniyomi.domain.sync.causal.OrganizationEdition
import aniyomi.domain.sync.causal.OrganizationSessions
import aniyomi.domain.sync.causal.Stack
import aniyomi.domain.sync.causal.StoredOperation
import aniyomi.domain.sync.causal.SyncCommand
import aniyomi.domain.sync.causal.SyncPersistence
import aniyomi.domain.sync.causal.SyncScope
import aniyomi.domain.sync.causal.Value
import io.kotest.matchers.shouldBe
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource

class CategoryPresenceProjectionTest {
    @AfterEach
    fun resetProvider() {
        ContentSessions.provider = null
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `own unique rename does not hide a concurrent presence conflict received after commit`(stack: Stack) =
        runBlocking<Unit> {
            SyncSqliteFixture(stack).use { f ->
                val real = f.repository()
                val created = real.author(CreateCategory("category", "Original"))
                val local = requireNotNull(real.categoryBindings().getValue("category"))
                val competitor = f.repository(SyncScope("collection", "epoch", "tablet"))
                val wrapped = object : SyncPersistence by real {
                    override suspend fun authorOrganizationBatch(
                        commands: List<SyncCommand>,
                        expectedCategories: Map<String, Long?>,
                        editions: List<OrganizationEdition>,
                        isCurrent: () -> Boolean,
                    ): List<StoredOperation> {
                        val committed = real.authorOrganizationBatch(commands, expectedCategories, editions, isCurrent)
                        competitor.author(DeleteCategory("category"), setOf(created.operation.operationId))
                        return committed
                    }
                }
                install(wrapped)
                val decision = OrganizationSessions.open(stack, false)
                decision.rename(local, "Mine") shouldBe true
                val organization = real.state().organization
                organization.registers.getValue(FieldRef(Field.CATEGORY_NAME, categoryId = "category"))
                    .value shouldBe Value.TextValue("Mine")
                organization.registers.getValue(FieldRef(Field.CATEGORY_DELETED, categoryId = "category"))
                    .value shouldBe null
                organization.categoryConflicts.getValue("category").isEmpty() shouldBe false
                decision.requiresConflictDecision shouldBe true
            }
        }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `own create name does not count as projected presence after a causal delete wins before inspection`(
        stack: Stack,
    ) = runBlocking<Unit> {
        SyncSqliteFixture(stack).use { f ->
            val real = f.repository()
            val competitor = f.repository(SyncScope("collection", "epoch", "tablet"))
            var createdId: String? = null
            val wrapped = object : SyncPersistence by real {
                override suspend fun authorOrganizationBatch(
                    commands: List<SyncCommand>,
                    expectedCategories: Map<String, Long?>,
                    editions: List<OrganizationEdition>,
                    isCurrent: () -> Boolean,
                ): List<StoredOperation> {
                    val committed = real.authorOrganizationBatch(commands, expectedCategories, editions, isCurrent)
                    val category = (commands.single().payload as CreateCategory).categoryId
                    createdId = category
                    competitor.author(DeleteCategory(category), setOf(committed.single().operation.operationId))
                    return committed
                }
            }
            install(wrapped)
            val decision = OrganizationSessions.open(stack, false)
            decision.create("Mine") shouldBe true
            val organization = real.state().organization
            val id = requireNotNull(createdId)
            organization.registers.getValue(FieldRef(Field.CATEGORY_NAME, categoryId = id))
                .value shouldBe Value.TextValue("Mine")
            organization.categoryDeleted(id) shouldBe true
            f.scalar("SELECT COUNT(*) FROM category WHERE id>0") shouldBe "0"
            decision.requiresConflictDecision shouldBe true
        }
    }

    private fun install(repository: SyncPersistence) {
        ContentSessions.provider = object : ContentSyncProvider {
            override suspend fun target(stack: Stack, editionId: Long, itemId: Long): ContentSyncTarget? = null
            override suspend fun organizationTarget(stack: Stack) = repository
        }
    }
}
