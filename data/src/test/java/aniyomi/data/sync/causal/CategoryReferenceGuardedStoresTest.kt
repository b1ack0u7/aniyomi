package aniyomi.data.sync.causal

import aniyomi.domain.sync.causal.CategoryReferencePersistence
import aniyomi.domain.sync.causal.Stack
import io.kotest.matchers.shouldBe
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource
import tachiyomi.data.entries.anime.AnimeRepositoryImpl
import tachiyomi.data.entries.manga.MangaRepositoryImpl

class CategoryReferenceGuardedStoresTest {
    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `expired acknowledgement rolls back actual journal deletions at each boundary`(
        stack: Stack,
    ) = runBlocking<Unit> {
        SyncSqliteFixture(stack).use { f ->
            f.seedCategory(10, "First")
            f.seedCategory(11, "Second")
            f.execute("DELETE FROM category WHERE id IN (10,11)")
            val references = f.references()
            val before = references.categoryReferenceSnapshot()
            before.boundaries.size shouldBe 2
            val ids = before.boundaries.map { it.id }.toSet()
            for (cut in 0..3) {
                var checks = 0
                val error = runCatching {
                    references.acknowledgeCategoryReferences(ids) { checks++ < cut }
                }.exceptionOrNull()
                (error is IllegalStateException) shouldBe true
                checks shouldBe cut + 1
                references.categoryReferenceSnapshot() shouldBe before
            }
            runCatching { references.acknowledgeCategoryReferences(ids) }.isFailure shouldBe true
            references.categoryReferenceSnapshot() shouldBe before
            references.acknowledgeCategoryReferences(ids) { true }
            references.categoryReferenceSnapshot().boundaries shouldBe emptyList()
            f.seedCategory(10, "New lifetime")
            f.execute("DELETE FROM category WHERE id=10")
            val newer = references.categoryReferenceSnapshot()
            newer.boundaries.size shouldBe 1
            references.acknowledgeCategoryReferences(ids) { true }
            references.categoryReferenceSnapshot() shouldBe newer
            f.scalar("SELECT COUNT(*) FROM sync_event") shouldBe "0"
            f.scalar("SELECT COUNT(*) FROM sync_outbox") shouldBe "0"
        }
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `default assignment expiry after delete and inserts restores memberships clock and outbox`(stack: Stack) =
        runBlocking<Unit> {
            SyncSqliteFixture(stack).use { f ->
                val title = f.seed().first
                f.seedCategory(10, "Previous")
                f.seedCategory(11, "First selection")
                f.seedCategory(12, "Second selection")
                f.execute("INSERT INTO ${f.membershipTable}(${f.titleTable}_id,category_id) VALUES($title,10)")
                val before = f.assignmentState()
                for (cut in 0..3) {
                    var checks = 0
                    val result = runCatching {
                        f.assign(title, listOf(11, 12)) { checks++ < cut }
                    }
                    result.isFailure shouldBe true
                    checks shouldBe cut + 1
                    f.assignmentState() shouldBe before
                }
            }
        }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `fresh default assignment succeeds and empty selection derives system category without an event`(stack: Stack) =
        runBlocking<Unit> {
            SyncSqliteFixture(stack).use { f ->
                val title = f.seed().first
                f.seedCategory(10, "Previous")
                f.seedCategory(11, "Chosen")
                f.execute("INSERT INTO ${f.membershipTable}(${f.titleTable}_id,category_id) VALUES($title,10)")
                f.assign(title, listOf(11)) { true }
                f.scalar("SELECT group_concat(category_id, ',') FROM ${f.membershipTable}") shouldBe "11"
                f.assign(title, emptyList()) { true }
                f.scalar("SELECT COUNT(*) FROM ${f.membershipTable}") shouldBe "0"
                f.scalar("SELECT COUNT(*) FROM category WHERE id=0") shouldBe "1"
                f.scalar("SELECT COUNT(*) FROM sync_category_local_identity WHERE local_id=0") shouldBe "0"
                f.scalar("SELECT COUNT(*) FROM sync_event") shouldBe "0"
                f.scalar("SELECT COUNT(*) FROM sync_outbox") shouldBe "0"
                f.scalar("SELECT COUNT(*) FROM sync_category_reference_boundary") shouldBe "0"
            }
        }

    private fun SyncSqliteFixture.references(): CategoryReferencePersistence = when (stack) {
        Stack.MANGA -> MangaCategoryReferenceRepository(requireNotNull(mangaHandler))
        Stack.ANIME -> AnimeCategoryReferenceRepository(requireNotNull(animeHandler))
    }

    private suspend fun SyncSqliteFixture.assign(title: Long, ids: List<Long>, current: () -> Boolean) {
        when (stack) {
            Stack.MANGA -> MangaRepositoryImpl(requireNotNull(mangaHandler)).setMangaCategories(title, ids, current)
            Stack.ANIME -> AnimeRepositoryImpl(requireNotNull(animeHandler)).setAnimeCategories(title, ids, current)
        }
    }

    private suspend fun SyncSqliteFixture.assignmentState(): List<List<List<String?>>> = listOf(
        rows("SELECT ${titleTable}_id,category_id FROM $membershipTable ORDER BY category_id", 2),
        rows("SELECT * FROM sync_incorporation_clock", 2),
        rows("SELECT * FROM sync_category_local_identity ORDER BY local_id", 2),
        rows("SELECT * FROM sync_category_reference_boundary ORDER BY id", 4),
        rows("SELECT operation_id,original_hash FROM sync_event ORDER BY operation_id", 2),
        rows("SELECT operation_id,original_hash FROM sync_outbox ORDER BY operation_id", 2),
    )
}
