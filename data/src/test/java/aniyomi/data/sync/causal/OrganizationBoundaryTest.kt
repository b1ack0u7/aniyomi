package aniyomi.data.sync.causal

import aniyomi.domain.sync.causal.ContentSessions
import aniyomi.domain.sync.causal.ContentSyncProvider
import aniyomi.domain.sync.causal.ContentSyncTarget
import aniyomi.domain.sync.causal.DeclareEdition
import aniyomi.domain.sync.causal.EditionKey
import aniyomi.domain.sync.causal.OrganizationSessions
import aniyomi.domain.sync.causal.SecondaryContentIdentity
import aniyomi.domain.sync.causal.Stack
import aniyomi.domain.sync.causal.SyncPersistence
import aniyomi.domain.sync.causal.SyncScope
import io.kotest.assertions.throwables.shouldThrowAny
import io.kotest.matchers.shouldBe
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource

class OrganizationBoundaryTest {
    @AfterEach
    fun resetProvider() {
        ContentSessions.provider = null
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `observed collection replacement permanently expires the old callback even when restored`(stack: Stack) =
        runBlocking<Unit> {
            SyncSqliteFixture(stack).use { f ->
                val first = f.repository()
                val second = f.repository(SyncScope("other-collection", "epoch", "phone"))
                var current: SyncPersistence = first
                ContentSessions.provider = object : ContentSyncProvider {
                    override suspend fun target(stack: Stack, editionId: Long, itemId: Long): ContentSyncTarget? = null
                    override suspend fun organizationTarget(stack: Stack) = current
                }
                val dialog = OrganizationSessions.open(stack, false)
                current = second
                shouldThrowAny { dialog.create("Old dialog") }
                current = first
                runCatching { dialog.create("Old dialog") }
                first.outbox().size shouldBe 0
                second.outbox().size shouldBe 0
                dialog.isCurrent shouldBe false
            }
        }

    @Test
    fun `season binding failure permanently expires decision even when provider restores the same key`() =
        runBlocking<Unit> {
            SyncSqliteFixture(Stack.ANIME).use { f ->
                val repo = f.repository()
                val local = f.seed().first
                val key = EditionKey("collection", Stack.ANIME, 1, "/title")
                repo.bindEdition(key, local)
                repo.author(DeclareEdition(key, "Public", ""))
                var resolves = true
                ContentSessions.provider = object : ContentSyncProvider {
                    override suspend fun target(stack: Stack, editionId: Long, itemId: Long) =
                        if (resolves) ContentSyncTarget(repo, key) else null
                    override suspend fun organizationTarget(stack: Stack) = repo
                }
                val identity = SecondaryContentIdentity(local, 1, "/title")
                val dialog = OrganizationSessions.open(Stack.ANIME, false)
                dialog.observeSeasons(listOf(identity))
                resolves = false
                shouldThrowAny { dialog.seasonParent(identity, null, "2") }
                resolves = true
                runCatching { dialog.seasonParent(identity, null, "2") }
                repo.outbox().size shouldBe 1
                f.scalar("SELECT remote_season_number FROM anime WHERE id=$local") shouldBe "-1.0"
                dialog.isCurrent shouldBe false
            }
        }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `organization integration cannot authorize primary legacy writes for its enrolled edition`(stack: Stack) =
        runBlocking<Unit> {
            SyncSqliteFixture(stack).use { f ->
                val repo = f.repository()
                val local = f.seed().first
                val key = EditionKey("collection", stack, 1, "/title")
                repo.bindEdition(key, local)
                repo.author(DeclareEdition(key, "Public", ""))
                ContentSessions.provider = object : ContentSyncProvider {
                    override suspend fun target(stack: Stack, editionId: Long, itemId: Long): ContentSyncTarget? = null
                    override suspend fun organizationTarget(stack: Stack) = repo
                }
                val session = runCatching { ContentSessions.openEdition(stack, local, false) }.getOrNull()
                if (session != null) {
                    val consumed = session.favorite(true)
                    if (!consumed && session.permitsLegacyWrites) {
                        f.execute("UPDATE ${f.titleTable} SET favorite=1 WHERE id=$local")
                    }
                }
                f.scalar("SELECT favorite FROM ${f.titleTable} WHERE id=$local") shouldBe "0"
                repo.outbox().size shouldBe 1
            }
        }
}
