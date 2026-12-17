package aniyomi.data.sync.causal

import aniyomi.domain.sync.causal.ContentSessions
import aniyomi.domain.sync.causal.ContentSyncProvider
import aniyomi.domain.sync.causal.ContentSyncTarget
import aniyomi.domain.sync.causal.CreateCategory
import aniyomi.domain.sync.causal.DeclareEdition
import aniyomi.domain.sync.causal.EditionKey
import aniyomi.domain.sync.causal.Field
import aniyomi.domain.sync.causal.FieldRef
import aniyomi.domain.sync.causal.ImportDecision
import aniyomi.domain.sync.causal.Origin
import aniyomi.domain.sync.causal.SecondaryContentIdentity
import aniyomi.domain.sync.causal.SecondaryContentMutation
import aniyomi.domain.sync.causal.SecondaryContentSession
import aniyomi.domain.sync.causal.SetFavorite
import aniyomi.domain.sync.causal.SetMemberships
import aniyomi.domain.sync.causal.Stack
import aniyomi.domain.sync.causal.SyncPersistence
import aniyomi.domain.sync.causal.Value
import io.kotest.matchers.shouldBe
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource

class SecondaryIndexedObservationAdversarialTest {
    @AfterEach
    fun detach() {
        ContentSessions.provider = null
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `indexed membership actions preserve unseen later import contenders for every displayed title`(
        stack: Stack,
    ) = runBlocking<Unit> {
        SyncSqliteFixture(stack).use { fixture ->
            val bound = fixture.bound()
            val fallback = mutableListOf<Boolean>()
            bound.install(fallback)
            val view = SecondaryContentSession(stack)
            view.observe(bound.identities)
            fallback shouldBe listOf(false)
            val before = bound.repository.state()
            val oldBasis = bound.editions.associate { edition ->
                edition.id to before.registers.getValue(bound.membership(edition)).provenance
            }
            bound.editions.forEachIndexed { index, edition ->
                bound.repository.author(
                    ImportDecision(
                        "b".repeat(64),
                        "late-$index",
                        oldBasis.getValue(edition.id),
                        bound.membership(edition),
                        Value.BooleanValue(false),
                    ),
                    basis = oldBasis.getValue(edition.id),
                    origin = Origin.IMPORT,
                )
            }
            view.observe(bound.identities)
            fallback shouldBe listOf(false)
            val local = requireNotNull(bound.repository.categoryBindings().getValue("category"))
            val batch = view.prepare(
                bound.identities.map { SecondaryContentMutation(it, memberships = setOf(local)) },
            )
            batch.commit { error("An enrolled action cannot use legacy persistence") } shouldBe true
            bound.repository.outbox().takeLast(2).zip(bound.editions).forEach { (operation, edition) ->
                operation.operation.basis shouldBe oldBasis.getValue(edition.id)
            }
            val result = bound.repository.state()
            bound.editions.forEach { edition ->
                result.registers.getValue(bound.membership(edition)).candidates.map { it.value }.toSet() shouldBe
                    setOf(Value.BooleanValue(true), Value.BooleanValue(false))
            }
            batch.permitsEffects shouldBe false
            fixture.scalar("PRAGMA integrity_check") shouldBe "ok"
            fixture.scalar("PRAGMA foreign_key_check") shouldBe null
        }
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `a later global fallback cannot overwrite an earlier indexed title observation`(stack: Stack) =
        runBlocking<Unit> {
            SyncSqliteFixture(stack).use { fixture ->
                val bound = fixture.bound()
                val fallback = mutableListOf<Boolean>()
                bound.install(fallback)
                val first = bound.editions.first()
                val second = bound.editions.last()
                val view = SecondaryContentSession(stack)
                view.observe(listOf(bound.identities.first()))
                val oldBasis = bound.repository.state().registers.getValue(
                    FieldRef(Field.FAVORITE, first.id),
                ).provenance
                bound.repository.author(SetFavorite(first.id, false), basis = oldBasis)
                bound.repository.author(SetMemberships(second.id, emptySet()))
                fixture.execute("UPDATE sync_review_projection_migration SET complete = 0")
                view.observe(listOf(bound.identities.last()))
                fallback shouldBe listOf(false, true)
                val secondBasis = bound.repository.state().registers.getValue(
                    FieldRef(Field.FAVORITE, second.id),
                ).provenance
                view.prepare(
                    listOf(
                        SecondaryContentMutation(bound.identities.first(), favorite = true),
                        SecondaryContentMutation(bound.identities.last(), favorite = false),
                    ),
                ).commit { error("An enrolled action cannot use legacy persistence") } shouldBe true
                val authored = bound.repository.outbox().takeLast(2)
                authored.first().operation.basis shouldBe oldBasis
                authored.last().operation.basis shouldBe secondBasis
                fixture.scalar("PRAGMA integrity_check") shouldBe "ok"
            }
        }

    private suspend fun SyncSqliteFixture.bound(): Bound {
        val repository = repository()
        repository.author(CreateCategory("category", "Personal"))
        val editions = mutableListOf<EditionKey>()
        val identities = (1..2).map { index ->
            val url = "/adversarial-$index"
            val (parent) = seed(url = url, itemUrl = "/child-$index")
            val edition = EditionKey(repository.scope.collectionId, stack, 1, url)
            repository.bindEdition(edition, parent)
            repository.author(DeclareEdition(edition, "Title $index", "Source"))
            repository.author(SetFavorite(edition.id, true))
            repository.author(
                ImportDecision(
                    "a".repeat(64),
                    "membership-$index",
                    emptySet(),
                    FieldRef(Field.MEMBERSHIP, edition.id, categoryId = "category"),
                    Value.BooleanValue(true),
                ),
                origin = Origin.IMPORT,
            )
            editions += edition
            SecondaryContentIdentity(parent, 1, url)
        }
        while (!repository.prepareReviewedBackupProjection(128) {}) Unit
        return Bound(stack, repository, editions, identities)
    }

    private data class Bound(
        val stack: Stack,
        val repository: SyncPersistence,
        val editions: List<EditionKey>,
        val identities: List<SecondaryContentIdentity>,
    ) {
        fun membership(edition: EditionKey) = FieldRef(Field.MEMBERSHIP, edition.id, categoryId = "category")

        fun install(fallback: MutableList<Boolean>) {
            ContentSessions.provider = object : ContentSyncProvider {
                override suspend fun target(stack: Stack, editionId: Long, itemId: Long): ContentSyncTarget {
                    require(stack == this@Bound.stack && itemId == -1L)
                    val identity = identities.single { it.editionId == editionId }
                    return ContentSyncTarget(repository, editions.single { it.url == identity.url })
                }

                override suspend fun organizationTarget(stack: Stack) = repository

                override suspend fun captureSecondary(
                    stack: Stack,
                    repository: SyncPersistence,
                    editions: Set<EditionKey>,
                    isCurrent: () -> Boolean,
                ) = repository.captureSecondaryContent(editions, isCurrent).also {
                    fallback += it.fullState != null
                }
            }
        }
    }
}
