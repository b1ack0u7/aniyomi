package eu.kanade.tachiyomi.ui.reader

import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.viewModelScope
import aniyomi.domain.sync.causal.Stack
import eu.kanade.domain.base.BasePreferences
import eu.kanade.domain.source.manga.interactor.GetMangaIncognitoState
import eu.kanade.domain.sync.PrivateProgressLaunches
import eu.kanade.domain.sync.PrivateProgressSession
import eu.kanade.tachiyomi.ui.reader.model.ReaderChapter
import eu.kanade.tachiyomi.ui.reader.setting.ReaderPreferences
import io.kotest.matchers.shouldBe
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import tachiyomi.domain.download.service.DownloadPreferences
import tachiyomi.domain.entries.manga.model.Manga
import tachiyomi.domain.items.chapter.interactor.GetChaptersByMangaId
import tachiyomi.domain.items.chapter.model.Chapter
import tachiyomi.domain.library.service.LibraryPreferences
import kotlin.coroutines.intrinsics.suspendCoroutineUninterceptedOrReturn

class PrivateReaderChapterListTest {
    @BeforeEach
    fun prepare() {
        Dispatchers.setMain(StandardTestDispatcher())
    }

    @AfterEach
    fun cleanup() {
        Dispatchers.resetMain()
    }

    @ParameterizedTest
    @ValueSource(booleans = [false, true])
    fun `reader navigation filters use the private successor instead of public completion`(skipRead: Boolean) {
        val title = Manga.create().copy(
            id = 31,
            source = 7,
            url = "/title",
            chapterFlags = Manga.CHAPTER_SHOW_UNREAD,
        )
        val chapters = (1L..3L).map {
            Chapter.create().copy(id = it, mangaId = title.id, url = "/$it", read = true, lastPageRead = 19)
        }
        val session = PrivateProgressSession(Stack.MANGA, title.id, title.source, title.url) { true }
        chapters.forEach { session.observe(PrivateProgressSession.Item(it.id, it.mangaId, it.url)) }
        session.reset(session.preview(null))
        session.completion(3, true)
        val request = PrivateProgressLaunches.offer(session, PrivateProgressSession.Item(1, title.id, "/1"))
        PrivateProgressLaunches.consume(Stack.MANGA) shouldBe request

        val readerPreferences = mockk<ReaderPreferences>()
        every { readerPreferences.skipRead().get() } returns skipRead
        every { readerPreferences.skipFiltered().get() } returns !skipRead
        every { readerPreferences.skipDupe().get() } returns false
        val basePreferences = mockk<BasePreferences>()
        every { basePreferences.downloadedOnly().get() } returns false
        val downloads = mockk<DownloadPreferences>()
        every { downloads.autoDownloadWhileReading().get() } returns 0
        val getChapters = mockk<GetChaptersByMangaId>()
        coEvery { getChapters.await(title.id, applyScanlatorFilter = true) } returns chapters
        val getIncognitoState = mockk<GetMangaIncognitoState> {
            every { subscribe(any()) } returns flowOf(true)
        }
        val model = ReaderViewModel(
            SavedStateHandle(mapOf("chapter_id" to 1L)),
            sourceManager = mockk(), downloadManager = mockk(), downloadProvider = mockk(), imageSaver = mockk(),
            readerPreferences = readerPreferences, basePreferences = basePreferences, downloadPreferences = downloads,
            trackPreferences = mockk(), trackChapter = mockk(), getManga = mockk(), getChaptersByMangaId = getChapters,
            getNextChapters = mockk(), upsertHistory = mockk(), updateChapter = mockk(), setMangaViewerFlags = mockk(),
            getIncognitoState = getIncognitoState, libraryPreferences = mockk(), sourceRequests = mockk(),
        )
        try {
            model.attachPrivateProgress(request)
            model.viewModelScope.cancel()
            val stateField = ReaderViewModel::class.java.getDeclaredField("mutableState").apply { isAccessible = true }

            @Suppress("UNCHECKED_CAST")
            val state = stateField.get(model) as MutableStateFlow<ReaderViewModel.State>
            state.value = state.value.copy(manga = title)
            val chaptersGetter = ReaderViewModel::class.java.getDeclaredMethod("getChapterList").apply {
                isAccessible = true
            }

            @Suppress("UNCHECKED_CAST")
            val navigation = chaptersGetter.invoke(model) as List<ReaderChapter>

            navigation.map { it.chapter.id }.toSet() shouldBe setOf(1L, 2L)
            navigation.all { !it.chapter.read && it.chapter.last_page_read == 0 } shouldBe true
            chapters.all { it.read && it.lastPageRead == 19L } shouldBe true
        } finally {
            model.viewModelScope.cancel()
            session.close()
        }
    }

    @Test
    fun `private automatic duplicate completion survives returning to detail and reopening`() {
        val title = Manga.create().copy(id = 31, source = 7, url = "/title")
        val chapters = (1L..2L).map {
            Chapter.create().copy(
                id = it,
                mangaId = title.id,
                url = "/$it",
                read = true,
                lastPageRead = 19,
                chapterNumber = 1.0,
            )
        }
        val session = PrivateProgressSession(Stack.MANGA, title.id, title.source, title.url) { true }
        val items = chapters.map { PrivateProgressSession.Item(it.id, it.mangaId, it.url) }
        items.forEach { session.observe(it) }
        session.reset(session.preview(null))
        val request = PrivateProgressLaunches.offer(session, items.first())
        PrivateProgressLaunches.consume(Stack.MANGA) shouldBe request
        val readerPreferences = mockk<ReaderPreferences>()
        every { readerPreferences.skipRead().get() } returns false
        every { readerPreferences.skipFiltered().get() } returns false
        every { readerPreferences.skipDupe().get() } returns false
        val base = mockk<BasePreferences>()
        every { base.downloadedOnly().get() } returns false
        val downloads = mockk<DownloadPreferences>()
        every { downloads.autoDownloadWhileReading().get() } returns 0
        val getChapters = mockk<GetChaptersByMangaId>()
        coEvery { getChapters.await(title.id, applyScanlatorFilter = true) } returns chapters
        val library = mockk<LibraryPreferences>()
        every { library.markDuplicateReadChapterAsRead().get() } returns
            setOf(LibraryPreferences.MARK_DUPLICATE_CHAPTER_READ_EXISTING)
        val getIncognitoState = mockk<GetMangaIncognitoState> {
            every { subscribe(any()) } returns flowOf(true)
        }
        val model = ReaderViewModel(
            SavedStateHandle(mapOf("chapter_id" to 1L)),
            sourceManager = mockk(), downloadManager = mockk(), downloadProvider = mockk(), imageSaver = mockk(),
            readerPreferences = readerPreferences, basePreferences = base, downloadPreferences = downloads,
            trackPreferences = mockk(), trackChapter = mockk(), getManga = mockk(), getChaptersByMangaId = getChapters,
            getNextChapters = mockk(), upsertHistory = mockk(), updateChapter = mockk(), setMangaViewerFlags = mockk(),
            getIncognitoState = getIncognitoState, libraryPreferences = library, sourceRequests = mockk(),
        )
        try {
            model.attachPrivateProgress(request)
            model.viewModelScope.cancel()
            val stateField = ReaderViewModel::class.java.getDeclaredField("mutableState").apply { isAccessible = true }

            @Suppress("UNCHECKED_CAST")
            val state = stateField.get(model) as MutableStateFlow<ReaderViewModel.State>
            state.value = state.value.copy(manga = title)
            val chaptersGetter = ReaderViewModel::class.java.getDeclaredMethod("getChapterList").apply {
                isAccessible = true
            }

            @Suppress("UNCHECKED_CAST")
            val navigation = chaptersGetter.invoke(model) as List<ReaderChapter>
            session.checkpoint(session.cycle(items.first()), 19, true) shouldBe true
            val completion = ReaderViewModel::class.java.declaredMethods.single {
                it.name == "updateChapterProgressOnComplete"
            }.apply { isAccessible = true }
            val cyclesField = ReaderViewModel::class.java.getDeclaredField("privateCycles").apply {
                isAccessible = true
            }

            @Suppress("UNCHECKED_CAST")
            val cycles = cyclesField.get(model) as Map<Long, PrivateProgressSession.Cycle>
            val tokens = cycles.mapValues { (_, cycle) -> requireNotNull(session.checkpointToken(cycle)) }
            val captureType = ReaderViewModel::class.java.declaredClasses.single {
                it.simpleName == "PrivateCheckpointCapture"
            }
            val constructor = captureType.getDeclaredConstructor(
                PrivateProgressLaunches.Request::class.java,
                PrivateProgressSession.Checkpoint::class.java,
                Map::class.java,
            ).apply { isAccessible = true }
            val capture = constructor.newInstance(request, tokens.getValue(1L), tokens)
            runBlocking {
                suspendCoroutineUninterceptedOrReturn<Unit> { continuation ->
                    completion.invoke(model, navigation.first { it.chapter.id == 1L }, capture, { true }, continuation)
                }
            }

            navigation.single { it.chapter.id == 2L }.chapter.read shouldBe true
            session.project(items[1], chapters[1].lastPageRead, chapters[1].read).completed shouldBe true
            chapters.all { it.read && it.lastPageRead == 19L } shouldBe true
        } finally {
            model.viewModelScope.cancel()
            session.close()
        }
    }
}
