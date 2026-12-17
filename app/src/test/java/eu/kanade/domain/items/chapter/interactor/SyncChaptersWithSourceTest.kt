package eu.kanade.domain.items.chapter.interactor

import aniyomi.domain.sync.causal.ContentSessions
import aniyomi.domain.sync.causal.ContentSyncProvider
import eu.kanade.domain.entries.manga.interactor.GetExcludedScanlators
import eu.kanade.domain.entries.manga.interactor.UpdateManga
import eu.kanade.tachiyomi.data.download.manga.MangaDownloadProvider
import eu.kanade.tachiyomi.source.MangaSource
import eu.kanade.tachiyomi.source.model.SChapter
import io.kotest.matchers.shouldBe
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.coVerifyOrder
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import tachiyomi.domain.entries.manga.model.Manga
import tachiyomi.domain.items.chapter.interactor.GetChaptersByMangaId
import tachiyomi.domain.items.chapter.interactor.ShouldUpdateDbChapter
import tachiyomi.domain.items.chapter.model.Chapter
import tachiyomi.domain.items.chapter.repository.ChapterRepository
import tachiyomi.domain.library.service.LibraryPreferences

class SyncChaptersWithSourceTest {

    @AfterEach
    fun resetProvider() {
        ContentSessions.provider = null
    }

    @Test
    fun `source changes persist before updating the fetch interval`() = runTest {
        val fixture = Fixture()

        val added = fixture.sync.await(listOf(fixture.remote), fixture.entry, fixture.source)

        added.single().id shouldBe 10L
        coVerifyOrder {
            fixture.repository.syncChapters(any(), any(), listOf(5L))
            fixture.updateEntry.awaitUpdateFetchIntervalAndLastUpdate(fixture.entry, any(), any())
        }
    }

    @Test
    fun `persistence failures propagate without advancing the fetch interval`() = runTest {
        val fixture = Fixture()
        val failure = IllegalStateException("write failed")
        coEvery { fixture.repository.syncChapters(any(), any(), any()) } throws failure

        val result = runCatching { fixture.sync.await(listOf(fixture.remote), fixture.entry, fixture.source) }

        result.exceptionOrNull() shouldBe failure
        coVerify(exactly = 0) { fixture.updateEntry.awaitUpdateFetchIntervalAndLastUpdate(any(), any(), any()) }
    }

    @Test
    fun `persistence cancellation propagates without advancing the fetch interval`() = runTest {
        val fixture = Fixture()
        val cancellation = CancellationException("cancelled during write")
        coEvery { fixture.repository.syncChapters(any(), any(), any()) } throws cancellation

        val result = runCatching { fixture.sync.await(listOf(fixture.remote), fixture.entry, fixture.source) }

        result.exceptionOrNull() shouldBe cancellation
        coVerify(exactly = 0) { fixture.updateEntry.awaitUpdateFetchIntervalAndLastUpdate(any(), any(), any()) }
    }

    @Test
    fun `installed integration permits local catalog retirement without resolving sync targets`() = runTest {
        val fixture = Fixture()
        ContentSessions.provider = ContentSyncProvider { _, _, _ -> error("Catalog must remain local") }

        fixture.sync.await(listOf(fixture.remote), fixture.entry, fixture.source).single().id shouldBe 10L

        coVerify(exactly = 1) { fixture.repository.syncChapters(any(), any(), listOf(5L)) }
        coVerify(exactly = 1) { fixture.updateEntry.awaitUpdateFetchIntervalAndLastUpdate(any(), any(), any()) }
    }

    @Test
    fun `provider transition during catalog lookup cannot publish a legacy source decision`() = runTest {
        val fixture = Fixture()
        coEvery { fixture.getItems.await(1) } answers {
            ContentSessions.provider = ContentSyncProvider { _, _, _ -> null }
            emptyList()
        }

        runCatching { fixture.sync.await(listOf(fixture.remote), fixture.entry, fixture.source) }
            .isFailure shouldBe true

        coVerify(exactly = 0) { fixture.repository.syncChapters(any(), any(), any()) }
    }

    @Test
    fun `new source identity does not inherit projected completion under an integration`() = runTest {
        val fixture = Fixture()
        val existing = Chapter.create().copy(
            id = 5,
            mangaId = 1,
            url = "/old",
            name = "Chapter 2",
            chapterNumber = 2.0,
            read = true,
            bookmark = true,
        )
        coEvery { fixture.getItems.await(1) } returns listOf(existing)
        coEvery { fixture.shouldUpdate.await(any(), any()) } returns false
        every { fixture.preferences.markDuplicateReadChapterAsRead().get() } returns
            setOf(LibraryPreferences.MARK_DUPLICATE_CHAPTER_READ_NEW)
        val oldSource = SChapter.create().apply {
            url = "/old"
            name = "Chapter 2"
            chapter_number = 2f
        }
        ContentSessions.provider = ContentSyncProvider { _, _, _ -> null }

        val result = fixture.sync.await(listOf(fixture.remote, oldSource), fixture.entry, fixture.source)

        result.single().read shouldBe false
        result.single().bookmark shouldBe false
        coVerify(exactly = 1) { fixture.repository.syncChapters(any(), emptyList(), emptyList()) }
    }

    @Test
    fun `catalog metadata update cannot resend stale personal manga fields`() = runTest {
        val fixture = Fixture()
        coEvery { fixture.shouldUpdate.await(any(), any()) } returns true
        val metadata = SChapter.create().apply {
            url = "/old"
            name = "Chapter 1"
        }

        fixture.sync.await(listOf(metadata), fixture.entry, fixture.source)

        coVerify(exactly = 1) {
            fixture.repository.syncChapters(
                emptyList(),
                match {
                    it.single().let { update ->
                        update.mangaId == null &&
                            update.url == null &&
                            update.read == null &&
                            update.bookmark == null &&
                            update.lastPageRead == null &&
                            update.version == null
                    }
                },
                emptyList(),
            )
        }
    }

    @Test
    fun `retired item with a matching number cannot transfer personal state to another URL under sync`() = runTest {
        val fixture = Fixture()
        val previous = Chapter.create().copy(
            id = 5,
            mangaId = 1,
            url = "/old",
            name = "Chapter 2",
            chapterNumber = 2.0,
            read = true,
            bookmark = true,
        )
        coEvery { fixture.getItems.await(1) } returns listOf(previous)
        ContentSessions.provider = ContentSyncProvider { _, _, _ -> error("Catalog must remain local") }

        val added = fixture.sync.await(listOf(fixture.remote), fixture.entry, fixture.source).single()

        added.read shouldBe false
        added.bookmark shouldBe false
        coVerify(exactly = 1) { fixture.repository.syncChapters(any(), emptyList(), listOf(5L)) }
    }

    @Test
    fun `initial hydration of an uninitialized synced favorite writes zero fetch dates`() = runTest {
        val fixture = Fixture()
        val stub = fixture.entry.copy(favorite = true, initialized = false, dateAdded = 0L, lastUpdate = 0L)

        val added = fixture.sync.await(listOf(fixture.remote), stub, fixture.source)

        added.single().dateFetch shouldBe 0L
        coVerify(exactly = 1) {
            fixture.repository.syncChapters(match { it.single().dateFetch == 0L }, any(), any())
        }
    }

    @Test
    fun `subsequent refresh after hydration assigns positive fetch dates`() = runTest {
        val fixture = Fixture()
        val hydrated = fixture.entry.copy(favorite = true, initialized = true, dateAdded = 0L, lastUpdate = 1000L)

        val added = fixture.sync.await(listOf(fixture.remote), hydrated, fixture.source)

        (added.single().dateFetch > 0L) shouldBe true
    }

    @Test
    fun `explicit initial hydration flag suppresses fetch dates even after details mark initialized`() = runTest {
        val fixture = Fixture()
        val justInitialized = fixture.entry.copy(favorite = true, initialized = true, dateAdded = 0L, lastUpdate = 0L)

        val added = fixture.sync.await(
            listOf(fixture.remote),
            justInitialized,
            fixture.source,
            initialHydration = true,
        )

        added.single().dateFetch shouldBe 0L
    }

    @Test
    fun `trailing slash removal on source preserves existing chapter row url and personal state`() = runTest {
        val fixture = Fixture()
        val existing = Chapter.create().copy(
            id = 5,
            mangaId = 1,
            url = "/manga/1/",
            name = "Chapter 1",
            chapterNumber = 1.0,
            read = true,
            bookmark = true,
        )
        coEvery { fixture.getItems.await(1) } returns listOf(existing)
        coEvery { fixture.shouldUpdate.await(any(), any()) } returns true
        ContentSessions.provider = ContentSyncProvider { _, _, _ -> error("Catalog must remain local") }
        val sourceWithoutSlash = SChapter.create().apply {
            url = "/manga/1"
            name = "Chapter 1 Updated"
            chapter_number = 1f
        }

        val added = fixture.sync.await(listOf(sourceWithoutSlash), fixture.entry, fixture.source)

        added shouldBe emptyList()
        coVerify(exactly = 1) {
            fixture.repository.syncChapters(
                emptyList(),
                match { updates ->
                    updates.single().let { update ->
                        update.id == 5L &&
                            update.url == null &&
                            update.read == null &&
                            update.bookmark == null &&
                            update.name == "Chapter 1 Updated"
                    }
                },
                emptyList(),
            )
        }
    }

    @Test
    fun `trailing slash addition on source preserves existing chapter row url and personal state`() = runTest {
        val fixture = Fixture()
        val existing = Chapter.create().copy(
            id = 5,
            mangaId = 1,
            url = "/manga/1",
            name = "Chapter 1",
            chapterNumber = 1.0,
            read = true,
            bookmark = true,
        )
        coEvery { fixture.getItems.await(1) } returns listOf(existing)
        coEvery { fixture.shouldUpdate.await(any(), any()) } returns false
        ContentSessions.provider = ContentSyncProvider { _, _, _ -> error("Catalog must remain local") }
        val sourceWithSlash = SChapter.create().apply {
            url = "/manga/1/"
            name = "Chapter 1"
            chapter_number = 1f
        }

        val added = fixture.sync.await(listOf(sourceWithSlash), fixture.entry, fixture.source)

        added shouldBe emptyList()
        coVerify(exactly = 0) { fixture.repository.syncChapters(any(), any(), any()) }
    }

    @Test
    fun `source emitting both trailing slash variants matches exact row without colliding on alternate`() = runTest {
        val fixture = Fixture()
        val existing = Chapter.create().copy(
            id = 5,
            mangaId = 1,
            url = "/manga/1/",
            name = "Chapter 1",
            chapterNumber = 1.0,
            read = true,
        )
        coEvery { fixture.getItems.await(1) } returns listOf(existing)
        coEvery { fixture.shouldUpdate.await(any(), any()) } returns false
        ContentSessions.provider = ContentSyncProvider { _, _, _ -> error("Catalog must remain local") }
        val variantWithoutSlash = SChapter.create().apply {
            url = "/manga/1"
            name = "Chapter 1 Alt"
            chapter_number = 1f
        }
        val variantWithSlash = SChapter.create().apply {
            url = "/manga/1/"
            name = "Chapter 1"
            chapter_number = 1f
        }

        val added = fixture.sync.await(listOf(variantWithoutSlash, variantWithSlash), fixture.entry, fixture.source)

        added.single().url shouldBe "/manga/1"
        coVerify(exactly = 1) {
            fixture.repository.syncChapters(
                match { it.single().url == "/manga/1" },
                emptyList(),
                emptyList(),
            )
        }
    }

    @Test
    fun `exact url match takes precedence when db already contains both trailing slash variants`() = runTest {
        val fixture = Fixture()
        val withoutSlash = Chapter.create().copy(
            id = 5,
            mangaId = 1,
            url = "/manga/1",
            name = "Chapter 1",
            chapterNumber = 1.0,
        )
        val withSlash = Chapter.create().copy(
            id = 6,
            mangaId = 1,
            url = "/manga/1/",
            name = "Chapter 1",
            chapterNumber = 1.0,
        )
        coEvery { fixture.getItems.await(1) } returns listOf(withoutSlash, withSlash)
        coEvery { fixture.shouldUpdate.await(any(), any()) } returns false
        val sourceWithoutSlash = SChapter.create().apply {
            url = "/manga/1"
            name = "Chapter 1"
            chapter_number = 1f
        }

        val added = fixture.sync.await(listOf(sourceWithoutSlash), fixture.entry, fixture.source)

        added shouldBe emptyList()
        coVerify(exactly = 1) {
            fixture.repository.syncChapters(emptyList(), emptyList(), listOf(6L))
        }
    }

    private class Fixture {
        val repository = mockk<ChapterRepository>()
        val updateEntry = mockk<UpdateManga>(relaxed = true)
        val entry = Manga.create().copy(id = 1, title = "Entry", source = 1)
        val source = mockk<MangaSource>()
        val remote = SChapter.create().apply {
            url = "/new"
            name = "Chapter 2"
            chapter_number = 2f
        }
        val getItems = mockk<GetChaptersByMangaId>()
        val preferences = mockk<LibraryPreferences>(relaxed = true)
        private val getExcludedScanlators = mockk<GetExcludedScanlators>()
        val shouldUpdate = mockk<ShouldUpdateDbChapter>()
        val sync = SyncChaptersWithSource(
            downloadManager = mockk(),
            downloadProvider = mockk<MangaDownloadProvider>(relaxed = true),
            chapterRepository = repository,
            shouldUpdateDbChapter = shouldUpdate,
            updateManga = updateEntry,
            getChaptersByMangaId = getItems,
            getExcludedScanlators = getExcludedScanlators,
            libraryPreferences = preferences,
        )

        init {
            every { source.id } returns 1
            coEvery { repository.isLegacyCatalogProtected(1) } returns false
            every { preferences.markDuplicateReadChapterAsRead().get() } returns emptySet()
            coEvery { getItems.await(1) } returns listOf(
                Chapter.create().copy(id = 5, mangaId = 1, url = "/old", name = "Chapter 1", chapterNumber = 1.0),
            )
            coEvery { repository.syncChapters(any(), any(), any()) } answers {
                firstArg<List<Chapter>>().map { it.copy(id = 10) }
            }
            coEvery { getExcludedScanlators.await(1) } returns emptySet()
        }
    }
}
