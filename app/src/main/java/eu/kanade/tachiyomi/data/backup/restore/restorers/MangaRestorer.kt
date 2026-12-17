package eu.kanade.tachiyomi.data.backup.restore.restorers

import aniyomi.domain.sync.causal.ItemKey
import eu.kanade.domain.entries.manga.interactor.UpdateManga
import eu.kanade.tachiyomi.data.backup.models.BackupCategory
import eu.kanade.tachiyomi.data.backup.models.BackupChapter
import eu.kanade.tachiyomi.data.backup.models.BackupHistory
import eu.kanade.tachiyomi.data.backup.models.BackupManga
import eu.kanade.tachiyomi.data.backup.models.BackupTracking
import eu.kanade.tachiyomi.data.backup.restore.ReviewedBackupChoice
import kotlinx.serialization.json.JsonObject
import tachiyomi.data.MangaUpdateStrategyColumnAdapter
import tachiyomi.data.MemoColumnAdapter
import tachiyomi.data.handlers.manga.MangaDatabaseHandler
import tachiyomi.domain.category.manga.interactor.GetMangaCategories
import tachiyomi.domain.entries.manga.interactor.GetMangaByUrlAndSourceId
import tachiyomi.domain.entries.manga.interactor.MangaFetchInterval
import tachiyomi.domain.entries.manga.model.Manga
import tachiyomi.domain.items.chapter.interactor.GetChaptersByMangaId
import tachiyomi.domain.items.chapter.model.Chapter
import tachiyomi.domain.track.manga.interactor.GetMangaTracks
import tachiyomi.domain.track.manga.interactor.InsertMangaTrack
import tachiyomi.domain.track.manga.model.MangaTrack
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.get
import java.time.ZonedDateTime
import java.util.Date
import kotlin.math.max

class MangaRestorer(
    private val handler: MangaDatabaseHandler = Injekt.get(),
    private val getCategories: GetMangaCategories = Injekt.get(),
    private val getMangaByUrlAndSourceId: GetMangaByUrlAndSourceId = Injekt.get(),
    private val getChaptersByMangaId: GetChaptersByMangaId = Injekt.get(),
    private val updateManga: UpdateManga = Injekt.get(),
    private val getTracks: GetMangaTracks = Injekt.get(),
    private val insertTrack: InsertMangaTrack = Injekt.get(),
    fetchInterval: MangaFetchInterval = Injekt.get(),
) {

    private var now = ZonedDateTime.now()
    private var currentFetchWindow = fetchInterval.getWindow(now)

    init {
        now = ZonedDateTime.now()
        currentFetchWindow = fetchInterval.getWindow(now)
    }

    suspend fun requireLegacyState() {
        handler.await {
            check(syncQueries.legacyRestoreBlocked().executeAsOne() == 0L) {
                "Persisted synchronization state requires a reviewed backup import"
            }
        }
    }

    suspend fun getExistingMatcher(): (Long, String) -> Boolean {
        val urlsBySource = handler.awaitList { mangaQueries.getAllMangaSourceAndUrl() }
            .groupBy({ it.source }, { it.url })
            .mapValues { (_, urls) -> urls.toHashSet() }
        return { source, url -> urlsBySource[source]?.contains(url) == true }
    }

    suspend fun restore(
        backupManga: BackupManga,
        backupCategories: List<BackupCategory>,
        onWarning: (String) -> Unit = {},
    ) = restore(backupManga, backupCategories, null, {}, null, onWarning)

    internal suspend fun restoreReviewed(
        backupManga: BackupManga,
        backupCategories: List<BackupCategory>,
        choice: ReviewedBackupChoice,
        guard: () -> Unit,
        revalidate: suspend (Manga?, List<Chapter>) -> Unit,
        onWarning: (String) -> Unit,
        syncWrite: (suspend (Long, Map<String, Long>) -> Unit)? = null,
        preserveExistingProgressOnly: Boolean = false,
    ) = restore(
        backupManga,
        backupCategories,
        choice,
        guard,
        revalidate,
        onWarning,
        syncWrite,
        preserveExistingProgressOnly,
    )

    private suspend fun restore(
        backupManga: BackupManga,
        backupCategories: List<BackupCategory>,
        choice: ReviewedBackupChoice?,
        guard: () -> Unit,
        revalidate: (suspend (Manga?, List<Chapter>) -> Unit)?,
        onWarning: (String) -> Unit,
        syncWrite: (suspend (Long, Map<String, Long>) -> Unit)? = null,
        preserveExistingProgressOnly: Boolean = false,
    ) {
        require(choice != ReviewedBackupChoice.SKIP)
        val keepDevice = choice == ReviewedBackupChoice.KEEP_DEVICE
        val reviewed = choice != null
        val skippedHistory = handler.await(inTransaction = true) {
            guard()
            check(syncWrite != null || syncQueries.legacyRestoreBlocked().executeAsOne() == 0L) {
                "Persisted synchronization state requires a reviewed backup import"
            }
            val dbManga = findExistingManga(backupManga)
            val existingChapters = if (revalidate == null) {
                null
            } else {
                dbManga?.let { getChaptersByMangaId.await(it.id) }.orEmpty()
            }
            if (revalidate != null) {
                revalidate(dbManga, existingChapters.orEmpty())
            }
            guard()
            val manga = backupManga.getMangaImpl().let {
                if (syncWrite == null || it.source == 0L) it else it.copy(favorite = dbManga?.favorite ?: false)
            }
            val restoredManga = when {
                keepDevice -> mergeUnmatchedMemo(manga, checkNotNull(dbManga))
                dbManga == null -> restoreNewManga(manga)
                else -> restoreExistingManga(manga, dbManga, reviewed)
            }

            val (skippedHistory, ids) = restoreMangaDetails(
                manga = restoredManga,
                chapters = when {
                    preserveExistingProgressOnly ->
                        backupManga.chapters
                            .filter { it.catalogAvailable }
                            .map { it.copy(read = false, bookmark = false, lastPageRead = 0) }
                    syncWrite == null || manga.source == 0L -> backupManga.chapters
                    else -> {
                        backupManga.chapters.map { it.copy(read = false, bookmark = false, lastPageRead = 0) } +
                            backupManga.history.mapNotNull { it.chapter?.historyMetadata() }
                                .filter { metadata -> backupManga.chapters.none { it.url == metadata.url } }
                                .distinctBy { it.url }
                    }
                },
                categories = backupManga.categories,
                backupCategories = backupCategories,
                history = backupManga.history
                    .takeIf { !preserveExistingProgressOnly && (syncWrite == null || manga.source == 0L) }
                    .orEmpty(),
                tracks = backupManga.tracking,
                reviewed = reviewed,
                keepDevice = keepDevice,
                existingChapters = existingChapters,
                collectIds = !preserveExistingProgressOnly && syncWrite != null && manga.source != 0L,
                excludedScanlators = backupManga.excludedScanlators,
                preserveExistingProgressOnly = preserveExistingProgressOnly,
            )
            if (!preserveExistingProgressOnly && (syncWrite == null || manga.source == 0L)) {
                restoreDetachedCatalogState(restoredManga, backupManga.chapters, backupManga.history, keepDevice)
            }
            if (syncWrite != null) syncWrite(restoredManga.id, ids)
            guard()
            skippedHistory
        }
        if (skippedHistory > 0) {
            onWarning("$skippedHistory history entries could not be restored because their chapter metadata is missing")
        }
    }

    private suspend fun findExistingManga(backupManga: BackupManga): Manga? {
        return getMangaByUrlAndSourceId.await(backupManga.url, backupManga.source)
    }

    private suspend fun mergeUnmatchedMemo(manga: Manga, device: Manga): Manga {
        val memo = JsonObject(manga.memo + device.memo)
        return if (memo == device.memo) device else updateManga(device.copy(memo = memo))
    }

    private suspend fun restoreExistingManga(manga: Manga, dbManga: Manga, reviewed: Boolean): Manga {
        if (reviewed) {
            return updateManga(
                manga.copy(
                    id = dbManga.id,
                    initialized = dbManga.initialized || manga.description != null,
                    lastUpdate = dbManga.lastUpdate,
                    coverLastModified = dbManga.coverLastModified,
                    version = max(manga.version, dbManga.version),
                    memo = JsonObject(dbManga.memo + manga.memo),
                ),
            )
        }
        return if (manga.version > dbManga.version) {
            updateManga(dbManga.copyFrom(manga).copy(id = dbManga.id))
        } else {
            updateManga(manga.copyFrom(dbManga).copy(id = dbManga.id))
        }
    }

    private fun Manga.copyFrom(newer: Manga): Manga {
        return this.copy(
            favorite = this.favorite || newer.favorite,
            author = newer.author,
            artist = newer.artist,
            description = newer.description,
            genre = newer.genre,
            thumbnailUrl = newer.thumbnailUrl,
            status = newer.status,
            initialized = this.initialized || newer.initialized,
            version = newer.version,
        )
    }

    private suspend fun updateManga(manga: Manga): Manga {
        handler.await(true) {
            mangaQueries.update(
                source = manga.source,
                url = manga.url,
                artist = manga.artist,
                author = manga.author,
                description = manga.description,
                genre = manga.genre?.joinToString(separator = ", "),
                title = manga.title,
                status = manga.status,
                thumbnailUrl = manga.thumbnailUrl,
                favorite = manga.favorite,
                lastUpdate = manga.lastUpdate,
                nextUpdate = null,
                calculateInterval = null,
                initialized = manga.initialized,
                viewer = manga.viewerFlags,
                chapterFlags = manga.chapterFlags,
                coverLastModified = manga.coverLastModified,
                dateAdded = manga.dateAdded,
                mangaId = manga.id,
                updateStrategy = manga.updateStrategy.let(MangaUpdateStrategyColumnAdapter::encode),
                version = manga.version,
                isSyncing = 1,
                memo = manga.memo.let(MemoColumnAdapter::encode),
            )
        }
        return manga
    }

    private suspend fun restoreNewManga(
        manga: Manga,
    ): Manga {
        val restored = manga.copy(initialized = manga.description != null)
        return restored.copy(id = insertManga(restored))
    }

    private suspend fun restoreDetachedCatalogState(
        manga: Manga,
        children: List<BackupChapter>,
        history: List<BackupHistory>,
        keepDevice: Boolean,
    ) = handler.await(inTransaction = true) {
        val editionHash = ItemKey("fingerprint", manga.url).urlHash
        val metadata = children + history.mapNotNull { it.chapter }
        val active = metadata.filter { it.catalogAvailable }.mapTo(HashSet()) { it.url }
        metadata.filter { !it.catalogAvailable && it.url !in active }.distinctBy { it.url }.forEach { child ->
            if (chapterQueries.getChapterByUrlAndMangaId(child.url, manga.id).executeAsOneOrNull() != null) {
                return@forEach
            }
            val itemHash = ItemKey("fingerprint", child.url).urlHash
            val saved = catalogPersonalStateQueries.get("", "", manga.source, editionHash, itemHash)
                .executeAsOneOrNull()
            if (keepDevice && saved != null) return@forEach
            val matchingHistory = history.filter { it.url == child.url }
            val blocked = historyQueries.legacyRestoreHistoryBlocked(manga.source, editionHash, itemHash)
                .executeAsOne()
            val historyAt = if (blocked) {
                null
            } else {
                (matchingHistory.map { it.lastRead } + listOfNotNull(saved?.history_at))
                    .filter { it > 0 }.maxOrNull()
            }
            catalogPersonalStateQueries.remember(
                "",
                "",
                manga.source,
                editionHash,
                itemHash,
                manga.url,
                child.url,
                child.name,
                child.read || saved?.completed == true,
                child.bookmark || saved?.bookmark == true,
                max(child.lastPageRead, saved?.position ?: 0),
                false,
                historyAt,
                if (blocked) {
                    0
                } else {
                    max(
                        matchingHistory.maxOfOrNull { it.readDuration } ?: 0,
                        saved?.history_duration ?: 0,
                    )
                },
            )
        }
    }

    private suspend fun restoreChapters(
        manga: Manga,
        backupChapters: List<BackupChapter>,
        reviewed: Boolean,
        keepDevice: Boolean,
        existingChapters: List<Chapter>?,
        collectIds: Boolean,
        preserveExistingProgressOnly: Boolean = false,
    ): Map<String, Long> {
        val dbChaptersByUrl = (existingChapters ?: getChaptersByMangaId.await(manga.id))
            .associateBy { it.url }

        val (updatedChapters, newChapters) = backupChapters
            .filter { it.catalogAvailable || it.url in dbChaptersByUrl }
            .map { it.toChapterImpl() }
            .groupingBy { it.url }
            .reduce { _, kept, other ->
                kept.copy(
                    read = kept.read || other.read,
                    bookmark = kept.bookmark || other.bookmark,
                    lastPageRead = max(kept.lastPageRead, other.lastPageRead),
                    scanlator = kept.scanlator?.takeUnless { it.isBlank() } ?: other.scanlator,
                    dateFetch = listOf(kept.dateFetch, other.dateFetch).filter { it > 0 }.minOrNull() ?: 0,
                    dateUpload = max(kept.dateUpload, other.dateUpload),
                    lastModifiedAt = max(kept.lastModifiedAt, other.lastModifiedAt),
                    memo = JsonObject(other.memo + kept.memo),
                )
            }
            .values
            .mapNotNull {
                val chapter = it.copy(mangaId = manga.id)

                val dbChapter = dbChaptersByUrl[chapter.url]
                    ?: // New chapter
                    return@mapNotNull chapter

                if (keepDevice) return@mapNotNull null

                val effective = if (preserveExistingProgressOnly) {
                    chapter.copy(
                        read = dbChapter.read,
                        bookmark = dbChapter.bookmark,
                        lastPageRead = dbChapter.lastPageRead,
                    )
                } else {
                    chapter
                }

                if (effective.forComparison(reviewed) == dbChapter.forComparison(reviewed)) {
                    // Same state; skip
                    return@mapNotNull null
                }

                // Update to an existing chapter
                val metadata = if (reviewed) effective else effective.copyFrom(dbChapter)
                metadata.copy(
                    id = dbChapter.id,
                    scanlator = if (reviewed) {
                        effective.scanlator ?: dbChapter.scanlator
                    } else {
                        dbChapter.scanlator?.takeUnless { it.isBlank() } ?: effective.scanlator
                    },
                    read = if (preserveExistingProgressOnly) {
                        dbChapter.read
                    } else {
                        effective.read || dbChapter.read
                    },
                    bookmark = if (preserveExistingProgressOnly) {
                        dbChapter.bookmark
                    } else {
                        effective.bookmark || dbChapter.bookmark
                    },
                    lastPageRead = if (preserveExistingProgressOnly) {
                        dbChapter.lastPageRead
                    } else {
                        max(effective.lastPageRead, dbChapter.lastPageRead)
                    },
                    memo = if (reviewed) {
                        JsonObject(dbChapter.memo + effective.memo)
                    } else {
                        JsonObject(effective.memo + dbChapter.memo)
                    },
                )
            }
            .partition { it.id > 0 }

        val newIds = insertNewChapters(newChapters, collectIds)
        updateExistingChapters(updatedChapters, reviewed)
        return if (collectIds) dbChaptersByUrl.mapValues { it.value.id } + newIds else emptyMap()
    }

    private fun Chapter.forComparison(reviewed: Boolean) = copy(
        id = 0L,
        mangaId = 0L,
        dateFetch = 0L,
        dateUpload = if (reviewed) dateUpload else 0L,
        lastModifiedAt = 0L,
        version = 0L,
    )

    private suspend fun insertNewChapters(
        chapters: List<Chapter>,
        collectIds: Boolean = false,
    ): Map<String, Long> = handler.await(true) {
        buildMap {
            chapters.forEach { chapter ->
                chapterQueries.insert(
                    chapter.mangaId,
                    chapter.url,
                    chapter.name,
                    chapter.scanlator,
                    chapter.read,
                    chapter.bookmark,
                    chapter.lastPageRead,
                    chapter.chapterNumber,
                    chapter.sourceOrder,
                    chapter.dateFetch,
                    chapter.dateUpload,
                    chapter.version,
                    chapter.memo,
                )
                if (collectIds) {
                    put(chapter.url, chapterQueries.getExistingId(chapter.mangaId, chapter.url).executeAsOne())
                }
            }
        }
    }

    private suspend fun updateExistingChapters(chapters: List<Chapter>, reviewed: Boolean) {
        handler.await(true) {
            chapters.forEach { chapter ->
                chapterQueries.update(
                    mangaId = null,
                    url = null,
                    name = chapter.name.takeIf { reviewed },
                    scanlator = chapter.scanlator,
                    read = chapter.read,
                    bookmark = chapter.bookmark,
                    lastPageRead = chapter.lastPageRead,
                    chapterNumber = chapter.chapterNumber.takeIf { reviewed },
                    sourceOrder = chapter.sourceOrder.takeIf { reviewed },
                    dateFetch = null,
                    dateUpload = chapter.dateUpload.takeIf { reviewed },
                    chapterId = chapter.id,
                    version = chapter.version,
                    isSyncing = 0,
                    memo = chapter.memo.let(MemoColumnAdapter::encode),
                )
            }
        }
    }

    /**
     * Inserts manga and returns id
     *
     * @return id of [Manga], null if not found
     */
    private suspend fun insertManga(manga: Manga): Long {
        return handler.awaitOneExecutable(true) {
            mangaQueries.insert(
                source = manga.source,
                url = manga.url,
                artist = manga.artist,
                author = manga.author,
                description = manga.description,
                genre = manga.genre,
                title = manga.title,
                status = manga.status,
                thumbnailUrl = manga.thumbnailUrl,
                favorite = manga.favorite,
                lastUpdate = manga.lastUpdate,
                nextUpdate = 0L,
                calculateInterval = 0L,
                initialized = manga.initialized,
                viewerFlags = manga.viewerFlags,
                chapterFlags = manga.chapterFlags,
                coverLastModified = manga.coverLastModified,
                dateAdded = manga.dateAdded,
                updateStrategy = manga.updateStrategy,
                version = manga.version,
                memo = manga.memo,
            )
            mangaQueries.getExistingId(manga.source, manga.url)
        }
    }

    private suspend fun restoreMangaDetails(
        manga: Manga,
        chapters: List<BackupChapter>,
        categories: List<Long>,
        backupCategories: List<BackupCategory>,
        history: List<BackupHistory>,
        tracks: List<BackupTracking>,
        excludedScanlators: List<String>,
        reviewed: Boolean,
        keepDevice: Boolean,
        existingChapters: List<Chapter>?,
        collectIds: Boolean,
        preserveExistingProgressOnly: Boolean = false,
    ): Pair<Int, Map<String, Long>> {
        restoreCategories(manga, categories, backupCategories, reviewed)
        val ids = restoreChapters(
            manga,
            chapters,
            reviewed,
            keepDevice,
            existingChapters,
            collectIds,
            preserveExistingProgressOnly,
        )
        restoreTracking(manga, tracks, reviewed, keepDevice)
        val skippedHistory = restoreHistory(manga, history, reviewed, keepDevice)
        restoreExcludedScanlators(manga, excludedScanlators)
        updateManga.awaitUpdateFetchInterval(manga, now, currentFetchWindow)
        return skippedHistory to ids
    }

    /**
     * Restores the categories a manga is in.
     *
     * @param manga the manga whose categories have to be restored.
     * @param categories the categories to restore.
     */
    private suspend fun restoreCategories(
        manga: Manga,
        categories: List<Long>,
        backupCategories: List<BackupCategory>,
        reviewed: Boolean,
    ) {
        val dbCategories = getCategories.await()
        val dbCategoriesByName = dbCategories.associateBy { it.name }

        val backupCategoriesByOrder = if (reviewed) {
            backupCategories.groupBy { it.order }.mapNotNull { (order, candidates) ->
                candidates.singleOrNull()?.let { order to it }
            }.toMap()
        } else {
            backupCategories.associateBy { it.order }
        }

        val mangaCategoriesToUpdate = categories.mapNotNull { backupCategoryOrder ->
            backupCategoriesByOrder[backupCategoryOrder]?.let { backupCategory ->
                dbCategoriesByName[backupCategory.name]?.let { dbCategory ->
                    Pair(manga.id, dbCategory.id)
                }
            }
        }

        if (mangaCategoriesToUpdate.isNotEmpty()) {
            handler.await(true) {
                if (!reviewed) manga_categoryQueries.deleteMangaCategoryByMangaId(manga.id)
                mangaCategoriesToUpdate.forEach { (mangaId, categoryId) ->
                    manga_categoryQueries.insert(mangaId, categoryId)
                }
            }
        }
    }

    private suspend fun restoreHistory(
        manga: Manga,
        backupHistory: List<BackupHistory>,
        reviewed: Boolean,
        keepDevice: Boolean,
    ): Int {
        val mangaId = manga.id
        val editionHash = ItemKey("fingerprint", manga.url).urlHash
        var skippedHistory = 0
        val mergedHistory = backupHistory.groupingBy { it.url }.reduce { _, kept, other ->
            kept.copy(
                lastRead = max(kept.lastRead, other.lastRead),
                chapter = kept.chapter?.takeIf { it.url == kept.url }
                    ?: other.chapter?.takeIf { it.url == other.url },
                readDuration = if (reviewed) {
                    max(kept.readDuration, other.readDuration)
                } else {
                    kept.readDuration + other.readDuration
                },
            )
        }
        val toUpdate = mergedHistory.values.mapNotNull { history ->
            if (history.chapter?.catalogAvailable == false &&
                handler.awaitOneOrNull { chapterQueries.getChapterByUrlAndMangaId(history.url, mangaId) } == null
            ) {
                return@mapNotNull null
            }
            val suppressed = handler.awaitOne {
                historyQueries.legacyRestoreHistoryBlocked(
                    manga.source,
                    editionHash,
                    ItemKey("fingerprint", history.url).urlHash,
                )
            }
            if (suppressed) return@mapNotNull null
            val dbHistory = handler.awaitOneOrNull { historyQueries.getHistoryByChapterUrl(mangaId, history.url) }
            val item = history.getHistoryImpl()
            if (keepDevice && dbHistory != null) return@mapNotNull null
            // A reset row keeps its local history deletion even when the file has an older date.
            if (reviewed && dbHistory?.last_read?.time == 0L) return@mapNotNull null

            if (dbHistory == null) {
                var chapter = handler.awaitOneOrNull { chapterQueries.getChapterByUrlAndMangaId(history.url, mangaId) }
                if (chapter == null) {
                    history.chapter?.takeIf { it.url == history.url }?.let { metadata ->
                        insertNewChapters(
                            listOf(metadata.historyMetadata().toChapterImpl().copy(mangaId = mangaId)),
                        )
                        chapter = handler.awaitOneOrNull {
                            chapterQueries.getChapterByUrlAndMangaId(history.url, mangaId)
                        }
                    }
                }
                return@mapNotNull if (chapter == null) {
                    skippedHistory++
                    null
                } else {
                    // New history entry
                    item.copy(chapterId = chapter!!.id)
                }
            }

            // Update history entry
            item.copy(
                id = dbHistory.id,
                chapterId = dbHistory.chapter_id,
                readAt = max(item.readAt?.time ?: 0L, dbHistory.last_read?.time ?: 0L)
                    .takeIf { it > 0L }
                    ?.let { Date(it) },
                readDuration = max(item.readDuration, dbHistory.time_read) - dbHistory.time_read,
            )
        }

        if (toUpdate.isNotEmpty()) {
            handler.await(true) {
                toUpdate.forEach {
                    historyQueries.upsert(
                        it.chapterId,
                        it.readAt,
                        it.readDuration,
                    )
                }
            }
        }
        return skippedHistory
    }

    private suspend fun restoreTracking(
        manga: Manga,
        backupTracks: List<BackupTracking>,
        reviewed: Boolean,
        keepDevice: Boolean,
    ) {
        val dbTrackByTrackerId = getTracks.await(manga.id).associateBy { it.trackerId }

        val (existingTracks, newTracks) = backupTracks
            .mapNotNull {
                val track = it.getTrackImpl()
                val dbTrack = dbTrackByTrackerId[track.trackerId]
                    ?: // New track
                    return@mapNotNull track.copy(
                        id = 0, // Let DB assign new ID
                        mangaId = manga.id,
                    )

                if (keepDevice) return@mapNotNull null

                if (track.forComparison() == dbTrack.forComparison()) {
                    // Same state; skip
                    return@mapNotNull null
                }

                // Update to an existing track
                val metadata = if (reviewed) track else dbTrack
                metadata.copy(
                    id = dbTrack.id,
                    mangaId = dbTrack.mangaId,
                    remoteId = track.remoteId,
                    libraryId = track.libraryId,
                    lastChapterRead = max(dbTrack.lastChapterRead, track.lastChapterRead),
                )
            }
            .partition { it.id > 0 }

        if (newTracks.isNotEmpty()) {
            insertTrack.awaitAll(newTracks)
        }
        if (existingTracks.isNotEmpty()) {
            handler.await(true) {
                existingTracks.forEach { track ->
                    manga_trackQueries.update(
                        track.mangaId,
                        track.trackerId,
                        track.remoteId,
                        track.libraryId,
                        track.title,
                        track.lastChapterRead,
                        track.totalChapters,
                        track.status,
                        track.score,
                        track.remoteUrl,
                        track.startDate,
                        track.finishDate,
                        track.private,
                        track.id,
                    )
                }
            }
        }
    }

    private fun MangaTrack.forComparison() = this.copy(id = 0L, mangaId = 0L)

    /**
     * Restores the excluded scanlators for the manga.
     *
     * @param manga the manga whose excluded scanlators have to be restored.
     * @param excludedScanlators the excluded scanlators to restore.
     */
    private suspend fun restoreExcludedScanlators(manga: Manga, excludedScanlators: List<String>) {
        if (excludedScanlators.isEmpty()) return
        val existingExcludedScanlators = handler.awaitList {
            excluded_scanlatorQueries.getExcludedScanlatorsByMangaId(manga.id)
        }
        val toInsert = excludedScanlators.filter { it !in existingExcludedScanlators }
        if (toInsert.isNotEmpty()) {
            handler.await {
                toInsert.forEach {
                    excluded_scanlatorQueries.insert(manga.id, it)
                }
            }
        }
    }
}
