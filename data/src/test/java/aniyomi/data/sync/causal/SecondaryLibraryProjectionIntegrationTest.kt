package aniyomi.data.sync.causal

import aniyomi.domain.sync.causal.ContentSessions
import aniyomi.domain.sync.causal.ContentSyncProvider
import aniyomi.domain.sync.causal.ContentSyncTarget
import aniyomi.domain.sync.causal.DeclareEdition
import aniyomi.domain.sync.causal.EditionKey
import aniyomi.domain.sync.causal.Field
import aniyomi.domain.sync.causal.FieldRef
import aniyomi.domain.sync.causal.Operation
import aniyomi.domain.sync.causal.SecondaryContentIdentity
import aniyomi.domain.sync.causal.SecondaryContentMutation
import aniyomi.domain.sync.causal.SecondaryContentSession
import aniyomi.domain.sync.causal.SecondaryContentSnapshots
import aniyomi.domain.sync.causal.SetFavorite
import aniyomi.domain.sync.causal.Stack
import aniyomi.domain.sync.causal.StoredOperation
import aniyomi.domain.sync.causal.SyncPersistence
import aniyomi.domain.sync.causal.SyncReducer
import aniyomi.domain.sync.causal.Value
import io.kotest.matchers.shouldBe
import io.mockk.every
import io.mockk.mockkObject
import io.mockk.unmockkObject
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource

class SecondaryLibraryProjectionIntegrationTest {
    @AfterEach
    fun detach() {
        ContentSessions.provider = null
        unmockkObject(SyncReducer)
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `fresh library sessions use persisted projections without full replay or native writes`(stack: Stack) =
        runBlocking<Unit> {
            SyncSqliteFixture(stack).use { fixture ->
                val repository = fixture.repository()
                val identities = fixture.populate(repository)
                while (!repository.prepareReviewedBackupProjection(128) {}) Unit
                val before = fixture.protectedRows()
                val replays = trackReplays()
                repeat(2) {
                    fixture.installProvider(repository, identities)
                    SecondaryContentSession(stack).observe(identities)
                }
                replays shouldBe emptyList()
                fixture.protectedRows() shouldBe before
                fixture.scalar("SELECT count(*) FROM sync_review_projection_state") shouldBe "2"
                fixture.scalar("PRAGMA integrity_check") shouldBe "ok"
                fixture.scalar("PRAGMA foreign_key_check") shouldBe null
            }
        }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `a cold index falls back only once when titles are observed separately`(stack: Stack) = runBlocking<Unit> {
        SyncSqliteFixture(stack).use { fixture ->
            val repository = fixture.repository()
            val identities = fixture.populate(repository)
            fixture.execute("DELETE FROM sync_review_projection_migration")
            fixture.clearSharedCaches(repository.scope)
            val cold = fixture.repository()
            fixture.installProvider(cold, identities)
            val before = fixture.protectedRows()
            val replays = trackReplays()
            val session = SecondaryContentSession(stack)
            identities.forEach { session.observe(listOf(it)) }
            session.observe(identities)
            replays shouldBe listOf(4)
            fixture.protectedRows() shouldBe before
        }
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `a repeated library emission does not absorb unseen later choices for another title`(stack: Stack) =
        runBlocking<Unit> {
            SyncSqliteFixture(stack).use { fixture ->
                val repository = fixture.repository()
                val identities = fixture.populate(repository)
                while (!repository.prepareReviewedBackupProjection(128) {}) Unit
                fixture.installProvider(repository, identities)
                val session = SecondaryContentSession(stack)
                session.observe(identities)
                val identity = identities.last()
                val edition = EditionKey(repository.scope.collectionId, stack, identity.sourceId, identity.url)
                val field = FieldRef(Field.FAVORITE, edition.id)
                val originalBasis = repository.state().registers.getValue(field).provenance
                val late = StoredOperation.create(
                    Operation(
                        repository.scope.collectionId, stack, repository.scope.dataEpoch, "late", 1, "late-choice",
                        SetFavorite(edition.id, false), repository.checkpoints(), originalBasis,
                    ),
                )
                repository.receive(late.bytes())
                session.observe(identities)
                val batch = session.prepare(listOf(SecondaryContentMutation(identity, favorite = true)))
                batch.commit { error("An enrolled library cannot use a legacy write") } shouldBe true
                repository.outbox().last().operation.basis shouldBe originalBasis
                repository.state().registers.getValue(field).candidates.map { it.value }.toSet() shouldBe
                    setOf(Value.BooleanValue(true), Value.BooleanValue(false))
                batch.permitsEffects shouldBe false
                fixture.scalar("PRAGMA integrity_check") shouldBe "ok"
            }
        }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `expiry after projection work rolls back the derived cache and publishes no observation`(stack: Stack) =
        runBlocking<Unit> {
            SyncSqliteFixture(stack).use { fixture ->
                val repository = fixture.repository()
                val identities = fixture.populate(repository)
                while (!repository.prepareReviewedBackupProjection(128) {}) Unit
                val before = fixture.protectedRows()
                var expired = false
                mockkObject(SyncReducer)
                every { SyncReducer.projectReviewedEdition(any(), any(), any(), any()) } answers {
                    callOriginal().also { expired = true }
                }
                val editions = identities.mapTo(mutableSetOf()) {
                    EditionKey(repository.scope.collectionId, stack, it.sourceId, it.url)
                }
                assertThrows<IllegalStateException> { repository.captureSecondaryContent(editions) { !expired } }
                fixture.scalar("SELECT count(*) FROM sync_review_projection_state") shouldBe "0"
                fixture.protectedRows() shouldBe before
                fixture.scalar("PRAGMA integrity_check") shouldBe "ok"
            }
        }

    private fun trackReplays(): MutableList<Int> {
        val replays = mutableListOf<Int>()
        mockkObject(SyncReducer)
        every { SyncReducer.reduce(any(), any()) } answers {
            replays += firstArg<Collection<Operation>>().size
            callOriginal()
        }
        every { SyncReducer.reduceForOpening(any(), any(), any()) } answers {
            replays += firstArg<List<Operation>>().size
            callOriginal()
        }
        return replays
    }

    private suspend fun SyncSqliteFixture.populate(repository: SyncPersistence): List<SecondaryContentIdentity> =
        (1..2).map { number ->
            val url = "/library-$number"
            val (parent) = seed(url = url, itemUrl = "/child-$number")
            val edition = EditionKey(repository.scope.collectionId, stack, 1, url)
            repository.bindEdition(edition, parent)
            repository.author(DeclareEdition(edition, "Library $number", "Source"))
            repository.author(SetFavorite(edition.id, true))
            SecondaryContentIdentity(parent, 1, url)
        }

    private fun SyncSqliteFixture.installProvider(
        repository: SyncPersistence,
        identities: List<SecondaryContentIdentity>,
    ) {
        ContentSessions.provider = object : ContentSyncProvider {
            override suspend fun target(stack: Stack, editionId: Long, itemId: Long): ContentSyncTarget? {
                val identity = identities.singleOrNull { it.editionId == editionId } ?: return null
                require(stack == this@installProvider.stack && itemId == -1L)
                return ContentSyncTarget(
                    repository,
                    EditionKey(repository.scope.collectionId, stack, identity.sourceId, identity.url),
                )
            }

            override suspend fun organizationTarget(stack: Stack) = repository

            override suspend fun captureSecondary(
                stack: Stack,
                repository: SyncPersistence,
                editions: Set<EditionKey>,
                isCurrent: () -> Boolean,
            ): SecondaryContentSnapshots = repository.captureSecondaryContent(editions, isCurrent)
        }
    }

    private suspend fun SyncSqliteFixture.protectedRows() = listOf(
        titleTable, itemTable, historyTable, "category", membershipTable,
        "sync_event", "sync_outbox", "sync_binding", "sync_checkpoint", "sync_scope",
    ).associateWith { table ->
        val columns = rows("PRAGMA table_info($table)", 6).map { requireNotNull(it[1]) }
        val quoted = columns.joinToString(",") { "quote($it)" }
        val order = columns.indices.joinToString(",") { (it + 1).toString() }
        rows("SELECT $quoted FROM $table ORDER BY $order", columns.size)
    }
}
