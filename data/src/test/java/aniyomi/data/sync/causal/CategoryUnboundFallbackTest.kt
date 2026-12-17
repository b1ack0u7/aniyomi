package aniyomi.data.sync.causal

import aniyomi.domain.sync.causal.ContentSessions
import aniyomi.domain.sync.causal.CreateCategory
import aniyomi.domain.sync.causal.OrganizationSessions
import aniyomi.domain.sync.causal.Stack
import aniyomi.domain.sync.causal.SyncScope
import io.kotest.matchers.shouldBe
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.Arguments
import org.junit.jupiter.params.provider.EnumSource
import org.junit.jupiter.params.provider.MethodSource
import tachiyomi.data.category.anime.AnimeCategoryRepositoryImpl
import tachiyomi.data.category.manga.MangaCategoryRepositoryImpl
import tachiyomi.domain.category.anime.interactor.DeleteAnimeCategory
import tachiyomi.domain.category.anime.interactor.HideAnimeCategory
import tachiyomi.domain.category.anime.interactor.RenameAnimeCategory
import tachiyomi.domain.category.anime.interactor.ReorderAnimeCategory
import tachiyomi.domain.category.manga.interactor.DeleteMangaCategory
import tachiyomi.domain.category.manga.interactor.HideMangaCategory
import tachiyomi.domain.category.manga.interactor.RenameMangaCategory
import tachiyomi.domain.category.manga.interactor.ReorderMangaCategory
import tachiyomi.domain.download.service.DownloadPreferences
import tachiyomi.domain.library.service.LibraryPreferences
import java.util.stream.Stream

class CategoryUnboundFallbackTest {
    enum class Action { RENAME, DELETE, REORDER, HIDE }

    @AfterEach
    fun resetProvider() {
        ContentSessions.provider = null
    }

    @ParameterizedTest
    @MethodSource("boundCases")
    fun `new legacy context never mutates category bound by a retired provider`(stack: Stack, action: Action) =
        runBlocking<Unit> {
            SyncSqliteFixture(stack).use { f ->
                val old = f.repository(SyncScope("old-collection", "old-epoch", "retired-device"))
                old.author(CreateCategory("old-category", "Bound"))
                val local = requireNotNull(old.categoryBindings().getValue("old-category"))
                f.seedCategory(20, "Local", order = 1, flags = 91)
                ContentSessions.provider = null
                val newContext = OrganizationSessions.open(stack, false)
                newContext.permitsLegacyWrites shouldBe true
                val before = f.rows("SELECT id,name,sort,flags,hidden FROM category ORDER BY id", 5)
                f.action(action, local, 20) { newContext.permitsLegacyWrites }
                f.rows("SELECT id,name,sort,flags,hidden FROM category ORDER BY id", 5) shouldBe before
                old.outbox().size shouldBe 1
            }
        }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `unbound public category fallback retains working presentation and organization without shared sync metadata`(
        stack: Stack,
    ) = runBlocking<Unit> {
        SyncSqliteFixture(stack).use { f ->
            ContentSessions.provider = null
            f.seedCategory(10, "First", flags = 17)
            f.seedCategory(20, "Second", order = 1, flags = 29, hidden = true)
            f.action(Action.RENAME, 10, 20) { true }
            f.scalar("SELECT name FROM category WHERE id=10") shouldBe "Renamed"
            f.action(Action.HIDE, 10, 20) { true }
            f.scalar("SELECT flags || ':' || hidden FROM category WHERE id=10") shouldBe "17:1"
            f.action(Action.REORDER, 10, 20) { true }
            f.scalar("SELECT sort FROM category WHERE id=20") shouldBe "0"
            f.scalar("SELECT sort FROM category WHERE id=10") shouldBe "1"
            f.action(Action.DELETE, 10, 20) { true }
            f.scalar("SELECT COUNT(*) FROM category WHERE id>0") shouldBe "1"
            f.scalar("SELECT COUNT(*) FROM sync_category_local_identity") shouldBe "1"
            f.scalar("SELECT COUNT(*) FROM sync_category_reference_boundary WHERE local_id=10") shouldBe "1"
            f.scalar("SELECT flags || ':' || hidden || ':' || sort FROM category WHERE id=20") shouldBe "29:1:0"
            listOf("sync_scope", "sync_event", "sync_outbox", "sync_category_binding").forEach {
                f.scalar("SELECT COUNT(*) FROM $it") shouldBe "0"
            }
        }
    }

    private suspend fun SyncSqliteFixture.action(
        action: Action,
        selected: Long,
        reordered: Long,
        isCurrent: () -> Boolean,
    ) {
        val library = mockk<LibraryPreferences>(relaxed = true)
        val downloads = mockk<DownloadPreferences>(relaxed = true)
        every { library.defaultMangaCategory().get() } returns -1
        every { library.defaultAnimeCategory().get() } returns -1
        every { library.mangaUpdateCategories().get() } returns emptySet()
        every { library.mangaUpdateCategoriesExclude().get() } returns emptySet()
        every { library.animeUpdateCategories().get() } returns emptySet()
        every { library.animeUpdateCategoriesExclude().get() } returns emptySet()
        every { downloads.removeExcludeCategories().get() } returns emptySet()
        every { downloads.removeExcludeAnimeCategories().get() } returns emptySet()
        every { downloads.downloadNewChapterCategories().get() } returns emptySet()
        every { downloads.downloadNewChapterCategoriesExclude().get() } returns emptySet()
        every { downloads.downloadNewEpisodeCategories().get() } returns emptySet()
        every { downloads.downloadNewEpisodeCategoriesExclude().get() } returns emptySet()
        if (stack == Stack.MANGA) {
            val repository = MangaCategoryRepositoryImpl(requireNotNull(mangaHandler))
            val category = requireNotNull(repository.getMangaCategory(selected))
            when (action) {
                Action.RENAME -> RenameMangaCategory(repository, requireUnbound = true)
                    .await(category, "Renamed", isCurrent)
                Action.DELETE -> DeleteMangaCategory(repository, library, downloads, requireUnbound = true).let {
                    it.await(it.preview(selected), isCurrent)
                }
                Action.REORDER -> ReorderMangaCategory(repository, requireUnbound = true)
                    .await(requireNotNull(repository.getMangaCategory(reordered)), 0, isCurrent)
                Action.HIDE -> HideMangaCategory(repository, requireUnbound = true).await(category, isCurrent)
            }
        } else {
            val repository = AnimeCategoryRepositoryImpl(requireNotNull(animeHandler))
            val category = requireNotNull(repository.getAnimeCategory(selected))
            when (action) {
                Action.RENAME -> RenameAnimeCategory(repository, requireUnbound = true)
                    .await(category, "Renamed", isCurrent)
                Action.DELETE -> DeleteAnimeCategory(repository, library, downloads, requireUnbound = true).let {
                    it.await(it.preview(selected), isCurrent)
                }
                Action.REORDER -> ReorderAnimeCategory(repository, requireUnbound = true)
                    .await(requireNotNull(repository.getAnimeCategory(reordered)), 0, isCurrent)
                Action.HIDE -> HideAnimeCategory(repository, requireUnbound = true).await(category, isCurrent)
            }
        }
    }

    companion object {
        @JvmStatic
        fun boundCases(): Stream<Arguments> = Stack.entries.flatMap { stack ->
            Action.entries.map { action -> Arguments.of(stack, action) }
        }.stream()
    }
}
