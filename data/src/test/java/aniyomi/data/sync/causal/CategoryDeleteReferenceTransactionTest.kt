package aniyomi.data.sync.causal

import aniyomi.domain.sync.causal.ContentSessions
import aniyomi.domain.sync.causal.ContentSyncProvider
import aniyomi.domain.sync.causal.ContentSyncTarget
import aniyomi.domain.sync.causal.CreateCategory
import aniyomi.domain.sync.causal.OrganizationSessions
import aniyomi.domain.sync.causal.PersistencePoint
import aniyomi.domain.sync.causal.Stack
import io.kotest.matchers.shouldBe
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource
import tachiyomi.core.common.preference.InMemoryPreferenceStore.InMemoryPreference
import tachiyomi.core.common.preference.PreferenceStore
import tachiyomi.data.category.manga.MangaCategoryRepositoryImpl
import tachiyomi.domain.category.manga.interactor.DeleteMangaCategory
import tachiyomi.domain.download.service.DownloadPreferences
import tachiyomi.domain.library.service.LibraryPreferences

class CategoryDeleteReferenceTransactionTest {
    @AfterEach
    fun resetProvider() {
        ContentSessions.provider = null
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `reference introduced after event insert rolls back scoped deletion archive membership and outbox`(
        stack: Stack,
    ) = runBlocking<Unit> {
        SyncSqliteFixture(stack).use { f ->
            var armed = false
            var referenced = false
            val repository = f.repository(failpoint = { point ->
                if (armed && point == PersistencePoint.EVENT) referenced = true
            })
            repository.author(CreateCategory("category", "Original"))
            val local = requireNotNull(repository.categoryBindings().getValue("category"))
            val title = f.seed().first
            f.execute("INSERT INTO ${f.membershipTable}(${f.titleTable}_id,category_id) VALUES($title,$local)")
            f.execute("UPDATE category SET flags=57,hidden=1 WHERE id=$local")
            ContentSessions.provider = object : ContentSyncProvider {
                override suspend fun target(stack: Stack, editionId: Long, itemId: Long): ContentSyncTarget? = null
                override suspend fun organizationTarget(stack: Stack) = repository
            }
            val decision = OrganizationSessions.open(stack, false)
            val beforeScopes = f.rows("SELECT * FROM sync_scope ORDER BY collection_id,data_epoch,device_id", 4)
            armed = true
            val result = runCatching { decision.delete(local) { !referenced } }
            result.isFailure shouldBe true
            referenced shouldBe true
            f.scalar("SELECT name || ':' || flags || ':' || hidden FROM category WHERE id=$local")
                .shouldBe("Original:57:1")
            f.scalar("SELECT COUNT(*) FROM ${f.membershipTable} WHERE category_id=$local") shouldBe "1"
            f.scalar("SELECT COUNT(*) FROM sync_category_archive") shouldBe "0"
            f.scalar("SELECT COUNT(*) FROM sync_category_member_archive") shouldBe "0"
            f.scalar("SELECT COUNT(*) FROM sync_event") shouldBe "1"
            f.rows("SELECT * FROM sync_scope ORDER BY collection_id,data_epoch,device_id", 4) shouldBe beforeScopes
            repository.outbox().size shouldBe 1
        }
    }

    @Test
    fun `legacy manga delete preserves references for review and preserves anime and remaining rows`() =
        runBlocking<Unit> {
            SyncSqliteFixture(Stack.MANGA).use { f ->
                ContentSessions.provider = null
                f.seedCategory(42, "Removed")
                f.seedCategory(99, "Keep", order = 1, flags = 91, hidden = true)
                val preferences = PublicPreferences()
                val library = preferences.library
                val downloads = preferences.downloads
                library.defaultMangaCategory().set(42)
                library.defaultAnimeCategory().set(42)
                val mangaSets = listOf(
                    library.mangaUpdateCategories(),
                    library.mangaUpdateCategoriesExclude(),
                    downloads.removeExcludeCategories(),
                    downloads.downloadNewChapterCategories(),
                    downloads.downloadNewChapterCategoriesExclude(),
                )
                val animeSets = listOf(
                    library.animeUpdateCategories(),
                    library.animeUpdateCategoriesExclude(),
                    downloads.removeExcludeAnimeCategories(),
                    downloads.downloadNewEpisodeCategories(),
                    downloads.downloadNewEpisodeCategoriesExclude(),
                )
                (mangaSets + animeSets).forEach { it.set(setOf("42", "99")) }
                val context = OrganizationSessions.open(Stack.MANGA, false)
                var scopedPolicyCalls = 0
                val consumed = context.delete(42) {
                    scopedPolicyCalls++
                    false
                }
                consumed shouldBe false
                scopedPolicyCalls shouldBe 0
                val deleteCategory = DeleteMangaCategory(
                    MangaCategoryRepositoryImpl(requireNotNull(f.mangaHandler)),
                    library,
                    downloads,
                    requireUnbound = true,
                )
                deleteCategory.await(deleteCategory.preview(42)) { context.permitsLegacyWrites }
                    .shouldBe(DeleteMangaCategory.Result.LocalReferencesPending)
                mangaSets.forEach { it.get() shouldBe setOf("42", "99") }
                animeSets.forEach { it.get() shouldBe setOf("42", "99") }
                library.defaultMangaCategory().get() shouldBe 42
                library.defaultAnimeCategory().get() shouldBe 42
                f.scalar("SELECT COUNT(*) FROM category WHERE id=42") shouldBe "0"
                f.scalar("SELECT flags || ':' || hidden || ':' || sort FROM category WHERE id=99")
                    .shouldBe("91:1:0")
                f.scalar("SELECT COUNT(*) FROM sync_event") shouldBe "0"
                f.scalar("SELECT COUNT(*) FROM sync_outbox") shouldBe "0"
            }
        }

    private class PublicPreferences {
        private val integers = mutableMapOf<String, InMemoryPreference<Int>>()
        private val sets = mutableMapOf<String, InMemoryPreference<Set<String>>>()
        private val store = mockk<PreferenceStore>()

        init {
            every { store.getInt(any(), any()) } answers {
                integers.getOrPut(firstArg()) { InMemoryPreference(firstArg(), null, secondArg()) }
            }
            every { store.getStringSet(any(), any()) } answers {
                sets.getOrPut(firstArg()) { InMemoryPreference(firstArg(), null, secondArg()) }
            }
        }

        val library = LibraryPreferences(store)
        val downloads = DownloadPreferences(store)
    }
}
