package aniyomi.data.sync.causal

import aniyomi.domain.sync.causal.Stack
import io.kotest.matchers.shouldBe
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource
import tachiyomi.data.category.anime.AnimeCategoryRepositoryImpl
import tachiyomi.data.category.manga.MangaCategoryRepositoryImpl

class CategoryReferenceLegacyTest {
    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `legacy delete preview rejects reused rows and later members inside SQL`(stack: Stack) = runBlocking<Unit> {
        for (reused in listOf(false, true)) {
            SyncSqliteFixture(stack).use { f ->
                f.seedCategory(10, "Personal", flags = 19, hidden = true)
                val manga = f.mangaHandler?.let(::MangaCategoryRepositoryImpl)
                val anime = f.animeHandler?.let(::AnimeCategoryRepositoryImpl)
                val preview = requireNotNull(
                    manga?.previewCategoryDeletion(10) ?: anime?.previewCategoryDeletion(10),
                )
                if (reused) {
                    f.execute("DELETE FROM category WHERE id=10")
                    f.seedCategory(10, "Personal", flags = 19, hidden = true)
                } else {
                    val title = f.seed().first
                    f.execute("INSERT INTO ${f.membershipTable}(${f.titleTable}_id,category_id) VALUES($title,10)")
                }
                val journal = f.rows("SELECT * FROM sync_category_reference_boundary ORDER BY id", 4)
                runCatching {
                    if (manga != null) {
                        manga.deleteUnboundCategory(preview) { true }
                    } else {
                        requireNotNull(anime).deleteUnboundCategory(preview) { true }
                    }
                }.isFailure shouldBe true
                f.scalar("SELECT COUNT(*) FROM category WHERE id=10") shouldBe "1"
                f.rows("SELECT * FROM sync_category_reference_boundary ORDER BY id", 4) shouldBe journal
                f.scalar("SELECT COUNT(*) FROM sync_outbox") shouldBe "0"
            }
        }
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `legacy exact preview deletes and journals without touching counterpart or shared operations`(stack: Stack) =
        runBlocking<Unit> {
            SyncSqliteFixture(stack).use { f ->
                f.seedCategory(10, "Personal", flags = 19, hidden = true)
                f.seedCategory(11, "Keep", order = 7, flags = 91)
                val manga = f.mangaHandler?.let(::MangaCategoryRepositoryImpl)
                val anime = f.animeHandler?.let(::AnimeCategoryRepositoryImpl)
                val preview = requireNotNull(
                    manga?.previewCategoryDeletion(10) ?: anime?.previewCategoryDeletion(10),
                )
                if (manga != null) {
                    manga.deleteUnboundCategory(preview) { true }
                } else {
                    requireNotNull(anime).deleteUnboundCategory(preview) { true }
                }
                f.scalar("SELECT COUNT(*) FROM category WHERE id=10") shouldBe "0"
                f.scalar("SELECT flags || ':' || sort FROM category WHERE id=11") shouldBe "91:0"
                f.scalar("SELECT previous_identity FROM sync_category_reference_boundary WHERE local_id=10")
                    .shouldBe(preview.localIdentity)
                f.scalar("SELECT COUNT(*) FROM sync_outbox") shouldBe "0"
                f.scalar("SELECT COUNT(*) FROM sync_event") shouldBe "0"
            }
        }
}
