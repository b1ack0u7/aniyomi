package aniyomi.data.sync.causal

import aniyomi.domain.sync.causal.ContentSessions
import aniyomi.domain.sync.causal.ContentSyncProvider
import aniyomi.domain.sync.causal.ContentSyncTarget
import aniyomi.domain.sync.causal.DeclareEdition
import aniyomi.domain.sync.causal.EditionKey
import aniyomi.domain.sync.causal.OrganizationSessions
import aniyomi.domain.sync.causal.SecondaryContentIdentity
import aniyomi.domain.sync.causal.SetSeasonParent
import aniyomi.domain.sync.causal.SimulatedReplica
import aniyomi.domain.sync.causal.Stack
import io.kotest.matchers.shouldBe
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.Arguments
import org.junit.jupiter.params.provider.MethodSource
import java.util.stream.Stream

class SeasonIncorporationBoundaryTest {
    enum class Missing { PARENT, CHILD }

    @AfterEach
    fun resetProvider() {
        ContentSessions.provider = null
    }

    @ParameterizedTest
    @MethodSource("missingCases")
    fun `visual season contexts require declarations for every physically bound edition`(
        missing: Missing,
        private: Boolean,
    ) = runBlocking<Unit> {
        SyncSqliteFixture(Stack.ANIME).use { f ->
            val repository = f.repository()
            val parent = f.seed("/parent").first
            val child = f.seed("/child").first
            val parentKey = EditionKey("collection", Stack.ANIME, 1, "/parent")
            val childKey = EditionKey("collection", Stack.ANIME, 1, "/child")
            repository.bindEdition(parentKey, parent)
            repository.bindEdition(childKey, child)
            val declared = if (missing == Missing.PARENT) childKey else parentKey
            repository.author(DeclareEdition(declared, "Public", ""))
            f.execute("UPDATE anime SET user_season_flags=37 WHERE id=$child")
            val keys = mapOf(parent to parentKey, child to childKey)
            ContentSessions.provider = object : ContentSyncProvider {
                override suspend fun target(stack: Stack, editionId: Long, itemId: Long) =
                    keys[editionId]?.let { ContentSyncTarget(repository, it) }
                override suspend fun organizationTarget(stack: Stack) = repository
            }
            val parentIdentity = SecondaryContentIdentity(parent, 1, "/parent")
            val childIdentity = SecondaryContentIdentity(child, 1, "/child")
            val decision = OrganizationSessions.observeCollection(Stack.ANIME, private)
            val beforeEvents = f.scalar("SELECT COUNT(*) FROM sync_event")
            val beforeOutbox = repository.outbox().size
            val seasonSql = "SELECT id,parent_id,remote_season_number,remote_season_source_order," +
                "user_season_flags FROM anime ORDER BY id"
            val beforeRows = f.rows(seasonSql, 5)
            val observed = runCatching { decision.observeSeasons(listOf(parentIdentity, childIdentity)) }
            if (observed.isSuccess && !private) {
                runCatching {
                    when (missing) {
                        Missing.PARENT -> decision.seasonParent(childIdentity, parentIdentity, "1")
                        Missing.CHILD -> decision.seasonOrder(parentIdentity, listOf(childIdentity))
                    }
                }
            }
            f.scalar("SELECT COUNT(*) FROM sync_event") shouldBe beforeEvents
            repository.outbox().size shouldBe beforeOutbox
            f.rows(seasonSql, 5) shouldBe beforeRows
            observed.isFailure shouldBe true
        }
    }

    @Test
    fun `remote season with bound but undeclared parent stays pending until its declaration without echo`() =
        runBlocking<Unit> {
            SyncSqliteFixture(Stack.ANIME).use { f ->
                val repository = f.repository()
                val parent = f.seed("/parent").first
                val child = f.seed("/child").first
                val parentKey = EditionKey("collection", Stack.ANIME, 1, "/parent")
                val childKey = EditionKey("collection", Stack.ANIME, 1, "/child")
                repository.bindEdition(parentKey, parent)
                repository.bindEdition(childKey, child)
                f.execute("UPDATE anime SET user_season_flags=37 WHERE id=$child")
                f.execute(
                    "UPDATE episode SET user_seen=1,user_bookmark=1,user_fillermark=1," +
                        "user_last_second_seen=42,remote_total_seconds=120",
                )
                val episodeSql = "SELECT id,anime_id,remote_url,user_seen,user_bookmark,user_fillermark," +
                    "user_last_second_seen,remote_total_seconds FROM episode ORDER BY id"
                val beforeEpisodes = f.rows(episodeSql, 8)
                val remote = SimulatedReplica("collection", Stack.ANIME, "epoch", "tablet")
                repository.receive(remote.author(DeclareEdition(childKey, "Child", "")).bytes())
                repository.receive(
                    remote.author(SetSeasonParent(childKey.id, parentKey.id, "Special01.00")).bytes(),
                )
                (parentKey.id in repository.state().organization.pendingSeasonParents) shouldBe true
                f.scalar("SELECT parent_id FROM anime WHERE id=$child") shouldBe null
                f.scalar("SELECT projection_status FROM sync_season_projection WHERE local_id=$child")
                    .shouldBe("pending")
                f.scalar("SELECT descriptive_number FROM sync_season_projection WHERE local_id=$child")
                    .shouldBe("Special01.00")
                f.scalar("SELECT user_season_flags FROM anime WHERE id=$child") shouldBe "37"
                f.rows(episodeSql, 8) shouldBe beforeEpisodes
                repository.outbox().size shouldBe 0
                repository.receive(remote.author(DeclareEdition(parentKey, "Parent", "")).bytes())
                f.scalar("SELECT parent_id FROM anime WHERE id=$child") shouldBe parent.toString()
                f.scalar("SELECT projection_status FROM sync_season_projection WHERE local_id=$child")
                    .shouldBe("applied")
                f.scalar("SELECT descriptive_number FROM sync_season_projection WHERE local_id=$child")
                    .shouldBe("Special01.00")
                f.scalar("SELECT user_season_flags FROM anime WHERE id=$child") shouldBe "37"
                f.scalar("SELECT COUNT(*) FROM anime WHERE id=$child") shouldBe "1"
                f.rows(episodeSql, 8) shouldBe beforeEpisodes
                repository.outbox().size shouldBe 0
            }
        }

    companion object {
        @JvmStatic
        fun missingCases(): Stream<Arguments> = Missing.entries.flatMap { missing ->
            listOf(false, true).map { private -> Arguments.of(missing, private) }
        }.stream()
    }
}
