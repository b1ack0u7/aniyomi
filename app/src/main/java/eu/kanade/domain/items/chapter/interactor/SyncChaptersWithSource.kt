package eu.kanade.domain.items.chapter.interactor

import aniyomi.data.sync.causal.catalogItemIdentities
import aniyomi.data.sync.causal.validateSecondaryPhysicalObservation
import aniyomi.domain.sync.causal.CatalogMutationPolicy
import aniyomi.domain.sync.causal.SecondaryContentIdentity
import aniyomi.domain.sync.causal.trailingSlashAlternate
import eu.kanade.domain.entries.manga.interactor.GetExcludedScanlators
import eu.kanade.domain.entries.manga.interactor.UpdateManga
import eu.kanade.domain.entries.manga.model.isInitialCatalogHydration
import eu.kanade.domain.entries.manga.model.toSManga
import eu.kanade.domain.items.chapter.model.copyFromSChapter
import eu.kanade.domain.items.chapter.model.toSChapter
import eu.kanade.domain.sync.CatalogRefreshExpired
import eu.kanade.domain.sync.CatalogRefreshResult
import eu.kanade.domain.sync.MangaCatalogRefresh
import eu.kanade.tachiyomi.data.download.manga.MangaDownloadManager
import eu.kanade.tachiyomi.data.download.manga.MangaDownloadProvider
import eu.kanade.tachiyomi.source.MangaSource
import eu.kanade.tachiyomi.source.model.SChapter
import eu.kanade.tachiyomi.source.online.HttpSource
import tachiyomi.data.entries.manga.MangaMapper
import tachiyomi.data.items.chapter.ChapterSanitizer
import tachiyomi.domain.entries.manga.model.Manga
import tachiyomi.domain.items.chapter.interactor.GetChaptersByMangaId
import tachiyomi.domain.items.chapter.interactor.ShouldUpdateDbChapter
import tachiyomi.domain.items.chapter.model.Chapter
import tachiyomi.domain.items.chapter.model.NoChaptersException
import tachiyomi.domain.items.chapter.model.toChapterUpdate
import tachiyomi.domain.items.chapter.repository.ChapterRepository
import tachiyomi.domain.items.chapter.service.ChapterRecognition
import tachiyomi.domain.library.service.LibraryPreferences
import tachiyomi.source.local.entries.manga.isLocal
import java.lang.Long.max
import java.time.ZonedDateTime
import java.util.TreeSet

class SyncChaptersWithSource(
    private val downloadManager: MangaDownloadManager,
    private val downloadProvider: MangaDownloadProvider,
    private val chapterRepository: ChapterRepository,
    private val shouldUpdateDbChapter: ShouldUpdateDbChapter,
    private val updateManga: UpdateManga,
    private val getChaptersByMangaId: GetChaptersByMangaId,
    private val getExcludedScanlators: GetExcludedScanlators,
    private val libraryPreferences: LibraryPreferences,
) {

    /**
     * Method to synchronize db chapters with source ones
     *
     * @param rawSourceChapters the chapters from the source.
     * @param manga the manga the chapters belong to.
     * @param source the source the manga belongs to.
     * @return Newly added chapters
     */
    suspend fun await(
        rawSourceChapters: List<SChapter>,
        manga: Manga,
        source: MangaSource,
        manualFetch: Boolean = false,
        fetchWindow: Pair<Long, Long> = Pair(0, 0),
        initialHydration: Boolean = false,
    ): List<Chapter> = refreshCatalog(
        rawSourceChapters,
        manga,
        source,
        manualFetch,
        fetchWindow,
        null,
        initialHydration,
    ).items

    suspend fun awaitRefresh(
        rawSourceChapters: List<SChapter>,
        manga: Manga,
        source: MangaSource,
        manualFetch: Boolean,
        fetchWindow: Pair<Long, Long>,
        refresh: MangaCatalogRefresh,
        initialHydration: Boolean = false,
    ): CatalogRefreshResult<Chapter> = refreshCatalog(
        rawSourceChapters,
        manga,
        source,
        manualFetch,
        fetchWindow,
        refresh,
        initialHydration,
    )

    private suspend fun refreshCatalog(
        rawSourceChapters: List<SChapter>,
        manga: Manga,
        source: MangaSource,
        manualFetch: Boolean,
        fetchWindow: Pair<Long, Long>,
        refresh: MangaCatalogRefresh?,
        initialHydration: Boolean,
    ): CatalogRefreshResult<Chapter> {
        val policy = refresh?.policy ?: CatalogMutationPolicy.capture()
        if (rawSourceChapters.isEmpty() && !source.isLocal()) {
            throw NoChaptersException()
        }

        val now = ZonedDateTime.now()
        val nowMillis = now.toInstant().toEpochMilli()

        val sourceChapters = rawSourceChapters
            .distinctBy { it.url }
            .mapIndexed { i, sChapter ->
                Chapter.create()
                    .copyFromSChapter(sChapter)
                    .copy(name = with(ChapterSanitizer) { sChapter.name.sanitize(manga.title) })
                    .copy(mangaId = manga.id, sourceOrder = i.toLong())
            }

        val permitsLegacyInheritance = policy.permitsLegacyPersonalInheritance &&
            !chapterRepository.isLegacyCatalogProtected(manga.id)
        val dbChapters = getChaptersByMangaId.await(manga.id)
        val dbChaptersByUrl = dbChapters.associateBy { it.url }
        val sourceChapterUrls = sourceChapters.mapTo(HashSet()) { it.url }
        val matchedDbUrls = sourceChapterUrls.filterTo(HashSet()) { it in dbChaptersByUrl }
        val trailingSlashMatchesBySourceUrl = buildMap {
            for (sourceChapter in sourceChapters) {
                val sourceUrl = sourceChapter.url
                if (sourceUrl in dbChaptersByUrl) continue
                val altUrl = trailingSlashAlternate(sourceUrl) ?: continue
                if (altUrl in sourceChapterUrls || altUrl in matchedDbUrls) continue
                val dbChapter = dbChaptersByUrl[altUrl] ?: continue
                put(sourceUrl, dbChapter)
                matchedDbUrls.add(altUrl)
            }
        }

        val newChapters = mutableListOf<Chapter>()
        val updatedChapters = mutableListOf<Chapter>()
        val renames = mutableListOf<Pair<Long, suspend () -> Unit>>()
        val removedChapters = dbChapters.filterNot { it.url in matchedDbUrls }
        policy.requireStableCatalog(removingItems = removedChapters.isNotEmpty())

        // Used to not set upload date of older chapters
        // to a higher value than newer chapters
        var maxSeenUploadDate = 0L

        for (sourceChapter in sourceChapters) {
            var chapter = sourceChapter

            // Update metadata from source if necessary.
            if (source is HttpSource) {
                val sChapter = chapter.toSChapter()
                source.prepareNewChapter(sChapter, manga.toSManga())
                chapter = chapter.copyFromSChapter(sChapter)
            }

            // Recognize chapter number for the chapter.
            val chapterNumber = ChapterRecognition.parseChapterNumber(
                manga.title,
                chapter.name,
                chapter.chapterNumber,
            )
            chapter = chapter.copy(chapterNumber = chapterNumber)

            val dbChapter = dbChaptersByUrl[chapter.url] ?: trailingSlashMatchesBySourceUrl[sourceChapter.url]

            if (dbChapter == null) {
                val toAddChapter = if (chapter.dateUpload == 0L) {
                    val altDateUpload = if (maxSeenUploadDate == 0L) nowMillis else maxSeenUploadDate
                    chapter.copy(dateUpload = altDateUpload)
                } else {
                    maxSeenUploadDate = max(maxSeenUploadDate, sourceChapter.dateUpload)
                    chapter
                }
                newChapters.add(toAddChapter)
            } else {
                if (shouldUpdateDbChapter.await(dbChapter, chapter)) {
                    val shouldRenameChapter = downloadProvider.isChapterDirNameChanged(
                        dbChapter,
                        chapter,
                    ) &&
                        downloadManager.isChapterDownloaded(
                            dbChapter.name,
                            dbChapter.scanlator,
                            manga.title,
                            manga.source,
                        )

                    if (shouldRenameChapter) {
                        if (refresh == null) {
                            downloadManager.renameChapter(source, manga, dbChapter, chapter)
                        } else {
                            val target = chapter
                            renames +=
                                dbChapter.id to { downloadManager.renameChapter(source, manga, dbChapter, target) }
                        }
                    }
                    var toChangeChapter = dbChapter.copy(
                        name = chapter.name,
                        chapterNumber = chapter.chapterNumber,
                        scanlator = chapter.scanlator,
                        sourceOrder = chapter.sourceOrder,
                    )
                    // Only ever fill in a missing date; sources without real upload dates report
                    // the current time and would otherwise overwrite the recorded one every update.
                    if (chapter.dateUpload != 0L && dbChapter.dateUpload == 0L) {
                        toChangeChapter = toChangeChapter.copy(dateUpload = chapter.dateUpload)
                    }
                    updatedChapters.add(toChangeChapter)
                }
            }
        }

        // Return if there's nothing to add, delete, or update to avoid unnecessary db transactions.
        if (newChapters.isEmpty() && removedChapters.isEmpty() && updatedChapters.isEmpty()) {
            if (manualFetch || manga.fetchInterval == 0 || manga.nextUpdate < fetchWindow.first) {
                // Nothing was written, so the chapters already read above are still current and
                // save the interval calculation a second pass over the whole chapter list.
                suspend fun updateCalendar(current: Manga): Boolean {
                    val excludedScanlators = getExcludedScanlators.await(manga.id)
                    return updateManga.awaitUpdateFetchInterval(
                        current,
                        now,
                        fetchWindow,
                        chapters = dbChapters.filterNot { it.scanlator in excludedScanlators },
                    )
                }
                if (refresh == null) {
                    updateCalendar(manga)
                } else {
                    refresh.write(checkChildren = true) {
                        if (getChaptersByMangaId.await(manga.id) != dbChapters) throw CatalogRefreshExpired()
                        check(updateCalendar(mangaQueries.getMangaById(manga.id, MangaMapper::mapManga).executeAsOne()))
                    }
                }
            }
            return CatalogRefreshResult(emptyList(), emptyList())
        }

        val changedOrDuplicateReadUrls = mutableSetOf<String>()

        val deletedChapterNumbers = TreeSet<Double>()
        val deletedReadChapterNumbers = TreeSet<Double>()
        val deletedBookmarkedChapterNumbers = TreeSet<Double>()

        val readChapterNumbers = dbChapters
            .asSequence()
            .filter { it.read && it.isRecognizedNumber }
            .map { it.chapterNumber }
            .toSet()

        removedChapters.forEach { chapter ->
            if (chapter.read) deletedReadChapterNumbers.add(chapter.chapterNumber)
            if (chapter.bookmark) deletedBookmarkedChapterNumbers.add(chapter.chapterNumber)
            deletedChapterNumbers.add(chapter.chapterNumber)
        }

        val deletedChapterNumberDateFetchMap = removedChapters.sortedByDescending { it.dateFetch }
            .associate { it.chapterNumber to it.dateFetch }

        val markDuplicateAsRead = permitsLegacyInheritance &&
            libraryPreferences.markDuplicateReadChapterAsRead().get()
                .contains(LibraryPreferences.MARK_DUPLICATE_CHAPTER_READ_NEW)

        val suppressInitialFetchDates = initialHydration || manga.isInitialCatalogHydration()

        // Date fetch is set in such a way that the upper ones will have bigger value than the lower ones
        // Sources MUST return the chapters from most to less recent, which is common.
        var itemCount = newChapters.size
        val updatedToAdd = newChapters.map { toAddItem ->
            val dateFetch = if (suppressInitialFetchDates) 0L else nowMillis + itemCount--
            var chapter = toAddItem.copy(dateFetch = dateFetch)

            if (chapter.chapterNumber in readChapterNumbers && markDuplicateAsRead) {
                changedOrDuplicateReadUrls.add(chapter.url)
                chapter = chapter.copy(read = true)
            }

            if (!permitsLegacyInheritance ||
                !chapter.isRecognizedNumber ||
                chapter.chapterNumber !in deletedChapterNumbers
            ) {
                return@map chapter
            }

            chapter = chapter.copy(
                read = chapter.chapterNumber in deletedReadChapterNumbers,
                bookmark = chapter.chapterNumber in deletedBookmarkedChapterNumbers,
            )

            // Try to to use the fetch date of the original entry to not pollute 'Updates' tab
            deletedChapterNumberDateFetchMap[chapter.chapterNumber]?.let {
                chapter = chapter.copy(dateFetch = it)
            }

            changedOrDuplicateReadUrls.add(chapter.url)

            chapter
        }

        policy.requireStableCatalog(removingItems = removedChapters.isNotEmpty())
        suspend fun persistCatalog(current: Manga): List<Chapter> {
            val addedChapters = chapterRepository.syncChapters(
                chaptersToAdd = updatedToAdd,
                chaptersToUpdate = updatedChapters.map {
                    it.toChapterUpdate().copy(
                        mangaId = null,
                        url = null,
                        read = null,
                        bookmark = null,
                        lastPageRead = null,
                        version = null,
                    )
                },
                chapterIdsToDelete = removedChapters.map { it.id },
            )
            // Also sets this manga as updated since chapters were changed.
            // Note that last_update actually represents last time the chapter list changed at all
            val calendarUpdated = updateManga.awaitUpdateFetchIntervalAndLastUpdate(current, now, fetchWindow)
            if (refresh != null) check(calendarUpdated)

            val excludedScanlators = getExcludedScanlators.await(manga.id).toHashSet()

            return addedChapters.filterNot {
                it.url in changedOrDuplicateReadUrls || it.scanlator in excludedScanlators
            }
        }
        if (refresh == null) return CatalogRefreshResult(persistCatalog(manga), emptyList())

        val accepted = refresh.write(checkChildren = true) {
            if (getChaptersByMangaId.await(manga.id) != dbChapters) throw CatalogRefreshExpired()
            val added = persistCatalog(mangaQueries.getMangaById(manga.id, MangaMapper::mapManga).executeAsOne())
            val addedIds = added.mapTo(HashSet()) { it.id }
            val identities = catalogItemIdentities(refresh.observed.edition).filter { it.itemId in addedIds }
            check(identities.size == added.size)
            CatalogRefreshResult(added, identities)
        }
        if (renames.isNotEmpty()) {
            val original = refresh.observed.children.associateBy(SecondaryContentIdentity::itemId)
            try {
                refresh.write {
                    validateSecondaryPhysicalObservation(
                        renames.map { (id, _) -> original.getValue(id) },
                        checkLegacyIdentity = false,
                    )
                    renames.forEach { (_, rename) ->
                        refresh.requireCurrent()
                        rename()
                    }
                }
            } catch (_: CatalogRefreshExpired) {
                // The catalogue commit succeeded before the deferred rename lost authorization.
            } catch (_: IllegalArgumentException) {
                // A replaced item cannot authorize a filesystem action for its predecessor.
            }
        }
        return accepted
    }
}
