package eu.kanade.tachiyomi.data.library.manga

import android.content.Context
import android.content.pm.ServiceInfo
import android.os.Build
import androidx.work.BackoffPolicy
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.ExistingWorkPolicy
import androidx.work.ForegroundInfo
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkInfo
import androidx.work.WorkQuery
import androidx.work.WorkerParameters
import androidx.work.workDataOf
import aniyomi.domain.sync.causal.CatalogMutationPolicy
import aniyomi.domain.sync.causal.Stack
import eu.kanade.domain.base.BasePreferences
import eu.kanade.domain.entries.manga.interactor.UpdateManga
import eu.kanade.domain.entries.manga.model.isInitialCatalogHydration
import eu.kanade.domain.entries.manga.model.toSManga
import eu.kanade.domain.items.chapter.interactor.SyncChaptersWithSource
import eu.kanade.domain.items.chapter.model.toSChapter
import eu.kanade.domain.source.manga.interactor.GetMangaIncognitoState
import eu.kanade.domain.sync.CatalogRefreshExpired
import eu.kanade.domain.sync.CatalogRefreshResult
import eu.kanade.domain.sync.CatalogUpdateRestrictions
import eu.kanade.domain.sync.CategoryReferenceUse
import eu.kanade.domain.sync.LocalCategoryReferences
import eu.kanade.domain.sync.MangaCatalogRefresh
import eu.kanade.presentation.util.formattedMessage
import eu.kanade.tachiyomi.data.cache.MangaCoverCache
import eu.kanade.tachiyomi.data.download.manga.MangaDownloadManager
import eu.kanade.tachiyomi.data.library.CategoryReferencesPending
import eu.kanade.tachiyomi.data.library.CategoryUpdateOrigin
import eu.kanade.tachiyomi.data.library.CategoryUpdateRequest
import eu.kanade.tachiyomi.data.library.CategoryUpdateRequestExpired
import eu.kanade.tachiyomi.data.library.HYDRATION_BATCH_LIMIT
import eu.kanade.tachiyomi.data.library.HYDRATION_CONCURRENCY
import eu.kanade.tachiyomi.data.library.HYDRATION_NEXT_BATCH_DELAY_SECONDS
import eu.kanade.tachiyomi.data.library.LibraryUpdateProgress
import eu.kanade.tachiyomi.data.library.LibraryUpdateRetryController
import eu.kanade.tachiyomi.data.library.LibraryUpdateRetryJob
import eu.kanade.tachiyomi.data.library.LibraryUpdateRetryStore
import eu.kanade.tachiyomi.data.library.LibraryUpdateRun
import eu.kanade.tachiyomi.data.library.LibraryUpdateSummary
import eu.kanade.tachiyomi.data.library.LibraryUpdateType
import eu.kanade.tachiyomi.data.library.PublicLibraryUpdateTracker
import eu.kanade.tachiyomi.data.library.filterPublicLibraryItems
import eu.kanade.tachiyomi.data.library.hydrationLibraryUpdateConstraints
import eu.kanade.tachiyomi.data.library.libraryUpdateConstraints
import eu.kanade.tachiyomi.data.library.selectHydrationBatch
import eu.kanade.tachiyomi.data.notification.Notifications
import eu.kanade.tachiyomi.network.SourceRequestCoordinator
import eu.kanade.tachiyomi.source.model.SManga
import eu.kanade.tachiyomi.source.model.UpdateStrategy
import eu.kanade.tachiyomi.util.storage.getUriCompat
import eu.kanade.tachiyomi.util.system.isConnectedToWifi
import eu.kanade.tachiyomi.util.system.isRunning
import eu.kanade.tachiyomi.util.system.isRunningFlow
import eu.kanade.tachiyomi.util.system.workManager
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import logcat.LogPriority
import mihon.core.database.DatabaseInitializer
import mihon.domain.items.chapter.interactor.FilterChaptersForDownload
import tachiyomi.core.common.i18n.stringResource
import tachiyomi.core.common.util.lang.withIOContext
import tachiyomi.core.common.util.system.logcat
import tachiyomi.domain.category.manga.interactor.GetMangaCategories
import tachiyomi.domain.category.model.Category
import tachiyomi.domain.entries.manga.interactor.GetLibraryManga
import tachiyomi.domain.entries.manga.interactor.GetManga
import tachiyomi.domain.entries.manga.interactor.MangaFetchInterval
import tachiyomi.domain.entries.manga.model.Manga
import tachiyomi.domain.items.chapter.interactor.GetChaptersByMangaId
import tachiyomi.domain.items.chapter.model.Chapter
import tachiyomi.domain.items.chapter.model.NoChaptersException
import tachiyomi.domain.library.manga.LibraryManga
import tachiyomi.domain.library.model.filterByLibraryCategories
import tachiyomi.domain.library.service.LibraryPreferences
import tachiyomi.domain.library.service.LibraryPreferences.Companion.DEVICE_ONLY_ON_WIFI
import tachiyomi.domain.library.service.LibraryPreferences.Companion.ENTRY_HAS_UNVIEWED
import tachiyomi.domain.library.service.LibraryPreferences.Companion.ENTRY_NON_COMPLETED
import tachiyomi.domain.library.service.LibraryPreferences.Companion.ENTRY_NON_VIEWED
import tachiyomi.domain.library.service.LibraryPreferences.Companion.ENTRY_OUTSIDE_RELEASE_PERIOD
import tachiyomi.domain.source.manga.model.SourceNotInstalledException
import tachiyomi.domain.source.manga.service.MangaSourceManager
import tachiyomi.i18n.MR
import tachiyomi.source.local.entries.manga.isLocal
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.get
import uy.kohesive.injekt.injectLazy
import java.io.File
import java.time.Instant
import java.time.ZonedDateTime
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

class MangaLibraryUpdateJob(private val context: Context, workerParams: WorkerParameters) :
    CoroutineWorker(context, workerParams) {

    private val catalogPolicy = CatalogMutationPolicy.capture()
    private val sourceManager: MangaSourceManager by injectLazy()
    private val libraryPreferences: LibraryPreferences by injectLazy()
    private val downloadManager: MangaDownloadManager by injectLazy()
    private val coverCache: MangaCoverCache by injectLazy()
    private val getCategories: GetMangaCategories by injectLazy()
    private val getLibraryManga: GetLibraryManga by injectLazy()
    private val getManga: GetManga by injectLazy()
    private val updateManga: UpdateManga by injectLazy()
    private val syncChaptersWithSource: SyncChaptersWithSource by injectLazy()
    private val getChaptersByMangaId: GetChaptersByMangaId by injectLazy()
    private val mangaFetchInterval: MangaFetchInterval by injectLazy()
    private val filterChaptersForDownload: FilterChaptersForDownload by injectLazy()
    private val getIncognitoState: GetMangaIncognitoState by injectLazy()

    private fun isSourceIncognito(sourceId: Long): Boolean = getIncognitoState.await(sourceId)

    private val sourceRequests: SourceRequestCoordinator by injectLazy()
    private val retries by lazy {
        LibraryUpdateRetryController(context, LibraryUpdateType.MANGA, sourceRequests)
    }

    private val notifier by lazy { MangaLibraryUpdateNotifier(context) }

    private val hydrationOnly: Boolean
        get() = inputData.getBoolean(KEY_HYDRATION_ONLY, false)

    private var categoryReferences: CategoryReferenceUse? = null
    private var categoryRequest: CategoryUpdateRequest? = null

    private var mangaToUpdate: List<LibraryManga> = mutableListOf()
    private var hasMoreToHydrate: Boolean = false
    private var hydratedCount: Int = 0

    override suspend fun doWork(): Result {
        if (!Injekt.get<DatabaseInitializer>().awaitReadyOrFailure()) return Result.retry()
        sourceManager.isInitialized.first { it }
        if (!runLock.tryLock()) return Result.retry()
        val result = try {
            updateLibrary()
        } finally {
            runLock.unlock()
            retries.schedule()
        }
        if (hydrationOnly && result == Result.success() && hasMoreToHydrate && hydratedCount > 0) {
            startHydration(
                context = context,
                initialDelaySeconds = HYDRATION_NEXT_BATCH_DELAY_SECONDS,
                append = true,
            )
        }
        return result
    }

    private suspend fun updateLibrary(): Result {
        if (tags.contains(WORK_NAME_AUTO) || inputData.getBoolean(KEY_RETRY, false) || hydrationOnly) {
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.P) {
                val preferences = Injekt.get<LibraryPreferences>()
                val restrictions = preferences.autoUpdateDeviceRestrictions().get()
                if ((DEVICE_ONLY_ON_WIFI in restrictions) && !context.isConnectedToWifi()) {
                    return Result.retry()
                }
            }

            // Find a running manual worker. If exists, try again later
            if (context.workManager.isRunning(WORK_NAME_MANUAL)) {
                return Result.retry()
            }
        }

        return withIOContext {
            try {
                if (!hydrationOnly) {
                    readCategoryRequest(CategoryUpdateRequest.readCategoryId(inputData, Stack.MANGA))
                }
                val summary = LibraryUpdateRun(
                    startDownloads = { downloadManager.startDownloadsAutomatically() },
                    onSuccess = {
                        requireCategoryRequestCurrent()
                        if (!hydrationOnly) {
                            libraryPreferences.mangaLastUpdatedTimestamp().set(Instant.now().toEpochMilli())
                        }
                    },
                    canDownload = {
                        !hydrationOnly && categoryRequestCurrent() && catalogPolicy.permitsAutomaticDownloads
                    },
                ).execute {
                    val categoryId = if (hydrationOnly) {
                        -1L
                    } else {
                        CategoryUpdateRequest.readCategoryId(inputData, Stack.MANGA)
                    }
                    addMangaToQueue(categoryId)
                    if (!hydrationOnly &&
                        filterPublicLibraryItems(mangaToUpdate, { it.manga.source }, ::isSourceIncognito).isNotEmpty()
                    ) {
                        try {
                            setForeground(getForegroundInfo())
                        } catch (e: IllegalStateException) {
                            logcat(LogPriority.ERROR, e) { "Not allowed to set foreground job" }
                        }
                    }
                    updateChapterList(this)
                }
                if (summary.categoryExpired || summary.referenceReviewRequired) Result.failure() else Result.success()
            } catch (_: CategoryReferencesPending) {
                summaryChannel.tryEmit(LibraryUpdateSummary(0, 0, referenceReviewRequired = true))
                notifier.showCategoryReferencesPending()
                Result.failure()
            } catch (_: CategoryUpdateRequestExpired) {
                summaryChannel.tryEmit(LibraryUpdateSummary(0, 0, categoryExpired = true))
                notifier.showCategoryRequestExpired()
                Result.failure()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                logcat(LogPriority.ERROR, e)
                Result.failure()
            } finally {
                progressChannel.value = null
                notifier.cancelProgressNotification()
            }
        }
    }

    override suspend fun getForegroundInfo(): ForegroundInfo {
        val notifier = MangaLibraryUpdateNotifier(context)
        return ForegroundInfo(
            Notifications.ID_LIBRARY_PROGRESS,
            notifier.progressNotificationBuilder.build(),
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
            } else {
                0
            },
        )
    }

    /**
     * Adds list of manga to be updated.
     *
     * @param categoryId the ID of the category to update, or -1 if no category specified.
     */
    private suspend fun addMangaToQueue(categoryId: Long) {
        if (hydrationOnly) {
            val libraryManga = getLibraryManga.await()
            val incognitoBySource = HashMap<Long, Boolean>()
            val selection = selectHydrationBatch(
                candidates = libraryManga,
                limit = HYDRATION_BATCH_LIMIT,
                idOf = { it.manga.id },
                sourceIdOf = { it.manga.source },
                titleOf = { it.manga.title },
                isEligible = { entry ->
                    val manga = entry.manga
                    manga.isInitialCatalogHydration() &&
                        manga.updateStrategy == UpdateStrategy.ALWAYS_UPDATE &&
                        !incognitoBySource.getOrPut(manga.source) { isSourceIncognito(manga.source) } &&
                        sourceManager.get(manga.source) != null
                },
            )
            mangaToUpdate = selection.batch
            hasMoreToHydrate = selection.hasMore
            return
        }
        if (categoryId != CategoryUpdateRequest.readCategoryId(inputData, Stack.MANGA)) {
            throw CategoryUpdateRequestExpired()
        }
        val request = readCategoryRequest(categoryId)
        if (!LocalCategoryReferences.refresh(Stack.MANGA)) throw CategoryReferencesPending()
        val references = CategoryReferenceUse.capture(Stack.MANGA) ?: throw CategoryReferencesPending()
        categoryReferences = references
        if (request != null) {
            val category = getCategories.awaitOne(categoryId)
            if (!request.matches(category) ||
                !request.isCurrent(Injekt.get<BasePreferences>().incognitoMode().get())
            ) {
                throw CategoryUpdateRequestExpired()
            }
            categoryRequest = request
            requireCategoryRequestCurrent()
        }
        val libraryManga = getLibraryManga.await()
        requireCategoryRequestCurrent()

        val retryIds = if (inputData.getBoolean(KEY_RETRY, false)) retries.dueIds() else null
        val listToUpdate = if (retryIds != null) {
            libraryManga.filter { it.manga.id in retryIds }.distinctBy { it.manga.id }
        } else if (categoryId != -1L) {
            libraryManga.filter { categoryId in it.categories }
        } else {
            val categoriesToUpdate = libraryPreferences.mangaUpdateCategories().get().map { it.toLong() }
            val categoriesToExclude = libraryPreferences.mangaUpdateCategoriesExclude().get().map { it.toLong() }
            libraryManga.filterByLibraryCategories(categoriesToUpdate, categoriesToExclude) { it.categories }
        }

        val restrictions = libraryPreferences.autoUpdateItemRestrictions().get()
        val skippedUpdates = mutableListOf<Pair<Manga, String?>>()
        val (_, fetchWindowUpperBound) = mangaFetchInterval.getWindow(ZonedDateTime.now())

        mangaToUpdate = listToUpdate
            .filter {
                when {
                    it.manga.updateStrategy != UpdateStrategy.ALWAYS_UPDATE -> {
                        skippedUpdates.add(
                            it.manga to context.stringResource(MR.strings.skipped_reason_not_always_update),
                        )
                        false
                    }

                    !it.manga.initialized -> true

                    ENTRY_NON_COMPLETED in restrictions && it.manga.status.toInt() == SManga.COMPLETED -> {
                        skippedUpdates.add(
                            it.manga to context.stringResource(MR.strings.skipped_reason_completed),
                        )
                        false
                    }

                    ENTRY_HAS_UNVIEWED in restrictions && it.unreadCount != 0L -> {
                        skippedUpdates.add(
                            it.manga to context.stringResource(MR.strings.skipped_reason_not_caught_up),
                        )
                        false
                    }

                    ENTRY_NON_VIEWED in restrictions && it.totalChapters > 0L && !it.hasStarted -> {
                        skippedUpdates.add(
                            it.manga to context.stringResource(MR.strings.skipped_reason_not_started),
                        )
                        false
                    }

                    ENTRY_OUTSIDE_RELEASE_PERIOD in restrictions && it.manga.nextUpdate > fetchWindowUpperBound -> {
                        skippedUpdates.add(
                            it.manga to context.stringResource(MR.strings.skipped_reason_not_in_release_period),
                        )
                        false
                    }
                    else -> true
                }
            }
            .sortedBy { it.manga.title }

        requireCategoryRequestCurrent()

        if (retryIds != null) {
            val queuedIds = mangaToUpdate.mapTo(mutableSetOf()) { it.manga.id }
            (retryIds - queuedIds).forEach(retries::completed)
        }

        requireCategoryRequestCurrent()
        if (tags.contains(WORK_NAME_MANUAL) && !inputData.getBoolean(KEY_RETRY, false)) {
            sourceRequests.resumeChallenges(LibraryUpdateType.MANGA)
        }
        notifier.showQueueSizeWarningNotificationIfNeeded(
            filterPublicLibraryItems(mangaToUpdate, { it.manga.source }, ::isSourceIncognito),
        )

        val publicSkipped = filterPublicLibraryItems(skippedUpdates, { it.first.source }, ::isSourceIncognito)
        if (publicSkipped.isNotEmpty()) {
            // TODO: surface skipped reasons to user?
            logcat {
                publicSkipped
                    .groupBy { it.second }
                    .map { (reason, entries) -> "$reason: [${entries.map { it.first.title }.sorted().joinToString()}]" }
                    .joinToString()
            }
        }
    }

    /**
     * Method that updates manga in [mangaToUpdate]. It's called in a background thread, so it's safe
     * to do heavy operations or network calls here.
     * For each manga it calls [updateManga] and updates the notification showing the current
     * progress.
     *
     * @return an observable delivering the progress of each update.
     */
    private suspend fun updateChapterList(run: LibraryUpdateRun): LibraryUpdateSummary {
        requireCategoryRequestCurrent()
        if (hydrationOnly && mangaToUpdate.isEmpty()) {
            return LibraryUpdateSummary(newItems = 0, failed = 0)
        }
        val references = if (hydrationOnly) {
            null
        } else {
            categoryReferences ?: throw CategoryReferencesPending()
        }
        val semaphore = Semaphore(if (hydrationOnly) HYDRATION_CONCURRENCY else 5)
        val completedHydrations = AtomicInteger(0)
        val visibility = PublicLibraryUpdateTracker(
            items = mangaToUpdate.map { it.manga },
            hydrationOnly = hydrationOnly,
            sourceIdOf = { it.source },
            titleOf = { it.title },
            isIncognito = ::isSourceIncognito,
        )
        val newUpdates = CopyOnWriteArrayList<Pair<Manga, CatalogRefreshResult<Chapter>>>()
        val failedUpdates = CopyOnWriteArrayList<Pair<Manga, String?>>()
        val fetchWindow = mangaFetchInterval.getWindow(ZonedDateTime.now())
        if (visibility.hasPublicWork) {
            progressChannel.value = LibraryUpdateProgress(current = 0, total = visibility.publicTotal)
        }

        coroutineScope {
            mangaToUpdate.groupBy { it.manga.source }.values
                .map { mangaInSource ->
                    async {
                        semaphore.withPermit {
                            mangaInSource.forEach { libraryManga ->
                                val manga = libraryManga.manga
                                ensureActive()
                                requireCategoryRequestCurrent()
                                if (references != null && !references.isCurrent()) throw CategoryReferencesPending()

                                // Don't continue to update if manga is not in library
                                val stillFavorite = getManga.await(manga.id)?.favorite == true
                                requireCategoryRequestCurrent()
                                if (!stillFavorite) {
                                    retries.completed(manga.id)
                                    return@forEach
                                }

                                withUpdateNotification(
                                    visibility,
                                    manga,
                                ) {
                                    try {
                                        requireCategoryRequestCurrent()
                                        if (references != null && !references.isCurrent()) {
                                            throw CategoryReferencesPending()
                                        }
                                        val (refresh, accepted) = updateManga(manga, fetchWindow)
                                            ?: return@withUpdateNotification
                                        completedHydrations.incrementAndGet()
                                        val newChapters = accepted.items.sortedByDescending { it.sourceOrder }
                                        requireCategoryRequestCurrent()
                                        retries.completed(manga.id)

                                        if (newChapters.isNotEmpty() && !isSourceIncognito(manga.source)) {
                                            val chaptersToDownload = filterChaptersForDownload.await(manga, newChapters)
                                            requireCategoryRequestCurrent()
                                            if (chaptersToDownload.isNotEmpty() && !isSourceIncognito(manga.source)) {
                                                run.queueDownloads { isCurrent ->
                                                    if (isSourceIncognito(manga.source)) return@queueDownloads false
                                                    val selected = chaptersToDownload.mapTo(HashSet()) { it.id }
                                                    downloadManager.downloadNewChapters(
                                                        manga,
                                                        chaptersToDownload,
                                                        accepted.identities.filter { it.itemId in selected },
                                                        isCurrent,
                                                    ) { refresh.validateAtSink(this) }
                                                }
                                            }
                                            requireCategoryRequestCurrent()
                                            if (!isSourceIncognito(manga.source)) {
                                                libraryPreferences.incrementNewMangaUpdatesCount(newChapters.size)

                                                // Convert to the manga that contains new chapters
                                                newUpdates.add(manga to accepted.copy(items = newChapters))
                                            }
                                        }
                                    } catch (e: CategoryReferencesPending) {
                                        throw e
                                    } catch (e: CategoryUpdateRequestExpired) {
                                        throw e
                                    } catch (e: CancellationException) {
                                        throw e
                                    } catch (e: Throwable) {
                                        ensureActive()
                                        requireCategoryRequestCurrent()
                                        if (hydrationOnly && e is SourceNotInstalledException) {
                                            return@withUpdateNotification
                                        }
                                        retries.failed(manga.id, manga.source, e)
                                        val errorMessage = when (e) {
                                            is NoChaptersException -> context.stringResource(
                                                MR.strings.no_chapters_error,
                                            )
                                            // failedUpdates will already have the source, don't need to copy it into the message
                                            is SourceNotInstalledException -> context.stringResource(
                                                MR.strings.loader_not_implemented_error,
                                            )
                                            else -> with(context) { e.formattedMessage }
                                        }
                                        failedUpdates.add(manga to errorMessage)
                                    }
                                }
                            }
                        }
                    }
                }
                .awaitAll()
        }

        hydratedCount = completedHydrations.get()
        requireCategoryRequestCurrent()
        notifier.cancelProgressNotification()

        val publicNewUpdates = filterPublicLibraryItems(newUpdates, { it.first.source }, ::isSourceIncognito)
        if (publicNewUpdates.isNotEmpty()) {
            notifier.showUpdateNotifications(publicNewUpdates)
        }

        val publicFailedUpdates = filterPublicLibraryItems(failedUpdates, { it.first.source }, ::isSourceIncognito)
        if (publicFailedUpdates.isNotEmpty()) {
            if (hydrationOnly) {
                logcat(LogPriority.WARN) {
                    "Background manga catalog hydration skipped ${publicFailedUpdates.size} failed title(s)"
                }
            } else {
                val errorFile = writeErrorFile(publicFailedUpdates)
                requireCategoryRequestCurrent()
                if (errorFile != null) {
                    notifier.showUpdateErrorNotification(
                        publicFailedUpdates.size,
                        errorFile.getUriCompat(context),
                    )
                }
            }
        }

        requireCategoryRequestCurrent()
        return LibraryUpdateSummary(
            newItems = publicNewUpdates.sumOf { it.second.items.size },
            failed = publicFailedUpdates.size,
        ).also {
            if (!hydrationOnly) {
                summaryChannel.tryEmit(it)
            }
        }
    }

    private fun readCategoryRequest(categoryId: Long): CategoryUpdateRequest? {
        if (hydrationOnly || categoryId <= 0) return null
        return CategoryUpdateRequest.fromData(inputData, Stack.MANGA, categoryId)
            ?.takeIf { it.isCurrent(Injekt.get<BasePreferences>().incognitoMode().get()) }
            ?: throw CategoryUpdateRequestExpired()
    }

    private fun categoryRequestCurrent(): Boolean {
        if (hydrationOnly) return true
        val categoryId = runCatching { CategoryUpdateRequest.readCategoryId(inputData, Stack.MANGA) }
            .getOrNull() ?: return false
        return (
            categoryId <= 0 ||
                categoryRequest?.isCurrent(Injekt.get<BasePreferences>().incognitoMode().get()) == true
            ) &&
            categoryReferences?.isCurrent() == true
    }

    private fun requireCategoryRequestCurrent() {
        if (hydrationOnly) return
        val categoryId = CategoryUpdateRequest.readCategoryId(inputData, Stack.MANGA)
        if (categoryId > 0 && categoryRequest?.isCurrent(Injekt.get<BasePreferences>().incognitoMode().get()) != true) {
            throw CategoryUpdateRequestExpired()
        }
        if (categoryReferences?.isCurrent() != true) throw CategoryReferencesPending()
    }

    /**
     * Updates the chapters for the given manga and adds them to the database.
     *
     * @param manga the manga to update.
     * @return the new chapters eligible for update reporting.
     */
    private suspend fun updateManga(
        manga: Manga,
        fetchWindow: Pair<Long, Long>,
    ): Pair<MangaCatalogRefresh, CatalogRefreshResult<Chapter>>? {
        val source = if (hydrationOnly) {
            sourceManager.get(manga.source) ?: return null
        } else {
            sourceManager.getOrStub(manga.source)
        }
        val updateRestrictions = libraryPreferences.autoUpdateItemRestrictions().get().toSet()
        val refresh = MangaCatalogRefresh.observe(
            manga,
            isCurrent = {
                categoryRequestCurrent() && libraryPreferences.autoUpdateItemRestrictions().get() == updateRestrictions
            },
            libraryUpdate = true,
            eligibleCategories = ::catalogCategoryEligible,
            requestedCategory = categoryRequest?.let { it.localId to it.referenceIdentity },
            restrictions = CatalogUpdateRestrictions(updateRestrictions, fetchWindow.second),
        ) ?: return null

        return try {
            val initialHydration = manga.isInitialCatalogHydration()
            val fetchMetadata = libraryPreferences.autoUpdateMetadata().get() || !manga.initialized
            val currentChapters = getChaptersByMangaId.await(manga.id)
                .sortedBy { it.sourceOrder }
                .map(Chapter::toSChapter)
            val fetchUpdate = suspend {
                refresh.write { Unit }
                requireCategoryRequestCurrent()
                source.getMangaUpdate(
                    manga = manga.toSManga(),
                    chapters = currentChapters,
                    fetchDetails = fetchMetadata,
                    fetchChapters = true,
                )
            }
            val mangaUpdate = if (manga.isLocal()) {
                fetchUpdate()
            } else {
                sourceRequests.withRequest(LibraryUpdateType.MANGA, manga.source, fetchUpdate)
            }
            requireCategoryRequestCurrent()
            val current = refresh.write {
                val metadataEdition = checkNotNull(getManga.await(manga.id))
                if (fetchMetadata) {
                    check(
                        updateManga.awaitUpdateFromSource(
                            metadataEdition,
                            mangaUpdate.manga,
                            manualFetch = false,
                            coverCache,
                        ),
                    )
                }
                checkNotNull(getManga.await(manga.id))
            }

            requireCategoryRequestCurrent()
            val result = syncChaptersWithSource.awaitRefresh(
                mangaUpdate.chapters,
                current,
                source,
                false,
                fetchWindow,
                refresh,
                initialHydration = initialHydration,
            )
            val reported = if (initialHydration) CatalogRefreshResult(emptyList(), emptyList()) else result
            refresh to reported
        } catch (_: CatalogRefreshExpired) {
            null
        }
    }

    private fun catalogCategoryEligible(categories: Set<Long>): Boolean {
        if (hydrationOnly || inputData.getBoolean(KEY_RETRY, false)) return true
        val categoryId = CategoryUpdateRequest.readCategoryId(inputData, Stack.MANGA)
        if (categoryId != -1L) return categoryId in categories
        val included = libraryPreferences.mangaUpdateCategories().get().map { it.toLong() }
        val excluded = libraryPreferences.mangaUpdateCategoriesExclude().get().map { it.toLong() }
        return (included.isEmpty() || categories.any { it in included }) && categories.none { it in excluded }
    }

    private suspend fun withUpdateNotification(
        visibility: PublicLibraryUpdateTracker<Manga>,
        manga: Manga,
        block: suspend () -> Unit,
    ) = coroutineScope {
        ensureActive()

        val visibleAtStart = visibility.onStart(
            item = manga,
            onProgress = { current, total, title ->
                progressChannel.value = LibraryUpdateProgress(current, total, title)
            },
            onNotify = { items, current, total ->
                notifier.showProgressNotification(items, current, total)
            },
        )

        block()

        ensureActive()

        visibility.onFinish(
            item = manga,
            visibleAtStart = visibleAtStart,
            onProgress = { current, total, title ->
                progressChannel.value = LibraryUpdateProgress(current, total, title)
            },
            onNotify = { items, current, total ->
                notifier.showProgressNotification(items, current, total)
            },
        )
    }

    /**
     * Writes basic file of update errors to cache dir.
     */
    private fun writeErrorFile(errors: List<Pair<Manga, String?>>): File? {
        try {
            val visibleErrors = filterPublicLibraryItems(errors, { it.first.source }, ::isSourceIncognito)
            if (visibleErrors.isNotEmpty()) {
                val file = LibraryUpdateType.MANGA.createErrorFile(
                    context.externalCacheDir ?: context.cacheDir,
                )
                file.bufferedWriter().use { out ->
                    out.write(
                        context.stringResource(MR.strings.library_errors_help, ERROR_LOG_HELP_URL) + "\n\n",
                    )
                    // Error file format:
                    // ! Error
                    //   # Source
                    //     - Manga
                    visibleErrors.groupBy({ it.second }, { it.first }).forEach { (error, mangas) ->
                        out.write("\n! ${error}\n")
                        mangas.groupBy { it.source }.forEach { (srcId, mangas) ->
                            val source = sourceManager.getOrStub(srcId)
                            out.write("  # $source\n")
                            mangas.forEach {
                                out.write("    - ${it.title}\n")
                            }
                        }
                    }
                }
                return file
            }
        } catch (_: Exception) {}
        return null
    }

    enum class StartResult {
        Started,
        AlreadyRunning,
        CategoryExpired,
    }

    companion object {
        private const val TAG = "LibraryUpdate"
        private const val WORK_NAME_AUTO = "LibraryUpdate-auto"
        private const val WORK_NAME_MANUAL = "LibraryUpdate-manual"
        internal const val WORK_NAME_HYDRATION = "LibraryUpdate-hydration"

        private const val ERROR_LOG_HELP_URL = "https://aniyomi.org/docs/guides/troubleshooting/"

        /**
         * Key for category to update.
         */
        private const val KEY_RETRY = "retry"
        internal const val KEY_HYDRATION_ONLY = "hydrationOnly"
        private val runLock = Mutex()

        private const val KEY_CATEGORY = "category"

        private val progressChannel = MutableStateFlow<LibraryUpdateProgress?>(null)

        /**
         * Non-null while a run is in progress, so screens can show how far along it is.
         */
        val progress: StateFlow<LibraryUpdateProgress?> = progressChannel.asStateFlow()

        private val summaryChannel = MutableSharedFlow<LibraryUpdateSummary>(
            extraBufferCapacity = 1,
            onBufferOverflow = BufferOverflow.DROP_OLDEST,
        )

        /**
         * Emits once per finished run, so screens can report the outcome without depending on
         * notifications being permitted.
         */
        val summaries: SharedFlow<LibraryUpdateSummary> = summaryChannel.asSharedFlow()

        fun isRunningFlow(context: Context): Flow<Boolean> = context.workManager.isRunningFlow(TAG)

        fun cancelAllWorks(context: Context) {
            LibraryUpdateRetryController.cancel(context, LibraryUpdateType.MANGA)
            context.workManager.cancelAllWorkByTag(TAG)
        }

        fun setupTask(
            context: Context,
            prefInterval: Int? = null,
        ) {
            LibraryUpdateRetryStore(context).nextDueAt(LibraryUpdateType.MANGA)?.let {
                LibraryUpdateRetryJob.schedule(context, LibraryUpdateType.MANGA, it)
            }
            val preferences = Injekt.get<LibraryPreferences>()
            val interval = prefInterval ?: preferences.autoUpdateInterval().get()
            if (interval > 0) {
                val restrictions = preferences.autoUpdateDeviceRestrictions().get()
                val constraints = libraryUpdateConstraints(restrictions)

                val request = PeriodicWorkRequestBuilder<MangaLibraryUpdateJob>(
                    interval.toLong(),
                    TimeUnit.HOURS,
                    10,
                    TimeUnit.MINUTES,
                )
                    .addTag(TAG)
                    .addTag(WORK_NAME_AUTO)
                    .setConstraints(constraints)
                    .setBackoffCriteria(BackoffPolicy.LINEAR, 10, TimeUnit.MINUTES)
                    .build()

                context.workManager.enqueueUniquePeriodicWork(
                    WORK_NAME_AUTO,
                    ExistingPeriodicWorkPolicy.UPDATE,
                    request,
                )
            } else {
                context.workManager.cancelUniqueWork(WORK_NAME_AUTO)
            }
        }

        fun startNow(
            context: Context,
            category: Category? = null,
            origin: CategoryUpdateOrigin? = null,
        ): Boolean = startNowResult(context, category, origin) == StartResult.Started

        fun startNowResult(
            context: Context,
            category: Category? = null,
            origin: CategoryUpdateOrigin? = null,
        ): StartResult {
            val seal = if (category != null && category.id > 0) origin?.seal(category) else null
            if (category != null && category.id > 0 && (origin?.isCurrent() != true || seal == null)) {
                return StartResult.CategoryExpired
            }
            val wm = context.workManager
            if (wm.isRunning(TAG)) {
                // Already running either as a scheduled or manual job
                return StartResult.AlreadyRunning
            }

            if (seal != null &&
                (origin?.isCurrent() != true || !seal.isCurrent(Injekt.get<BasePreferences>().incognitoMode().get()))
            ) {
                return StartResult.CategoryExpired
            }

            val categoryData = workDataOf(KEY_CATEGORY to category?.id)
            val inputData = seal?.attachTo(categoryData) ?: categoryData
            val request = OneTimeWorkRequestBuilder<MangaLibraryUpdateJob>()
                .addTag(TAG)
                .addTag(WORK_NAME_MANUAL)
                .setInputData(inputData)
                .build()
            if (seal != null &&
                (origin?.isCurrent() != true || !seal.isCurrent(Injekt.get<BasePreferences>().incognitoMode().get()))
            ) {
                return StartResult.CategoryExpired
            }
            wm.enqueueUniqueWork(WORK_NAME_MANUAL, ExistingWorkPolicy.KEEP, request)

            return StartResult.Started
        }

        fun startHydration(
            context: Context,
            initialDelaySeconds: Long = 0L,
            append: Boolean = false,
        ): Boolean = startHydration(
            context = context,
            restrictions = Injekt.get<LibraryPreferences>().autoUpdateDeviceRestrictions().get(),
            initialDelaySeconds = initialDelaySeconds,
            append = append,
        )

        internal fun startHydration(
            context: Context,
            restrictions: Set<String>,
            initialDelaySeconds: Long = 0L,
            append: Boolean = false,
        ): Boolean {
            val wm = context.workManager
            if (!append) {
                val active = runCatching {
                    wm.getWorkInfosForUniqueWork(WORK_NAME_HYDRATION).get().any { info ->
                        info.state == WorkInfo.State.RUNNING || info.state == WorkInfo.State.ENQUEUED
                    }
                }.getOrDefault(false)
                if (active) return false
            }
            val request = OneTimeWorkRequestBuilder<MangaLibraryUpdateJob>()
                .addTag(TAG)
                .addTag(WORK_NAME_HYDRATION)
                .setInputData(workDataOf(KEY_HYDRATION_ONLY to true))
                .setConstraints(hydrationLibraryUpdateConstraints(restrictions))
                .apply {
                    if (initialDelaySeconds > 0L) {
                        setInitialDelay(initialDelaySeconds, TimeUnit.SECONDS)
                    }
                }
                .build()
            val policy = if (append) ExistingWorkPolicy.APPEND_OR_REPLACE else ExistingWorkPolicy.KEEP
            wm.enqueueUniqueWork(WORK_NAME_HYDRATION, policy, request)
            return true
        }

        fun startRetry(context: Context, entryIds: List<Long>): Boolean = startRetry(
            context,
            entryIds,
            Injekt.get<LibraryPreferences>().autoUpdateDeviceRestrictions().get(),
        )

        internal fun startRetry(context: Context, entryIds: List<Long>, restrictions: Set<String>): Boolean {
            val wm = context.workManager
            if (entryIds.isEmpty() || wm.isRunning(TAG)) return false
            val request = OneTimeWorkRequestBuilder<MangaLibraryUpdateJob>()
                .addTag(TAG)
                .setInputData(workDataOf(KEY_RETRY to true))
                .setConstraints(libraryUpdateConstraints(restrictions))
                .build()
            wm.enqueueUniqueWork("${WORK_NAME_MANUAL}-retry", ExistingWorkPolicy.KEEP, request)
            return true
        }

        fun stop(context: Context) {
            LibraryUpdateRetryController.cancel(context, LibraryUpdateType.MANGA)
            val wm = context.workManager
            val workQuery = WorkQuery.Builder.fromTags(listOf(TAG))
                .addStates(listOf(WorkInfo.State.RUNNING))
                .build()
            wm.getWorkInfos(workQuery).get()
                // Should only return one work but just in case
                .forEach {
                    wm.cancelWorkById(it.id)

                    // Re-enqueue cancelled scheduled work
                    if (it.tags.contains(WORK_NAME_AUTO)) {
                        setupTask(context)
                    }
                }
        }
    }
}
