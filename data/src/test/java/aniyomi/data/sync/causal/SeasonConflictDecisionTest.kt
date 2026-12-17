package aniyomi.data.sync.causal

import aniyomi.domain.sync.causal.ContentSessions
import aniyomi.domain.sync.causal.ContentSyncProvider
import aniyomi.domain.sync.causal.ContentSyncTarget
import aniyomi.domain.sync.causal.DeclareEdition
import aniyomi.domain.sync.causal.EditionKey
import aniyomi.domain.sync.causal.Field
import aniyomi.domain.sync.causal.FieldRef
import aniyomi.domain.sync.causal.OrganizationSessions
import aniyomi.domain.sync.causal.SecondaryContentIdentity
import aniyomi.domain.sync.causal.SetSeasonOrder
import aniyomi.domain.sync.causal.SetSeasonParent
import aniyomi.domain.sync.causal.SimulatedReplica
import aniyomi.domain.sync.causal.Stack
import aniyomi.domain.sync.causal.Value
import io.kotest.matchers.shouldBe
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource

class SeasonConflictDecisionTest {
    @AfterEach
    fun reset() {
        ContentSessions.provider = null
    }

    @Test
    fun `order choice applies to observed children and sidecar`() = runBlocking<Unit> {
        SyncSqliteFixture(Stack.ANIME).use { f ->
            val repo = f.repository()
            val keys = listOf("/parent", "/a", "/b").associate { url ->
                val local = f.seed(url).first
                local to EditionKey("collection", Stack.ANIME, 1, url)
            }
            val peer = SimulatedReplica("collection", Stack.ANIME, "epoch", "peer")
            keys.forEach { (local, key) ->
                repo.bindEdition(key, local)
                peer.receive(repo.author(DeclareEdition(key, "Title", "")))
            }
            val parent = keys.values.single { it.url == "/parent" }
            val a = keys.values.single { it.url == "/a" }
            val b = keys.values.single { it.url == "/b" }
            peer.receive(repo.author(SetSeasonParent(a.id, parent.id, "1")))
            peer.receive(repo.author(SetSeasonParent(b.id, parent.id, "2")))
            repo.author(SetSeasonOrder(parent.id, listOf(a.id, b.id)))
            repo.receive(peer.author(SetSeasonOrder(parent.id, listOf(b.id, a.id))).bytes())
            ContentSessions.provider = object : ContentSyncProvider {
                override suspend fun target(stack: Stack, editionId: Long, itemId: Long) =
                    keys[editionId]?.let { ContentSyncTarget(repo, it) }
                override suspend fun organizationTarget(stack: Stack) = repo
            }
            val session = OrganizationSessions.open(Stack.ANIME, false)
            session.observeSeasons(keys.map { (local, key) -> SecondaryContentIdentity(local, key.sourceId, key.url) })
            val preview = session.previewSeasonConflict(FieldRef(Field.SEASON_ORDER, editionId = parent.id))
            session.resolveSeasonConflict(preview, Value.IdsValue(listOf(b.id, a.id))) shouldBe true
            session.requiresConflictDecision shouldBe false
            val bLocal = keys.entries.single { it.value == b }.key
            f.scalar("SELECT remote_season_source_order FROM anime WHERE id=$bLocal") shouldBe "0"
        }
    }

    @Test
    fun `explicit choice projects sidecar and rejects missing destination before preview`() = runBlocking<Unit> {
        SyncSqliteFixture(Stack.ANIME).use { f ->
            val repo = f.repository()
            val keys = listOf("/child", "/a", "/b").associate { url ->
                val local = f.seed(url).first
                local to EditionKey("collection", Stack.ANIME, 1, url)
            }
            val peer = SimulatedReplica("collection", Stack.ANIME, "epoch", "peer")
            keys.forEach { (local, key) ->
                repo.bindEdition(key, local)
                peer.receive(repo.author(DeclareEdition(key, "Title", "")))
            }
            val child = keys.values.single { it.url == "/child" }
            val a = keys.values.single { it.url == "/a" }
            val b = keys.values.single { it.url == "/b" }
            repo.author(SetSeasonParent(child.id, a.id, "1"))
            repo.receive(peer.author(SetSeasonParent(child.id, b.id, "2")).bytes())
            ContentSessions.provider = object : ContentSyncProvider {
                override suspend fun target(stack: Stack, editionId: Long, itemId: Long) =
                    keys[editionId]?.let { ContentSyncTarget(repo, it) }
                override suspend fun organizationTarget(stack: Stack) = repo
            }
            fun identity(local: Long, key: EditionKey) = SecondaryContentIdentity(local, key.sourceId, key.url)
            val session = OrganizationSessions.open(Stack.ANIME, false)
            val identities = keys.map { (local, key) -> identity(local, key) }
            session.observeSeasons(identities.filter { it.url != "/b" })
            val field = FieldRef(Field.SEASON_PARENT, editionId = child.id)
            runCatching { session.previewSeasonConflict(field) }.isFailure shouldBe true
            val complete = OrganizationSessions.open(Stack.ANIME, false)
            complete.observeSeasons(identities)
            val preview = complete.previewSeasonConflict(field)
            val choice = Value.SeasonParentValue(a.id, "1")
            val before = repo.outbox().size
            f.execute(
                "CREATE TRIGGER abort_season_resolution BEFORE UPDATE OF parent_id ON anime " +
                    "BEGIN SELECT RAISE(ABORT, 'resolution failure'); END",
            )
            runCatching { complete.resolveSeasonConflict(preview, choice) }.isFailure shouldBe true
            repo.outbox().size shouldBe before
            f.execute("DROP TRIGGER abort_season_resolution")
            val retry = OrganizationSessions.open(Stack.ANIME, false)
            retry.observeSeasons(identities)
            val retryPreview = retry.previewSeasonConflict(field)
            retry.resolveSeasonConflict(retryPreview, choice) shouldBe true
            retry.requiresConflictDecision shouldBe false
            val childLocal = keys.entries.single { it.value == child }.key
            val parentLocal = keys.entries.single { it.value == a }.key
            f.scalar("SELECT parent_id FROM anime WHERE id=$childLocal") shouldBe parentLocal.toString()
            f.scalar("SELECT projection_status FROM sync_season_projection WHERE local_id=$childLocal") shouldBe
                "applied"
        }
    }

    @Test
    fun `candidate arriving after preview remains in conflict and sidecar stays gated`() = runBlocking<Unit> {
        SyncSqliteFixture(Stack.ANIME).use { f ->
            val repo = f.repository()
            val keys = listOf("/child", "/a", "/b", "/c").associate { url ->
                val local = f.seed(url).first
                local to EditionKey("collection", Stack.ANIME, 1, url)
            }
            val peer = SimulatedReplica("collection", Stack.ANIME, "epoch", "peer")
            val late = SimulatedReplica("collection", Stack.ANIME, "epoch", "late")
            keys.forEach { (local, key) ->
                repo.bindEdition(key, local)
                val declaration = repo.author(DeclareEdition(key, "Title", ""))
                peer.receive(declaration)
                late.receive(declaration)
            }
            val child = keys.values.single { it.url == "/child" }
            val a = keys.values.single { it.url == "/a" }
            val b = keys.values.single { it.url == "/b" }
            val c = keys.values.single { it.url == "/c" }
            repo.author(SetSeasonParent(child.id, a.id, "1"))
            repo.receive(peer.author(SetSeasonParent(child.id, b.id, "2")).bytes())
            ContentSessions.provider = object : ContentSyncProvider {
                override suspend fun target(stack: Stack, editionId: Long, itemId: Long) =
                    keys[editionId]?.let { ContentSyncTarget(repo, it) }
                override suspend fun organizationTarget(stack: Stack) = repo
            }
            val session = OrganizationSessions.open(Stack.ANIME, false)
            session.observeSeasons(keys.map { (local, key) -> SecondaryContentIdentity(local, key.sourceId, key.url) })
            val field = FieldRef(Field.SEASON_PARENT, editionId = child.id)
            val preview = session.previewSeasonConflict(field)
            repo.receive(late.author(SetSeasonParent(child.id, c.id, "3")).bytes())
            session.resolveSeasonConflict(preview, Value.SeasonParentValue(a.id, "1")) shouldBe true
            session.requiresConflictDecision shouldBe true
            repo.state().organization.registers[field]?.candidates?.map { it.value }?.toSet() shouldBe
                setOf(Value.SeasonParentValue(a.id, "1"), Value.SeasonParentValue(c.id, "3"))
        }
    }

    @ParameterizedTest
    @ValueSource(strings = ["local_id", "parent_edition_id", "descriptive_number", "projection_status"])
    fun `changed sidecar rejects conflict resolution without authoring or repairing it`(column: String) =
        runBlocking<Unit> {
            SyncSqliteFixture(Stack.ANIME).use { f ->
                val repo = f.repository()
                val keys = listOf("/child", "/a", "/b").associate { url ->
                    val local = f.seed(url).first
                    local to EditionKey("collection", Stack.ANIME, 1, url)
                }
                val peer = SimulatedReplica("collection", Stack.ANIME, "epoch", "peer")
                keys.forEach { (local, key) ->
                    repo.bindEdition(key, local)
                    peer.receive(repo.author(DeclareEdition(key, "Title", "")))
                }
                val child = keys.values.single { it.url == "/child" }
                val a = keys.values.single { it.url == "/a" }
                val b = keys.values.single { it.url == "/b" }
                repo.author(SetSeasonParent(child.id, a.id, "1"))
                repo.receive(peer.author(SetSeasonParent(child.id, b.id, "2")).bytes())
                ContentSessions.provider = object : ContentSyncProvider {
                    override suspend fun target(stack: Stack, editionId: Long, itemId: Long) =
                        keys[editionId]?.let { ContentSyncTarget(repo, it) }
                    override suspend fun organizationTarget(stack: Stack) = repo
                }
                val session = OrganizationSessions.open(Stack.ANIME, false)
                session.observeSeasons(
                    keys.map { (local, key) ->
                        SecondaryContentIdentity(local, key.sourceId, key.url)
                    },
                )
                val preview = session.previewSeasonConflict(FieldRef(Field.SEASON_PARENT, editionId = child.id))
                val value = if (column == "local_id") {
                    keys.entries.single { it.value == b }.key.toString()
                } else {
                    "'tampered'"
                }
                f.execute("UPDATE sync_season_projection SET $column=$value WHERE edition_id='${child.id}'")
                val before = f.rows("SELECT * FROM sync_season_projection ORDER BY edition_id", 7)
                val outbox = repo.outbox()
                val checkpoints = repo.checkpoints()
                runCatching {
                    session.resolveSeasonConflict(preview, Value.SeasonParentValue(a.id, "1"))
                }.isFailure shouldBe true
                repo.outbox() shouldBe outbox
                repo.checkpoints() shouldBe checkpoints
                f.rows("SELECT * FROM sync_season_projection ORDER BY edition_id", 7) shouldBe before
                val reopened = OrganizationSessions.open(Stack.ANIME, false)
                reopened.observeSeasons(
                    keys.map { (local, key) ->
                        SecondaryContentIdentity(local, key.sourceId, key.url)
                    },
                )
                runCatching {
                    reopened.previewSeasonConflict(FieldRef(Field.SEASON_PARENT, editionId = child.id))
                }.isFailure shouldBe true
                repo.outbox() shouldBe outbox
            }
        }

    @Test
    fun `stale destination rejects without writing an operation`() = runBlocking<Unit> {
        SyncSqliteFixture(Stack.ANIME).use { f ->
            val repo = f.repository()
            val keys = listOf("/child", "/a", "/b").associate { url ->
                val local = f.seed(url).first
                local to EditionKey("collection", Stack.ANIME, 1, url)
            }
            val peer = SimulatedReplica("collection", Stack.ANIME, "epoch", "peer")
            keys.forEach { (local, key) ->
                repo.bindEdition(key, local)
                peer.receive(repo.author(DeclareEdition(key, "Title", "")))
            }
            val child = keys.values.single { it.url == "/child" }
            val a = keys.values.single { it.url == "/a" }
            val b = keys.values.single { it.url == "/b" }
            repo.author(SetSeasonParent(child.id, a.id, "1"))
            repo.receive(peer.author(SetSeasonParent(child.id, b.id, "2")).bytes())
            ContentSessions.provider = object : ContentSyncProvider {
                override suspend fun target(stack: Stack, editionId: Long, itemId: Long) =
                    keys[editionId]?.let { ContentSyncTarget(repo, it) }
                override suspend fun organizationTarget(stack: Stack) = repo
            }
            val session = OrganizationSessions.open(Stack.ANIME, false)
            session.observeSeasons(keys.map { (local, key) -> SecondaryContentIdentity(local, key.sourceId, key.url) })
            val preview = session.previewSeasonConflict(FieldRef(Field.SEASON_PARENT, editionId = child.id))
            val before = repo.outbox().size
            val bLocal = keys.entries.single { it.value == b }.key
            f.execute("UPDATE anime SET remote_url='/reused' WHERE id=$bLocal")
            runCatching {
                session.resolveSeasonConflict(preview, Value.SeasonParentValue(a.id, "1"))
            }.isFailure shouldBe true
            repo.outbox().size shouldBe before
        }
    }
}
