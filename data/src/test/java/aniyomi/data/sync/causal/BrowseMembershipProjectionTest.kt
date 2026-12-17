package aniyomi.data.sync.causal

import aniyomi.domain.sync.causal.ContentSessions
import aniyomi.domain.sync.causal.ContentSyncProvider
import aniyomi.domain.sync.causal.ContentSyncTarget
import aniyomi.domain.sync.causal.DeclareEdition
import aniyomi.domain.sync.causal.EditionKey
import aniyomi.domain.sync.causal.Field
import aniyomi.domain.sync.causal.FieldRef
import aniyomi.domain.sync.causal.SecondaryContentIdentity
import aniyomi.domain.sync.causal.SecondaryContentMutation
import aniyomi.domain.sync.causal.SecondaryContentSession
import aniyomi.domain.sync.causal.SetMemberships
import aniyomi.domain.sync.causal.Stack
import aniyomi.domain.sync.causal.SyncPersistence
import io.kotest.matchers.shouldBe
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource
import tachiyomi.domain.category.model.Category

class BrowseMembershipProjectionTest {
    @AfterEach
    fun cleanup() {
        ContentSessions.provider = null
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `omitting a displayed legacy membership cannot report a scoped favorite decision as fully applied`(
        stack: Stack,
    ) = runBlocking<Unit> {
        SyncSqliteFixture(stack).use { f ->
            val b = f.bound()
            f.execute(
                "INSERT INTO ${f.membershipTable}(${f.titleTable}_id,category_id) VALUES(${b.identity.editionId},9)",
            )
            val mutation = f.observed(b.identity, observedMemberships = setOf(9))
            val view = SecondaryContentSession(stack)
            view.observe(listOf(b.identity))
            val before = b.repository.outbox()
            val batch = view.prepare(listOf(mutation))
            assertThrows<IllegalArgumentException> { batch.commit { error("scoped decision used legacy fallback") } }
            b.repository.outbox() shouldBe before
            f.scalar("SELECT favorite FROM ${f.titleTable} WHERE id=${b.identity.editionId}") shouldBe "0"
            f.rows("SELECT category_id FROM ${f.membershipTable} ORDER BY category_id", 1) shouldBe listOf(listOf("9"))
            f.scalar("SELECT COUNT(*) FROM ${f.historyTable}") shouldBe "0"
            batch.permitsEffects shouldBe false
        }
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `a new unprojectable legacy membership after prepare rejects the transaction before favorite or outbox`(
        stack: Stack,
    ) = runBlocking<Unit> {
        SyncSqliteFixture(stack).use { f ->
            val b = f.bound()
            val edition = EditionKey("collection", stack, 1, "/title")
            b.repository.author(SetMemberships(edition.id, setOf("bound-category")))
            val mutation = f.observed(b.identity, observedMemberships = setOf(10))
            val view = SecondaryContentSession(stack)
            view.observe(listOf(b.identity))
            val batch = view.prepare(listOf(mutation))
            f.execute(
                "INSERT INTO ${f.membershipTable}(${f.titleTable}_id,category_id) VALUES(${b.identity.editionId},9)",
            )
            val before = b.repository.outbox()
            assertThrows<IllegalArgumentException> { batch.commit { error("scoped decision used legacy fallback") } }
            b.repository.outbox() shouldBe before
            f.scalar("SELECT favorite FROM ${f.titleTable} WHERE id=${b.identity.editionId}") shouldBe "0"
            f.rows("SELECT category_id FROM ${f.membershipTable} ORDER BY category_id", 1) shouldBe
                listOf(listOf("9"), listOf("10"))
            f.scalar("SELECT COUNT(*) FROM ${f.historyTable}") shouldBe "0"
            f.scalar("PRAGMA integrity_check") shouldBe "ok"
            batch.permitsEffects shouldBe false
        }
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `unbound categories outside current memberships do not block a complete scoped choice`(
        stack: Stack,
    ) = runBlocking<Unit> {
        SyncSqliteFixture(stack).use { f ->
            val b = f.bound()
            val mutation = f.observed(b.identity, observedMemberships = emptySet())
            val view = SecondaryContentSession(stack)
            view.observe(listOf(b.identity))
            val before = b.repository.outbox().size
            val batch = view.prepare(listOf(mutation))
            batch.commit { error("scoped positive used legacy fallback") } shouldBe true
            b.repository.outbox().size shouldBe before + 2
            f.scalar("SELECT favorite FROM ${f.titleTable} WHERE id=${b.identity.editionId}") shouldBe "1"
            f.rows("SELECT category_id FROM ${f.membershipTable}", 1) shouldBe listOf(listOf("10"))
            f.scalar("SELECT flags FROM category WHERE id=9") shouldBe "41"
            f.scalar("SELECT hidden FROM category WHERE id=9") shouldBe "1"
            (9L in b.repository.categoryBindings().values) shouldBe false
            f.scalar("SELECT COUNT(*) FROM ${f.historyTable}") shouldBe "0"
            batch.permitsEffects shouldBe true
        }
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `a concurrent bound public membership remains outside the observed basis and still conflicts`(
        stack: Stack,
    ) = runBlocking<Unit> {
        SyncSqliteFixture(stack).use { f ->
            val b = f.bound()
            val edition = EditionKey("collection", stack, 1, "/title")
            b.repository.bindCategory("shared-nine", 9)
            b.repository.createCategory("shared-nine", "Legacy")
            val initial = b.repository.author(SetMemberships(edition.id, setOf("bound-category")))
            val mutation = f.observed(b.identity, observedMemberships = setOf(10))
            val view = SecondaryContentSession(stack)
            view.observe(listOf(b.identity))
            val batch = view.prepare(listOf(mutation))
            val concurrent = b.repository.author(
                SetMemberships(edition.id, setOf("shared-nine")),
                setOf(initial.operation.operationId),
            )
            val before = b.repository.outbox().size
            batch.commit { error("concurrent bound choice used legacy fallback") } shouldBe true
            b.repository.outbox().size shouldBe before + 2
            b.repository.outbox().takeLast(2).all {
                concurrent.operation.operationId !in it.operation.basis
            } shouldBe true
            val field = FieldRef(Field.MEMBERSHIP, edition.id, categoryId = "shared-nine")
            b.repository.state().registers.getValue(field).candidates.size shouldBe 2
            b.repository.state().registers.getValue(field).value shouldBe null
            f.scalar("SELECT COUNT(*) FROM ${f.historyTable}") shouldBe "0"
            batch.permitsEffects shouldBe false
            batch.commit { error("duplicate concurrent choice") } shouldBe false
            b.repository.outbox().size shouldBe before + 2
        }
    }

    private data class Bound(val repository: SyncPersistence, val identity: SecondaryContentIdentity)

    private suspend fun SyncSqliteFixture.bound(): Bound {
        val (parent, _) = seed()
        seedCategory(9, "Legacy", flags = 41, hidden = true)
        seedCategory(10, "Bound", order = 1)
        val repository = repository()
        val edition = EditionKey("collection", stack, 1, "/title")
        repository.bindEdition(edition, parent)
        repository.author(DeclareEdition(edition, "Title", "Fixture"))
        repository.bindCategory("bound-category", 10)
        repository.createCategory("bound-category", "Bound")
        ContentSessions.provider = object : ContentSyncProvider {
            override suspend fun organizationTarget(stack: Stack): SyncPersistence = repository
            override suspend fun target(stack: Stack, editionId: Long, itemId: Long): ContentSyncTarget {
                stack shouldBe edition.stack
                editionId shouldBe parent
                itemId shouldBe -1
                return ContentSyncTarget(repository, edition)
            }
        }
        val identity = if (stack == Stack.MANGA) {
            requireNotNull(mangaHandler).await(inTransaction = true) {
                SecondaryContentIdentity(
                    parent,
                    1,
                    "/title",
                    editionGeneration = syncIncorporationQueries.generation("edition", parent).executeAsOne(),
                    editionBindings = syncQueries.getBindingSnapshotsForLocal("edition", parent)
                        .map { it.toString() }.toSet(),
                )
            }
        } else {
            requireNotNull(animeHandler).await(inTransaction = true) {
                SecondaryContentIdentity(
                    parent,
                    1,
                    "/title",
                    editionGeneration = syncIncorporationQueries.generation("edition", parent).executeAsOne(),
                    editionBindings = syncQueries.getBindingSnapshotsForLocal("edition", parent)
                        .map { it.toString() }.toSet(),
                )
            }
        }
        return Bound(repository, identity)
    }

    private suspend fun SyncSqliteFixture.observed(
        identity: SecondaryContentIdentity,
        observedMemberships: Set<Long>,
    ): SecondaryContentMutation {
        val (categories, lifetimes) = if (stack == Stack.MANGA) {
            requireNotNull(mangaHandler).await(inTransaction = true) {
                categoryQueries.getCategories().executeAsList().filter { it.id != 0L }
                    .map { Category(it.id, it.name, it.order, it.flags, it.hidden == 1L) } to
                    secondaryCategoryLifetimes()
            }
        } else {
            requireNotNull(animeHandler).await(inTransaction = true) {
                categoryQueries.getCategories().executeAsList().filter { it.id != 0L }
                    .map { Category(it.id, it.name, it.order, it.flags, it.hidden == 1L) } to
                    secondaryCategoryLifetimes()
            }
        }
        return SecondaryContentMutation(
            identity,
            favorite = true,
            memberships = setOf(10),
            observedCategories = categories,
            observedCategoryLifetimes = lifetimes,
            observedMemberships = observedMemberships,
        )
    }
}
