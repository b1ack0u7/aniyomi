package eu.kanade.tachiyomi.ui.reader

import android.app.Application
import android.net.Uri
import androidx.annotation.IntRange
import androidx.compose.runtime.Immutable
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import aniyomi.domain.sync.causal.ContentConflictException
import aniyomi.domain.sync.causal.ContentPrivacyBoundary
import aniyomi.domain.sync.causal.ContentSession
import aniyomi.domain.sync.causal.ContentSessions
import aniyomi.domain.sync.causal.Field
import aniyomi.domain.sync.causal.Position
import aniyomi.domain.sync.causal.Stack
import eu.kanade.domain.base.BasePreferences
import eu.kanade.domain.entries.manga.interactor.SetMangaViewerFlags
import eu.kanade.domain.entries.manga.model.readerOrientation
import eu.kanade.domain.entries.manga.model.readingMode
import eu.kanade.domain.entries.manga.model.toSManga
import eu.kanade.domain.items.chapter.model.toDbChapter
import eu.kanade.domain.items.currentCompletedChapter
import eu.kanade.domain.source.manga.interactor.GetMangaIncognitoState
import eu.kanade.domain.sync.ContentContinuation
import eu.kanade.domain.sync.LocalContentWriteQueue
import eu.kanade.domain.sync.PrivateProgressLaunches
import eu.kanade.domain.sync.PrivateProgressSession
import eu.kanade.domain.sync.projectChapter
import eu.kanade.domain.track.manga.interactor.TrackChapter
import eu.kanade.domain.track.service.TrackPreferences
import eu.kanade.tachiyomi.data.database.models.manga.isRecognizedNumber
import eu.kanade.tachiyomi.data.database.models.manga.toDomainChapter
import eu.kanade.tachiyomi.data.download.manga.MangaDownloadManager
import eu.kanade.tachiyomi.data.download.manga.MangaDownloadProvider
import eu.kanade.tachiyomi.data.download.manga.model.MangaDownload
import eu.kanade.tachiyomi.data.library.LibraryUpdateType
import eu.kanade.tachiyomi.data.saver.Image
import eu.kanade.tachiyomi.data.saver.ImageSaver
import eu.kanade.tachiyomi.data.saver.Location
import eu.kanade.tachiyomi.network.SourceAccessRestriction
import eu.kanade.tachiyomi.network.SourceRequestCoordinator
import eu.kanade.tachiyomi.network.SourceRequestPausedException
import eu.kanade.tachiyomi.source.model.Page
import eu.kanade.tachiyomi.source.online.HttpSource
import eu.kanade.tachiyomi.ui.base.delegate.SessionOverlayPreferenceStore
import eu.kanade.tachiyomi.ui.reader.loader.ChapterLoader
import eu.kanade.tachiyomi.ui.reader.loader.DownloadPageLoader
import eu.kanade.tachiyomi.ui.reader.loader.HttpPageLoader
import eu.kanade.tachiyomi.ui.reader.loader.SourcePageLoadCoordinator
import eu.kanade.tachiyomi.ui.reader.model.InsertPage
import eu.kanade.tachiyomi.ui.reader.model.ReaderChapter
import eu.kanade.tachiyomi.ui.reader.model.ReaderPage
import eu.kanade.tachiyomi.ui.reader.model.ViewerChapters
import eu.kanade.tachiyomi.ui.reader.setting.ReaderOrientation
import eu.kanade.tachiyomi.ui.reader.setting.ReaderPreferences
import eu.kanade.tachiyomi.ui.reader.setting.ReadingMode
import eu.kanade.tachiyomi.ui.reader.viewer.Viewer
import eu.kanade.tachiyomi.util.chapter.filterDownloadedChapters
import eu.kanade.tachiyomi.util.chapter.removeDuplicates
import eu.kanade.tachiyomi.util.editCover
import eu.kanade.tachiyomi.util.lang.byteSize
import eu.kanade.tachiyomi.util.lang.takeBytes
import eu.kanade.tachiyomi.util.storage.DiskUtil
import eu.kanade.tachiyomi.util.storage.cacheImageDir
import eu.kanade.tachiyomi.util.system.activeNetworkState
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.launchIn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.flow.updateAndGet
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import logcat.LogPriority
import tachiyomi.core.common.preference.toggle
import tachiyomi.core.common.util.lang.launchIO
import tachiyomi.core.common.util.lang.launchNonCancellable
import tachiyomi.core.common.util.lang.withIOContext
import tachiyomi.core.common.util.lang.withUIContext
import tachiyomi.core.common.util.system.logcat
import tachiyomi.domain.download.service.DownloadPreferences
import tachiyomi.domain.entries.manga.interactor.GetManga
import tachiyomi.domain.entries.manga.model.Manga
import tachiyomi.domain.history.manga.interactor.GetNextChapters
import tachiyomi.domain.history.manga.interactor.UpsertMangaHistory
import tachiyomi.domain.history.manga.model.MangaHistoryUpdate
import tachiyomi.domain.items.chapter.interactor.GetChaptersByMangaId
import tachiyomi.domain.items.chapter.interactor.UpdateChapter
import tachiyomi.domain.items.chapter.model.ChapterUpdate
import tachiyomi.domain.items.chapter.repository.ChapterRepository
import tachiyomi.domain.items.chapter.service.getChapterSort
import tachiyomi.domain.library.service.LibraryPreferences
import tachiyomi.domain.source.manga.service.MangaSourceManager
import tachiyomi.source.local.entries.manga.isLocal
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.get
import java.time.Instant
import java.util.Date
import java.util.concurrent.ConcurrentHashMap

/**
 * Presenter used by the activity to perform background operations.
 */
class ReaderViewModel @JvmOverloads constructor(
    private val savedState: SavedStateHandle,
    private val sourceManager: MangaSourceManager = Injekt.get(),
    private val downloadManager: MangaDownloadManager = Injekt.get(),
    private val downloadProvider: MangaDownloadProvider = Injekt.get(),
    private val imageSaver: ImageSaver = Injekt.get(),
    val readerPreferences: ReaderPreferences = Injekt.get(),
    private val basePreferences: BasePreferences = Injekt.get(),
    private val downloadPreferences: DownloadPreferences = Injekt.get(),
    private val trackPreferences: TrackPreferences = Injekt.get(),
    private val trackChapter: TrackChapter = Injekt.get(),
    private val getManga: GetManga = Injekt.get(),
    private val getChaptersByMangaId: GetChaptersByMangaId = Injekt.get(),
    private val getNextChapters: GetNextChapters = Injekt.get(),
    private val upsertHistory: UpsertMangaHistory = Injekt.get(),
    private val updateChapter: UpdateChapter = Injekt.get(),
    private val setMangaViewerFlags: SetMangaViewerFlags = Injekt.get(),
    private val getIncognitoState: GetMangaIncognitoState = Injekt.get(),
    private val libraryPreferences: LibraryPreferences = Injekt.get(),
    private val sourceRequests: SourceRequestCoordinator = Injekt.get(),
) : ViewModel() {

    private val mutableState = MutableStateFlow(State())
    val state = mutableState.asStateFlow()

    private val eventChannel = Channel<Event>()
    val eventFlow = eventChannel.receiveAsFlow()

    private val sourceRestriction = MutableStateFlow<SourceAccessRestriction?>(null)

    /**
     * The manga loaded in the reader. It can be null when instantiated for a short time.
     */
    val manga: Manga?
        get() = state.value.manga

    val sourceName: String
        get() = manga?.let { sourceManager.getOrStub(it.source).name }.orEmpty()

    /**
     * The chapter id of the currently loaded chapter. Used to restore from process kill.
     */
    private val sessionState = ReaderSessionState(savedState)
    private var privateSessionOrigin: Boolean? = sessionState.privateOrigin
    private val contentWrites = LocalContentWriteQueue()
    private val contentSessionStore = ReaderContentSessionStore(
        writes = contentWrites,
        openSession = { id, resumeToken ->
            ContentSessions.open(
                Stack.MANGA,
                manga!!.id,
                id,
                incognitoMode,
                resumeToken = resumeToken,
            )
        },
        readResumeToken = sessionState::resumeToken,
        writeResumeToken = sessionState::saveResumeToken,
        clearResumeToken = sessionState::clearResumeToken,
    )

    private data class ProgressWriteKey(val chapterId: Long)

    private fun launchContentWrite(
        chapterId: Long? = null,
        coalesceKey: Any? = null,
        block: suspend CoroutineScope.() -> Unit,
    ): Job = if (chapterId != null) {
        contentSessionStore.launchWrite(chapterId = chapterId, coalesceKey = coalesceKey, block = block)
    } else {
        contentWrites.launch(coalesceKey = coalesceKey, block = block)
    }

    private val progressMutex = Mutex()

    @Volatile
    private var privateProgressRequest: PrivateProgressLaunches.Request? = null
    private data class PrivateCheckpointCapture(
        val request: PrivateProgressLaunches.Request,
        val checkpoint: PrivateProgressSession.Checkpoint?,
        val duplicates: Map<Long, PrivateProgressSession.Checkpoint>,
    ) {
        val session: PrivateProgressSession get() = request.session
    }

    private val privateCycles = ConcurrentHashMap<Long, PrivateProgressSession.Cycle>()
    private val privateProgressExpiredState = MutableStateFlow(false)
    val privateProgressExpired = privateProgressExpiredState.asStateFlow()

    fun attachPrivateProgress(request: PrivateProgressLaunches.Request) {
        check(privateProgressRequest == null && needsInit())
        check(request.session.stack == Stack.MANGA && request.isCurrent)
        privateProgressRequest = request
        privateSessionOrigin = true
        sessionState.privateLaunch()
        viewModelScope.launchIO {
            kotlinx.coroutines.flow.merge(
                request.session.updates,
                ContentSessions.providerChanges,
                getIncognitoState.subscribe(request.session.sourceId),
            ).collect {
                if (!ContentPrivacyBoundary.isChanging && !privateProgressIsCurrent()) {
                    privateProgressExpiredState.value = true
                }
            }
        }
    }

    fun privateProgressIsCurrent(): Boolean {
        val request = privateProgressRequest ?: return true
        if (request.isExpired) return false
        if (!request.session.isCurrent) return false
        val active = state.value.viewerChapters?.currChapter?.chapter?.id ?: request.itemId
        val cycle = privateCycles[active] ?: return request.isCurrent
        return request.session.isCurrent(cycle)
    }

    private suspend fun validatePrivateChapter(
        chapter: eu.kanade.tachiyomi.data.database.models.manga.Chapter,
    ): Boolean {
        val request = privateProgressRequest ?: return true
        val row = chapter.toDomainChapter()
        val valid = row != null &&
            request.validateSelected(
                PrivateProgressSession.Item(row.id, row.mangaId, row.url),
            )
        if (!valid) privateProgressExpiredState.value = true
        return valid
    }

    private fun projectPrivateChapter(chapter: tachiyomi.domain.items.chapter.model.Chapter):
        tachiyomi.domain.items.chapter.model.Chapter {
        val request = privateProgressRequest ?: return chapter
        check(request.session.isCurrent) { "Private progress context expired" }
        val projected = request.session.projectChapter(chapter)
        privateCycles.getOrPut(chapter.id) {
            request.session.cycle(PrivateProgressSession.Item(chapter.id, chapter.mangaId, chapter.url))
        }
        return projected
    }

    private val progressIntent = ReaderProgressIntent(
        savedState.get<Long>("chapter_id")?.let { chapter ->
            savedState.get<Int>("page_index")?.let { chapter to it }
        },
    )
    private val progressCheckpointer = ReaderProgressCheckpointer()

    private var chapterId = savedState.get<Long>("chapter_id") ?: -1L
        set(value) {
            sessionState.saveChapter(value)
            field = value
        }

    /**
     * The visible page index of the currently loaded chapter. Used to restore from process kill.
     */
    private var chapterPageIndex = savedState.get<Int>("page_index") ?: -1
        set(value) {
            sessionState.savePage(value)
            field = value
        }

    /**
     * The chapter loader for the loaded manga. It'll be null until [manga] is set.
     */
    private var loader: ChapterLoader? = null

    /**
     * The time the chapter was started reading
     */
    private var chapterReadStartTime: Long? = null

    private var chapterToDownload: MangaDownload? = null

    /**
     * Chapter list for the active manga. It's retrieved lazily and should be accessed for the first
     * time in a background thread to avoid blocking the UI.
     */
    private val chapterList by lazy {
        val manga = manga!!
        val chapters = runBlocking { getChaptersByMangaId.await(manga.id, applyScanlatorFilter = true) }
            .map(::projectPrivateChapter)

        val selectedChapter = chapters.find { it.id == chapterId }
            ?: error("Requested chapter of id $chapterId not found in chapter list")

        val chaptersForReader = when {
            (readerPreferences.skipRead().get() || readerPreferences.skipFiltered().get()) -> {
                val filteredChapters = chapters.filterNot {
                    when {
                        readerPreferences.skipRead().get() && it.read -> true
                        readerPreferences.skipFiltered().get() -> {
                            (manga.unreadFilterRaw == Manga.CHAPTER_SHOW_READ && !it.read) ||
                                (manga.unreadFilterRaw == Manga.CHAPTER_SHOW_UNREAD && it.read) ||
                                (
                                    manga.downloadedFilterRaw ==
                                        Manga.CHAPTER_SHOW_DOWNLOADED &&
                                        !downloadManager.isChapterDownloaded(
                                            it.name,
                                            it.scanlator,
                                            manga.title,
                                            manga.source,
                                        )
                                    ) ||
                                (
                                    manga.downloadedFilterRaw ==
                                        Manga.CHAPTER_SHOW_NOT_DOWNLOADED &&
                                        downloadManager.isChapterDownloaded(
                                            it.name,
                                            it.scanlator,
                                            manga.title,
                                            manga.source,
                                        )
                                    ) ||
                                (manga.bookmarkedFilterRaw == Manga.CHAPTER_SHOW_BOOKMARKED && !it.bookmark) ||
                                (manga.bookmarkedFilterRaw == Manga.CHAPTER_SHOW_NOT_BOOKMARKED && it.bookmark)
                        }
                        else -> false
                    }
                }

                if (filteredChapters.any { it.id == chapterId }) {
                    filteredChapters
                } else {
                    filteredChapters + listOf(selectedChapter)
                }
            }
            else -> chapters
        }

        chaptersForReader
            .sortedWith(getChapterSort(manga, sortDescending = false))
            .run {
                if (readerPreferences.skipDupe().get()) {
                    removeDuplicates(selectedChapter)
                } else {
                    this
                }
            }
            .run {
                if (basePreferences.downloadedOnly().get()) {
                    filterDownloadedChapters(manga)
                } else {
                    this
                }
            }
            .map { it.toDbChapter() }
            .map(::ReaderChapter)
    }

    val incognitoMode: Boolean
        get() = privateSessionOrigin ?: getIncognitoState.await(manga?.source)

    @Volatile
    private var incognitoReaderPreferences: ReaderPreferences? = null

    fun activeReaderPreferences(forceIncognito: Boolean = false): ReaderPreferences {
        if (!forceIncognito && !incognitoMode) return readerPreferences
        return incognitoReaderPreferences ?: synchronized(this) {
            incognitoReaderPreferences ?: ReaderPreferences(
                SessionOverlayPreferenceStore(Injekt.get()),
            ).also { incognitoReaderPreferences = it }
        }
    }

    private suspend fun contentSession(chapterId: Long): ContentSession = contentSessionStore.getOrOpen(chapterId)

    private suspend fun openContentSession(chapterId: Long): ContentSession =
        contentSessionStore.openSerialized(chapterId)

    private fun saveContentSession(chapterId: Long, session: ContentSession) {
        contentSessionStore.save(chapterId, session)
    }

    fun onPageSeek(index: Int) {
        getCurrentChapter()?.chapter?.id?.let { progressIntent.seek(it, index) }
    }
    private val downloadAheadAmount = downloadPreferences.autoDownloadWhileReading().get()

    init {
        // To save state
        state.map { it.viewerChapters?.currChapter }
            .distinctUntilChanged()
            .filterNotNull()
            .onEach { currentChapter ->
                if (chapterPageIndex >= 0) {
                    // Restore from SavedState
                    currentChapter.requestedPage = chapterPageIndex
                    currentChapter.chapter.last_page_read = chapterPageIndex
                } else if (!currentChapter.chapter.read) {
                    currentChapter.requestedPage = currentChapter.chapter.last_page_read
                }
                chapterId = currentChapter.chapter.id!!
            }
            .launchIn(viewModelScope)

        viewModelScope.launchIO {
            state.map { it.manga?.source }.filterNotNull().distinctUntilChanged().collectLatest { source ->
                sourceRequests.observeMangaRestriction(source).collectLatest { restriction ->
                    sourceRestriction.value = restriction
                    if (restriction != null) {
                        mutableState.update {
                            val dialog = it.dialog as? Dialog.SourcePaused ?: return@update it
                            it.copy(dialog = dialog.copy(restriction = restriction))
                        }
                    }
                }
            }
        }
        viewModelScope.launchIO {
            state.map { it.selectedPage }.filterNotNull().distinctUntilChanged().collectLatest { page ->
                page.collectSourceAccessWarnings(
                    sourceRestriction,
                    state.map { it.dialog == null }.distinctUntilChanged(),
                ) {
                    showSourcePausedDialog(SourcePauseTarget.Page(page), onlyWhenNoDialog = true)
                }
            }
        }
    }

    override fun onCleared() {
        flushPendingProgress(close = true)
        if (incognitoMode) contentSessionStore.closePrivateImmediately()
        contentWrites.close {
            contentSessionStore.closeAll()
        }
        privateProgressRequest = null
        privateCycles.clear()
        val currentChapters = state.value.viewerChapters
        if (currentChapters != null) {
            currentChapters.unref()
            chapterToDownload?.takeUnless { incognitoMode }?.let {
                downloadManager.addDownloadsToStartOfQueue(listOf(it))
            }
        }
        loader?.clearPrivateCache()
    }

    /**
     * Called when the user pressed the back button and is going to leave the reader. Used to
     * trigger deletion of the downloaded chapters.
     */
    fun onActivityFinish() {
        flushPendingProgress()
        if (!incognitoMode) deletePendingChapters()
    }

    /**
     * Whether this presenter is initialized yet.
     */
    fun needsInit(): Boolean {
        return manga == null
    }

    /**
     * Initializes this presenter with the given [mangaId] and [initialChapterId]. This method will
     * fetch the manga from the database and initialize the initial chapter.
     */
    suspend fun init(
        mangaId: Long,
        initialChapterId: Long,
        continuation: String? = null,
    ): Result<Boolean> {
        if (!needsInit()) return Result.success(true)
        return withIOContext {
            try {
                val manga = getManga.await(mangaId)
                if (manga != null) {
                    sourceManager.isInitialized.first { it }
                    privateProgressRequest?.let { request ->
                        check(
                            request.isCurrent &&
                                request.titleId == mangaId &&
                                request.session.observeTitle(manga.id, manga.source, manga.url),
                        )
                        check(getIncognitoState.await(manga.source))
                    }
                    privateSessionOrigin = sessionState.rememberOrigin(getIncognitoState.await(manga.source))
                    if (incognitoMode) {
                        chapterPageIndex = -1
                        progressIntent.discardRestoredPage()
                    }
                    mutableState.update { it.copy(manga = manga) }
                    if (chapterId == -1L) chapterId = initialChapterId
                    if (continuation != null) {
                        check(!incognitoMode)
                        val continuationSession = openContentSession(chapterId)
                        val position = if (savedState.get<String>(ContentContinuation.READER_APPLIED) == continuation) {
                            ContentContinuation.restore(
                                continuation,
                                Stack.MANGA,
                                mangaId,
                                chapterId,
                                continuationSession,
                            ) { !incognitoMode }
                        } else {
                            ContentContinuation.validate(
                                continuation,
                                Stack.MANGA,
                                mangaId,
                                chapterId,
                                false,
                                continuationSession,
                            ) { !incognitoMode }
                        } as Position.Pages
                        chapterPageIndex = position.pageIndex.toInt()
                        sessionState.savePage(chapterPageIndex)
                        savedState[ContentContinuation.READER_APPLIED] = continuation
                    }

                    val context = Injekt.get<Application>()
                    val source = sourceManager.getOrStub(manga.source)
                    loader = ChapterLoader(
                        context,
                        downloadManager,
                        downloadProvider,
                        manga,
                        source,
                        ::canLoadAhead,
                        privateSession = incognitoMode,
                        onSourceRecovered = ::onSourceRecovered,
                    )

                    loadChapter(loader!!, chapterList.first { chapterId == it.chapter.id })
                    Result.success(true)
                } else {
                    // Unlikely but okay
                    Result.success(false)
                }
            } catch (e: Throwable) {
                if (e is CancellationException) {
                    throw e
                }
                Result.failure(e)
            }
        }
    }

    /**
     * Loads the given [chapter] with this [loader] and updates the currently active chapters.
     * Callers must handle errors.
     */
    private suspend fun loadChapter(
        loader: ChapterLoader,
        chapter: ReaderChapter,
    ): ViewerChapters {
        getCurrentChapter()?.takeIf { it !== chapter }?.let {
            (it.pageLoader as? HttpPageLoader)?.stopPreloading()
        }
        check(validatePrivateChapter(chapter.chapter)) { "Private chapter identity changed" }
        val session = openContentSession(chapter.chapter.id!!)
        saveContentSession(chapter.chapter.id!!, session)
        privateProgressRequest?.let { request ->
            check(
                request.session.isCurrent &&
                    privateCycles[chapter.chapter.id!!]?.let(request.session::isCurrent) == true,
            )
            val projected = projectPrivateChapter(requireNotNull(chapter.chapter.toDomainChapter()))
            chapter.chapter.last_page_read = projected.lastPageRead.toInt()
            chapter.chapter.read = projected.read
        }
        loader.loadChapter(chapter)
        check(validatePrivateChapter(chapter.chapter)) { "Private chapter identity changed" }

        val chapterPos = chapterList.indexOf(chapter)
        val newChapters = ViewerChapters(
            chapter,
            chapterList.getOrNull(chapterPos - 1),
            chapterList.getOrNull(chapterPos + 1),
        )

        withUIContext {
            mutableState.update {
                // Add new references first to avoid unnecessary recycling
                newChapters.ref()
                it.viewerChapters?.unref()

                chapterToDownload = cancelQueuedDownloads(newChapters.currChapter)
                it.copy(
                    viewerChapters = newChapters,
                    bookmarked = newChapters.currChapter.chapter.bookmark,
                )
            }
        }
        preloadNextChapterAfter(newChapters)
        contentSessionStore.evictOutside(
            setOfNotNull(
                newChapters.currChapter.chapter.id,
                newChapters.prevChapter?.chapter?.id,
                newChapters.nextChapter?.chapter?.id,
            ),
        )
        return newChapters
    }

    /**
     * Called when the user changed to the given [chapter] when changing pages from the viewer.
     * It's used only to set this chapter as active.
     */
    private fun loadNewChapter(chapter: ReaderChapter, flushTimer: Boolean = true) {
        val loader = loader ?: return

        if (flushTimer) {
            flushReadTimer(restart = true)
        }
        viewModelScope.launchIO {
            if (!incognitoMode) logcat { "Loading ${chapter.chapter.url}" }

            try {
                loadChapter(loader, chapter)
            } catch (e: Throwable) {
                if (e is CancellationException) {
                    throw e
                }
                if (e is ContentConflictException) {
                    eventChannel.send(Event.InitialChapterError(e))
                } else if (!e.isSourceAccessError() ||
                    !showSourcePausedDialog(SourcePauseTarget.AdjacentChapter(chapter, activate = true))
                ) {
                    eventChannel.send(Event.PageError(e))
                }
                if (!incognitoMode) logcat(LogPriority.ERROR, e)
            }
        }
    }

    /**
     * Called when the user is going to load the prev/next chapter through the toolbar buttons.
     */
    private suspend fun loadAdjacent(chapter: ReaderChapter) {
        val loader = loader ?: return

        if (!incognitoMode) logcat { "Loading adjacent ${chapter.chapter.url}" }

        flushReadTimer(restart = true)
        mutableState.update { it.copy(isLoadingAdjacentChapter = true) }
        try {
            withIOContext {
                loadChapter(loader, chapter)
            }
        } catch (e: Throwable) {
            if (e is CancellationException) {
                throw e
            }
            if (e is ContentConflictException) {
                eventChannel.send(Event.InitialChapterError(e))
            } else if (!e.isSourceAccessError() ||
                !showSourcePausedDialog(SourcePauseTarget.AdjacentChapter(chapter, activate = true))
            ) {
                eventChannel.send(Event.PageError(e))
            }
            if (!incognitoMode) logcat(LogPriority.ERROR, e)
        } finally {
            mutableState.update { it.copy(isLoadingAdjacentChapter = false) }
        }
    }

    private fun onSourceRecovered() {
        val chapters = state.value.viewerChapters ?: return
        val nextError = (chapters.nextChapter?.state as? ReaderChapter.State.Error)?.error
        if (nextError.isSourceAccessError()) {
            preloadNextChapterAfter(chapters)
        }
    }

    private var nextChapterPreloadJob: Job? = null

    private fun preloadNextChapterAfter(chapters: ViewerChapters) {
        nextChapterPreloadJob?.cancel()
        val next = chapters.nextChapter ?: return
        nextChapterPreloadJob = viewModelScope.launchIO {
            if (!canLoadAhead()) return@launchIO
            val current = chapters.currChapter
            if (current.pageLoader is HttpPageLoader) {
                current.pages.orEmpty().forEach { page ->
                    page.statusFlow.first { it == Page.State.READY || it == Page.State.ERROR }
                }
            }
            if (canLoadAhead()) preload(next)
        }
    }

    private fun canLoadAhead(): Boolean =
        !readerPreferences.loadAheadOnlyOverWifi().get() || Injekt.get<Application>().activeNetworkState().isWifi

    /**
     * Called when the viewers decide it's a good time to preload a [chapter] and improve the UX so
     * that the user doesn't have to wait too long to continue reading.
     */
    suspend fun preload(chapter: ReaderChapter) {
        if (chapter.state is ReaderChapter.State.Loaded || chapter.state == ReaderChapter.State.Loading) {
            return
        }

        if (chapter.pageLoader?.isLocal == false) {
            val manga = manga ?: return
            val dbChapter = chapter.chapter
            val isDownloaded = downloadManager.isChapterDownloaded(
                dbChapter.name,
                dbChapter.scanlator,
                manga.title,
                manga.source,
                skipCache = true,
            )
            if (isDownloaded) {
                chapter.state = ReaderChapter.State.Wait
            }
        }

        if (chapter.state != ReaderChapter.State.Wait && chapter.state !is ReaderChapter.State.Error) {
            return
        }

        val loader = loader ?: return
        try {
            if (!incognitoMode) logcat { "Preloading ${chapter.chapter.url}" }
            loader.loadChapter(chapter, preload = true)
        } catch (e: Throwable) {
            if (e is CancellationException) {
                throw e
            }
            return
        }
        eventChannel.trySend(Event.ReloadViewerChapters)
    }

    fun onViewerLoaded(viewer: Viewer?) {
        mutableState.update {
            it.copy(viewer = viewer)
        }
    }

    /**
     * Called every time a page changes on the reader. Used to mark the flag of chapters being
     * read, update tracking services, enqueue downloaded chapter deletion, and updating the active chapter if this
     * [page]'s chapter is different from the currently active.
     */
    fun onPageSelected(page: ReaderPage) {
        // InsertPage doesn't change page progress
        if (page is InsertPage) {
            return
        }

        mutableState.update { it.copy(selectedPage = page) }

        val selectedChapter = page.chapter
        val pages = selectedChapter.pages ?: return
        val progress = ReaderPageProgress.capture(page, pages.lastIndex)
        val previousChapter = getCurrentChapter()
        val chapterChanged = selectedChapter != previousChapter
        previousChapter?.takeIf { it !== selectedChapter }?.let {
            (it.pageLoader as? HttpPageLoader)?.stopPreloading()
        }
        (selectedChapter.pageLoader as? HttpPageLoader)?.preloadPages(pages, page.index)

        // Flush outgoing chapter progress and timer before enqueueing the new chapter's progress write.
        if (chapterChanged) {
            flushReadTimer(restart = true)
        }

        // Save last page read and mark as read if needed
        val chapterId = selectedChapter.chapter.id!!
        val selection = progressIntent.select(chapterId, progress.index)
        mutableState.update { it.copy(currentPage = progress.index + 1) }
        selectedChapter.requestedPage = progress.index
        chapterPageIndex = progress.index
        if (!progress.failed && !selection.restored) {
            selectedChapter.chapter.last_page_read = progress.index
            val historyObservation = contentSessionStore.cached(chapterId)?.historyObservation() ?: -1
            progressCheckpointer.onProgress(
                readerChapter = selectedChapter,
                chapterId = chapterId,
                pageIndex = progress.index,
                completed = progress.completed,
                deliberate = selection.deliberate,
                historyActivity = selection.historyActivity,
                historyObservation = historyObservation,
            ).forEach { checkpoint ->
                saveChapterProgress(checkpoint)
            }
        }

        if (chapterChanged) {
            if (!incognitoMode) logcat { "Setting ${selectedChapter.chapter.url} as active" }
            loadNewChapter(selectedChapter, flushTimer = false)
        }

        val inDownloadRange = page.number.toDouble() / pages.size > 0.25
        if (inDownloadRange) {
            downloadNextChapters()
        }

        eventChannel.trySend(Event.PageChanged)
    }

    private fun downloadNextChapters() {
        if (incognitoMode || downloadAheadAmount == 0) return
        val manga = manga ?: return

        // Only download ahead if current + next chapter is already downloaded too to avoid jank
        if (getCurrentChapter()?.pageLoader !is DownloadPageLoader) return
        val nextChapter = state.value.viewerChapters?.nextChapter?.chapter ?: return

        viewModelScope.launchIO {
            val isNextChapterDownloaded = downloadManager.isChapterDownloaded(
                nextChapter.name,
                nextChapter.scanlator,
                manga.title,
                manga.source,
            )
            if (!isNextChapterDownloaded) return@launchIO

            val chaptersToDownload = getNextChapters.await(manga.id, nextChapter.id!!).run {
                if (readerPreferences.skipDupe().get()) {
                    removeDuplicates(nextChapter.toDomainChapter()!!)
                } else {
                    this
                }
            }.take(downloadAheadAmount)
            downloadManager.downloadChapters(
                manga,
                chaptersToDownload,
            )
        }
    }

    /**
     * Removes [currentChapter] from download queue
     * if setting is enabled and [currentChapter] is queued for download
     */
    private fun cancelQueuedDownloads(currentChapter: ReaderChapter): MangaDownload? {
        if (incognitoMode) return null
        return downloadManager.getQueuedDownloadOrNull(currentChapter.chapter.id!!.toLong())?.also {
            downloadManager.cancelQueuedDownloads(listOf(it))
        }
    }

    /**
     * Determines if deleting option is enabled and nth to last chapter actually exists.
     * If both conditions are satisfied enqueues chapter for delete
     * @param currentChapter current chapter, which is going to be marked as read.
     */
    private suspend fun deleteChapterIfNeeded(currentChapter: ReaderChapter, permitsEffects: () -> Boolean) {
        if (!permitsEffects()) return
        val removeAfterReadSlots = downloadPreferences.removeAfterReadSlots().get()
        if (removeAfterReadSlots == -1) return

        // Determine which chapter should be deleted and enqueue
        val currentChapterPosition = chapterList.indexOf(currentChapter)
        val chapterToDelete = chapterList.getOrNull(currentChapterPosition - removeAfterReadSlots)

        // If chapter is completely read, no need to download it
        chapterToDownload = null

        if (chapterToDelete != null) {
            enqueueDeleteReadChapters(chapterToDelete, permitsEffects)
        }
    }

    private fun flushPendingProgress(close: Boolean = false) {
        progressCheckpointer.flush()?.let { checkpoint ->
            saveChapterProgress(checkpoint, close = close)
        }
    }

    private fun saveChapterProgress(
        checkpoint: ReaderProgressCheckpointer.Checkpoint,
        close: Boolean = false,
    ) {
        val chapterId = checkpoint.chapterId
        val privateCheckpoint = privateProgressRequest?.let { request ->
            val cycle = privateCycles[chapterId]
            val duplicates = if (checkpoint.completed) {
                privateCycles.mapNotNull { (id, value) ->
                    request.session.checkpointToken(value)?.let { id to it }
                }.toMap()
            } else {
                emptyMap()
            }
            PrivateCheckpointCapture(request, cycle?.let(request.session::checkpointToken), duplicates)
        }
        val coalesceKey = if (!checkpoint.deliberate && !checkpoint.completed && checkpoint.historyActivity) {
            ProgressWriteKey(chapterId)
        } else {
            null
        }
        launchContentWrite(chapterId = chapterId, coalesceKey = coalesceKey) {
            updateChapterProgress(
                checkpoint = checkpoint,
                privateCheckpoint = privateCheckpoint,
                close = close,
            )
        }
    }

    /**
     * Saves the chapter progress (last read page and whether it's read)
     * if incognito mode isn't on.
     */
    private suspend fun updateChapterProgress(
        checkpoint: ReaderProgressCheckpointer.Checkpoint,
        privateCheckpoint: PrivateCheckpointCapture?,
        close: Boolean = false,
    ) = progressMutex.withLock {
        val readerChapter = checkpoint.readerChapter
        val pageIndex = checkpoint.pageIndex
        val chapter = readerChapter.chapter

        if (privateCheckpoint != null) {
            val token = privateCheckpoint.checkpoint
            if (token == null || !privateCheckpoint.request.validateSelected(token.cycle.item)) {
                if (!close && privateProgressRequest?.session === privateCheckpoint.session) {
                    privateProgressExpiredState.value = true
                }
                return@withLock
            }
        }

        val session = try {
            contentSession(chapter.id!!)
        } catch (e: ContentConflictException) {
            eventChannel.trySend(Event.InitialChapterError(e))
            return@withLock
        }
        val complete = checkpoint.completed
        val occurredAtUtcMs = checkpoint.occurredAtUtcMs
        val elapsed = chapterReadStartTime?.let { (occurredAtUtcMs - it).coerceAtLeast(0) } ?: 0
        val handled = session.checkpoint(
            position = Position.Pages(pageIndex.toLong()),
            completed = true.takeIf { complete },
            occurredAtUtcMs = occurredAtUtcMs,
            elapsedMs = elapsed,
            deliberate = checkpoint.deliberate,
            editionName = manga!!.title,
            itemName = chapter.name,
            historyActivity = checkpoint.historyActivity,
            historyObservation = checkpoint.historyObservation,
        )
        if (handled) contentSessionStore.propagateContinuationBasis(session)
        saveContentSession(chapter.id!!, session)
        privateCheckpoint?.let { captured ->
            val token = requireNotNull(captured.checkpoint)
            if (!captured.request.validateSelected(token.cycle.item)) {
                if (!close && privateProgressRequest?.session === captured.session) {
                    privateProgressExpiredState.value = true
                }
                return@withLock
            }
            if (!captured.session.checkpoint(
                    token,
                    pageIndex.toLong(),
                    true.takeIf { complete },
                    deliberate = checkpoint.deliberate,
                )
            ) {
                if (
                    !close &&
                    privateProgressRequest?.session === captured.session &&
                    !captured.session.isCurrent(token.cycle)
                ) {
                    privateProgressExpiredState.value = true
                }
                return@withLock
            }
        }
        if (handled) chapterReadStartTime = occurredAtUtcMs
        if (!handled) {
            try {
                Injekt.get<ChapterRepository>().updateChapter(
                    ChapterUpdate(
                        id = chapter.id!!,
                        read = true.takeIf { complete || chapter.read },
                        lastPageRead = pageIndex.toLong(),
                    ),
                )
            } catch (e: Exception) {
                if (e is kotlinx.coroutines.CancellationException) throw e
                logcat(LogPriority.ERROR, e)
                return@withLock
            }
        }
        if (complete) {
            chapter.read = true
            updateChapterProgressOnComplete(readerChapter, privateCheckpoint) {
                session.permitsEffects(Field.COMPLETION, true)
            }
        }
    }

    private suspend fun updateChapterProgressOnComplete(
        readerChapter: ReaderChapter,
        privateCheckpoint: PrivateCheckpointCapture?,
        permitsEffects: () -> Boolean,
    ) {
        readerChapter.chapter.read = true
        if (!incognitoMode && !permitsEffects()) return
        if (!incognitoMode) {
            updateTrackChapterRead(readerChapter, permitsEffects)
            if (!permitsEffects()) return
            deleteChapterIfNeeded(readerChapter, permitsEffects)
        }

        if (!incognitoMode && !permitsEffects()) return
        val markDuplicateAsRead = libraryPreferences.markDuplicateReadChapterAsRead().get()
            .contains(LibraryPreferences.MARK_DUPLICATE_CHAPTER_READ_EXISTING)
        if (!markDuplicateAsRead) return

        val duplicateUnreadChapters = chapterList
            .mapNotNull {
                val chapter = it.chapter
                if (
                    !chapter.read &&
                    chapter.isRecognizedNumber &&
                    chapter.chapter_number == readerChapter.chapter.chapter_number
                ) {
                    ChapterUpdate(id = chapter.id!!, read = true)
                } else {
                    null
                }
            }
        duplicateUnreadChapters.forEach { update ->
            val session = contentSession(update.id)
            if (!incognitoMode && !permitsEffects()) return
            privateCheckpoint?.let { captured ->
                val token = captured.duplicates[update.id] ?: return
                if (!captured.request.validateSelected(token.cycle.item)) {
                    privateProgressExpiredState.value = true
                    return
                }
                if (!captured.session.completion(token, true)) {
                    if (privateProgressRequest?.session === captured.session &&
                        !captured.session.isCurrent(token.cycle)
                    ) {
                        privateProgressExpiredState.value = true
                    }
                    return
                }
            }
            if (!session.completion(true, manual = false)) updateChapter.await(update)
            saveContentSession(update.id, session)
            chapterList.firstOrNull { it.chapter.id == update.id }?.chapter?.read = true
        }
    }

    fun restartReadTimer() {
        chapterReadStartTime = Instant.now().toEpochMilli()
    }

    fun flushReadTimer(restart: Boolean = false) {
        flushPendingProgress()
        val occurredAtUtcMs = System.currentTimeMillis()
        val current = getCurrentChapter()
        if (current != null) {
            launchContentWrite(chapterId = current.chapter.id) {
                updateHistory(current, occurredAtUtcMs, restart)
            }
        } else if (restart) {
            restartReadTimer()
        }
    }

    /**
     * Saves the chapter last read history if incognito mode isn't on.
     */
    private suspend fun updateHistory(
        readerChapter: ReaderChapter,
        occurredAtUtcMs: Long,
        restartTimer: Boolean = false,
    ) = progressMutex.withLock {
        val chapter = readerChapter.chapter
        val session = try {
            contentSession(chapter.id!!)
        } catch (e: ContentConflictException) {
            eventChannel.trySend(Event.InitialChapterError(e))
            return@withLock
        }
        val readAt = Date(occurredAtUtcMs)
        val sessionReadDuration = chapterReadStartTime?.let { (occurredAtUtcMs - it).coerceAtLeast(0) } ?: 0
        if (!session.checkpoint(
                position = Position.Pages(chapter.last_page_read.toLong()),
                occurredAtUtcMs = occurredAtUtcMs,
                elapsedMs = sessionReadDuration,
                editionName = manga!!.title,
                itemName = chapter.name,
                historyActivity = false,
                updatePosition = false,
            )
        ) {
            upsertHistory.await(MangaHistoryUpdate(chapter.id!!, readAt, sessionReadDuration))
        }
        saveContentSession(chapter.id!!, session)
        chapterReadStartTime = if (restartTimer) occurredAtUtcMs else null
    }

    /**
     * Called from the activity to load and set the next chapter as active.
     */
    suspend fun loadNextChapter() {
        val nextChapter = state.value.viewerChapters?.nextChapter ?: return
        loadAdjacent(nextChapter)
    }

    /**
     * Called from the activity to load and set the previous chapter as active.
     */
    suspend fun loadPreviousChapter() {
        val prevChapter = state.value.viewerChapters?.prevChapter ?: return
        loadAdjacent(prevChapter)
    }

    /**
     * Returns the currently active chapter.
     */
    private fun getCurrentChapter(): ReaderChapter? {
        return state.value.currentChapter
    }

    fun getSource() = manga?.source?.let { sourceManager.getOrStub(it) } as? HttpSource

    fun getChapterUrl(): String? {
        val sChapter = getCurrentChapter()?.chapter ?: return null
        val source = getSource() ?: return null

        return try {
            source.getChapterUrl(sChapter)
        } catch (e: Exception) {
            if (!incognitoMode) logcat(LogPriority.ERROR, e)
            null
        }
    }

    /**
     * Bookmarks the currently active chapter.
     */
    fun toggleChapterBookmark() {
        if (privateProgressRequest != null && !privateProgressIsCurrent()) return
        val chapter = getCurrentChapter()?.chapter ?: return
        val request = privateProgressRequest
        val token = request?.let { privateCycles[chapter.id]?.let(it.session::checkpointToken) }
        if (request != null && token == null) return
        val bookmarked = !chapter.bookmark
        chapter.bookmark = bookmarked

        launchContentWrite(chapterId = chapter.id) {
            if (request != null) {
                val captured = requireNotNull(token)
                if (!request.validateSelected(captured.cycle.item)) {
                    if (privateProgressRequest === request) privateProgressExpiredState.value = true
                } else if (!request.session.mark(captured, bookmark = bookmarked)) {
                    request.session.marks(requireNotNull(chapter.id))?.bookmark?.let { current ->
                        chapter.bookmark = current
                        if (privateProgressRequest === request && getCurrentChapter()?.chapter?.id == chapter.id) {
                            mutableState.update { it.copy(bookmarked = current) }
                        }
                    }
                }
                return@launchContentWrite
            }
            val session = contentSession(chapter.id!!)
            if (!session.bookmark(bookmarked)) {
                updateChapter.await(ChapterUpdate(id = chapter.id!!, bookmark = bookmarked))
            }
            saveContentSession(chapter.id!!, session)
        }

        mutableState.update {
            it.copy(
                bookmarked = bookmarked,
            )
        }
    }

    /**
     * Returns the viewer position used by this manga or the default one.
     */
    fun getMangaReadingMode(resolveDefault: Boolean = true): Int {
        val default = readerPreferences.defaultReadingMode().get()
        val readingMode = ReadingMode.fromPreference(manga?.readingMode?.toInt())
        return when {
            resolveDefault && readingMode == ReadingMode.DEFAULT -> default
            else -> manga?.readingMode?.toInt() ?: default
        }
    }

    /**
     * Updates the viewer position for the open manga.
     */
    fun setMangaReadingMode(readingMode: ReadingMode) {
        val manga = manga ?: return
        if (incognitoMode) {
            val updatedManga = manga.copy(
                viewerFlags = updateViewerFlag(
                    manga.viewerFlags,
                    readingMode.flagValue.toLong(),
                    ReadingMode.MASK.toLong(),
                ),
            )
            val currChapters = state.value.viewerChapters
            if (currChapters != null) {
                val currChapter = currChapters.currChapter
                currChapter.requestedPage = currChapter.chapter.last_page_read
                mutableState.update {
                    it.copy(
                        manga = updatedManga,
                        viewerChapters = currChapters,
                    )
                }
                viewModelScope.launchIO {
                    eventChannel.send(Event.ReloadViewerChapters)
                }
            } else {
                mutableState.update { it.copy(manga = updatedManga) }
            }
            return
        }
        runBlocking(Dispatchers.IO) {
            setMangaViewerFlags.awaitSetReadingMode(
                manga.id,
                readingMode.flagValue.toLong(),
            )
            val currChapters = state.value.viewerChapters
            if (currChapters != null) {
                // Save current page
                val currChapter = currChapters.currChapter
                currChapter.requestedPage = currChapter.chapter.last_page_read

                mutableState.update {
                    it.copy(
                        manga = getManga.await(manga.id),
                        viewerChapters = currChapters,
                    )
                }
                eventChannel.send(Event.ReloadViewerChapters)
            }
        }
    }

    /**
     * Returns the orientation type used by this manga or the default one.
     */
    fun getMangaOrientation(resolveDefault: Boolean = true): Int {
        val default = readerPreferences.defaultOrientationType().get()
        val orientation = ReaderOrientation.fromPreference(manga?.readerOrientation?.toInt())
        return when {
            resolveDefault && orientation == ReaderOrientation.DEFAULT -> default
            else -> manga?.readerOrientation?.toInt() ?: default
        }
    }

    /**
     * Updates the orientation type for the open manga.
     */
    fun setMangaOrientationType(orientation: ReaderOrientation) {
        val manga = manga ?: return
        if (incognitoMode) {
            val updatedManga = manga.copy(
                viewerFlags = updateViewerFlag(
                    manga.viewerFlags,
                    orientation.flagValue.toLong(),
                    ReaderOrientation.MASK.toLong(),
                ),
            )
            val currChapters = state.value.viewerChapters
            if (currChapters != null) {
                val currChapter = currChapters.currChapter
                currChapter.requestedPage = currChapter.chapter.last_page_read
                mutableState.update {
                    it.copy(
                        manga = updatedManga,
                        viewerChapters = currChapters,
                    )
                }
                viewModelScope.launchIO {
                    eventChannel.send(Event.SetOrientation(getMangaOrientation()))
                    eventChannel.send(Event.ReloadViewerChapters)
                }
            } else {
                mutableState.update { it.copy(manga = updatedManga) }
                viewModelScope.launchIO {
                    eventChannel.send(Event.SetOrientation(getMangaOrientation()))
                }
            }
            return
        }
        viewModelScope.launchIO {
            setMangaViewerFlags.awaitSetOrientation(manga.id, orientation.flagValue.toLong())
            val currChapters = state.value.viewerChapters
            if (currChapters != null) {
                // Save current page
                val currChapter = currChapters.currChapter
                currChapter.requestedPage = currChapter.chapter.last_page_read

                mutableState.update {
                    it.copy(
                        manga = getManga.await(manga.id),
                        viewerChapters = currChapters,
                    )
                }
                eventChannel.send(Event.SetOrientation(getMangaOrientation()))
                eventChannel.send(Event.ReloadViewerChapters)
            }
        }
    }

    fun toggleCropBorders(): Boolean {
        val isPagerType = ReadingMode.isPagerType(getMangaReadingMode())
        if (incognitoMode) {
            val overlay = incognitoReaderPreferences
            var enabled = false
            mutableState.update { current ->
                if (isPagerType) {
                    val previous = overlay?.cropBorders()?.get()
                        ?: current.cropBordersPaged
                        ?: readerPreferences.cropBorders().get()
                    enabled = !previous
                    overlay?.cropBorders()?.set(enabled)
                    current.copy(cropBordersPaged = enabled)
                } else {
                    val previous = overlay?.cropBordersWebtoon()?.get()
                        ?: current.cropBordersWebtoon
                        ?: readerPreferences.cropBordersWebtoon().get()
                    enabled = !previous
                    overlay?.cropBordersWebtoon()?.set(enabled)
                    current.copy(cropBordersWebtoon = enabled)
                }
            }
            return enabled
        }
        return if (isPagerType) {
            readerPreferences.cropBorders().toggle()
        } else {
            readerPreferences.cropBordersWebtoon().toggle()
        }
    }

    private fun updateViewerFlag(current: Long, flag: Long, mask: Long): Long {
        return current and mask.inv() or (flag and mask)
    }

    internal fun seedSessionForTest(manga: Manga, incognito: Boolean) {
        privateSessionOrigin = incognito
        mutableState.update { it.copy(manga = manga) }
    }

    /**
     * Generate a filename for the given [manga] and [page]
     */
    private fun generateFilename(
        manga: Manga,
        page: ReaderPage,
    ): String {
        val chapter = page.chapter.chapter
        val filenameSuffix = " - ${page.number}"
        return DiskUtil.buildValidFilename(
            "${manga.title} - ${chapter.name}".takeBytes(
                DiskUtil.MAX_FILE_NAME_BYTES - filenameSuffix.byteSize(),
            ),
        ) + filenameSuffix
    }

    fun showMenus(visible: Boolean) {
        mutableState.update { it.copy(menuVisible = visible) }
    }

    fun showLoadingDialog() {
        mutableState.update { it.copy(dialog = Dialog.Loading) }
    }

    fun showSourcePausedDialog(
        target: SourcePauseTarget = SourcePauseTarget.InitialChapter,
        onlyWhenNoDialog: Boolean = false,
    ): Boolean {
        if (target is SourcePauseTarget.Page && !target.page.errorFlow.value.isSourceAccessError()) return false
        val source = manga?.source ?: return false
        val restriction = sourceRequests.mangaRestriction(source) ?: return false
        val updated = mutableState.updateAndGet {
            if (onlyWhenNoDialog &&
                (it.dialog != null || (target is SourcePauseTarget.Page && it.selectedPage !== target.page))
            ) {
                it
            } else {
                it.copy(dialog = Dialog.SourcePaused(restriction, target))
            }
        }
        return updated.dialog == Dialog.SourcePaused(restriction, target)
    }

    fun retryPage(page: ReaderPage) {
        if (!showSourcePausedDialog(SourcePauseTarget.Page(page))) page.chapter.pageLoader?.retryPage(page)
    }

    fun retryChapterPreload(chapter: ReaderChapter) {
        val error = (chapter.state as? ReaderChapter.State.Error)?.error
        val target = SourcePauseTarget.AdjacentChapter(chapter, activate = false)
        if (error.isSourceAccessError() && showSourcePausedDialog(target)) return
        viewModelScope.launchIO {
            preload(chapter)
            val newError = (chapter.state as? ReaderChapter.State.Error)?.error
            if (newError != null && newError.isSourceAccessError()) {
                showSourcePausedDialog(target)
            }
        }
    }

    fun getSourcePauseUrl(target: SourcePauseTarget, fallbackUrl: String?): String? {
        val source = getSource() ?: return fallbackUrl
        return when (target) {
            is SourcePauseTarget.Page -> {
                target.page.imageUrl?.takeIf { it.startsWith("http", true) }
                    ?: target.page.url.takeIf { it.startsWith("http", true) }
                    ?: fallbackUrl
                    ?: source.baseUrl
            }
            is SourcePauseTarget.AdjacentChapter -> {
                runCatching { source.getChapterUrl(target.chapter.chapter) }.getOrNull()
                    ?.takeIf { it.startsWith("http", true) }
                    ?: fallbackUrl
                    ?: source.baseUrl
            }
            SourcePauseTarget.InitialChapter -> {
                fallbackUrl
                    ?: manga?.let { runCatching { source.getMangaUrl(it.toSManga()) }.getOrNull() }
                    ?: source.baseUrl
            }
        }
    }

    fun onResumeFromWebView() {
        val source = manga?.source ?: return
        val dialog = state.value.dialog as? Dialog.SourcePaused
        if (dialog != null && dialog.restriction.challenge && sourceRequests.mangaRestriction(source) == null) {
            retrySourceFromReader()
            return
        }
        if (SourcePageLoadCoordinator.instance.isInRecoveryProbe(source) &&
            sourceRequests.mangaRestriction(source) == null
        ) {
            val selectedPage = state.value.selectedPage
            if (selectedPage != null &&
                selectedPage.status == Page.State.ERROR &&
                selectedPage.errorFlow.value.isSourceAccessError()
            ) {
                selectedPage.chapter.pageLoader?.retryPage(selectedPage)
            }
        }
    }

    fun retrySourceFromReader() {
        val dialog = state.value.dialog as? Dialog.SourcePaused ?: return
        val manga = manga ?: return
        val loader = loader ?: return
        val target = dialog.target
        if (target is SourcePauseTarget.Page && target.page.chapter.pageLoader?.isRecycled != false) {
            closeDialog()
            return
        }
        val restriction = sourceRequests.mangaRestriction(manga.source) ?: dialog.restriction
        if (!restriction.canRetry(System.currentTimeMillis())) {
            showSourcePausedDialog(target)
            return
        }
        mutableState.update { it.copy(dialog = Dialog.Loading) }
        viewModelScope.launchIO {
            try {
                if (restriction.forbidden &&
                    !sourceRequests.resumeForbidden(LibraryUpdateType.MANGA, manga.source)
                ) {
                    if (!showSourcePausedDialog(target)) {
                        reportSourceRetryError(
                            SourceRequestPausedException(
                                sourceRequests.deadline(LibraryUpdateType.MANGA, manga.source),
                            ),
                            target,
                        )
                    }
                    return@launchIO
                }
                if (restriction.challenge) {
                    sourceRequests.resumeChallenge(LibraryUpdateType.MANGA, manga.source)
                }
                SourcePageLoadCoordinator.instance.enterRecoveryProbe(manga.source)
                when (target) {
                    SourcePauseTarget.InitialChapter -> {
                        loadChapter(loader, chapterList.first { chapterId == it.chapter.id })
                    }
                    is SourcePauseTarget.AdjacentChapter -> {
                        if (target.activate) {
                            loadChapter(loader, target.chapter)
                        } else {
                            preload(target.chapter)
                            val preloadError = (target.chapter.state as? ReaderChapter.State.Error)?.error
                            if (preloadError != null) throw preloadError
                        }
                    }
                    is SourcePauseTarget.Page -> {
                        target.page.chapter.pageLoader?.retryPage(target.page)
                    }
                }
                closeDialog()
            } catch (error: Throwable) {
                if (error is CancellationException) throw error
                reportSourceRetryError(error, target)
            }
        }
    }

    private suspend fun reportSourceRetryError(error: Throwable, target: SourcePauseTarget) {
        when (target) {
            SourcePauseTarget.InitialChapter -> eventChannel.send(Event.InitialChapterError(error))
            is SourcePauseTarget.AdjacentChapter, is SourcePauseTarget.Page -> {
                if (!showSourcePausedDialog(target)) {
                    closeDialog()
                    eventChannel.send(Event.PageError(error))
                }
            }
        }
    }

    fun openReadingModeSelectDialog() {
        mutableState.update { it.copy(dialog = Dialog.ReadingModeSelect) }
    }

    fun openOrientationModeSelectDialog() {
        mutableState.update { it.copy(dialog = Dialog.OrientationModeSelect) }
    }

    fun openPageDialog(page: ReaderPage) {
        mutableState.update { it.copy(dialog = Dialog.PageActions(page)) }
    }

    fun openSettingsDialog() {
        mutableState.update { it.copy(dialog = Dialog.Settings) }
    }

    fun closeDialog() {
        mutableState.update { it.copy(dialog = null) }
    }

    fun setBrightnessOverlayValue(value: Int) {
        mutableState.update { it.copy(brightnessOverlayValue = value) }
    }

    /**
     * Saves the image of this the selected page on the pictures directory and notifies the UI of the result.
     * There's also a notification to allow sharing the image somewhere else or deleting it.
     */
    fun saveImage() {
        val page = (state.value.dialog as? Dialog.PageActions)?.page
        if (page?.status != Page.State.READY) return
        val manga = manga ?: return

        val context = Injekt.get<Application>()
        val notifier = SaveImageNotifier(context)
        notifier.onClear()

        val filename = generateFilename(manga, page)

        // Pictures directory.
        val relativePath = if (readerPreferences.folderPerManga().get()) {
            DiskUtil.buildValidFilename(
                manga.title,
            )
        } else {
            ""
        }

        // Copy file in background.
        viewModelScope.launchNonCancellable {
            try {
                val uri = imageSaver.save(
                    image = Image.Page(
                        inputStream = page.stream!!,
                        name = filename,
                        location = Location.Pictures.create(relativePath),
                    ),
                )
                withUIContext {
                    notifier.onComplete(uri)
                    eventChannel.send(Event.SavedImage(SaveImageResult.Success(uri)))
                }
            } catch (e: Throwable) {
                notifier.onError(e.message)
                eventChannel.send(Event.SavedImage(SaveImageResult.Error(e)))
            }
        }
    }

    /**
     * Shares the image of this the selected page and notifies the UI with the path of the file to share.
     * The image must be first copied to the internal partition because there are many possible
     * formats it can come from, like a zipped chapter, in which case it's not possible to directly
     * get a path to the file and it has to be decompressed somewhere first. Only the last shared
     * image will be kept so it won't be taking lots of internal disk space.
     */
    fun shareImage(copyToClipboard: Boolean) {
        val page = (state.value.dialog as? Dialog.PageActions)?.page
        if (page?.status != Page.State.READY) return
        val manga = manga ?: return

        val context = Injekt.get<Application>()
        val destDir = context.cacheImageDir

        val filename = generateFilename(manga, page)

        try {
            viewModelScope.launchNonCancellable {
                destDir.deleteRecursively()
                val uri = imageSaver.save(
                    image = Image.Page(
                        inputStream = page.stream!!,
                        name = filename,
                        location = Location.Cache,
                    ),
                )
                eventChannel.send(if (copyToClipboard) Event.CopyImage(uri) else Event.ShareImage(uri, page))
            }
        } catch (e: Throwable) {
            if (!incognitoMode) logcat(LogPriority.ERROR, e)
        }
    }

    /**
     * Sets the image of this the selected page as cover and notifies the UI of the result.
     */
    fun setAsCover() {
        val page = (state.value.dialog as? Dialog.PageActions)?.page
        if (page?.status != Page.State.READY) return
        val manga = manga ?: return
        val stream = page.stream ?: return

        viewModelScope.launchNonCancellable {
            val result = try {
                manga.editCover(Injekt.get(), stream())
                if (manga.isLocal() || manga.favorite) {
                    SetAsCoverResult.Success
                } else {
                    SetAsCoverResult.AddToLibraryFirst
                }
            } catch (e: Exception) {
                SetAsCoverResult.Error
            }
            eventChannel.send(Event.SetCoverResult(result))
        }
    }

    enum class SetAsCoverResult {
        Success,
        AddToLibraryFirst,
        Error,
    }

    sealed interface SaveImageResult {
        class Success(val uri: Uri) : SaveImageResult
        class Error(val error: Throwable) : SaveImageResult
    }

    /**
     * Starts the service that updates the last chapter read in sync services. This operation
     * will run in a background thread and errors are ignored.
     */
    private fun updateTrackChapterRead(readerChapter: ReaderChapter, permitsEffects: () -> Boolean) {
        if (incognitoMode || !permitsEffects()) return
        if (!trackPreferences.autoUpdateTrack().get()) return

        val manga = manga ?: return
        val context = Injekt.get<Application>()

        val chapterNumber = readerChapter.chapter.chapter_number.toDouble()
        if (!permitsEffects()) return
        viewModelScope.launchNonCancellable {
            trackChapter.await(context, manga.id, chapterNumber)
        }
    }

    /**
     * Enqueues this [chapter] to be deleted when [deletePendingChapters] is called. The download
     * manager handles persisting it across process deaths.
     */
    private suspend fun enqueueDeleteReadChapters(chapter: ReaderChapter, permitsEffects: () -> Boolean) {
        if (!chapter.chapter.read) return
        val manga = manga ?: return

        val completedChapter = chapter.chapter.toDomainChapter() ?: return
        val current = currentCompletedChapter(completedChapter, permitsEffects) {
            Injekt.get<ChapterRepository>().getChapterById(it)
        } ?: return
        viewModelScope.launchNonCancellable {
            downloadManager.enqueueChaptersToDelete(listOf(current), manga)
        }
    }

    /**
     * Deletes all the pending chapters. This operation will run in a background thread and errors
     * are ignored.
     */
    private fun deletePendingChapters() {
        viewModelScope.launchNonCancellable {
            downloadManager.deletePendingChapters()
        }
    }

    @Immutable
    data class State(
        val manga: Manga? = null,
        val viewerChapters: ViewerChapters? = null,
        val bookmarked: Boolean = false,
        val isLoadingAdjacentChapter: Boolean = false,
        val currentPage: Int = -1,
        val selectedPage: ReaderPage? = null,

        /**
         * Viewer used to display the pages (pager, webtoon, ...).
         */
        val viewer: Viewer? = null,
        val dialog: Dialog? = null,
        val menuVisible: Boolean = false,
        @IntRange(from = -100, to = 100) val brightnessOverlayValue: Int = 0,
        val cropBordersPaged: Boolean? = null,
        val cropBordersWebtoon: Boolean? = null,
    ) {
        val currentChapter: ReaderChapter?
            get() = viewerChapters?.currChapter

        val totalPages: Int
            get() = currentChapter?.pages?.size ?: -1
    }

    sealed interface SourcePauseTarget {
        data object InitialChapter : SourcePauseTarget
        data class AdjacentChapter(val chapter: ReaderChapter, val activate: Boolean = false) : SourcePauseTarget
        data class Page(val page: ReaderPage) : SourcePauseTarget

        fun shouldFinishOnDismiss(): Boolean = this is InitialChapter
    }

    sealed interface Dialog {
        data object Loading : Dialog
        data class SourcePaused(
            val restriction: SourceAccessRestriction,
            val target: SourcePauseTarget = SourcePauseTarget.InitialChapter,
        ) : Dialog
        data object Settings : Dialog
        data object ReadingModeSelect : Dialog
        data object OrientationModeSelect : Dialog
        data class PageActions(val page: ReaderPage) : Dialog
    }

    sealed interface Event {
        data class InitialChapterError(val error: Throwable) : Event
        data class PageError(val error: Throwable) : Event
        data object ReloadViewerChapters : Event
        data object PageChanged : Event
        data class SetOrientation(val orientation: Int) : Event
        data class SetCoverResult(val result: SetAsCoverResult) : Event

        data class SavedImage(val result: SaveImageResult) : Event
        data class ShareImage(val uri: Uri, val page: ReaderPage) : Event
        data class CopyImage(val uri: Uri) : Event
    }
}

internal class ReaderContentSessionStore(
    private val writes: LocalContentWriteQueue,
    private val openSession: suspend (chapterId: Long, resumeToken: String?) -> ContentSession,
    private val readResumeToken: (Long) -> String?,
    private val writeResumeToken: (Long, String?) -> Unit,
    private val clearResumeToken: (Long) -> Unit = { writeResumeToken(it, null) },
) {
    private val sessions = ConcurrentHashMap<Long, ContentSession>()
    private val inFlightWrites = ConcurrentHashMap<Long, Int>()
    private val mutex = Mutex()
    private var latestContinuationBasis: Set<String>? = null

    @Volatile
    private var protectedChapterIds: Set<Long>? = null

    fun cached(chapterId: Long): ContentSession? = sessions[chapterId]

    fun launchWrite(
        chapterId: Long,
        coalesceKey: Any? = null,
        block: suspend CoroutineScope.() -> Unit,
    ): Job {
        markWriteStarted(chapterId)
        var registered = false
        return try {
            val job = writes.launch(coalesceKey = coalesceKey, block = block)
            job.invokeOnCompletion { markWriteFinished(chapterId) }
            registered = true
            job
        } finally {
            if (!registered) markWriteFinished(chapterId)
        }
    }

    fun evictOutside(keepIds: Set<Long>): Job {
        val protected = keepIds.toSet()
        protectedChapterIds = protected
        return writes.launch {
            evictIdleLocked(protected)
        }
    }

    private fun markWriteStarted(chapterId: Long) {
        inFlightWrites.merge(chapterId, 1, Int::plus)
    }

    private fun markWriteFinished(chapterId: Long) {
        val remaining = inFlightWrites.compute(chapterId) { _, count ->
            val next = (count ?: 0) - 1
            if (next > 0) next else null
        }
        if (remaining == null) {
            val keepIds = protectedChapterIds
            if (keepIds != null && chapterId !in keepIds && sessions.containsKey(chapterId)) {
                evictOutside(keepIds)
            }
        }
    }

    private fun hasInFlightWrite(chapterId: Long): Boolean = (inFlightWrites[chapterId] ?: 0) > 0

    private suspend fun evictIdleLocked(fallbackKeepIds: Set<Long>) = mutex.withLock {
        val keepIds = protectedChapterIds ?: fallbackKeepIds
        for ((id, session) in sessions.entries.toList()) {
            if (id in keepIds || session.isPrivate || hasInFlightWrite(id)) continue
            if (sessions.remove(id, session)) {
                session.close()
                clearResumeToken(id)
            }
        }
    }

    suspend fun getOrOpen(chapterId: Long): ContentSession = mutex.withLock {
        val existing = sessions[chapterId]
        if (existing != null) {
            latestContinuationBasis?.let(existing::adoptContinuationBasis)
            return@withLock existing
        }
        val resumeToken = readResumeToken(chapterId)
        openSession(chapterId, resumeToken).also { session ->
            if (resumeToken != null) {
                latestContinuationBasis?.let(session::adoptContinuationBasis)
            } else if (latestContinuationBasis == null) {
                session.currentContinuationBasis().takeIf { it.isNotEmpty() }?.let {
                    latestContinuationBasis = it
                }
            }
            save(chapterId, session)
            sessions[chapterId] = session
        }
    }

    suspend fun openSerialized(chapterId: Long): ContentSession {
        val result = CompletableDeferred<ContentSession>()
        val job = launchWrite(chapterId) {
            try {
                result.complete(getOrOpen(chapterId))
            } catch (e: Throwable) {
                result.completeExceptionally(e)
                if (e is CancellationException) throw e
            }
        }
        job.invokeOnCompletion { cause ->
            if (!result.isCompleted) {
                result.completeExceptionally(cause ?: CancellationException("Content write queue closed"))
            }
        }
        return result.await()
    }

    suspend fun propagateContinuationBasis(source: ContentSession) {
        val latest = source.currentContinuationBasis()
        if (latest.isEmpty()) return
        mutex.withLock {
            latestContinuationBasis = latest
            sessions.forEach { (id, sibling) ->
                if (sibling !== source) {
                    sibling.adoptContinuationBasis(latest)
                    save(id, sibling)
                }
            }
        }
    }

    fun save(chapterId: Long, session: ContentSession) {
        if (!session.isPrivate) {
            writeResumeToken(chapterId, session.resumeToken())
        }
    }

    fun closePrivateImmediately() {
        sessions.values.forEach { it.close() }
    }

    suspend fun closeAll() {
        mutex.withLock {
            protectedChapterIds = null
            sessions.values.forEach { it.close() }
            sessions.clear()
            latestContinuationBasis = null
        }
    }
}
