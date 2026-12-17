package aniyomi.data.sync.causal

import aniyomi.domain.sync.causal.ContentSessions
import aniyomi.domain.sync.causal.ContentSyncProvider
import aniyomi.domain.sync.causal.ContentSyncTarget
import aniyomi.domain.sync.causal.DeclareEdition
import aniyomi.domain.sync.causal.EditionKey
import aniyomi.domain.sync.causal.Field
import aniyomi.domain.sync.causal.FieldRef
import aniyomi.domain.sync.causal.PersistencePoint
import aniyomi.domain.sync.causal.SecondaryContentIdentity
import aniyomi.domain.sync.causal.SecondaryContentMutation
import aniyomi.domain.sync.causal.SecondaryContentSession
import aniyomi.domain.sync.causal.SetFavorite
import aniyomi.domain.sync.causal.SetMemberships
import aniyomi.domain.sync.causal.Stack
import aniyomi.domain.sync.causal.SyncPersistence
import io.kotest.matchers.shouldBe
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.Arguments
import org.junit.jupiter.params.provider.EnumSource
import org.junit.jupiter.params.provider.MethodSource
import tachiyomi.data.history.anime.AnimeHistoryRepositoryImpl
import tachiyomi.data.history.manga.MangaHistoryRepositoryImpl
import tachiyomi.domain.category.model.Category
import java.util.stream.Stream

class HistoryScopedTest {
    @AfterEach
    fun cleanup() {
        ContentSessions.provider = null
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `observed scoped favorite and empty membership commit together without producing another history row`(
        stack: Stack,
    ) = runBlocking<Unit> {
        SyncSqliteFixture(stack).use { f ->
            val bound = f.bind()
            val before = bound.repository.outbox().size
            val session = SecondaryContentSession(stack)
            session.observe(listOf(bound.identity))
            val batch = session.prepare(listOf(bound.mutation()))
            batch.commit { error("scoped history escaped to legacy") } shouldBe true
            batch.permitsEffects shouldBe true
            bound.repository.outbox().size shouldBe before + 2
            f.scalar("SELECT favorite FROM ${f.titleTable} WHERE id=${bound.identity.editionId}") shouldBe "1"
            f.scalar("SELECT count(*) FROM ${f.membershipTable}") shouldBe "0"
            f.scalar("SELECT count(*) FROM ${f.historyTable}") shouldBe "1"
            batch.commit { error("repeat escaped to legacy") } shouldBe false
            bound.repository.outbox().size shouldBe before + 2
        }
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `category inventory appearing after preparation rejects both scoped changes inside the transaction`(
        stack: Stack,
    ) = runBlocking<Unit> {
        SyncSqliteFixture(stack).use { f ->
            val bound = f.bind()
            val before = bound.repository.outbox()
            val session = SecondaryContentSession(stack)
            session.observe(listOf(bound.identity))
            val batch = session.prepare(listOf(bound.mutation()))
            f.seedCategory(9, "New category while queued")
            assertThrows<IllegalArgumentException> { batch.commit { error("legacy escape") } }
            bound.repository.outbox() shouldBe before
            batch.permitsEffects shouldBe false
            f.scalar("SELECT favorite FROM ${f.titleTable} WHERE id=${bound.identity.editionId}") shouldBe "0"
            f.scalar("SELECT count(*) FROM ${f.membershipTable}") shouldBe "0"
            f.scalar("SELECT count(*) FROM ${f.historyTable}") shouldBe "1"
        }
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `parent identity changed after preparation cannot become fallback or author a favorite`(stack: Stack) =
        runBlocking<Unit> {
            SyncSqliteFixture(stack).use { f ->
                val bound = f.bind()
                val before = bound.repository.outbox()
                val session = SecondaryContentSession(stack)
                session.observe(listOf(bound.identity))
                val batch = session.prepare(listOf(bound.mutation()))
                f.execute("UPDATE ${f.titleTable} SET remote_url='/replacement' WHERE id=${bound.identity.editionId}")
                assertThrows<IllegalArgumentException> { batch.commit { error("legacy escape") } }
                bound.repository.outbox() shouldBe before
                batch.permitsEffects shouldBe false
                f.scalar("SELECT favorite FROM ${f.titleTable} WHERE id=${bound.identity.editionId}") shouldBe "0"
                f.scalar("SELECT count(*) FROM ${f.historyTable}") shouldBe "1"
            }
        }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `outbox failure rolls back combined scoped confirmation and permits exact command retry`(stack: Stack) =
        runBlocking<Unit> {
            SyncSqliteFixture(stack).use { f ->
                var abort = false
                val repository = f.repository(failpoint = {
                    if (abort &&
                        it == PersistencePoint.OUTBOX
                    ) {
                        error("abort")
                    }
                })
                val bound = f.bind(repository)
                val before = repository.outbox()
                val session = SecondaryContentSession(stack)
                session.observe(listOf(bound.identity))
                val batch = session.prepare(listOf(bound.mutation()))
                abort = true
                assertThrows<IllegalStateException> { batch.commit { error("legacy escape") } }
                repository.outbox() shouldBe before
                f.scalar("SELECT favorite FROM ${f.titleTable} WHERE id=${bound.identity.editionId}") shouldBe "0"
                batch.permitsEffects shouldBe false
                abort = false
                batch.commit { error("legacy escape") } shouldBe true
                repository.outbox().size shouldBe before.size + 2
                batch.permitsEffects shouldBe true
                f.scalar("SELECT count(*) FROM ${f.historyTable}") shouldBe "1"
            }
        }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `category binding without a personal category declaration rejects selection before authoring favorite`(
        stack: Stack,
    ) = runBlocking<Unit> {
        SyncSqliteFixture(stack).use { f ->
            val bound = f.bind()
            f.seedCategory(9, "Undeclared")
            bound.repository.bindCategory("undeclared", 9)
            val before = bound.repository.outbox()
            val session = SecondaryContentSession(stack)
            session.observe(listOf(bound.identity))
            assertThrows<IllegalArgumentException> {
                session.prepare(
                    listOf(SecondaryContentMutation(bound.identity, favorite = true, memberships = setOf(9))),
                )
            }
            bound.repository.outbox() shouldBe before
            f.scalar("SELECT favorite FROM ${f.titleTable} WHERE id=${bound.identity.editionId}") shouldBe "0"
        }
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `concurrent favorite removal stays a durable conflict and cannot authorize complete history confirmation`(
        stack: Stack,
    ) = runBlocking<Unit> {
        SyncSqliteFixture(stack).use { f ->
            val bound = f.bind()
            f.execute("UPDATE ${f.itemTable} SET ${f.progressColumn}=77")
            val edition = EditionKey("collection", stack, 81, "/observed")
            val session = SecondaryContentSession(stack)
            session.observe(listOf(bound.identity))
            bound.repository.author(SetFavorite(edition.id, false))
            val before = bound.repository.outbox().size
            val batch = session.prepare(listOf(bound.mutation()))
            batch.commit { error("conflicted scoped history escaped to legacy") } shouldBe true
            val state = bound.repository.state()
            val favorite = state.registers.getValue(FieldRef(Field.FAVORITE, edition.id))
            favorite.candidates.size shouldBe 2
            favorite.value shouldBe null
            state.blockedEditions.contains(edition.id) shouldBe true
            batch.permitsEffects shouldBe false
            batch.permitsEffects(bound.identity) shouldBe false
            bound.repository.outbox().size shouldBe before + 2
            f.scalar("SELECT favorite FROM ${f.titleTable} WHERE id=${bound.identity.editionId}") shouldBe "0"
            f.scalar("SELECT ${f.progressColumn} FROM ${f.itemTable}") shouldBe "77"
            f.scalar("SELECT count(*) FROM ${f.historyTable}") shouldBe "1"
        }
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `accepted favorite with concurrent membership conflict cannot announce complete confirmation`(stack: Stack) =
        runBlocking<Unit> {
            SyncSqliteFixture(stack).use { f ->
                val base = f.bind()
                f.seedCategory(9, "Shown personal category", flags = 41, hidden = true)
                base.repository.bindCategory("observed-personal", 9)
                base.repository.createCategory("observed-personal", "Shown personal category")
                val proof = if (stack == Stack.MANGA) {
                    requireNotNull(f.mangaHandler).await(inTransaction = true) { secondaryCategoryLifetimes() }
                } else {
                    requireNotNull(f.animeHandler).await(inTransaction = true) { secondaryCategoryLifetimes() }
                }
                val bound = base.copy(
                    categoryLifetimes = proof,
                    categories = listOf(Category(9, "Shown personal category", 0, 41, true)),
                )
                f.execute("UPDATE ${f.itemTable} SET ${f.progressColumn}=77")
                val edition = EditionKey("collection", stack, 81, "/observed")
                val session = SecondaryContentSession(stack)
                session.observe(listOf(bound.identity))
                bound.repository.author(SetMemberships(edition.id, setOf("observed-personal")))
                val before = bound.repository.outbox().size
                val batch = session.prepare(listOf(bound.mutation()))
                batch.commit { error("partial scoped confirmation escaped to legacy") } shouldBe true
                val state = bound.repository.state()
                val membership = state.registers.getValue(
                    FieldRef(Field.MEMBERSHIP, edition.id, categoryId = "observed-personal"),
                )
                membership.candidates.size shouldBe 2
                membership.value shouldBe null
                state.organization.categoryConflicts["observed-personal"] shouldBe
                    setOf(requireNotNull(membership.conflictId))
                state.blockedEditions.contains(edition.id) shouldBe false
                batch.permitsEffects shouldBe false
                batch.permitsEffects(bound.identity) shouldBe false
                bound.repository.outbox().size shouldBe before + 2
                f.scalar("SELECT favorite FROM ${f.titleTable} WHERE id=${bound.identity.editionId}") shouldBe "1"
                f.scalar("SELECT count(*) FROM ${f.membershipTable} WHERE category_id=9") shouldBe "1"
                f.scalar("SELECT ${f.progressColumn} FROM ${f.itemTable}") shouldBe "77"
                f.scalar("SELECT count(*) FROM ${f.historyTable}") shouldBe "1"
                f.scalar("SELECT flags FROM category WHERE id=9") shouldBe "41"
                f.scalar("SELECT hidden FROM category WHERE id=9") shouldBe "1"
            }
        }

    @ParameterizedTest
    @MethodSource("staleBindings")
    fun `an orphaned binding for the same source and URL cannot authorize history legacy fallback`(
        stack: Stack,
        staleLocalId: Long?,
    ) = runBlocking<Unit> {
        SyncSqliteFixture(stack).use { f ->
            val bound = f.bind()
            ContentSessions.provider = null
            f.execute("UPDATE sync_binding SET local_id=${staleLocalId ?: "NULL"} WHERE entity_kind='edition'")
            val observed = if (stack == Stack.MANGA) {
                MangaHistoryRepositoryImpl(requireNotNull(f.mangaHandler)).getMangaHistory("")
                    .first().single().contentIdentity
            } else {
                AnimeHistoryRepositoryImpl(requireNotNull(f.animeHandler)).getAnimeHistory("")
                    .first().single().contentIdentity
            }
            requireNotNull(observed).editionBindings shouldBe emptySet()
            val mutation = bound.mutation().copy(identity = observed)
            val before = bound.repository.outbox()
            assertThrows<IllegalArgumentException> {
                if (stack == Stack.MANGA) {
                    MangaSecondaryContentWriter(requireNotNull(f.mangaHandler)).write(listOf(mutation)) { true }
                } else {
                    AnimeSecondaryContentWriter(requireNotNull(f.animeHandler)).write(listOf(mutation)) { true }
                }
            }
            bound.repository.outbox() shouldBe before
            f.scalar("SELECT favorite FROM ${f.titleTable} WHERE id=${observed.editionId}") shouldBe "0"
            f.scalar("SELECT count(*) FROM ${f.membershipTable}") shouldBe "0"
            f.scalar("SELECT count(*) FROM ${f.historyTable}") shouldBe "1"
        }
    }

    private data class Bound(
        val identity: SecondaryContentIdentity,
        val repository: SyncPersistence,
        val categoryLifetimes: Map<Long, String>,
        val categories: List<Category> = emptyList(),
    ) {
        fun mutation() = SecondaryContentMutation(
            identity,
            favorite = true,
            memberships = emptySet(),
            observedCategoryLifetimes = categoryLifetimes,
            observedCategories = categories,
        )
    }

    private suspend fun SyncSqliteFixture.bind(repository: SyncPersistence = repository()): Bound {
        val (title, child) = seed("/observed", "/history-item", 81)
        val edition = EditionKey("collection", stack, 81, "/observed")
        repository.bindEdition(edition, title)
        repository.author(DeclareEdition(edition, "Observed title", "Fixture"))
        if (stack == Stack.MANGA) {
            execute("INSERT INTO history(chapter_id,last_read,time_read) VALUES($child,123456789,0)")
        } else {
            execute("INSERT INTO anime_history(episode_id,last_seen) VALUES($child,123456789)")
        }
        val identity = if (stack == Stack.MANGA) {
            MangaHistoryRepositoryImpl(requireNotNull(mangaHandler)).getMangaHistory("")
                .first().single().contentIdentity
        } else {
            AnimeHistoryRepositoryImpl(requireNotNull(animeHandler)).getAnimeHistory("")
                .first().single().contentIdentity
        }
        ContentSessions.provider = ContentSyncProvider { requestedStack, parentId, itemId ->
            require(requestedStack == stack && parentId == title && itemId == -1L)
            ContentSyncTarget(repository, edition, null)
        }
        val categoryLifetimes = if (stack == Stack.MANGA) {
            requireNotNull(mangaHandler).await(inTransaction = true) { secondaryCategoryLifetimes() }
        } else {
            requireNotNull(animeHandler).await(inTransaction = true) { secondaryCategoryLifetimes() }
        }
        return Bound(requireNotNull(identity), repository, categoryLifetimes)
    }

    companion object {
        @JvmStatic
        fun staleBindings(): Stream<Arguments> = Stack.entries.flatMap { stack ->
            listOf(null, 987654321L).map { localId -> Arguments.of(stack, localId) }
        }.stream()
    }
}
