package eu.kanade.tachiyomi.data.download.manga

import android.content.Context
import androidx.core.content.edit
import aniyomi.domain.sync.causal.SecondaryContentIdentity
import aniyomi.domain.sync.causal.Stack
import aniyomi.util.DataSaver
import aniyomi.util.DataSaver.Companion.getImage
import com.hippo.unifile.UniFile
import eu.kanade.domain.entries.manga.model.getComicInfo
import eu.kanade.domain.items.chapter.model.toSChapter
import eu.kanade.domain.source.service.SourcePreferences
import eu.kanade.domain.sync.LibrarySyncPlatform
import eu.kanade.tachiyomi.data.cache.ChapterCache
import eu.kanade.tachiyomi.data.download.CatalogDownloadAuthorization
import eu.kanade.tachiyomi.data.download.CatalogDownloadOrder
import eu.kanade.tachiyomi.data.download.DownloadStartState
import eu.kanade.tachiyomi.data.download.NotificationDownloadProof
import eu.kanade.tachiyomi.data.download.catalogOrderCurrent
import eu.kanade.tachiyomi.data.download.manga.model.MangaDownload
import eu.kanade.tachiyomi.data.library.LibraryUpdateType
import eu.kanade.tachiyomi.data.library.manga.MangaLibraryUpdateNotifier
import eu.kanade.tachiyomi.data.notification.NotificationHandler
import eu.kanade.tachiyomi.network.SourceRequestCoordinator
import eu.kanade.tachiyomi.network.requireSourceSuccess
import eu.kanade.tachiyomi.source.UnmeteredSource
import eu.kanade.tachiyomi.source.model.Page
import eu.kanade.tachiyomi.source.online.HttpSource
import eu.kanade.tachiyomi.util.storage.DiskUtil
import eu.kanade.tachiyomi.util.storage.DiskUtil.NOMEDIA_FILE
import eu.kanade.tachiyomi.util.storage.saveTo
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flatMapMerge
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.retryWhen
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.supervisorScope
import logcat.LogPriority
import mihon.core.archive.ZipWriter
import nl.adaptivity.xmlutil.serialization.XML
import okhttp3.Response
import okio.Buffer
import okio.ForwardingSource
import okio.Throttler
import okio.buffer
import tachiyomi.core.common.i18n.stringResource
import tachiyomi.core.common.storage.extension
import tachiyomi.core.common.util.lang.launchIO
import tachiyomi.core.common.util.lang.withIOContext
import tachiyomi.core.common.util.system.ImageUtil
import tachiyomi.core.common.util.system.logcat
import tachiyomi.core.metadata.comicinfo.COMIC_INFO_FILE
import tachiyomi.core.metadata.comicinfo.ComicInfo
import tachiyomi.data.Database
import tachiyomi.data.handlers.manga.MangaDatabaseHandler
import tachiyomi.domain.category.manga.interactor.GetMangaCategories
import tachiyomi.domain.download.service.DownloadPreferences
import tachiyomi.domain.entries.manga.model.Manga
import tachiyomi.domain.items.chapter.model.Chapter
import tachiyomi.domain.source.manga.service.MangaSourceManager
import tachiyomi.domain.track.manga.interactor.GetMangaTracks
import tachiyomi.i18n.MR
import tachiyomi.i18n.aniyomi.AYMR
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.get
import java.io.File
import java.io.IOException
import java.text.DateFormat
import java.util.Date
import java.util.Locale

/**
 * This class is the one in charge of downloading chapters.
 *
 * Its queue contains the list of chapters to download. In order to download them, the downloader
 * subscription must be running and the list of chapters must be sent to them by [downloadsRelay].
 *
 * The queue manipulation must be done in one thread (currently the main thread) to avoid unexpected
 * behavior, but it's safe to read it from multiple threads.
 */
class MangaDownloader(
    private val context: Context,
    private val provider: MangaDownloadProvider,
    private val cache: MangaDownloadCache,
    private val sourceManager: MangaSourceManager = Injekt.get(),
    private val chapterCache: ChapterCache = Injekt.get(),
    private val downloadPreferences: DownloadPreferences = Injekt.get(),
    private val xml: XML = Injekt.get(),
    private val getCategories: GetMangaCategories = Injekt.get(),
    private val getMangaTracks: GetMangaTracks = Injekt.get(),
    // SY -->
    private val sourcePreferences: SourcePreferences = Injekt.get(),
    // SY <--
) {

    /**
     * Store for persisting downloads across restarts.
     */
    private val store = MangaDownloadStore(context)
    private val smartStore = context.getSharedPreferences(
        LibrarySyncPlatform.privateStoreName("smart_manga_downloads"),
        Context.MODE_PRIVATE,
    )
    private val startState = DownloadStartState(smartStore)
    private val limiter = MangaDownloadLimiter(smartStore, downloadPreferences)
    private val sourceRequests: SourceRequestCoordinator by lazy { Injekt.get() }
    private val restored = CompletableDeferred<Unit>()

    suspend fun awaitRestored() = restored.await()

    /**
     * Queue where active downloads are kept.
     */
    private val _queueState = MutableStateFlow<List<MangaDownload>>(emptyList())
    val queueState = _queueState.asStateFlow()

    /**
     * Notifier for the downloader state and progress.
     */
    private val notifier by lazy { MangaDownloadNotifier(context) }

    /**
     * The throttler used to control the download speed.
     */
    private val throttler = Throttler()

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var downloaderJob: Job? = null
    private var workerOwner: String? = null

    /**
     * Whether the downloader is running.
     */
    val isRunning: Boolean
        get() = downloaderJob?.isActive ?: false

    /**
     * Whether the downloader is paused
     */
    @Volatile
    var isPaused: Boolean = false

    init {
        // Restoring hits the database once per queued manga, so keep it off the main thread
        scope.launchIO {
            try {
                sourceManager.isInitialized.first { it }
                store.restore { addAllToQueue(it, preserveErrors = true) }
            } finally {
                restored.complete(Unit)
            }
        }
    }

    /**
     * Starts the downloader. It doesn't do anything if it's already running or there isn't anything
     * to download.
     *
     * @return true if the downloader is started, false otherwise.
     */
    @Synchronized
    fun start(automatic: Boolean = false, owner: String? = null): Boolean {
        if (automatic && !startState.canStartAutomatically()) return false
        if (isRunning || queueState.value.isEmpty()) {
            return false
        }

        val pending = queueState.value.filter {
            it.status != MangaDownload.State.DOWNLOADED && (!automatic || it.status != MangaDownload.State.ERROR)
        }
        if (pending.isEmpty()) return false
        pending.forEach {
            if (it.status != MangaDownload.State.QUEUE) {
                it.status = MangaDownload.State.QUEUE
                store.update(it)
            }
        }

        isPaused = false
        workerOwner = owner
        smartStore.edit { putBoolean("resume", true) }
        MangaDownloadResumeJob.cancel(context)

        launchDownloaderJob()

        return pending.isNotEmpty()
    }

    /**
     * Stops the downloader.
     */
    @Synchronized
    fun stop(reason: String? = null) {
        smartStore.edit { putBoolean("resume", false) }
        MangaDownloadResumeJob.cancel(context)
        cancelDownloaderJob()
        queueState.value
            .filter { it.status == MangaDownload.State.DOWNLOADING }
            .forEach { it.status = MangaDownload.State.ERROR }

        if (reason != null) {
            notifier.onWarning(reason)
            return
        }

        if (isPaused && queueState.value.isNotEmpty()) {
            notifier.onPaused()
        } else {
            notifier.onComplete()
        }

        isPaused = false

        MangaDownloadJob.stop(context)
    }

    /**
     * Pauses the downloader
     */
    @Synchronized
    fun pause() {
        smartStore.edit { putBoolean("resume", false) }
        MangaDownloadResumeJob.cancel(context)
        cancelDownloaderJob()
        queueState.value
            .filter { it.status == MangaDownload.State.DOWNLOADING }
            .forEach { it.status = MangaDownload.State.QUEUE }
        isPaused = true
    }

    /**
     * Removes everything from the queue.
     */
    @Synchronized
    fun clearQueue() {
        smartStore.edit { putBoolean("resume", false) }
        MangaDownloadResumeJob.cancel(context)
        cancelDownloaderJob()

        internalClearQueue()
        notifier.dismissProgress()
    }

    /**
     * Prepares the subscriptions to start downloading.
     */
    private fun launchDownloaderJob() {
        if (isRunning) return

        downloaderJob = scope.launch {
            supervisorScope {
                val jobs = mutableMapOf<MangaDownload, Job>()
                while (isActive) {
                    jobs.entries.removeAll { !it.value.isActive }
                    val pending = queueState.value.filter {
                        it.status.value <= MangaDownload.State.DOWNLOADING.value
                    }
                    jobs.filterKeys { it !in pending }.values.forEach { it.cancel() }
                    val groups = pending.groupBy { it.source.id }
                    val now = System.currentTimeMillis()
                    groups.forEach { (source, downloads) ->
                        val message = waitingMessage(source)
                        downloads.forEach { it.waitingMessage.value = message }
                    }
                    val activeSources = jobs.filterValues { it.isActive }.keys.map { it.source.id }.toSet()
                    groups.entries.asSequence()
                        .filter { (source, _) -> source !in activeSources && limiter.ready(source) }
                        .take((5 - activeSources.size).coerceAtLeast(0))
                        .forEach { (_, downloads) ->
                            val download = downloads.first()
                            jobs[download] = launchDownloadJob(download)
                        }
                    if (pending.isEmpty() && jobs.values.none { it.isActive }) {
                        stop()
                        return@supervisorScope
                    }
                    if (pending.isNotEmpty() && jobs.values.none { it.isActive }) {
                        val wakeAt = groups.keys.filterNot { limiter.blocked(it) }
                            .minOfOrNull { limiter.deadline(it) }
                        if (wakeAt == null || wakeAt - now > FOREGROUND_WAIT_LIMIT_MS) {
                            suspendUntilReady(wakeAt)
                            return@supervisorScope
                        }
                    }
                    delay(500)
                }
            }
        }
    }

    private fun waitingMessage(source: Long): String? = when {
        limiter.forbidden(source) -> context.stringResource(AYMR.strings.smart_download_forbidden)
        limiter.blocked(source) -> context.stringResource(AYMR.strings.smart_download_challenge)
        limiter.deadline(source) > System.currentTimeMillis() -> context.stringResource(
            AYMR.strings.smart_download_waiting,
            DateFormat.getDateTimeInstance(DateFormat.SHORT, DateFormat.MEDIUM)
                .format(Date(limiter.deadline(source))),
        )
        else -> null
    }

    @Synchronized
    fun onWorkerStopped(owner: String) {
        if (workerOwner == owner && isRunning) {
            suspendForNetwork(context.stringResource(AYMR.strings.download_paused))
        }
    }

    @Synchronized
    fun suspendForNetwork(reason: String) {
        if (!smartStore.getBoolean("resume", false)) return
        if (!limiter.enabled) {
            stop(reason)
            return
        }
        cancelDownloaderJob()
        queueState.value.filter { it.status == MangaDownload.State.DOWNLOADING }
            .forEach { it.status = MangaDownload.State.QUEUE }
        smartStore.edit { putBoolean("resume", true) }
        MangaDownloadResumeJob.schedule(context, System.currentTimeMillis() + 30_000)
        notifier.onWaiting(reason, automatic = true)
    }

    @Synchronized
    private fun suspendUntilReady(wakeAt: Long?) {
        if (!smartStore.getBoolean("resume", false)) return
        if (wakeAt != null) MangaDownloadResumeJob.schedule(context, wakeAt)
        notifier.onWaiting(
            queueState.value.firstNotNullOfOrNull { it.waitingMessage.value }.orEmpty(),
            automatic = wakeAt != null,
        )
        MangaDownloadJob.stop(context)
        cancelDownloaderJob()
    }

    fun resumeChallenges() {
        startState.resumeManually()
        limiter.resumeChallenges()
    }

    fun prepareAutomaticStart(): Boolean {
        val hasPending = queueState.value.any {
            it.status != MangaDownload.State.ERROR && it.status != MangaDownload.State.DOWNLOADED
        }
        return hasPending && startState.prepareAutomaticStart()
    }

    fun pauseByUser() {
        startState.pauseByUser()
        pause()
    }

    private fun CoroutineScope.launchDownloadJob(download: MangaDownload) = launchIO {
        try {
            val order = download.catalogOrder
            if (order != null &&
                !Injekt.get<MangaDatabaseHandler>().catalogOrderCurrent(
                    order,
                    download.manga.id,
                    download.chapter.id,
                )
            ) {
                removeFromQueue(download)
                return@launchIO
            }
            downloadChapter(download)
            if (download.status == MangaDownload.State.DOWNLOADED) {
                limiter.completed(download.source.id)
                removeFromQueue(download)
            }
        } catch (e: Throwable) {
            if (e is CancellationException) throw e
            logcat(LogPriority.ERROR, e)
            notifier.onError(e.message)
            stop()
        }
    }

    private suspend fun <T> sourceRequest(source: Long, block: suspend () -> T): T {
        return sourceRequests.withRequest(LibraryUpdateType.MANGA, source) {
            limiter.beforeRequest(source)
            try {
                block()
            } catch (error: Throwable) {
                if (error is CancellationException) throw error
                currentCoroutineContext().ensureActive()
                if (limiter.defer(source, error, networkFailure = true)) throw SourceDownloadWaiting()
                throw error
            }
        }
    }

    private fun deferDownload(download: MangaDownload, error: Throwable): Boolean {
        if (!limiter.defer(download.source.id, error)) return false
        download.status = MangaDownload.State.QUEUE
        return true
    }

    /**
     * Destroys the downloader subscriptions.
     */
    private fun cancelDownloaderJob() {
        downloaderJob?.cancel()
        downloaderJob = null
    }

    /**
     * Creates a download object for every chapter and adds them to the downloads queue.
     *
     * @param manga the manga of the chapters to download.
     * @param chapters the list of chapters to download.
     * @param autoStart whether to start the downloader after enqueing the chapters.
     */
    fun queueChapters(
        manga: Manga,
        chapters: List<Chapter>,
        autoStart: Boolean,
        isCurrent: () -> Boolean = { true },
    ) = queueChaptersInternal(manga, chapters, autoStart, isCurrent, null)

    fun queueChapters(
        manga: Manga,
        chapters: List<Chapter>,
        autoStart: Boolean,
        isCurrent: () -> Boolean,
        notificationProofs: Map<Long, NotificationDownloadProof>,
    ) = queueChaptersInternal(manga, chapters, autoStart, isCurrent, notificationProofs)

    internal suspend fun queueNewChapters(
        manga: Manga,
        chapters: List<Chapter>,
        observed: List<SecondaryContentIdentity>,
        isCurrent: () -> Boolean,
        validateEdition: Database.() -> Unit,
    ): Boolean {
        if (chapters.isEmpty() || !isCurrent()) return false
        awaitRestored()
        val identities = observed.associateBy { it.itemId }
        val prepared = prepareChapters(manga, chapters, null)
        if (prepared.isEmpty()) return false
        val selected = prepared.map { download ->
            identities[download.chapter.id]?.takeIf {
                it.editionId == manga.id &&
                    it.sourceId == manga.source &&
                    it.url == manga.url &&
                    it.itemUrl == download.chapter.url
            } ?: return false
        }
        val downloads = prepared.zip(selected) { download, identity ->
            download.copy(catalogOrder = CatalogDownloadOrder.from(identity))
        }
        return CatalogDownloadAuthorization(downloadPreferences).enqueueManga(
            Injekt.get<MangaDatabaseHandler>(),
            selected,
            isCurrent,
            validateEdition,
        ) { ids ->
            addAllToQueue(downloads.filter { it.chapter.id in ids }, onlyNew = true)
        }
    }

    private fun queueChaptersInternal(
        manga: Manga,
        chapters: List<Chapter>,
        autoStart: Boolean,
        isCurrent: () -> Boolean,
        notificationProofs: Map<Long, NotificationDownloadProof>?,
    ) {
        if (chapters.isEmpty() || !isCurrent()) return
        if (notificationProofs != null &&
            chapters.any { chapter ->
                notificationProofs[chapter.id]?.matches(
                    Stack.MANGA,
                    manga.id,
                    manga.source,
                    manga.url,
                    chapter.id,
                    chapter.url,
                ) != true
            }
        ) {
            return
        }

        val wasEmpty = queueState.value.isEmpty()
        val chaptersToQueue = prepareChapters(manga, chapters, notificationProofs)

        if (chaptersToQueue.isNotEmpty() && isCurrent()) {
            if (!addAllToQueue(chaptersToQueue, onlyNew = true)) return

            if (!isCurrent()) return

            // Start downloader if needed
            if (autoStart && wasEmpty) {
                val queuedDownloads = queueState.value.count { it: MangaDownload -> it.source !is UnmeteredSource }
                val maxDownloadsFromSource = queueState.value
                    .groupBy { it.source }
                    .filterKeys { it !is UnmeteredSource }
                    .maxOfOrNull { it.value.size }
                    ?: 0
                if (
                    queuedDownloads > DOWNLOADS_QUEUED_WARNING_THRESHOLD ||
                    maxDownloadsFromSource > CHAPTERS_PER_SOURCE_QUEUE_WARNING_THRESHOLD
                ) {
                    notifier.onWarning(
                        context.stringResource(AYMR.strings.download_queue_size_warning),
                        WARNING_NOTIF_TIMEOUT_MS,
                        NotificationHandler.openUrl(context, MangaLibraryUpdateNotifier.HELP_WARNING_URL),
                    )
                }
                if (prepareAutomaticStart()) MangaDownloadJob.start(context, automatic = true)
            } else if (autoStart && smartStore.getBoolean("resume", false) && !isRunning) {
                MangaDownloadJob.start(context, automatic = true)
            }
        }
    }

    private fun prepareChapters(
        manga: Manga,
        chapters: List<Chapter>,
        notificationProofs: Map<Long, NotificationDownloadProof>?,
    ): List<MangaDownload> {
        val source = sourceManager.get(manga.source) as? HttpSource ?: return emptyList()
        // Listing the manga directory once beats walking the tree per chapter, which costs a
        // provider query per level on SAF storage.
        val downloadedDirNames = provider.findMangaDir(manga.title, source)
            ?.listFiles().orEmpty()
            .mapNotNullTo(hashSetOf()) { it.name }
        val queuedChapterIds = queueState.value.mapTo(hashSetOf()) { it.chapter.id }
        return chapters.asSequence()
            // Filter out those already downloaded.
            .filter { chapter ->
                provider.getValidChapterDirNames(chapter.name, chapter.scanlator)
                    .none { it in downloadedDirNames }
            }
            // Add chapters to queue from the start.
            .sortedByDescending { it.sourceOrder }
            // Filter out those already enqueued.
            .filter { it.id !in queuedChapterIds }
            // Create a download for each one.
            .map { MangaDownload(source, manga, it, notificationProofs?.getValue(it.id)) }
            .toList()
    }

    /**
     * Downloads a chapter.
     *
     * @param download the chapter to be downloaded.
     */
    private suspend fun downloadChapter(download: MangaDownload) {
        val mangaDir = provider.getMangaDir(download.manga.title, download.source)

        val availSpace = DiskUtil.getAvailableStorageSpace(mangaDir)
        if (availSpace != -1L && availSpace < MIN_DISK_SPACE) {
            download.status = MangaDownload.State.ERROR
            store.update(download)
            notifier.onError(
                context.stringResource(AYMR.strings.download_insufficient_space),
                download.chapter.name,
                download.manga.title,
                download.manga.id,
            )
            return
        }

        val chapterDirname = provider.getChapterDirName(download.chapter.name, download.chapter.scanlator)
        val tmpDir = mangaDir.createDirectory(chapterDirname + TMP_DIR_SUFFIX)!!

        try {
            // If the page list already exists, start from the file
            val pageList = download.pages ?: run {
                // Otherwise, pull page list from network and add them to download object
                val pages = sourceRequest(download.source.id) {
                    download.source.getPageList(download.chapter.toSChapter())
                }

                if (pages.isEmpty()) {
                    throw Exception(context.stringResource(MR.strings.page_list_empty_error))
                }
                // Don't trust index from source
                val reIndexedPages = pages.mapIndexed { index, page ->
                    Page(
                        index,
                        page.url,
                        page.imageUrl,
                        page.uri,
                    )
                }
                download.pages = reIndexedPages
                reIndexedPages
            }

            val dataSaver = if (sourcePreferences.dataSaverDownloader().get()) {
                DataSaver(download.source, sourcePreferences)
            } else {
                DataSaver.NoOp
            }

            // A page only ever writes its own file, so one listing here covers the whole chapter:
            // whatever survives the temp-file cleanup came from a previous, interrupted attempt.
            val (tmpFiles, existingImages) = tmpDir.listFiles().orEmpty().partition { it.extension == "tmp" }
            tmpFiles.forEach { it.delete() }

            download.status = MangaDownload.State.DOWNLOADING

            // Start downloading images, consider we can have downloaded images already
            // Extensions may resolve multiple requests internally; serialize page operations in smart mode.
            pageList.asFlow()
                .flatMapMerge(concurrency = if (limiter.enabled) 1 else 2) { page ->
                    flow {
                        // Fetch image URL if necessary
                        if (page.imageUrl.isNullOrEmpty()) {
                            page.status = Page.State.LOAD_PAGE
                            try {
                                page.imageUrl = sourceRequest(download.source.id) { download.source.getImageUrl(page) }
                            } catch (e: Throwable) {
                                if (e is CancellationException) throw e
                                if (deferDownload(download, e)) throw SourceDownloadWaiting()
                                page.status = Page.State.ERROR
                            }
                        }

                        withIOContext { getOrDownloadImage(page, download, tmpDir, existingImages, dataSaver) }
                        emit(page)
                    }.flowOn(Dispatchers.IO)
                }
                .collect {
                    // Do when page is downloaded.
                    notifier.onProgressChange(download)
                }

            // Do after download completes
            if (!isDownloadSuccessful(download, tmpDir)) {
                download.status = MangaDownload.State.ERROR
                store.update(download)
                return
            }

            createComicInfoFile(
                tmpDir,
                download.manga,
                download.chapter,
                download.source,
            )

            // Only rename the directory if it's downloaded
            if (downloadPreferences.saveChaptersAsCBZ().get()) {
                archiveChapter(mangaDir, chapterDirname, tmpDir)
            } else {
                tmpDir.renameTo(chapterDirname)
            }
            cache.addChapter(chapterDirname, mangaDir, download.manga)

            DiskUtil.createNoMediaFile(tmpDir, context)

            download.status = MangaDownload.State.DOWNLOADED
        } catch (error: Throwable) {
            if (error is CancellationException) throw error
            if (deferDownload(download, error)) {
                when {
                    limiter.forbidden(download.source.id) -> notifier.onWarning(
                        context.stringResource(AYMR.strings.smart_download_forbidden),
                    )
                    limiter.blocked(download.source.id) -> notifier.onSourceChallenge(download)
                }
                return
            }
            // If the page list threw, it will resume here
            logcat(LogPriority.ERROR, error)
            download.status = MangaDownload.State.ERROR
            store.update(download)
            notifier.onError(error.message, download.chapter.name, download.manga.title, download.manga.id)
        }
    }

    /**
     * Gets the image from the filesystem if it exists or downloads it otherwise.
     *
     * @param page the page to download.
     * @param download the download of the page.
     * @param tmpDir the temporary directory of the download.
     */
    private suspend fun getOrDownloadImage(
        page: Page,
        download: MangaDownload,
        tmpDir: UniFile,
        existingImages: List<UniFile>,
        dataSaver: DataSaver,
    ) {
        // If the image URL is empty, do nothing
        if (page.imageUrl == null) {
            return
        }

        val digitCount = (download.pages?.size ?: 0).toString().length.coerceAtLeast(3)
        val filename = "%0${digitCount}d".format(Locale.ENGLISH, page.number)

        // Try to find the image file
        val imageFile = existingImages.firstOrNull {
            val name = it.name.orEmpty()
            name.startsWith("$filename.") || name.startsWith("${filename}__001")
        }

        try {
            // If the image is already downloaded, do nothing. Otherwise download from network
            val file = when {
                imageFile != null -> imageFile
                chapterCache.isImageInCache(page.imageUrl!!) -> copyImageFromCache(
                    chapterCache.getImageFile(page.imageUrl!!),
                    tmpDir,
                    filename,
                )
                else -> downloadImage(page, download.source, tmpDir, filename, dataSaver)
            }

            // When the page is ready, set page path, progress (just in case) and status
            splitTallImageIfNeeded(file, filename, tmpDir)
            page.uri = file.uri
            page.progress = 100
            page.status = Page.State.READY
        } catch (e: Throwable) {
            if (e is CancellationException) throw e
            if (deferDownload(download, e)) throw SourceDownloadWaiting()
            // Mark this page as error and allow to download the remaining
            page.progress = 0
            page.status = Page.State.ERROR
            notifier.onError(e.message, download.chapter.name, download.manga.title, download.manga.id)
        }
    }

    /**
     * Downloads the image from network to a file in tmpDir.
     *
     * @param page the page to download.
     * @param source the source of the page.
     * @param tmpDir the temporary directory of the download.
     * @param filename the filename of the image.
     */
    private suspend fun downloadImage(
        page: Page,
        source: HttpSource,
        tmpDir: UniFile,
        filename: String,
        dataSaver: DataSaver,
    ): UniFile {
        page.status = Page.State.DOWNLOAD_IMAGE
        page.progress = 0
        return flow {
            val response = sourceRequest(source.id) {
                source.getImage(page, dataSaver).requireSourceSuccess()
            }
            val file = tmpDir.createFile("$filename.tmp")!!
            try {
                throttler.apply {
                    bytesPerSecond(downloadPreferences.downloadSpeedLimit().get().toLong() * 1024)
                }
                val networkSource = object : ForwardingSource(response.body.source()) {
                    override fun read(sink: Buffer, byteCount: Long): Long = try {
                        super.read(sink, byteCount)
                    } catch (error: IOException) {
                        throw SourceNetworkException(error)
                    }
                }
                val throttledSource = throttler.source(networkSource).buffer()
                throttledSource.saveTo(file.openOutputStream())
                throttledSource.close()
                val extension = getImageExtension(response, file)
                file.renameTo("$filename.$extension")
            } catch (e: Exception) {
                response.close()
                file.delete()
                currentCoroutineContext().ensureActive()
                throw e
            }
            emit(file)
        }
            // Source pauses must reach the queue without retrying this image.
            .retryWhen { error, attempt ->
                if (error is CancellationException) throw error
                val retry = limiter.canRetryImage(error, attempt)
                if (retry) delay((2L shl attempt.toInt()) * 1000)
                retry
            }
            .flowOn(Dispatchers.IO)
            .first()
    }

    /**
     * Copies the image from cache to file in tmpDir.
     *
     * @param cacheFile the file from cache.
     * @param tmpDir the temporary directory of the download.
     * @param filename the filename of the image.
     */
    private fun copyImageFromCache(cacheFile: File, tmpDir: UniFile, filename: String): UniFile {
        val tmpFile = tmpDir.createFile("$filename.tmp")!!
        cacheFile.inputStream().use { input ->
            tmpFile.openOutputStream().use { output ->
                input.copyTo(output)
            }
        }
        val extension = ImageUtil.findImageType(cacheFile.inputStream()) ?: return tmpFile
        tmpFile.renameTo("$filename.${extension.extension}")
        cacheFile.delete()
        return tmpFile
    }

    /**
     * Returns the extension of the downloaded image from the network response, or if it's null,
     * analyze the file. If everything fails, assume it's a jpg.
     *
     * @param response the network response of the image.
     * @param file the file where the image is already downloaded.
     */
    private fun getImageExtension(response: Response, file: UniFile): String {
        val mime = response.body.contentType()?.run { if (type == "image") "image/$subtype" else null }
        return ImageUtil.getExtensionFromMimeType(mime) { file.openInputStream() }
    }

    private fun splitTallImageIfNeeded(imageFile: UniFile, filenamePrefix: String, tmpDir: UniFile) {
        if (!downloadPreferences.splitTallImages().get()) return

        // A page split by a previous attempt keeps the "<prefix>__NNN" naming, so leave it alone
        if (imageFile.name.orEmpty().startsWith("${filenamePrefix}__")) return

        try {
            ImageUtil.splitTallImage(tmpDir, imageFile, filenamePrefix)
        } catch (e: Exception) {
            logcat(LogPriority.ERROR, e) { "Failed to split downloaded image" }
        }
    }

    /**
     * Checks if the download was successful.
     *
     * @param download the download to check.
     * @param tmpDir the directory where the download is currently stored.
     */
    private fun isDownloadSuccessful(
        download: MangaDownload,
        tmpDir: UniFile,
    ): Boolean {
        // Page list hasn't been initialized
        val downloadPageCount = download.pages?.size ?: return false
        // Ensure that all pages have been downloaded
        if (download.downloadedImages != downloadPageCount) {
            return false
        }
        // Ensure that the chapter folder has all the pages
        val downloadedImagesCount = tmpDir.listFiles().orEmpty().count {
            val fileName = it.name.orEmpty()
            when {
                fileName in listOf(COMIC_INFO_FILE, NOMEDIA_FILE) -> false
                fileName.endsWith(".tmp") -> false
                // Only count the first split page and not the others
                fileName.contains("__") && !fileName.endsWith("__001.jpg") -> false
                else -> true
            }
        }
        return downloadedImagesCount == downloadPageCount
    }

    /**
     * Archive the chapter pages as a CBZ.
     */
    private fun archiveChapter(
        mangaDir: UniFile,
        dirname: String,
        tmpDir: UniFile,
    ) {
        val zip = mangaDir.createFile("$dirname.cbz$TMP_DIR_SUFFIX")!!
        ZipWriter(context, zip).use { writer ->
            tmpDir.listFiles()?.forEach { file ->
                writer.write(file)
            }
        }
        zip.renameTo("$dirname.cbz")
        tmpDir.delete()
    }

    /**
     * Creates a ComicInfo.xml file inside the given directory.
     */
    private suspend fun createComicInfoFile(
        dir: UniFile,
        manga: Manga,
        chapter: Chapter,
        source: HttpSource,
    ) {
        val categories = getCategories.await(manga.id).map { it.name.trim() }.takeUnless { it.isEmpty() }
        val urls = getMangaTracks.await(manga.id)
            .mapNotNull { track ->
                track.remoteUrl.takeUnless { url -> url.isBlank() }?.trim()
            }
            .plus(source.getChapterUrl(chapter.toSChapter()).trim())
            .distinct()

        val comicInfo = getComicInfo(
            manga,
            chapter,
            urls,
            categories,
            source.name,
        )

        // Remove the old file
        dir.findFile(COMIC_INFO_FILE)?.delete()
        dir.createFile(COMIC_INFO_FILE)!!.openOutputStream().use {
            val comicInfoString = xml.encodeToString(ComicInfo.serializer(), comicInfo)
            it.write(comicInfoString.toByteArray())
        }
    }

    private fun addAllToQueue(
        downloads: List<MangaDownload>,
        preserveErrors: Boolean = false,
        onlyNew: Boolean = false,
    ): Boolean = store.withQueueLock {
        val queue = _queueState.value
        val selected = if (onlyNew) {
            val queued = queue.mapTo(hashSetOf()) { it.chapter.id }
            if (downloads.any { it.catalogOrder != null }) queued.addAll(store.storedItemIds())
            downloads.filter { queued.add(it.chapter.id) }
        } else {
            downloads
        }
        if (selected.isEmpty()) return@withQueueLock false
        selected.forEach { download ->
            download.waitingMessage.value = waitingMessage(download.source.id)
            if (!preserveErrors || download.status != MangaDownload.State.ERROR) {
                download.status = MangaDownload.State.QUEUE
            }
        }
        store.addAll(selected)
        _queueState.value = queue + selected
        true
    }

    private fun removeFromQueue(download: MangaDownload) {
        store.withQueueLock {
            val queue = _queueState.value
            if (queue.none { it === download }) return@withQueueLock
            store.remove(download)
            if (download.status == MangaDownload.State.DOWNLOADING || download.status == MangaDownload.State.QUEUE) {
                download.status = MangaDownload.State.NOT_DOWNLOADED
            }
            _queueState.value = queue.filterNot { it === download }
        }
    }

    private fun removeFromQueueIf(predicate: (MangaDownload) -> Boolean) {
        store.withQueueLock {
            val queue = _queueState.value
            val downloads = queue.filter { predicate(it) }
            store.removeAll(downloads)
            downloads.forEach { download ->
                if (download.status == MangaDownload.State.DOWNLOADING ||
                    download.status == MangaDownload.State.QUEUE
                ) {
                    download.status = MangaDownload.State.NOT_DOWNLOADED
                }
            }
            _queueState.value = queue - downloads.toSet()
        }
    }

    fun removeFromQueue(chapters: List<Chapter>) {
        val chapterIds = chapters.map { it.id }
        removeFromQueueIf { it.chapter.id in chapterIds }
    }

    fun removeFromQueue(manga: Manga) {
        removeFromQueueIf { it.manga.id == manga.id }
    }

    private fun internalClearQueue() {
        store.withQueueLock {
            _queueState.value.forEach { download ->
                if (download.status == MangaDownload.State.DOWNLOADING ||
                    download.status == MangaDownload.State.QUEUE
                ) {
                    download.status = MangaDownload.State.NOT_DOWNLOADED
                }
            }
            store.clear()
            _queueState.value = emptyList()
        }
    }

    fun updateQueue(downloads: List<MangaDownload>) {
        val wasRunning = isRunning || smartStore.getBoolean("resume", false)

        if (downloads.isEmpty()) {
            clearQueue()
            stop()
            return
        }

        pause()
        store.withQueueLock {
            val admitted = _queueState.value.filter { it.catalogOrder != null || it.notificationProof != null }
                .associateBy { it.chapter.id }
            val reordered = downloads.map { admitted[it.chapter.id] ?: it }.distinctBy { it.chapter.id }
            internalClearQueue()
            addAllToQueue(reordered, preserveErrors = true)
        }

        if (wasRunning) {
            smartStore.edit { putBoolean("resume", true) }
            MangaDownloadJob.start(context, automatic = true)
        }
    }

    companion object {
        const val TMP_DIR_SUFFIX = "_tmp"
        const val WARNING_NOTIF_TIMEOUT_MS = 30_000L
        const val CHAPTERS_PER_SOURCE_QUEUE_WARNING_THRESHOLD = 15
        private const val DOWNLOADS_QUEUED_WARNING_THRESHOLD = 30

        // Android may batch background jobs, so keep short rests in the foreground worker.
        private const val FOREGROUND_WAIT_LIMIT_MS = 180_000L
    }
}

// Arbitrary minimum required space to start a download: 200 MB
private const val MIN_DISK_SPACE = 200L * 1024 * 1024
