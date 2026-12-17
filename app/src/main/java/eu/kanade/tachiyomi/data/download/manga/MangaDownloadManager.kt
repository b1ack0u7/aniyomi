package eu.kanade.tachiyomi.data.download.manga

import android.content.Context
import aniyomi.domain.sync.causal.SecondaryContentIdentity
import aniyomi.domain.sync.causal.Stack
import eu.kanade.domain.sync.CategoryReferenceUse
import eu.kanade.domain.sync.LocalCategoryReferences
import eu.kanade.tachiyomi.data.download.NotificationDownloadProof
import eu.kanade.tachiyomi.data.download.manga.model.MangaDownload
import eu.kanade.tachiyomi.source.MangaSource
import eu.kanade.tachiyomi.source.model.Page
import eu.kanade.tachiyomi.util.size
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.asFlow
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.merge
import kotlinx.coroutines.flow.onStart
import kotlinx.coroutines.runBlocking
import logcat.LogPriority
import tachiyomi.core.common.i18n.stringResource
import tachiyomi.core.common.storage.extension
import tachiyomi.core.common.util.lang.launchIO
import tachiyomi.core.common.util.system.ImageUtil
import tachiyomi.core.common.util.system.logcat
import tachiyomi.data.Database
import tachiyomi.domain.category.manga.interactor.GetMangaCategories
import tachiyomi.domain.download.service.DownloadPreferences
import tachiyomi.domain.entries.manga.model.Manga
import tachiyomi.domain.items.chapter.model.Chapter
import tachiyomi.domain.source.manga.service.MangaSourceManager
import tachiyomi.domain.storage.service.StorageManager
import tachiyomi.i18n.MR
import tachiyomi.source.local.entries.manga.LocalMangaSource
import tachiyomi.source.local.io.ArchiveManga
import tachiyomi.source.local.io.manga.LocalMangaSourceFileSystem
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.get

/**
 * This class is used to manage chapter downloads in the application. It must be instantiated once
 * and retrieved through dependency injection. You can use this class to queue new chapters or query
 * downloaded chapters.
 */
class MangaDownloadManager(
    private val context: Context,
    private val storageManager: StorageManager = Injekt.get(),
    private val provider: MangaDownloadProvider = Injekt.get(),
    private val cache: MangaDownloadCache = Injekt.get(),
    private val getCategories: GetMangaCategories = Injekt.get(),
    private val sourceManager: MangaSourceManager = Injekt.get(),
    private val downloadPreferences: DownloadPreferences = Injekt.get(),
    private val downloader: MangaDownloader = MangaDownloader(context, provider, cache),
    private val pendingDeleter: MangaDownloadPendingDeleter = MangaDownloadPendingDeleter(context),
) {

    val isRunning: Boolean
        get() = downloader.isRunning

    val queueState
        get() = downloader.queueState

    // For use by DownloadService only
    suspend fun awaitRestored() = downloader.awaitRestored()

    fun downloaderStart(automatic: Boolean = false, owner: String? = null) = downloader.start(automatic, owner)
    fun downloaderStop(reason: String? = null) = downloader.stop(reason)
    fun suspendForNetwork(reason: String) = downloader.suspendForNetwork(reason)
    fun onWorkerStopped(owner: String) = downloader.onWorkerStopped(owner)

    val isDownloaderRunning
        get() = MangaDownloadJob.isRunningFlow(context)

    /**
     * Tells the downloader to begin downloads.
     */
    fun startDownloads() {
        downloader.resumeChallenges()
        if (downloader.isRunning) return

        MangaDownloadJob.start(context)
    }

    fun startDownloadsAutomatically() {
        if (downloader.isRunning || !downloader.prepareAutomaticStart()) return

        MangaDownloadJob.start(context, automatic = true)
    }

    /**
     * Tells the downloader to pause downloads.
     */
    fun pauseDownloads() {
        downloader.pauseByUser()
        downloader.stop()
    }

    /**
     * Empties the download queue.
     */
    fun clearQueue() {
        downloader.clearQueue()
        downloader.stop()
    }

    /**
     * Returns the download from queue if the chapter is queued for download
     * else it will return null which means that the chapter is not queued for download
     *
     * @param chapterId the chapter to check.
     */
    fun getQueuedDownloadOrNull(chapterId: Long): MangaDownload? {
        return queueState.value.find { it.chapter.id == chapterId }
    }

    fun getQueuedDownloadsByChapterId(): Map<Long, MangaDownload> {
        return queueState.value.associateBy { it.chapter.id }
    }

    fun startDownloadNow(chapterId: Long) {
        val existingDownload = getQueuedDownloadOrNull(chapterId)
        // If not in queue try to start a new download
        val toAdd = existingDownload ?: runBlocking { MangaDownload.fromChapterId(chapterId) } ?: return
        queueState.value.toMutableList().apply {
            existingDownload?.let { remove(it) }
            add(0, toAdd)
            reorderQueue(this)
        }
        startDownloads()
    }

    /**
     * Reorders the download queue.
     *
     * @param downloads value to set the download queue to
     */
    fun reorderQueue(downloads: List<MangaDownload>) {
        downloader.updateQueue(downloads)
    }

    suspend fun downloadNewChapters(
        manga: Manga,
        chapters: List<Chapter>,
        observed: List<SecondaryContentIdentity>,
        isCurrent: () -> Boolean,
        validateEdition: Database.() -> Unit = {},
    ): Boolean = downloader.queueNewChapters(
        manga,
        chapters,
        observed,
        isCurrent,
        validateEdition,
    )

    /**
     * Tells the downloader to enqueue the given list of chapters.
     *
     * @param manga the manga of the chapters.
     * @param chapters the list of chapters to enqueue.
     * @param autoStart whether to start the downloader after enqueing the chapters.
     */
    fun downloadChapters(
        manga: Manga,
        chapters: List<Chapter>,
        autoStart: Boolean = true,
        isCurrent: () -> Boolean = { true },
    ) {
        downloader.queueChapters(manga, chapters, autoStart, isCurrent)
    }

    fun downloadChapters(
        manga: Manga,
        chapters: List<Chapter>,
        autoStart: Boolean = true,
        isCurrent: () -> Boolean,
        notificationProofs: Map<Long, NotificationDownloadProof>,
    ) {
        downloader.queueChapters(manga, chapters, autoStart, isCurrent, notificationProofs)
    }

    /**
     * Tells the downloader to enqueue the given list of downloads at the start of the queue.
     *
     * @param downloads the list of downloads to enqueue.
     */
    fun addDownloadsToStartOfQueue(downloads: List<MangaDownload>) {
        if (downloads.isEmpty()) return
        queueState.value.toMutableList().apply {
            addAll(0, downloads)
            reorderQueue(this)
        }
        if (!MangaDownloadJob.isRunning(context)) startDownloadsAutomatically()
    }

    /**
     * Builds the page list of a downloaded chapter.
     *
     * @param source the source of the chapter.
     * @param manga the manga of the chapter.
     * @param chapter the downloaded chapter.
     * @return the list of pages from the chapter.
     */
    fun buildPageList(source: MangaSource, manga: Manga, chapter: Chapter): List<Page> {
        val chapterDir = provider.findChapterDir(
            chapter.name,
            chapter.scanlator,
            manga.title,
            source,
        )
        val files = chapterDir?.listFiles().orEmpty()
            .filter { it.isFile && ImageUtil.isImage(it.name) { it.openInputStream() } }

        if (files.isEmpty()) {
            throw Exception(context.stringResource(MR.strings.page_list_empty_error))
        }
        return files.sortedBy { it.name }
            .mapIndexed { i, file ->
                Page(i, uri = file.uri).apply { status = Page.State.READY }
            }
    }

    /** Returns downloaded IDs among chapters belonging to [manga]. */
    fun getDownloadedChapterIds(chapters: List<Chapter>, manga: Manga): Set<Long> {
        return cache.getDownloadedChapterIds(chapters, manga.title, manga.source)
    }

    /**
     * Returns true if the chapter is downloaded.
     *
     * @param chapterName the name of the chapter to query.
     * @param chapterScanlator scanlator of the chapter to query
     * @param mangaTitle the title of the manga to query.
     * @param sourceId the id of the source of the chapter.
     * @param skipCache whether to skip the directory cache and check in the filesystem.
     */
    fun isChapterDownloaded(
        chapterName: String,
        chapterScanlator: String?,
        mangaTitle: String,
        sourceId: Long,
        skipCache: Boolean = false,
    ): Boolean {
        return cache.isChapterDownloaded(
            chapterName,
            chapterScanlator,
            mangaTitle,
            sourceId,
            skipCache,
        )
    }

    /**
     * Returns the amount of downloaded chapters.
     */
    fun getDownloadCount(): Int {
        return cache.getTotalDownloadCount()
    }

    /**
     * Returns the amount of downloaded/local chapters for a manga.
     *
     * @param manga the manga to check.
     */
    fun getDownloadCount(manga: Manga): Int {
        return if (manga.source == LocalMangaSource.ID) {
            LocalMangaSourceFileSystem(storageManager).getFilesInMangaDirectory(manga.url)
                .count { it.isDirectory || ArchiveManga.isSupported(it) }
        } else {
            cache.getDownloadCount(manga)
        }
    }

    /**
     * Returns the size of downloaded chapters.
     */
    fun getDownloadSize(): Long {
        return cache.getTotalDownloadSize()
    }

    /**
     * Returns the size of downloaded/local episodes for an manga.
     *
     * @param manga the manga to check.
     */
    fun getDownloadSize(manga: Manga): Long {
        return if (manga.source == LocalMangaSource.ID) {
            LocalMangaSourceFileSystem(storageManager).getMangaDirectory(manga.url)
                ?.size() ?: 0L
        } else {
            cache.getDownloadSize(manga)
        }
    }

    fun cancelQueuedDownloads(downloads: List<MangaDownload>) {
        removeFromDownloadQueue(downloads.map { it.chapter })
    }

    /**
     * Deletes the directories of a list of downloaded chapters.
     *
     * @param chapters the list of chapters to delete.
     * @param manga the manga of the chapters.
     * @param source the source of the chapters.
     */
    fun deleteChapters(chapters: List<Chapter>, manga: Manga, source: MangaSource) {
        deleteChapters(chapters, manga, source, isCurrent = { true })
    }

    fun deleteChapters(
        chapters: List<Chapter>,
        manga: Manga,
        source: MangaSource,
        isCurrent: () -> Boolean,
    ) {
        deleteChapters(chapters, manga, source, isCurrent, validate = { isCurrent() })
    }

    fun deleteChapters(
        chapters: List<Chapter>,
        manga: Manga,
        source: MangaSource,
        isCurrent: () -> Boolean,
        validate: suspend () -> Boolean,
    ) = launchIO {
        if (!validate()) return@launchIO
        if (!LocalCategoryReferences.refresh(Stack.MANGA)) return@launchIO
        val references = CategoryReferenceUse.capture(Stack.MANGA) ?: return@launchIO
        val filteredChapters = getChaptersToDelete(chapters, manga, references)
        if (filteredChapters.isEmpty()) {
            return@launchIO
        }

        if (!references.isCurrent() || !validate()) return@launchIO
        removeFromDownloadQueue(filteredChapters)

        val (mangaDir, chapterDirs) = provider.findChapterDirs(filteredChapters, manga, source)
        chapterDirs.forEach {
            if (!references.isCurrent() || !validate()) return@launchIO
            it.delete()
        }
        if (!references.isCurrent() || !validate()) return@launchIO
        cache.removeChapters(filteredChapters, manga)

        // Delete manga directory if empty
        if (mangaDir?.listFiles()?.isEmpty() == true) {
            deleteManga(
                manga,
                source,
                removeQueued = false,
                isCurrent = { references.isCurrent() && isCurrent() },
                validate = { references.isCurrent() && validate() },
            ).join()
        }
    }

    /**
     * Deletes the directory of a downloaded manga.
     *
     * @param manga the manga to delete.
     * @param source the source of the manga.
     * @param removeQueued whether to also remove queued downloads.
     */
    fun deleteManga(
        manga: Manga,
        source: MangaSource,
        removeQueued: Boolean = true,
        isCurrent: () -> Boolean = { true },
    ) {
        deleteManga(manga, source, removeQueued, isCurrent, validate = { isCurrent() })
    }

    fun deleteManga(
        manga: Manga,
        source: MangaSource,
        removeQueued: Boolean = true,
        isCurrent: () -> Boolean,
        validate: suspend () -> Boolean,
    ) = launchIO {
        if (!isCurrent() || !validate()) return@launchIO
        if (removeQueued) {
            downloader.removeFromQueue(manga)
        }
        val directory = provider.findMangaDir(manga.title, source)
        if (!isCurrent() || !validate()) return@launchIO
        directory?.delete()
        cache.removeManga(manga)

        // Delete source directory if empty
        val sourceDir = provider.findSourceDir(source)
        if (sourceDir?.listFiles()?.isEmpty() == true) {
            if (!isCurrent() || !validate()) return@launchIO
            sourceDir.delete()
            cache.removeSource(source)
        }
    }

    private fun removeFromDownloadQueue(chapters: List<Chapter>) {
        val wasRunning = downloader.isRunning
        if (wasRunning) {
            downloader.pause()
        }

        downloader.removeFromQueue(chapters)

        if (wasRunning) {
            if (queueState.value.isEmpty()) {
                downloader.stop()
            } else if (queueState.value.isNotEmpty()) {
                downloader.start(automatic = true)
            }
        }
    }

    /**
     * Adds a list of chapters to be deleted later.
     *
     * @param chapters the list of chapters to delete.
     * @param manga the manga of the chapters.
     */
    suspend fun enqueueChaptersToDelete(chapters: List<Chapter>, manga: Manga) {
        if (!LocalCategoryReferences.refresh(Stack.MANGA)) return
        val references = CategoryReferenceUse.capture(Stack.MANGA) ?: return
        val filtered = getChaptersToDelete(chapters, manga, references)
        if (references.isCurrent() && filtered.isNotEmpty()) pendingDeleter.addChapters(filtered, manga)
    }

    /**
     * Triggers the execution of the deletion of pending chapters.
     */
    fun deletePendingChapters() {
        launchIO {
            if (!LocalCategoryReferences.refresh(Stack.MANGA)) return@launchIO
            val references = CategoryReferenceUse.capture(Stack.MANGA) ?: return@launchIO
            val pendingChapters = pendingDeleter.getPendingChapters()
            for ((manga, chapters) in pendingChapters) {
                if (!references.isCurrent()) return@launchIO
                val source = sourceManager.get(manga.source) ?: continue
                deleteChapters(chapters, manga, source)
            }
        }
    }

    /**
     * Renames source download folder
     *
     * @param oldSource the old source.
     * @param newSource the new source.
     */
    fun renameSource(oldSource: MangaSource, newSource: MangaSource) {
        val oldFolder = provider.findSourceDir(oldSource) ?: return
        val newName = provider.getSourceDirName(newSource)

        if (oldFolder.name == newName) return

        val capitalizationChanged = oldFolder.name.equals(newName, ignoreCase = true)
        if (capitalizationChanged) {
            val tempName = newName + MangaDownloader.TMP_DIR_SUFFIX
            if (!oldFolder.renameTo(tempName)) {
                logcat(LogPriority.ERROR) { "Failed to rename source download folder: ${oldFolder.name}" }
                return
            }
        }

        if (!oldFolder.renameTo(newName)) {
            logcat(LogPriority.ERROR) { "Failed to rename source download folder: ${oldFolder.name}" }
        }
    }

    /**
     * Renames an already downloaded chapter
     *
     * @param source the source of the manga.
     * @param manga the manga of the chapter.
     * @param oldChapter the existing chapter with the old name.
     * @param newChapter the target chapter with the new name.
     */
    suspend fun renameChapter(
        source: MangaSource,
        manga: Manga,
        oldChapter: Chapter,
        newChapter: Chapter,
    ) {
        val oldNames = provider.getValidChapterDirNames(oldChapter.name, oldChapter.scanlator)
        val mangaDir = provider.getMangaDir(manga.title, source)

        // Assume there's only 1 version of the chapter name formats present
        val oldDownload = oldNames.asSequence()
            .mapNotNull { mangaDir.findFile(it) }
            .firstOrNull() ?: return

        var newName = provider.getChapterDirName(newChapter.name, newChapter.scanlator)
        if (oldDownload.isFile && oldDownload.extension == "cbz") {
            newName += ".cbz"
        }

        if (oldDownload.name == newName) return

        if (oldDownload.renameTo(newName)) {
            cache.removeChapter(oldChapter, manga)
            cache.addChapter(newName, mangaDir, manga)
        } else {
            logcat(LogPriority.ERROR) { "Could not rename downloaded chapter: ${oldNames.joinToString()}" }
        }
    }

    private suspend fun getChaptersToDelete(
        chapters: List<Chapter>,
        manga: Manga,
        references: CategoryReferenceUse,
    ): List<Chapter> {
        if (!references.isCurrent()) return emptyList()
        // Retrieve the categories that are set to exclude from being deleted on read
        val categoriesToExclude = downloadPreferences.removeExcludeCategories().get().map(
            String::toLong,
        )

        val categoriesForManga = getCategories.await(manga.id)
            .map { it.id }
            .ifEmpty { listOf(0) }
        val filteredCategoryManga = if (categoriesForManga.intersect(categoriesToExclude).isNotEmpty()) {
            chapters.filterNot { it.read }
        } else {
            chapters
        }

        val eligible = if (!downloadPreferences.removeBookmarkedChapters().get()) {
            filteredCategoryManga.filterNot { it.bookmark }
        } else {
            filteredCategoryManga
        }
        return eligible.takeIf { references.isCurrent() }.orEmpty()
    }

    fun statusFlow(): Flow<MangaDownload> = queueState
        .flatMapLatest { downloads ->
            downloads
                .map { download ->
                    merge(
                        download.statusFlow.drop(1),
                        download.waitingMessage.drop(1),
                    ).map { download }
                }
                .merge()
        }
        .onStart {
            emitAll(
                queueState.value.filter { download -> download.status == MangaDownload.State.DOWNLOADING }.asFlow(),
            )
        }

    fun progressFlow(): Flow<MangaDownload> = queueState
        .flatMapLatest { downloads ->
            downloads
                .map { download ->
                    download.progressFlow.drop(1).map { download }
                }
                .merge()
        }
        .onStart {
            emitAll(
                queueState.value.filter { download -> download.status == MangaDownload.State.DOWNLOADING }
                    .asFlow(),
            )
        }
}
