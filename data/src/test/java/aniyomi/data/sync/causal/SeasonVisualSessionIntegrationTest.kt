package aniyomi.data.sync.causal

import aniyomi.domain.sync.causal.ContentSessions
import aniyomi.domain.sync.causal.ContentSyncProvider
import aniyomi.domain.sync.causal.ContentSyncTarget
import aniyomi.domain.sync.causal.DeclareEdition
import aniyomi.domain.sync.causal.EditionKey
import aniyomi.domain.sync.causal.OrganizationSeasonChange
import aniyomi.domain.sync.causal.OrganizationSessions
import aniyomi.domain.sync.causal.SecondaryContentIdentity
import aniyomi.domain.sync.causal.Stack
import io.kotest.assertions.throwables.shouldThrowAny
import io.kotest.matchers.shouldBe
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test

class SeasonVisualSessionIntegrationTest {
    @AfterEach
    fun reset() {
        ContentSessions.provider = null
    }

    @Test
    fun `visual batch preserves exact descriptive number and presentation with idempotent retry`() = runBlocking<Unit> {
        SyncSqliteFixture(Stack.ANIME).use { f ->
            val repo = f.repository()
            val parent = f.seed("/parent").first
            val child = f.seed("/child").first
            val keys = mapOf(
                parent to EditionKey("collection", Stack.ANIME, 1, "/parent"),
                child to EditionKey("collection", Stack.ANIME, 1, "/child"),
            )
            keys.forEach { (local, key) ->
                repo.bindEdition(key, local)
                repo.author(DeclareEdition(key, "Title", ""))
            }
            ContentSessions.provider = object : ContentSyncProvider {
                override suspend fun target(stack: Stack, editionId: Long, itemId: Long) =
                    keys[editionId]?.let { ContentSyncTarget(repo, it) }
                override suspend fun organizationTarget(stack: Stack) = repo
            }
            val p = SecondaryContentIdentity(parent, 1, "/parent")
            val c = SecondaryContentIdentity(child, 1, "/child")
            val session = OrganizationSessions.open(Stack.ANIME, false)
            session.observeSeasons(listOf(p, c))
            f.execute("UPDATE anime SET user_season_flags=91 WHERE id=$child")
            val changes = listOf(OrganizationSeasonChange(c, p, "Special 01.00"))
            session.seasons(changes, p, listOf(c)) shouldBe true
            session.seasons(changes, p, listOf(c)) shouldBe true
            f.scalar(
                "SELECT parent_id || ':' || remote_season_number || ':' || user_season_flags " +
                    "FROM anime WHERE id=$child",
            )
                .shouldBe("$parent:-1.0:91")
            f.scalar("SELECT descriptive_number FROM sync_season_projection WHERE local_id=$child")
                .shouldBe("Special 01.00")
            repo.outbox().size shouldBe 4
            val fresh = OrganizationSessions.open(Stack.ANIME, false)
            fresh.observeSeasons(listOf(p, c))
            fresh.descriptiveNumber(c) shouldBe "Special 01.00"
        }
    }

    @Test
    fun `stale edition binding after visual capture rejects all season commands`() = runBlocking<Unit> {
        SyncSqliteFixture(Stack.ANIME).use { f ->
            val repo = f.repository()
            val child = f.seed().first
            val key = EditionKey("collection", Stack.ANIME, 1, "/title")
            repo.bindEdition(key, child)
            repo.author(DeclareEdition(key, "Title", ""))
            ContentSessions.provider = object : ContentSyncProvider {
                override suspend fun target(stack: Stack, editionId: Long, itemId: Long) = ContentSyncTarget(repo, key)
                override suspend fun organizationTarget(stack: Stack) = repo
            }
            val c = SecondaryContentIdentity(child, 1, "/title")
            val session = OrganizationSessions.open(Stack.ANIME, false)
            session.observeSeasons(listOf(c))
            f.execute("UPDATE anime SET remote_url='/replacement' WHERE id=$child")
            shouldThrowAny { session.seasonParent(c, null, "2") }
            f.scalar("SELECT remote_url || ':' || remote_season_number FROM anime WHERE id=$child")
                .shouldBe("/replacement:-1.0")
            repo.outbox().size shouldBe 1
        }
    }

    @Test
    fun `known cycle rejects and rolls back a preceding command in the same visual batch`() = runBlocking<Unit> {
        SyncSqliteFixture(Stack.ANIME).use { f ->
            val repo = f.repository()
            val a = f.seed("/a").first
            val b = f.seed("/b").first
            val keys = mapOf(
                a to EditionKey("collection", Stack.ANIME, 1, "/a"),
                b to EditionKey("collection", Stack.ANIME, 1, "/b"),
            )
            keys.forEach { (local, key) ->
                repo.bindEdition(key, local)
                repo.author(DeclareEdition(key, "", ""))
            }
            ContentSessions.provider = object : ContentSyncProvider {
                override suspend fun target(stack: Stack, editionId: Long, itemId: Long) =
                    ContentSyncTarget(repo, keys.getValue(editionId))
                override suspend fun organizationTarget(stack: Stack) = repo
            }
            val first = SecondaryContentIdentity(a, 1, "/a")
            val second = SecondaryContentIdentity(b, 1, "/b")
            val session = OrganizationSessions.open(Stack.ANIME, false)
            session.observeSeasons(listOf(first, second))
            shouldThrowAny {
                session.seasons(
                    listOf(OrganizationSeasonChange(first, second, "1"), OrganizationSeasonChange(second, first, "2")),
                )
            }
            f.scalar("SELECT COUNT(*) FROM anime WHERE parent_id IS NOT NULL") shouldBe "0"
            repo.outbox().size shouldBe 2
            repo.state().appliedOperationIds.size shouldBe 2
        }
    }
}
