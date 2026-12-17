package eu.kanade.tachiyomi.ui.reader

import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.viewModelScope
import eu.kanade.domain.entries.manga.interactor.SetMangaViewerFlags
import eu.kanade.domain.entries.manga.model.readerOrientation
import eu.kanade.domain.entries.manga.model.readingMode
import eu.kanade.tachiyomi.ui.reader.setting.ReaderOrientation
import eu.kanade.tachiyomi.ui.reader.setting.ReaderPreferences
import eu.kanade.tachiyomi.ui.reader.setting.ReadingMode
import io.kotest.matchers.shouldBe
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import tachiyomi.core.common.preference.Preference
import tachiyomi.domain.download.service.DownloadPreferences
import tachiyomi.domain.entries.manga.interactor.GetManga
import tachiyomi.domain.entries.manga.model.Manga

class ReaderViewModelIncognitoPrefsTest {
    @BeforeEach
    fun prepare() {
        Dispatchers.setMain(StandardTestDispatcher())
    }

    @AfterEach
    fun cleanup() {
        Dispatchers.resetMain()
    }

    @Test
    fun `incognito reading mode, orientation, and crop borders stay in memory without persistence`() {
        val cropPagedPref = mockk<Preference<Boolean>>(relaxed = true) {
            every { get() } returns false
        }
        val cropWebtoonPref = mockk<Preference<Boolean>>(relaxed = true) {
            every { get() } returns false
        }
        val readerPreferences = mockk<ReaderPreferences> {
            every { defaultReadingMode() } returns mockk {
                every { get() } returns ReadingMode.RIGHT_TO_LEFT.flagValue
            }
            every { defaultOrientationType() } returns mockk {
                every { get() } returns ReaderOrientation.FREE.flagValue
            }
            every { cropBorders() } returns cropPagedPref
            every { cropBordersWebtoon() } returns cropWebtoonPref
        }
        val downloadPreferences = mockk<DownloadPreferences> {
            every { autoDownloadWhileReading() } returns mockk { every { get() } returns 0 }
        }
        val setMangaViewerFlags = mockk<SetMangaViewerFlags>(relaxed = true)
        val getManga = mockk<GetManga>(relaxed = true)
        val model = ReaderViewModel(
            savedState = SavedStateHandle(),
            sourceManager = mockk(relaxed = true),
            downloadManager = mockk(relaxed = true),
            downloadProvider = mockk(relaxed = true),
            imageSaver = mockk(relaxed = true),
            readerPreferences = readerPreferences,
            basePreferences = mockk(relaxed = true),
            downloadPreferences = downloadPreferences,
            trackPreferences = mockk(relaxed = true),
            trackChapter = mockk(relaxed = true),
            getManga = getManga,
            getChaptersByMangaId = mockk(relaxed = true),
            getNextChapters = mockk(relaxed = true),
            upsertHistory = mockk(relaxed = true),
            updateChapter = mockk(relaxed = true),
            setMangaViewerFlags = setMangaViewerFlags,
            getIncognitoState = mockk(relaxed = true),
            libraryPreferences = mockk(relaxed = true),
            sourceRequests = mockk(relaxed = true),
        )
        try {
            val manga = Manga.create().copy(id = 42L, source = 7L, viewerFlags = 0L)
            model.seedSessionForTest(manga, incognito = true)

            model.setMangaReadingMode(ReadingMode.LEFT_TO_RIGHT)
            model.state.value.manga?.readingMode shouldBe ReadingMode.LEFT_TO_RIGHT.flagValue.toLong()

            model.setMangaOrientationType(ReaderOrientation.LANDSCAPE)
            model.state.value.manga?.readingMode shouldBe ReadingMode.LEFT_TO_RIGHT.flagValue.toLong()
            model.state.value.manga?.readerOrientation shouldBe ReaderOrientation.LANDSCAPE.flagValue.toLong()

            model.toggleCropBorders() shouldBe true
            model.state.value.cropBordersPaged shouldBe true
            model.toggleCropBorders() shouldBe false
            model.state.value.cropBordersPaged shouldBe false

            model.setMangaReadingMode(ReadingMode.WEBTOON)
            model.toggleCropBorders() shouldBe true
            model.state.value.cropBordersWebtoon shouldBe true

            coVerify(exactly = 0) { setMangaViewerFlags.awaitSetReadingMode(any(), any()) }
            coVerify(exactly = 0) { setMangaViewerFlags.awaitSetOrientation(any(), any()) }
            coVerify(exactly = 0) { getManga.await(any()) }
            verify(exactly = 0) { cropPagedPref.set(any()) }
            verify(exactly = 0) { cropWebtoonPref.set(any()) }
        } finally {
            model.viewModelScope.cancel()
        }
    }

    @Test
    fun `public toggleCropBorders still persists to reader preferences`() {
        var cropPaged = false
        val cropPagedPref = mockk<Preference<Boolean>>(relaxed = true) {
            every { get() } answers { cropPaged }
            every { set(any()) } answers { cropPaged = firstArg() }
        }
        val readerPreferences = mockk<ReaderPreferences> {
            every { defaultReadingMode() } returns mockk {
                every { get() } returns ReadingMode.RIGHT_TO_LEFT.flagValue
            }
            every { cropBorders() } returns cropPagedPref
        }
        val downloadPreferences = mockk<DownloadPreferences> {
            every { autoDownloadWhileReading() } returns mockk { every { get() } returns 0 }
        }
        val model = ReaderViewModel(
            savedState = SavedStateHandle(),
            sourceManager = mockk(relaxed = true),
            downloadManager = mockk(relaxed = true),
            downloadProvider = mockk(relaxed = true),
            imageSaver = mockk(relaxed = true),
            readerPreferences = readerPreferences,
            basePreferences = mockk(relaxed = true),
            downloadPreferences = downloadPreferences,
            trackPreferences = mockk(relaxed = true),
            trackChapter = mockk(relaxed = true),
            getManga = mockk(relaxed = true),
            getChaptersByMangaId = mockk(relaxed = true),
            getNextChapters = mockk(relaxed = true),
            upsertHistory = mockk(relaxed = true),
            updateChapter = mockk(relaxed = true),
            setMangaViewerFlags = mockk(relaxed = true),
            getIncognitoState = mockk(relaxed = true),
            libraryPreferences = mockk(relaxed = true),
            sourceRequests = mockk(relaxed = true),
        )
        try {
            val manga = Manga.create().copy(id = 42L, source = 7L, viewerFlags = 0L)
            model.seedSessionForTest(manga, incognito = false)

            model.toggleCropBorders() shouldBe true

            verify(exactly = 1) { cropPagedPref.set(true) }
            model.state.value.cropBordersPaged shouldBe null
        } finally {
            model.viewModelScope.cancel()
        }
    }
}
