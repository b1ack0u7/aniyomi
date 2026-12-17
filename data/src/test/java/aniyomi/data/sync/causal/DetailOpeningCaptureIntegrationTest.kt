package aniyomi.data.sync.causal

import aniyomi.domain.sync.causal.CategoryMembershipDecision
import aniyomi.domain.sync.causal.ContentSessionBatchTarget
import aniyomi.domain.sync.causal.ContentSessions
import aniyomi.domain.sync.causal.ContentSyncProvider
import aniyomi.domain.sync.causal.ContentSyncTarget
import aniyomi.domain.sync.causal.DeclareEdition
import aniyomi.domain.sync.causal.DeclareItem
import aniyomi.domain.sync.causal.EditionKey
import aniyomi.domain.sync.causal.ItemKey
import aniyomi.domain.sync.causal.OrganizationSessions
import aniyomi.domain.sync.causal.SecondaryContentIdentity
import aniyomi.domain.sync.causal.SetMemberships
import aniyomi.domain.sync.causal.Stack
import aniyomi.domain.sync.causal.SyncPersistence
import io.kotest.matchers.shouldBe
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource

class DetailOpeningCaptureIntegrationTest {
    @AfterEach
    fun detach() {
        ContentSessions.provider = null
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `one observed parent supplies membership basis with two child queries per block`(stack: Stack) =
        runBlocking<Unit> {
            val queries = mutableListOf<String>()
            SyncSqliteFixture(stack, observeQuery = queries::add).use { fixture ->
                val (parent, child) = fixture.seed()
                val edition = EditionKey("collection", stack, 1, "/title")
                val item = ItemKey(edition.id, "/item")
                val repository = fixture.repository()
                repository.bindEdition(edition, parent)
                repository.bindItem(item, child)
                repository.author(DeclareEdition(edition, "Title", "Source"))
                repository.author(DeclareItem(item, "Child"))
                repository.createCategory("group", "Group")
                repository.author(SetMemberships(edition.id, setOf("group")))
                fixture.clearSharedCaches(repository.scope)
                val cold = fixture.repository()
                install(cold, parent, edition)
                val requested = listOf(-1L, child) + (10000L..10899L)
                repeat(3) { pass ->
                    if (pass == 1) {
                        while (!cold.prepareReviewedBackupProjection(128) {}) { }
                    }
                    queries.clear()
                    val sessions = ContentSessions.openBatch(stack, parent, requested, false)
                    val observed = requireNotNull(sessions[-1L])
                    sessions[child]?.hasScope shouldBe true
                    sessions[10899L] shouldBe null
                    queries.count { " AS parent_id, remote_url FROM ${fixture.itemTable} " in it } shouldBe 2
                    queries.count { "local_id IN (" in it && "FROM sync_binding" in it } shouldBe 2
                    fullReplayCount(queries) shouldBe if (pass == 0) 1 else 0
                    queries.clear()
                    val decision = CategoryMembershipDecision(
                        stack,
                        SecondaryContentIdentity(parent, 1, "/title"),
                        false,
                    ) { true }
                    decision.observe(openingParent = observed)
                    decision.hasScope shouldBe true
                    queries.isEmpty() shouldBe true
                    observed.close()
                    val expired = CategoryMembershipDecision(
                        stack,
                        SecondaryContentIdentity(parent, 1, "/title"),
                        false,
                    ) { true }
                    assertThrows<IllegalStateException> { expired.observe(openingParent = observed) }
                    decision.close()
                }
            }
        }

    @Test
    fun `season collection can consume only a complete fallback once`() = runBlocking<Unit> {
        val queries = mutableListOf<String>()
        SyncSqliteFixture(Stack.ANIME, observeQuery = queries::add).use { fixture ->
            val (parent, _) = fixture.seed()
            val repository = fixture.repository()
            val edition = EditionKey("collection", Stack.ANIME, 1, "/title")
            repository.bindEdition(edition, parent)
            repository.author(DeclareEdition(edition, "Title", "Source"))
            val other = EditionKey("collection", Stack.ANIME, 1, "/other")
            repository.author(DeclareEdition(other, "Other", "Source"))
            install(repository, parent, edition)
            repeat(2) { pass ->
                if (pass == 1) {
                    while (!repository.prepareReviewedBackupProjection(128) {}) { }
                }
                val sessions = ContentSessions.openBatch(
                    Stack.ANIME,
                    parent,
                    listOf(-1L),
                    false,
                    includeSeasonCollection = true,
                )
                val observed = requireNotNull(sessions[-1L])
                queries.clear()
                val seasons = OrganizationSessions.observeSeasonCollection(observed, false) { true }
                seasons.snapshotState?.editions?.keys shouldBe setOf(edition.id, other.id)
                organizationCaptureCount(queries) shouldBe pass
                seasons.close()
                queries.clear()
                OrganizationSessions.observeSeasonCollection(observed, false) { true }.close()
                organizationCaptureCount(queries) shouldBe 1
                observed.close()
            }
        }
    }

    @Test
    fun `private season observation discards unused public collection capture`() = runBlocking<Unit> {
        val queries = mutableListOf<String>()
        SyncSqliteFixture(Stack.ANIME, observeQuery = queries::add).use { fixture ->
            val (parent, _) = fixture.seed()
            val repository = fixture.repository()
            val edition = EditionKey("collection", Stack.ANIME, 1, "/title")
            repository.bindEdition(edition, parent)
            repository.author(DeclareEdition(edition, "Title", "Source"))
            install(repository, parent, edition)
            val observed = requireNotNull(
                ContentSessions.openBatch(
                    Stack.ANIME,
                    parent,
                    listOf(-1L),
                    false,
                    includeSeasonCollection = true,
                )[-1L],
            )
            queries.clear()
            OrganizationSessions.observeSeasonCollection(observed, true) { true }.close()
            organizationCaptureCount(queries) shouldBe 1
            queries.clear()
            OrganizationSessions.observeSeasonCollection(observed, false) { true }.close()
            organizationCaptureCount(queries) shouldBe 1
            observed.close()
        }
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `missing scoped parent never falls back to a legacy parent observation`(stack: Stack) = runBlocking<Unit> {
        SyncSqliteFixture(stack).use { fixture ->
            val (parent, child) = fixture.seed()
            val repository = fixture.repository()
            val edition = EditionKey("collection", stack, 1, "/title")
            install(repository, parent, edition, enrolled = false)
            ContentSessions.openBatch(stack, parent, listOf(-1L, child), false) shouldBe
                mapOf(-1L to null, child to null)
            val decision = CategoryMembershipDecision(stack, SecondaryContentIdentity(parent, 1, "/title"), false) {
                true
            }
            assertThrows<IllegalArgumentException> { decision.observe() }
            fixture.scalar("SELECT count(*) FROM sync_outbox") shouldBe "0"
            ContentSessions.provider = null
            val legacy = requireNotNull(ContentSessions.openBatch(stack, parent, listOf(-1L), false)[-1L])
            legacy.hasScope shouldBe false
            val local = CategoryMembershipDecision(stack, SecondaryContentIdentity(parent, 1, "/title"), false) { true }
            local.observe(openingParent = legacy)
            local.hasScope shouldBe false
        }
    }

    private fun fullReplayCount(queries: List<String>): Int = queries.count {
        "FROM sync_event" in it && "ORDER BY writer_rowid" in it
    }

    private fun organizationCaptureCount(queries: List<String>): Int = queries.count {
        "FROM sync_category_binding" in it
    }

    private fun install(
        repository: SyncPersistence,
        parent: Long,
        edition: EditionKey,
        enrolled: Boolean = true,
    ) {
        ContentSessions.provider = object : ContentSyncProvider {
            override suspend fun target(stack: Stack, editionId: Long, itemId: Long) =
                if (enrolled && stack == edition.stack && editionId == parent && itemId == -1L) {
                    ContentSyncTarget(repository, edition)
                } else {
                    null
                }

            override suspend fun capture(
                stack: Stack,
                editionId: Long,
                itemIds: List<Long>,
                isCurrent: () -> Boolean,
            ) = repository.captureContentSessions(editionId, itemIds, isCurrent)?.let {
                ContentSessionBatchTarget(repository, it)
            }

            override suspend fun organizationTarget(stack: Stack) = repository.takeIf { stack == edition.stack }
        }
    }
}
