package aniyomi.data.sync.causal

import aniyomi.domain.sync.causal.ContentSessions
import aniyomi.domain.sync.causal.ContentSyncProvider
import aniyomi.domain.sync.causal.ContentSyncTarget
import aniyomi.domain.sync.causal.EditCategory
import aniyomi.domain.sync.causal.OrganizationSessions
import aniyomi.domain.sync.causal.Stack
import io.kotest.matchers.shouldBe
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.Arguments
import org.junit.jupiter.params.provider.MethodSource
import java.util.stream.Stream

class CategoryIncorporationBoundaryTest {
    enum class Incomplete { BIND_ONLY, EDIT_WITHOUT_CREATE }
    enum class Action { RENAME, DELETE, REORDER }

    @AfterEach
    fun resetProvider() {
        ContentSessions.provider = null
    }

    @ParameterizedTest
    @MethodSource("incompleteCases")
    fun `binding without category declaration never authorizes a visual organization command`(
        stack: Stack,
        incomplete: Incomplete,
        action: Action,
    ) = runBlocking<Unit> {
        SyncSqliteFixture(stack).use { f ->
            val repository = f.repository()
            f.seedCategory(10, "Original", flags = 17, hidden = true)
            repository.bindCategory("category", 10)
            if (incomplete == Incomplete.EDIT_WITHOUT_CREATE) {
                repository.author(EditCategory("category", "Original"))
                ("category" in repository.state().organization.pendingCategoryIds) shouldBe true
            }
            ContentSessions.provider = object : ContentSyncProvider {
                override suspend fun target(stack: Stack, editionId: Long, itemId: Long): ContentSyncTarget? = null
                override suspend fun organizationTarget(stack: Stack) = repository
            }
            val decision = OrganizationSessions.open(stack, false)
            val eventsBefore = f.scalar("SELECT COUNT(*) FROM sync_event")
            val outboxBefore = repository.outbox().size
            val scopesBefore = f.rows("SELECT * FROM sync_scope ORDER BY collection_id,data_epoch,device_id", 4)
            val categoryBefore = f.rows("SELECT id,name,sort,flags,hidden FROM category ORDER BY id", 5)
            val result = runCatching {
                when (action) {
                    Action.RENAME -> decision.rename(10, "Unauthorized")
                    Action.DELETE -> decision.delete(10)
                    Action.REORDER -> decision.reorder(listOf(10))
                }
            }
            f.scalar("SELECT COUNT(*) FROM sync_event") shouldBe eventsBefore
            repository.outbox().size shouldBe outboxBefore
            f.rows("SELECT * FROM sync_scope ORDER BY collection_id,data_epoch,device_id", 4) shouldBe scopesBefore
            f.rows("SELECT id,name,sort,flags,hidden FROM category ORDER BY id", 5) shouldBe categoryBefore
            (result.isFailure || decision.requiresConflictDecision) shouldBe true
        }
    }

    companion object {
        @JvmStatic
        fun incompleteCases(): Stream<Arguments> = Stack.entries.flatMap { stack ->
            Incomplete.entries.flatMap { incomplete ->
                Action.entries.map { action -> Arguments.of(stack, incomplete, action) }
            }
        }.stream()
    }
}
