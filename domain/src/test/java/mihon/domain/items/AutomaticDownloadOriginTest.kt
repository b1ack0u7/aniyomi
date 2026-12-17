package mihon.domain.items

import aniyomi.domain.sync.causal.CategoryReferenceSafety
import aniyomi.domain.sync.causal.ContentSessions
import aniyomi.domain.sync.causal.ContentSyncProvider
import aniyomi.domain.sync.causal.Stack
import io.kotest.matchers.shouldBe
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.test.runTest
import mihon.domain.items.chapter.interactor.FilterChaptersForDownload
import mihon.domain.items.episode.interactor.FilterEpisodesForDownload
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import tachiyomi.domain.category.anime.interactor.GetAnimeCategories
import tachiyomi.domain.category.manga.interactor.GetMangaCategories
import tachiyomi.domain.download.service.DownloadPreferences
import tachiyomi.domain.entries.anime.model.Anime
import tachiyomi.domain.entries.manga.model.Manga
import tachiyomi.domain.items.chapter.interactor.GetChaptersByMangaId
import tachiyomi.domain.items.chapter.model.Chapter
import tachiyomi.domain.items.episode.interactor.GetEpisodesByAnimeId
import tachiyomi.domain.items.episode.model.Episode

class AutomaticDownloadOriginTest {
    private val preferences = mockk<DownloadPreferences>(relaxed = true)
    private val mangaCategories = mockk<GetMangaCategories>()
    private val animeCategories = mockk<GetAnimeCategories>()
    private val chapters = mockk<GetChaptersByMangaId>()
    private val episodes = mockk<GetEpisodesByAnimeId>()
    private val mangaFilter = FilterChaptersForDownload(chapters, preferences, mangaCategories)
    private val animeFilter = FilterEpisodesForDownload(episodes, preferences, animeCategories)
    private val manga = Manga.create().copy(id = 1, favorite = true)
    private val anime = Anime.create().copy(id = 1, favorite = true)
    private val chapter = Chapter.create().copy(id = 2, mangaId = 1)
    private val episode = Episode.create().copy(id = 2, animeId = 1)

    init {
        Stack.entries.forEach { CategoryReferenceSafety.setAllowed(it, true) }
        every { preferences.downloadNewChapterCategories().get() } returns emptySet()
        every { preferences.downloadNewChapterCategoriesExclude().get() } returns emptySet()
        every { preferences.downloadNewEpisodeCategories().get() } returns emptySet()
        every { preferences.downloadNewEpisodeCategoriesExclude().get() } returns emptySet()
        coEvery { chapters.isLegacyCatalogProtected(1) } returns false
        coEvery { episodes.isLegacyCatalogProtected(1) } returns false
    }

    @AfterEach
    fun resetProvider() {
        ContentSessions.provider = null
        Stack.entries.forEach { CategoryReferenceSafety.setAllowed(it, false) }
    }

    @Test
    fun `manga projected favorite and categories cannot trigger download planning`() = runTest {
        ContentSessions.provider = ContentSyncProvider { _, _, _ -> null }
        mangaFilter.await(manga, listOf(chapter)) shouldBe emptyList()
        coVerify(exactly = 0) { mangaCategories.await(any()) }
        coVerify(exactly = 0) { chapters.await(any()) }
    }

    @Test
    fun `anime projected favorite and categories cannot trigger download planning`() = runTest {
        ContentSessions.provider = ContentSyncProvider { _, _, _ -> null }
        animeFilter.await(anime, listOf(episode)) shouldBe emptyList()
        coVerify(exactly = 0) { animeCategories.await(any()) }
        coVerify(exactly = 0) { episodes.await(any()) }
    }

    @Test
    fun `legacy public manga still downloads newly discovered chapters`() = runTest {
        every { preferences.downloadNewChapters().get() } returns true
        every { preferences.downloadNewUnreadChaptersOnly().get() } returns false
        coEvery { mangaCategories.await(1) } returns emptyList()
        mangaFilter.await(manga, listOf(chapter)) shouldBe listOf(chapter)
    }

    @Test
    fun `legacy public anime still downloads newly discovered episodes`() = runTest {
        every { preferences.downloadNewEpisodes().get() } returns true
        every { preferences.downloadNewUnseenEpisodesOnly().get() } returns false
        coEvery { animeCategories.await(1) } returns emptyList()
        animeFilter.await(anime, listOf(episode)) shouldBe listOf(episode)
    }

    @Test
    fun `durable title protection blocks automatic downloads after reopening without a provider`() = runTest {
        every { preferences.downloadNewChapters().get() } returns true
        every { preferences.downloadNewEpisodes().get() } returns true
        every { preferences.downloadNewUnreadChaptersOnly().get() } returns false
        every { preferences.downloadNewUnseenEpisodesOnly().get() } returns false
        coEvery { mangaCategories.await(1) } returns emptyList()
        coEvery { animeCategories.await(1) } returns emptyList()
        coEvery { chapters.isLegacyCatalogProtected(1) } returns true
        coEvery { episodes.isLegacyCatalogProtected(1) } returns true

        mangaFilter.await(manga, listOf(chapter)) shouldBe emptyList()
        animeFilter.await(anime, listOf(episode)) shouldBe emptyList()
    }

    @Test
    fun `manga provider installation during category lookup discards planned effects`() = runTest {
        every { preferences.downloadNewChapters().get() } returns true
        every { preferences.downloadNewUnreadChaptersOnly().get() } returns false
        coEvery { mangaCategories.await(1) } answers {
            ContentSessions.provider = ContentSyncProvider { _, _, _ -> null }
            emptyList()
        }
        mangaFilter.await(manga, listOf(chapter)) shouldBe emptyList()
    }

    @Test
    fun `anime provider installation during category lookup discards planned effects`() = runTest {
        every { preferences.downloadNewEpisodes().get() } returns true
        every { preferences.downloadNewUnseenEpisodesOnly().get() } returns false
        coEvery { animeCategories.await(1) } answers {
            ContentSessions.provider = ContentSyncProvider { _, _, _ -> null }
            emptyList()
        }
        animeFilter.await(anime, listOf(episode)) shouldBe emptyList()
    }
}
