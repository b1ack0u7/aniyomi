package aniyomi.data.sync.causal

import aniyomi.domain.sync.causal.CategoryMembershipDecision
import aniyomi.domain.sync.causal.ContentSessions
import aniyomi.domain.sync.causal.ContentSyncProvider
import aniyomi.domain.sync.causal.ContentSyncTarget
import aniyomi.domain.sync.causal.DeclareEdition
import aniyomi.domain.sync.causal.EditionKey
import aniyomi.domain.sync.causal.Field
import aniyomi.domain.sync.causal.FieldRef
import aniyomi.domain.sync.causal.SecondaryContentIdentity
import aniyomi.domain.sync.causal.SecondaryContentWriter
import aniyomi.domain.sync.causal.SetMemberships
import aniyomi.domain.sync.causal.Stack
import aniyomi.domain.sync.causal.SyncPersistence
import aniyomi.domain.sync.causal.SyncScope
import aniyomi.domain.sync.causal.Value
import io.kotest.matchers.shouldBe
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource

class CategoryMembershipDecisionIntegrationTest {
    @AfterEach
    fun cleanup() {
        ContentSessions.provider = null
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `reopening discards a parseable cache alias pointing at a different bound category`(stack: Stack) =
        runBlocking<Unit> {
            SyncSqliteFixture(stack).use { f ->
                val bound = f.bind()
                f.seedCategory(43, "Second")
                bound.repository.bindCategory("second", 43)
                bound.repository.createCategory("second", "Second")
                bound.repository.prepareReviewedBackupProjection(128) {} shouldBe true
                bound.decision().close()
                val selectCache = "SELECT projection FROM sync_review_projection_state"
                val original = requireNotNull(f.scalar(selectCache))
                val emptyAliases = """"categoryAliases":{}"""
                val wrongAlias = """"categoryAliases":{"old-category":"second"}"""
                (emptyAliases in original) shouldBe true
                f.execute(
                    "UPDATE sync_review_projection_state SET projection = " +
                        "replace(projection,'$emptyAliases','$wrongAlias')",
                )
                f.scalar(selectCache) shouldBe original.replace(emptyAliases, wrongAlias)
                val before = bound.repository.outbox()
                val decision = bound.decision()
                f.scalar(selectCache) shouldBe original
                bound.repository.outbox() shouldBe before
                decision.commit(setOf(42L), f.writer()) shouldBe true
                bound.repository.outbox().drop(before.size).map { it.operation.payload } shouldBe
                    listOf(SetMemberships(EditionKey("collection", stack, 1, "/title").id, setOf("old-category")))
                f.scalar("SELECT category_id FROM ${f.membershipTable}") shouldBe "42"
            }
        }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `bound favorite and membership commit together with exact effect permission and no duplicate`(
        stack: Stack,
    ) = runBlocking<Unit> {
        SyncSqliteFixture(stack).use { f ->
            val bound = f.bind()
            val decision = bound.decision()
            val before = bound.repository.outbox().size
            decision.commit(setOf(42), f.writer(), favorite = true) shouldBe true
            decision.permitsFavoriteEffects shouldBe true
            f.scalar("SELECT favorite FROM ${f.titleTable}") shouldBe "1"
            f.scalar("SELECT category_id FROM ${f.membershipTable}") shouldBe "42"
            f.scalar("SELECT flags FROM category WHERE id=42") shouldBe "83"
            f.scalar("SELECT hidden FROM category WHERE id=42") shouldBe "1"
            f.scalar("SELECT COUNT(*) FROM ${f.historyTable}") shouldBe "0"
            bound.repository.outbox().size shouldBe before + 2
            decision.commit(setOf(42), f.writer(), favorite = true) shouldBe false
            bound.repository.outbox().size shouldBe before + 2
        }
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `private old category selection rejects a reused bound local id before any overlay authorization`(
        stack: Stack,
    ) = runBlocking<Unit> {
        SyncSqliteFixture(stack).use { f ->
            val bound = f.bind()
            val decision = bound.decision(private = true)
            f.execute("DELETE FROM category WHERE id=42")
            f.seedCategory(42, "Replacement")
            bound.repository.bindCategory("new-category", 42)
            bound.repository.createCategory("new-category", "Replacement")
            val before = bound.repository.outbox()
            assertThrows<IllegalStateException> { decision.commit(setOf(42), f.writer(), favorite = true) }
            bound.repository.outbox() shouldBe before
            f.scalar("SELECT favorite FROM ${f.titleTable}") shouldBe "0"
            f.scalar("SELECT COUNT(*) FROM ${f.membershipTable}") shouldBe "0"
            decision.permitsFavoriteEffects shouldBe false
        }
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `favorite projection failure rolls back earlier membership event projection and outbox`(
        stack: Stack,
    ) = runBlocking<Unit> {
        SyncSqliteFixture(stack).use { f ->
            val bound = f.bind()
            val decision = bound.decision()
            val before = bound.repository.outbox()
            f.execute(
                "CREATE TRIGGER reject_favorite BEFORE UPDATE OF favorite ON ${f.titleTable} " +
                    "WHEN NEW.favorite=1 BEGIN SELECT RAISE(ABORT, 'favorite fault'); END",
            )
            assertThrows<Exception> { decision.commit(setOf(42), f.writer(), favorite = true) }
            bound.repository.outbox() shouldBe before
            f.scalar("SELECT favorite FROM ${f.titleTable}") shouldBe "0"
            f.scalar("SELECT COUNT(*) FROM ${f.membershipTable}") shouldBe "0"
            decision.permitsFavoriteEffects shouldBe false
        }
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `public legacy favorite selection uses checked writer without creating sync metadata`(
        stack: Stack,
    ) = runBlocking<Unit> {
        SyncSqliteFixture(stack).use { f ->
            val parent = f.seed().first
            f.seedCategory(42, "Local", flags = 55)
            val decision = CategoryMembershipDecision(stack, SecondaryContentIdentity(parent, 1, "/title"), false) {
                true
            }
            decision.observe(f.writer())
            val beforeCommit = System.currentTimeMillis()
            decision.commit(setOf(0, 42), f.writer(), favorite = true) shouldBe true
            val afterCommit = System.currentTimeMillis()
            val addedAt = requireNotNull(f.scalar("SELECT date_added FROM ${f.titleTable}")).toLong()
            (addedAt in beforeCommit..afterCommit) shouldBe true
            f.scalar("SELECT favorite FROM ${f.titleTable}") shouldBe "1"
            f.scalar("SELECT category_id FROM ${f.membershipTable}") shouldBe "42"
            f.assertNoSharedSyncMetadata()
        }
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `successive own membership choices and cached favorite reversals do not conflict with themselves`(
        stack: Stack,
    ) = runBlocking<Unit> {
        SyncSqliteFixture(stack).use { f ->
            val bound = f.bind()
            val parentSession = ContentSessions.openEdition(stack, bound.parent, false)
            val view = bound.decision()
            val first = view.decision()
            first.commit(setOf(42), f.writer(), favorite = true) shouldBe true
            parentSession.adoptFavoriteDecision(first) shouldBe true
            val second = view.decision()
            second.commit(emptySet(), f.writer()) shouldBe true
            second.requiresConflictDecision shouldBe false
            f.scalar("SELECT COUNT(*) FROM ${f.membershipTable}") shouldBe "0"
            parentSession.favorite(false) shouldBe true
            f.scalar("SELECT favorite FROM ${f.titleTable}") shouldBe "0"
            view.synchronizeFavoriteBasis(parentSession)
            val third = view.decision()
            third.commit(setOf(42), f.writer(), favorite = true) shouldBe true
            third.requiresConflictDecision shouldBe false
            f.scalar("SELECT favorite FROM ${f.titleTable}") shouldBe "1"
            f.scalar("SELECT category_id FROM ${f.membershipTable}") shouldBe "42"
        }
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `a membership conflict preserves only the separately accepted own favorite effect`(
        stack: Stack,
    ) = runBlocking<Unit> {
        SyncSqliteFixture(stack).use { f ->
            val bound = f.bind()
            val decision = bound.decision()
            val edition = EditionKey("collection", stack, 1, "/title")
            val remote = f.repository(SyncScope("collection", "epoch", "tablet"))
            remote.author(SetMemberships(edition.id, emptySet()))
            var effects = 0
            if (decision.commit(setOf(42), f.writer(), favorite = true) && decision.permitsFavoriteEffects) effects++
            decision.requiresConflictDecision shouldBe true
            decision.permitsFavoriteEffects shouldBe true
            val state = bound.repository.state()
            state.registers[FieldRef(Field.FAVORITE, edition.id)]?.value shouldBe Value.BooleanValue(true)
            (state.registers[FieldRef(Field.MEMBERSHIP, edition.id, categoryId = "old-category")]?.conflictId != null)
                .shouldBe(true)
            if (decision.commit(setOf(42), f.writer(), favorite = true) && decision.permitsFavoriteEffects) effects++
            effects shouldBe 1
            f.scalar("SELECT favorite FROM ${f.titleTable}") shouldBe "1"
        }
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `legacy membership failure rolls back favorite timestamp and retry keeps its original public timestamp`(
        stack: Stack,
    ) = runBlocking<Unit> {
        SyncSqliteFixture(stack).use { f ->
            val parent = f.seed().first
            f.seedCategory(42, "Local")
            val decision = CategoryMembershipDecision(stack, SecondaryContentIdentity(parent, 1, "/title"), false) {
                true
            }
            decision.observe(f.writer())
            val timestamps = mutableListOf<Long>()
            val writer = SecondaryContentWriter { mutations, current ->
                timestamps += requireNotNull(mutations.single().favoriteAddedAtUtcMs)
                f.writer().write(mutations, current)
            }
            f.execute(
                "CREATE TRIGGER reject_membership BEFORE INSERT ON ${f.membershipTable} " +
                    "BEGIN SELECT RAISE(ABORT, 'membership fault'); END",
            )
            assertThrows<Exception> { decision.commit(setOf(42), writer, favorite = true) }
            f.scalar("SELECT favorite FROM ${f.titleTable}") shouldBe "0"
            f.scalar("SELECT date_added FROM ${f.titleTable}") shouldBe "0"
            f.scalar("SELECT COUNT(*) FROM ${f.membershipTable}") shouldBe "0"
            f.assertNoSharedSyncMetadata()
            f.execute("DROP TRIGGER reject_membership")
            decision.commit(setOf(42), writer, favorite = true) shouldBe true
            timestamps.size shouldBe 2
            timestamps[0] shouldBe timestamps[1]
            f.scalar("SELECT date_added FROM ${f.titleTable}") shouldBe timestamps[0].toString()
            f.scalar("SELECT category_id FROM ${f.membershipTable}") shouldBe "42"
            f.assertNoSharedSyncMetadata()
        }
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `a legacy parent cannot write a globally bound category through fallback`(stack: Stack) = runBlocking<Unit> {
        SyncSqliteFixture(stack).use { f ->
            val parent = f.seed().first
            f.seedCategory(42, "Local")
            val repository = f.repository()
            repository.bindCategory("scoped-category", 42)
            repository.createCategory("scoped-category", "Local")
            val decision = CategoryMembershipDecision(stack, SecondaryContentIdentity(parent, 1, "/title"), false) {
                true
            }
            decision.observe(f.writer())
            val before = repository.outbox()
            assertThrows<IllegalArgumentException> { decision.commit(setOf(42), f.writer(), favorite = true) }
            repository.outbox() shouldBe before
            f.scalar("SELECT favorite FROM ${f.titleTable}") shouldBe "0"
            f.scalar("SELECT date_added FROM ${f.titleTable}") shouldBe "0"
            f.scalar("SELECT COUNT(*) FROM ${f.membershipTable}") shouldBe "0"
        }
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `favorite handoff revalidates public parent while unrelated category changes preserve its own permit`(
        stack: Stack,
    ) = runBlocking<Unit> {
        SyncSqliteFixture(stack).use { f ->
            val bound = f.bind()
            val decision =
                CategoryMembershipDecision(stack, SecondaryContentIdentity(bound.parent, 1, "/title"), false) {
                    true
                }
            decision.observe(f.writer())
            decision.commit(setOf(42), f.writer(), favorite = true) shouldBe true
            bound.repository.createCategory("unrelated-category", "Unrelated")
            val before = bound.repository.outbox()
            decision.validateFavoriteContext() shouldBe true
            decision.permitsFavoriteEffects shouldBe true
            bound.repository.outbox() shouldBe before
            f.execute("UPDATE ${f.titleTable} SET remote_url='/replacement' WHERE id=${bound.parent}")
            assertThrows<IllegalArgumentException> { decision.validateFavoriteContext() }
            decision.permitsFavoriteEffects shouldBe false
            bound.repository.outbox() shouldBe before
            f.scalar("SELECT favorite FROM ${f.titleTable}") shouldBe "1"
        }
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `two own metadata declarations with one exact edition identity preserve category actions`(
        stack: Stack,
    ) = runBlocking<Unit> {
        SyncSqliteFixture(stack).use { f ->
            val bound = f.bind()
            val edition = EditionKey("collection", stack, 1, "/title")
            bound.repository.author(DeclareEdition(edition, "Other title metadata", "Other source label"))
            bound.repository.state().editions[edition.id]?.size shouldBe 2
            val decision = bound.decision()
            decision.commit(setOf(42), f.writer(), favorite = true) shouldBe true
            decision.requiresConflictDecision shouldBe false
            decision.permitsFavoriteEffects shouldBe true
            f.scalar("SELECT favorite FROM ${f.titleTable}") shouldBe "1"
            f.scalar("SELECT category_id FROM ${f.membershipTable}") shouldBe "42"
        }
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `concurrent metadata declarations with one exact edition identity preserve category actions`(
        stack: Stack,
    ) = runBlocking<Unit> {
        SyncSqliteFixture(stack).use { f ->
            val bound = f.bind()
            val edition = EditionKey("collection", stack, 1, "/title")
            f.repository(
                SyncScope("collection", "epoch", "tablet"),
            ).author(DeclareEdition(edition, "Other title metadata", "Other source label"))
            bound.repository.state().editions[edition.id]?.size shouldBe 2
            val decision = bound.decision()
            decision.commit(setOf(42), f.writer(), favorite = true) shouldBe true
            decision.requiresConflictDecision shouldBe false
            decision.permitsFavoriteEffects shouldBe true
            f.scalar("SELECT favorite FROM ${f.titleTable}") shouldBe "1"
            f.scalar("SELECT category_id FROM ${f.membershipTable}") shouldBe "42"
        }
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `local source title can add to default and synced bound category under active sync without sync leakage`(
        stack: Stack,
    ) = runBlocking<Unit> {
        SyncSqliteFixture(stack).use { f ->
            val localParent = f.seed(url = "/local-title", source = 0L).first
            val remoteParent = f.seed(url = "/remote-title", source = 1L).first
            f.seedCategory(42, "Synced")
            val repository = f.repository()
            repository.bindCategory("synced-category", 42)
            repository.createCategory("synced-category", "Synced")
            ContentSessions.provider = object : ContentSyncProvider {
                override suspend fun target(stack: Stack, editionId: Long, itemId: Long): ContentSyncTarget? = null
                override suspend fun organizationTarget(stack: Stack) = repository
                override suspend fun permitsLocalContent(stack: Stack, editionId: Long, itemId: Long) =
                    editionId == localParent && itemId == -1L
            }
            val beforeOutbox = repository.outbox()

            val defaultDecision = CategoryMembershipDecision(
                stack,
                SecondaryContentIdentity(localParent, 0L, "/local-title"),
                false,
            ) { true }
            defaultDecision.observe(f.writer())
            defaultDecision.commit(emptySet(), f.writer(), favorite = true) shouldBe true
            defaultDecision.permitsFavoriteEffects shouldBe true
            defaultDecision.validateFavoriteContext() shouldBe true
            f.scalar("SELECT favorite FROM ${f.titleTable} WHERE id=$localParent") shouldBe "1"
            f.scalar("SELECT COUNT(*) FROM ${f.membershipTable} WHERE ${f.titleTable}_id=$localParent") shouldBe "0"
            repository.outbox() shouldBe beforeOutbox
            f.scalar("SELECT COUNT(*) FROM sync_binding WHERE entity_kind='edition'") shouldBe "0"

            val syncedCategoryDecision = CategoryMembershipDecision(
                stack,
                SecondaryContentIdentity(localParent, 0L, "/local-title"),
                false,
            ) { true }
            syncedCategoryDecision.observe(f.writer())
            syncedCategoryDecision.commit(setOf(42L), f.writer(), favorite = true) shouldBe true
            f.scalar("SELECT favorite FROM ${f.titleTable} WHERE id=$localParent") shouldBe "1"
            f.scalar("SELECT category_id FROM ${f.membershipTable} WHERE ${f.titleTable}_id=$localParent") shouldBe "42"
            repository.outbox() shouldBe beforeOutbox
            f.scalar("SELECT COUNT(*) FROM sync_binding WHERE entity_kind='edition'") shouldBe "0"

            val unknownCategoryDecision = CategoryMembershipDecision(
                stack,
                SecondaryContentIdentity(localParent, 0L, "/local-title"),
                false,
            ) { true }
            unknownCategoryDecision.observe(f.writer())
            assertThrows<IllegalArgumentException> { unknownCategoryDecision.commit(setOf(999L), f.writer()) }

            val remoteDecision = CategoryMembershipDecision(
                stack,
                SecondaryContentIdentity(remoteParent, 1L, "/remote-title"),
                false,
            ) { true }
            assertThrows<IllegalArgumentException> { remoteDecision.observe(f.writer()) }
            repository.outbox() shouldBe beforeOutbox
        }
    }

    private suspend fun SyncSqliteFixture.assertNoSharedSyncMetadata() {
        val tables = requireNotNull(
            scalar(
                "SELECT group_concat(name, ',') FROM sqlite_master WHERE type='table' AND name GLOB 'sync_*'",
            ),
        ).split(',')
        ("sync_scope" in tables) shouldBe true
        tables.filterNot {
            it in
                setOf(
                    "sync_incorporation_clock",
                    "sync_incorporation_plan_clock",
                    "sync_incorporation_row",
                    "sync_category_local_identity",
                    "sync_secondary_revision",
                )
        }
            .forEach { scalar("SELECT COUNT(*) FROM $it") shouldBe "0" }
        scalar("SELECT COUNT(*) FROM sync_category_local_identity") shouldBe
            scalar("SELECT COUNT(*) FROM category WHERE id>0")
        scalar("SELECT COUNT(*) FROM sync_category_local_identity WHERE local_id=0") shouldBe "0"
        scalar("SELECT COUNT(*) FROM sync_incorporation_clock WHERE singleton=1") shouldBe "1"
        scalar("SELECT COUNT(*) FROM sync_incorporation_plan_clock WHERE singleton=1 AND revision=0") shouldBe "1"
        scalar("SELECT COUNT(*) FROM sync_secondary_revision") shouldBe scalar("SELECT COUNT(*) FROM $titleTable")
        scalar("SELECT COUNT(*) FROM sync_secondary_revision WHERE revision < 0") shouldBe "0"
        for ((kind, table) in listOf("edition" to titleTable, "item" to itemTable, "category" to "category")) {
            scalar("SELECT COUNT(*) FROM sync_incorporation_row WHERE entity_kind='$kind'") shouldBe
                scalar("SELECT COUNT(*) FROM $table")
        }
    }

    private suspend fun SyncSqliteFixture.bind(): Bound {
        val parent = seed().first
        seedCategory(42, "Public", flags = 83, hidden = true)
        val repository = repository()
        val edition = EditionKey("collection", stack, 1, "/title")
        repository.bindEdition(edition, parent)
        repository.author(DeclareEdition(edition, "Title", "Source"))
        repository.bindCategory("old-category", 42)
        repository.createCategory("old-category", "Public")
        ContentSessions.provider = object : ContentSyncProvider {
            override suspend fun target(stack: Stack, editionId: Long, itemId: Long) =
                ContentSyncTarget(repository, edition)
            override suspend fun organizationTarget(stack: Stack) = repository
        }
        return Bound(stack, parent, repository)
    }

    private data class Bound(val stack: Stack, val parent: Long, val repository: SyncPersistence) {
        suspend fun decision(private: Boolean = false) = CategoryMembershipDecision(
            stack,
            SecondaryContentIdentity(parent, 1, "/title"),
            private,
        ) { true }.also { it.observe() }
    }

    private fun SyncSqliteFixture.writer(): SecondaryContentWriter = if (stack == Stack.MANGA) {
        MangaSecondaryContentWriter(requireNotNull(mangaHandler))
    } else {
        AnimeSecondaryContentWriter(requireNotNull(animeHandler))
    }
}
