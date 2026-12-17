package aniyomi.data.sync.causal

import aniyomi.domain.sync.causal.Stack
import app.cash.sqldelight.Query
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource
import tachiyomi.data.category.anime.AnimeCategoryRepositoryImpl
import tachiyomi.data.category.manga.MangaCategoryRepositoryImpl
import tachiyomi.domain.category.model.Category
import tachiyomi.domain.category.model.CategoryUpdate
import java.util.concurrent.atomic.AtomicInteger

class CategoryReferenceDtoTest {
    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `category rows carry the lifetime from the same read and system zero has no personal proof`(stack: Stack) =
        runBlocking<Unit> {
            SyncSqliteFixture(stack).use { f ->
                f.seedCategory(42, "Visible", order = 3, flags = 17, hidden = true)
                val row = requireNotNull(f.category(42))
                row.referenceIdentity shouldBe f.scalar(
                    "SELECT identity FROM sync_category_local_identity WHERE local_id=42",
                )
                row.copy(referenceIdentity = null) shouldBe Category(42, "Visible", 3, 17, true)
                f.categories().single { it.id == 42L } shouldBe row
                requireNotNull(f.category(0)).referenceIdentity shouldBe null
            }
        }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `identical row reuse changes category equality and notifies the identity-aware list`(stack: Stack) =
        runBlocking<Unit> {
            SyncSqliteFixture(stack).use { f ->
                f.seedCategory(42, "Identical")
                val before = requireNotNull(f.category(42))
                val changes = AtomicInteger()
                val listener = Query.Listener { changes.incrementAndGet() }
                if (stack == Stack.MANGA) {
                    requireNotNull(f.mangaHandler).await(inTransaction = true) {
                        syncCategoryReferencesQueries.categoriesWithReference().addListener(listener)
                        categoryQueries.delete(42)
                        f.driver.execute(
                            null,
                            "INSERT INTO category(id,name,sort,flags,hidden) VALUES(42,'Identical',0,0,0)",
                            0,
                        ).value
                    }
                } else {
                    requireNotNull(f.animeHandler).await(inTransaction = true) {
                        syncCategoryReferencesQueries.categoriesWithReference().addListener(listener)
                        categoryQueries.delete(42)
                        f.driver.execute(
                            null,
                            "INSERT INTO category(id,name,sort,flags,hidden) VALUES(42,'Identical',0,0,0)",
                            0,
                        ).value
                    }
                }
                val after = requireNotNull(f.category(42))
                after.referenceIdentity shouldNotBe before.referenceIdentity
                after shouldNotBe before
                after.copy(referenceIdentity = null) shouldBe before.copy(referenceIdentity = null)
                (changes.get() > 0) shouldBe true
            }
        }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `binding changes invalidate displayed identities but rename and membership keep the same category`(
        stack: Stack,
    ) =
        runBlocking<Unit> {
            SyncSqliteFixture(stack).use { f ->
                f.seedCategory(42, "Original")
                val before = requireNotNull(f.category(42))
                if (stack == Stack.MANGA) {
                    MangaCategoryRepositoryImpl(requireNotNull(f.mangaHandler)).updatePartialMangaCategory(
                        CategoryUpdate(42, name = "Renamed"),
                    )
                } else {
                    AnimeCategoryRepositoryImpl(requireNotNull(f.animeHandler)).updatePartialAnimeCategory(
                        CategoryUpdate(42, name = "Renamed"),
                    )
                }
                val (title, _) = f.seed()
                val foreignKey = if (stack == Stack.MANGA) "manga_id" else "anime_id"
                f.execute("INSERT INTO ${f.membershipTable}($foreignKey,category_id) VALUES($title,42)")
                requireNotNull(f.category(42)).referenceIdentity shouldBe before.referenceIdentity
                f.repository().bindCategory("explicit-binding", 42)
                requireNotNull(f.category(42)).referenceIdentity shouldNotBe before.referenceIdentity
            }
        }

    private suspend fun SyncSqliteFixture.category(id: Long): Category? = when (stack) {
        Stack.MANGA -> MangaCategoryRepositoryImpl(requireNotNull(mangaHandler)).getMangaCategory(id)
        Stack.ANIME -> AnimeCategoryRepositoryImpl(requireNotNull(animeHandler)).getAnimeCategory(id)
    }

    private suspend fun SyncSqliteFixture.categories(): List<Category> = when (stack) {
        Stack.MANGA -> MangaCategoryRepositoryImpl(requireNotNull(mangaHandler)).getAllMangaCategories()
        Stack.ANIME -> AnimeCategoryRepositoryImpl(requireNotNull(animeHandler)).getAllAnimeCategories()
    }
}
