package aniyomi.data.sync.causal

import aniyomi.domain.sync.causal.ContentPrivacyBoundary
import aniyomi.domain.sync.causal.ContentSessions
import aniyomi.domain.sync.causal.ContentSyncProvider
import aniyomi.domain.sync.causal.ContentSyncTarget
import aniyomi.domain.sync.causal.DeclareEdition
import aniyomi.domain.sync.causal.EditionKey
import aniyomi.domain.sync.causal.Field
import aniyomi.domain.sync.causal.FieldRef
import aniyomi.domain.sync.causal.OrganizationEdition
import aniyomi.domain.sync.causal.OrganizationSession
import aniyomi.domain.sync.causal.OrganizationSessions
import aniyomi.domain.sync.causal.SecondaryContentIdentity
import aniyomi.domain.sync.causal.SetSeasonParent
import aniyomi.domain.sync.causal.SimulatedReplica
import aniyomi.domain.sync.causal.Stack
import aniyomi.domain.sync.causal.SyncCommand
import aniyomi.domain.sync.causal.SyncPersistence
import aniyomi.domain.sync.causal.Value
import io.kotest.matchers.shouldBe
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test

class SeasonCycleDecisionTest {
    @AfterEach
    fun detach() {
        ContentSessions.provider = null
    }

    private data class Cycle(
        val repository: SyncPersistence,
        val keys: Map<Long, EditionKey>,
        val late: SimulatedReplica,
        val provider: ContentSyncProvider,
    ) {
        val a get() = keys.values.single { it.url == "/a" }
        val b get() = keys.values.single { it.url == "/b" }
        val c get() = keys.values.single { it.url == "/c" }
        val identities get() = keys.map { (local, key) -> SecondaryContentIdentity(local, key.sourceId, key.url) }
        fun local(key: EditionKey) = keys.entries.single { it.value == key }.key
        suspend fun session(): OrganizationSession = OrganizationSessions.open(Stack.ANIME, false).also {
            it.observeSeasons(identities)
        }
    }

    private suspend fun seedCycle(fixture: SyncSqliteFixture, size: Int = 2): Cycle {
        val repository = fixture.repository()
        val peers = listOf("peer", "third", "late").map {
            SimulatedReplica("collection", Stack.ANIME, "epoch", it)
        }
        val keys = listOf("/a", "/b", "/c").associate { url ->
            val local = fixture.seed(url).first
            val key = EditionKey("collection", Stack.ANIME, 1, url)
            repository.bindEdition(key, local)
            val declaration = repository.author(DeclareEdition(key, url, "source"))
            peers.forEach { it.receive(declaration) }
            local to key
        }
        val a = keys.values.single { it.url == "/a" }
        val b = keys.values.single { it.url == "/b" }
        val c = keys.values.single { it.url == "/c" }
        repository.author(SetSeasonParent(a.id, b.id, "1"))
        repository.receive(peers[0].author(SetSeasonParent(b.id, if (size == 2) a.id else c.id, "2")).bytes())
        if (size == 3) repository.receive(peers[1].author(SetSeasonParent(c.id, a.id, "3")).bytes())
        val provider = object : ContentSyncProvider {
            override suspend fun target(stack: Stack, editionId: Long, itemId: Long) =
                keys[editionId]?.let { ContentSyncTarget(repository, it) }
            override suspend fun organizationTarget(stack: Stack) = repository
        }
        ContentSessions.provider = provider
        repository.state().organization.seasonCycles.single().size shouldBe size
        return Cycle(repository, keys, peers.last(), provider)
    }

    @Test
    fun `explicit edge removal projects all members without a fabricated resolution`() = runBlocking<Unit> {
        SyncSqliteFixture(Stack.ANIME).use { fixture ->
            val cycle = seedCycle(fixture)
            val episode = requireNotNull(
                fixture.scalar("SELECT id FROM episode WHERE anime_id=${cycle.local(cycle.a)}"),
            )
            fixture.execute(
                "UPDATE episode SET user_seen=1,user_last_second_seen=42,user_bookmark=1,user_fillermark=1 " +
                    "WHERE id=$episode",
            )
            fixture.execute("INSERT INTO anime_history(episode_id,last_seen) VALUES($episode,123456789)")
            val priorContent = fixture.rows(
                "SELECT E.user_seen,E.user_last_second_seen,E.user_bookmark,E.user_fillermark,H.last_seen " +
                    "FROM episode E JOIN anime_history H ON H.episode_id=E.id WHERE E.id=$episode",
                5,
            )
            val session = cycle.session()
            val preview = session.previewSeasonCycle(cycle.a.id)
            val before = cycle.repository.outbox().size
            session.breakSeasonCycle(preview) shouldBe true
            session.requiresConflictDecision shouldBe false
            val state = cycle.repository.state()
            state.organization.seasonCycles shouldBe emptySet()
            state.organization.registers[FieldRef(Field.SEASON_PARENT, cycle.a.id)]?.value shouldBe
                Value.SeasonParentValue(null, "1")
            fixture.scalar("SELECT parent_id FROM anime WHERE id=${cycle.local(cycle.a)}") shouldBe null
            fixture.scalar("SELECT parent_id FROM anime WHERE id=${cycle.local(cycle.b)}") shouldBe
                cycle.local(cycle.a).toString()
            fixture.scalar("SELECT projection_status FROM sync_season_projection WHERE edition_id='${cycle.a.id}'")
                .shouldBe("applied")
            cycle.repository.outbox().size shouldBe before + 1
            cycle.repository.outbox().last().operation.payload shouldBe SetSeasonParent(cycle.a.id, null, "1")
            cycle.repository.outbox().last().operation.basis shouldBe preview.basis
            fixture.rows(
                "SELECT E.user_seen,E.user_last_second_seen,E.user_bookmark,E.user_fillermark,H.last_seen " +
                    "FROM episode E JOIN anime_history H ON H.episode_id=E.id WHERE E.id=$episode",
                5,
            ) shouldBe priorContent
            runCatching { session.breakSeasonCycle(preview) }.isFailure shouldBe true
            cycle.repository.outbox().size shouldBe before + 1
        }
    }

    @Test
    fun `cycle lookup finds bound participants after local parent links have been cleared`() = runBlocking<Unit> {
        SyncSqliteFixture(Stack.ANIME).use { fixture ->
            val cycle = seedCycle(fixture)
            fixture.scalar("SELECT COUNT(*) FROM anime WHERE parent_id IS NOT NULL") shouldBe "0"
            val session = OrganizationSessions.open(Stack.ANIME, false)
            val root = cycle.identities.single { it.url == "/a" }
            session.observeSeasons(listOf(root))
            val destinations = session.relatedSeasonDestinations(root)
            destinations.map { it.key }.toSet() shouldBe setOf(cycle.a, cycle.b)
            destinations.map { it.localId }.toSet() shouldBe setOf(cycle.local(cycle.a), cycle.local(cycle.b))
        }
    }

    @Test
    fun `three member cycle becomes a chain after one explicit removal`() = runBlocking<Unit> {
        SyncSqliteFixture(Stack.ANIME).use { fixture ->
            val cycle = seedCycle(fixture, 3)
            val session = cycle.session()
            val preview = session.previewSeasonCycle(cycle.b.id)
            preview.members shouldBe setOf(cycle.a.id, cycle.b.id, cycle.c.id)
            session.breakSeasonCycle(preview) shouldBe true
            session.requiresConflictDecision shouldBe false
            cycle.repository.state().organization.seasonCycles shouldBe emptySet()
            fixture.scalar("SELECT parent_id FROM anime WHERE id=${cycle.local(cycle.b)}") shouldBe null
            fixture.scalar("SELECT parent_id FROM anime WHERE id=${cycle.local(cycle.a)}") shouldBe
                cycle.local(cycle.b).toString()
            fixture.scalar("SELECT parent_id FROM anime WHERE id=${cycle.local(cycle.c)}") shouldBe
                cycle.local(cycle.a).toString()
        }
    }

    @Test
    fun `late edge remains a candidate when an old cycle preview is confirmed`() = runBlocking<Unit> {
        SyncSqliteFixture(Stack.ANIME).use { fixture ->
            val cycle = seedCycle(fixture)
            val session = cycle.session()
            val preview = session.previewSeasonCycle(cycle.a.id)
            val late = cycle.late.author(SetSeasonParent(cycle.a.id, cycle.c.id, "late"))
            cycle.repository.receive(late.bytes())
            session.breakSeasonCycle(preview) shouldBe true
            session.requiresConflictDecision shouldBe true
            cycle.repository.state().organization.registers[FieldRef(Field.SEASON_PARENT, cycle.a.id)]
                ?.candidates?.map { it.value }?.toSet() shouldBe
                setOf(Value.SeasonParentValue(null, "1"), Value.SeasonParentValue(cycle.c.id, "late"))
            fixture.scalar("SELECT projection_status FROM sync_season_projection WHERE edition_id='${cycle.a.id}'")
                .shouldBe("conflict")
            fixture.scalar("SELECT parent_id FROM anime WHERE id=${cycle.local(cycle.a)}") shouldBe null
            (late.operation.operationId in preview.basis) shouldBe false
        }
    }

    @Test
    fun `normal season edits remain gated for a cyclic member`() = runBlocking<Unit> {
        SyncSqliteFixture(Stack.ANIME).use { fixture ->
            val cycle = seedCycle(fixture)
            val session = cycle.session()
            val before = cycle.repository.outbox().size
            runCatching {
                session.seasonParent(cycle.identities.single { it.url == "/a" }, null, "1")
            }.isFailure shouldBe true
            cycle.repository.outbox().size shouldBe before
            cycle.repository.state().organization.seasonCycles.single() shouldBe setOf(cycle.a.id, cycle.b.id)
        }
    }

    @Test
    fun `withdrawn binding cannot provide the required cycle destinations`() = runBlocking<Unit> {
        SyncSqliteFixture(Stack.ANIME).use { fixture ->
            val cycle = seedCycle(fixture)
            fixture.execute("UPDATE sync_binding SET local_id=NULL WHERE stable_id='${cycle.b.id}'")
            val destinations = cycle.repository.seasonDestinations(setOf(cycle.a.id, cycle.b.id)) { true }
            destinations shouldBe listOf(OrganizationEdition(cycle.a, cycle.local(cycle.a)))
            val before = cycle.repository.outbox().size
            runCatching {
                cycle.repository.previewSeasonCycle(cycle.a.id, destinations) { true }
            }.isFailure shouldBe true
            cycle.repository.outbox().size shouldBe before
        }
    }

    @Test
    fun `binding only title is not a declared season destination`() = runBlocking<Unit> {
        SyncSqliteFixture(Stack.ANIME).use { fixture ->
            val repository = fixture.repository()
            val local = fixture.seed("/unincorporated").first
            val key = EditionKey("collection", Stack.ANIME, 1, "/unincorporated")
            repository.bindEdition(key, local)
            repository.seasonDestinations(setOf(key.id)) { true } shouldBe emptyList()
            repository.outbox() shouldBe emptyList()
        }
    }

    @Test
    fun `redeclaring descriptive metadata does not erase a valid season identity`() = runBlocking<Unit> {
        SyncSqliteFixture(Stack.ANIME).use { fixture ->
            val cycle = seedCycle(fixture)
            cycle.repository.author(DeclareEdition(cycle.a, "A different display title", "renamed source"))
            val session = cycle.session()
            session.relatedSeasonDestinations(cycle.identities.single { it.url == "/a" })
                .map { it.key }.toSet() shouldBe setOf(cycle.a, cycle.b)
            session.breakSeasonCycle(session.previewSeasonCycle(cycle.a.id)) shouldBe true
            session.requiresConflictDecision shouldBe false
        }
    }

    @Test
    fun `reused destination identity after preview writes no operation`() = runBlocking<Unit> {
        SyncSqliteFixture(Stack.ANIME).use { fixture ->
            val cycle = seedCycle(fixture)
            val session = cycle.session()
            val preview = session.previewSeasonCycle(cycle.a.id)
            val before = cycle.repository.outbox().size
            fixture.execute("UPDATE anime SET remote_url='/reused' WHERE id=${cycle.local(cycle.b)}")
            runCatching { session.breakSeasonCycle(preview) }.isFailure shouldBe true
            cycle.repository.outbox().size shouldBe before
        }
    }

    @Test
    fun `sidecar tampering is rejected before an explicit cycle removal`() = runBlocking<Unit> {
        SyncSqliteFixture(Stack.ANIME).use { fixture ->
            val cycle = seedCycle(fixture)
            val session = cycle.session()
            val preview = session.previewSeasonCycle(cycle.a.id)
            val before = cycle.repository.outbox().size
            fixture.execute(
                "UPDATE sync_season_projection SET local_id=${cycle.local(cycle.c)} " +
                    "WHERE edition_id='${cycle.a.id}'",
            )
            runCatching { session.breakSeasonCycle(preview) }.isFailure shouldBe true
            cycle.repository.outbox().size shouldBe before
        }
    }

    @Test
    fun `provider and privacy ABA permanently expire cycle decisions`() = runBlocking<Unit> {
        SyncSqliteFixture(Stack.ANIME).use { fixture ->
            val cycle = seedCycle(fixture)
            val providerSession = cycle.session()
            val providerPreview = providerSession.previewSeasonCycle(cycle.a.id)
            val before = cycle.repository.outbox().size
            ContentSessions.provider = null
            ContentSessions.provider = cycle.provider
            runCatching { providerSession.breakSeasonCycle(providerPreview) }.isFailure shouldBe true
            val privacySession = cycle.session()
            val privacyPreview = privacySession.previewSeasonCycle(cycle.a.id)
            ContentPrivacyBoundary.change { }
            runCatching { privacySession.breakSeasonCycle(privacyPreview) }.isFailure shouldBe true
            cycle.repository.outbox().size shouldBe before
        }
    }

    @Test
    fun `forged cycle basis and scope are rejected in the owning transaction`() = runBlocking<Unit> {
        SyncSqliteFixture(Stack.ANIME).use { fixture ->
            val cycle = seedCycle(fixture)
            val session = cycle.session()
            val preview = session.previewSeasonCycle(cycle.a.id)
            val before = cycle.repository.outbox().size
            val payload = SetSeasonParent(cycle.a.id, null, "1")
            runCatching {
                cycle.repository.breakSeasonCycle(
                    preview.copy(basis = emptySet()),
                    SyncCommand(payload, emptySet(), "forged-basis"),
                ) { true }
            }.isFailure shouldBe true
            runCatching {
                cycle.repository.breakSeasonCycle(
                    preview.copy(scope = preview.scope.copy(dataEpoch = "other")),
                    SyncCommand(payload, preview.basis, "forged-scope"),
                ) { true }
            }.isFailure shouldBe true
            cycle.repository.outbox().size shouldBe before
        }
    }

    @Test
    fun `a real projection trigger rolls back sequence event outbox checkpoint and sidecars`() = runBlocking<Unit> {
        SyncSqliteFixture(Stack.ANIME).use { fixture ->
            val cycle = seedCycle(fixture)
            val session = cycle.session()
            val preview = session.previewSeasonCycle(cycle.a.id)
            val before = cycle.repository.state()
            val outbox = cycle.repository.outbox()
            val checkpoints = cycle.repository.checkpoints()
            val sequence = fixture.scalar("SELECT next_sequence FROM sync_scope WHERE device_id='phone'")
            fixture.execute(
                "CREATE TRIGGER abort_cycle_projection BEFORE UPDATE OF parent_id ON anime " +
                    "WHEN NEW.id=${cycle.local(cycle.b)} " +
                    "BEGIN SELECT RAISE(ABORT, 'cycle-rollback-trigger'); END",
            )
            val error = runCatching { session.breakSeasonCycle(preview) }.exceptionOrNull()
            requireNotNull(error)
            generateSequence(error) { it.cause }.any {
                it.message.orEmpty().contains("cycle-rollback-trigger")
            } shouldBe true
            cycle.repository.state() shouldBe before
            cycle.repository.outbox() shouldBe outbox
            cycle.repository.checkpoints() shouldBe checkpoints
            fixture.scalar("SELECT next_sequence FROM sync_scope WHERE device_id='phone'") shouldBe sequence
            fixture.scalar("SELECT projection_status FROM sync_season_projection WHERE edition_id='${cycle.a.id}'")
                .shouldBe("cycle")
            fixture.execute("DROP TRIGGER abort_cycle_projection")
            val retry = cycle.session()
            retry.breakSeasonCycle(retry.previewSeasonCycle(cycle.a.id)) shouldBe true
            retry.requiresConflictDecision shouldBe false
        }
    }
}
