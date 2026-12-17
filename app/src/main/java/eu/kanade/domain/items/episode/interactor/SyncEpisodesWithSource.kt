package eu.kanade.domain.items.episode.interactor

import aniyomi.data.sync.causal.catalogItemIdentities
import aniyomi.data.sync.causal.validateSecondaryPhysicalObservation
import aniyomi.domain.sync.causal.CatalogMutationPolicy
import aniyomi.domain.sync.causal.SecondaryContentIdentity
import aniyomi.domain.sync.causal.trailingSlashAlternate
import eu.kanade.domain.entries.anime.interactor.UpdateAnime
import eu.kanade.domain.entries.anime.model.isInitialCatalogHydration
import eu.kanade.domain.entries.anime.model.toSAnime
import eu.kanade.domain.items.episode.model.copyFromSEpisode
import eu.kanade.domain.items.episode.model.toSEpisode
import eu.kanade.domain.sync.AnimeCatalogRefresh
import eu.kanade.domain.sync.CatalogRefreshExpired
import eu.kanade.domain.sync.CatalogRefreshResult
import eu.kanade.tachiyomi.animesource.AnimeSource
import eu.kanade.tachiyomi.animesource.model.SEpisode
import eu.kanade.tachiyomi.animesource.online.AnimeHttpSource
import eu.kanade.tachiyomi.data.download.anime.AnimeDownloadManager
import eu.kanade.tachiyomi.data.download.anime.AnimeDownloadProvider
import tachiyomi.data.entries.anime.AnimeMapper
import tachiyomi.data.items.episode.EpisodeSanitizer
import tachiyomi.domain.entries.anime.model.Anime
import tachiyomi.domain.items.episode.interactor.GetEpisodesByAnimeId
import tachiyomi.domain.items.episode.interactor.ShouldUpdateDbEpisode
import tachiyomi.domain.items.episode.model.Episode
import tachiyomi.domain.items.episode.model.NoEpisodesException
import tachiyomi.domain.items.episode.model.toEpisodeUpdate
import tachiyomi.domain.items.episode.repository.EpisodeRepository
import tachiyomi.domain.items.episode.service.EpisodeRecognition
import tachiyomi.domain.library.service.LibraryPreferences
import tachiyomi.source.local.entries.anime.isLocal
import java.lang.Long.max
import java.time.ZonedDateTime
import java.util.TreeSet

class SyncEpisodesWithSource(
    private val downloadManager: AnimeDownloadManager,
    private val downloadProvider: AnimeDownloadProvider,
    private val episodeRepository: EpisodeRepository,
    private val shouldUpdateDbEpisode: ShouldUpdateDbEpisode,
    private val updateAnime: UpdateAnime,
    private val getEpisodesByAnimeId: GetEpisodesByAnimeId,
    private val libraryPreferences: LibraryPreferences,
) {

    /**
     * Method to synchronize db episodes with source ones
     *
     * @param rawSourceEpisodes the episodes from the source.
     * @param anime the anime the episodes belong to.
     * @param source the source the anime belongs to.
     * @return Newly added episodes
     */
    suspend fun await(
        rawSourceEpisodes: List<SEpisode>,
        anime: Anime,
        source: AnimeSource,
        manualFetch: Boolean = false,
        fetchWindow: Pair<Long, Long> = Pair(0, 0),
        initialHydration: Boolean = false,
    ): List<Episode> = refreshCatalog(
        rawSourceEpisodes,
        anime,
        source,
        manualFetch,
        fetchWindow,
        null,
        initialHydration,
    ).items

    suspend fun awaitRefresh(
        rawSourceEpisodes: List<SEpisode>,
        anime: Anime,
        source: AnimeSource,
        manualFetch: Boolean,
        fetchWindow: Pair<Long, Long>,
        refresh: AnimeCatalogRefresh,
        initialHydration: Boolean = false,
    ): CatalogRefreshResult<Episode> = refreshCatalog(
        rawSourceEpisodes,
        anime,
        source,
        manualFetch,
        fetchWindow,
        refresh,
        initialHydration,
    )

    private suspend fun refreshCatalog(
        rawSourceEpisodes: List<SEpisode>,
        anime: Anime,
        source: AnimeSource,
        manualFetch: Boolean,
        fetchWindow: Pair<Long, Long>,
        refresh: AnimeCatalogRefresh?,
        initialHydration: Boolean,
    ): CatalogRefreshResult<Episode> {
        val policy = refresh?.policy ?: CatalogMutationPolicy.capture()
        if (rawSourceEpisodes.isEmpty() && !source.isLocal()) {
            throw NoEpisodesException()
        }

        val now = ZonedDateTime.now()
        val nowMillis = now.toInstant().toEpochMilli()

        val sourceEpisodes = rawSourceEpisodes
            .distinctBy { it.url }
            .mapIndexed { i, sEpisode ->
                Episode.create()
                    .copyFromSEpisode(sEpisode)
                    .copy(name = with(EpisodeSanitizer) { sEpisode.name.sanitize(anime.title) })
                    .copy(animeId = anime.id, sourceOrder = i.toLong())
            }

        val permitsLegacyInheritance = policy.permitsLegacyPersonalInheritance &&
            !episodeRepository.isLegacyCatalogProtected(anime.id)
        val dbEpisodes = getEpisodesByAnimeId.await(anime.id)
        val dbEpisodesByUrl = dbEpisodes.associateBy { it.url }
        val sourceEpisodeUrls = sourceEpisodes.mapTo(HashSet()) { it.url }
        val matchedDbUrls = sourceEpisodeUrls.filterTo(HashSet()) { it in dbEpisodesByUrl }
        val trailingSlashMatchesBySourceUrl = buildMap {
            for (sourceEpisode in sourceEpisodes) {
                val sourceUrl = sourceEpisode.url
                if (sourceUrl in dbEpisodesByUrl) continue
                val altUrl = trailingSlashAlternate(sourceUrl) ?: continue
                if (altUrl in sourceEpisodeUrls || altUrl in matchedDbUrls) continue
                val dbEpisode = dbEpisodesByUrl[altUrl] ?: continue
                put(sourceUrl, dbEpisode)
                matchedDbUrls.add(altUrl)
            }
        }

        val newEpisodes = mutableListOf<Episode>()
        val updatedEpisodes = mutableListOf<Episode>()
        val renames = mutableListOf<Pair<Long, suspend () -> Unit>>()
        val removedEpisodes = dbEpisodes.filterNot { it.url in matchedDbUrls }
        policy.requireStableCatalog(removingItems = removedEpisodes.isNotEmpty())

        // Used to not set upload date of older episodes
        // to a higher value than newer episodes
        var maxSeenUploadDate = 0L

        for (sourceEpisode in sourceEpisodes) {
            var episode = sourceEpisode

            // Update metadata from source if necessary.
            if (source is AnimeHttpSource) {
                val sEpisode = episode.toSEpisode()
                source.prepareNewEpisode(sEpisode, anime.toSAnime())
                episode = episode.copyFromSEpisode(sEpisode)
            }

            // Recognize episode number for the episode.
            val episodeNumber = EpisodeRecognition.parseEpisodeNumber(
                anime.title,
                episode.name,
                episode.episodeNumber,
            )
            episode = episode.copy(episodeNumber = episodeNumber)

            val dbEpisode = dbEpisodesByUrl[episode.url] ?: trailingSlashMatchesBySourceUrl[sourceEpisode.url]

            if (dbEpisode == null) {
                val toAddEpisode = if (episode.dateUpload == 0L) {
                    val altDateUpload = if (maxSeenUploadDate == 0L) nowMillis else maxSeenUploadDate
                    episode.copy(dateUpload = altDateUpload)
                } else {
                    maxSeenUploadDate = max(maxSeenUploadDate, sourceEpisode.dateUpload)
                    episode
                }
                newEpisodes.add(toAddEpisode)
            } else {
                if (shouldUpdateDbEpisode.await(dbEpisode, episode)) {
                    val shouldRenameEpisode = downloadProvider.isEpisodeDirNameChanged(
                        dbEpisode,
                        episode,
                    ) &&
                        downloadManager.isEpisodeDownloaded(
                            dbEpisode.name,
                            dbEpisode.scanlator,
                            anime.title,
                            anime.source,
                        )

                    if (shouldRenameEpisode) {
                        if (refresh == null) {
                            downloadManager.renameEpisode(source, anime, dbEpisode, episode)
                        } else {
                            val target = episode
                            renames +=
                                dbEpisode.id to { downloadManager.renameEpisode(source, anime, dbEpisode, target) }
                        }
                    }
                    var toChangeEpisode = dbEpisode.copy(
                        name = episode.name,
                        episodeNumber = episode.episodeNumber,
                        scanlator = episode.scanlator,
                        summary = episode.summary,
                        sourceOrder = episode.sourceOrder,
                    )
                    // Only ever fill in a missing date; sources without real upload dates report
                    // the current time and would otherwise overwrite the recorded one every update.
                    if (episode.dateUpload != 0L && dbEpisode.dateUpload == 0L) {
                        toChangeEpisode = toChangeEpisode.copy(
                            dateUpload = sourceEpisode.dateUpload,
                        )
                    }
                    if (!toChangeEpisode.fillermark && permitsLegacyInheritance) {
                        toChangeEpisode = toChangeEpisode.copy(
                            fillermark = sourceEpisode.fillermark,
                        )
                    }
                    if (toChangeEpisode.previewUrl.isNullOrBlank()) {
                        toChangeEpisode = toChangeEpisode.copy(
                            previewUrl = sourceEpisode.previewUrl,
                        )
                    }
                    updatedEpisodes.add(toChangeEpisode)
                }
            }
        }

        // Return if there's nothing to add, delete, or update to avoid unnecessary db transactions.
        if (newEpisodes.isEmpty() && removedEpisodes.isEmpty() && updatedEpisodes.isEmpty()) {
            if (manualFetch || anime.fetchInterval == 0 || anime.nextUpdate < fetchWindow.first) {
                // Nothing was written, so the episodes already read above are still current and
                // save the interval calculation a second pass over the whole episode list.
                suspend fun updateCalendar(current: Anime): Boolean =
                    updateAnime.awaitUpdateFetchInterval(
                        current,
                        now,
                        fetchWindow,
                        episodes = dbEpisodes,
                    )
                if (refresh == null) {
                    updateCalendar(anime)
                } else {
                    refresh.write(checkChildren = true) {
                        if (getEpisodesByAnimeId.await(anime.id) != dbEpisodes) throw CatalogRefreshExpired()
                        check(updateCalendar(animeQueries.getAnimeById(anime.id, AnimeMapper::mapAnime).executeAsOne()))
                    }
                }
            }
            return CatalogRefreshResult(emptyList(), emptyList())
        }

        val changedOrDuplicateReadUrls = mutableSetOf<String>()

        val deletedEpisodeNumbers = TreeSet<Double>()
        val deletedSeenEpisodeNumbers = TreeSet<Double>()
        val deletedBookmarkedEpisodeNumbers = TreeSet<Double>()

        val readEpisodeNumbers = dbEpisodes
            .asSequence()
            .filter { it.seen && it.isRecognizedNumber }
            .map { it.episodeNumber }
            .toSet()

        removedEpisodes.forEach { episode ->
            if (episode.seen) deletedSeenEpisodeNumbers.add(episode.episodeNumber)
            if (episode.bookmark) deletedBookmarkedEpisodeNumbers.add(episode.episodeNumber)
            deletedEpisodeNumbers.add(episode.episodeNumber)
        }

        val deletedEpisodeNumberDateFetchMap = removedEpisodes.sortedByDescending { it.dateFetch }
            .associate { it.episodeNumber to it.dateFetch }

        val markDuplicateAsRead = permitsLegacyInheritance &&
            libraryPreferences.markDuplicateSeenEpisodeAsSeen().get()
                .contains(LibraryPreferences.MARK_DUPLICATE_EPISODE_SEEN_NEW)

        val suppressInitialFetchDates = initialHydration || anime.isInitialCatalogHydration()

        // Date fetch is set in such a way that the upper ones will have bigger value than the lower ones
        // Sources MUST return the episodes from most to less recent, which is common.
        var itemCount = newEpisodes.size
        val updatedToAdd = newEpisodes.map { toAddItem ->
            val dateFetch = if (suppressInitialFetchDates) 0L else nowMillis + itemCount--
            var episode = toAddItem.copy(dateFetch = dateFetch)

            if (episode.episodeNumber in readEpisodeNumbers && markDuplicateAsRead) {
                changedOrDuplicateReadUrls.add(episode.url)
                episode = episode.copy(seen = true)
            }

            if (!permitsLegacyInheritance ||
                !episode.isRecognizedNumber ||
                episode.episodeNumber !in deletedEpisodeNumbers
            ) {
                return@map episode
            }

            episode = episode.copy(
                seen = episode.episodeNumber in deletedSeenEpisodeNumbers,
                bookmark = episode.episodeNumber in deletedBookmarkedEpisodeNumbers,
            )

            // Try to to use the fetch date of the original entry to not pollute 'Updates' tab
            deletedEpisodeNumberDateFetchMap[episode.episodeNumber]?.let {
                episode = episode.copy(dateFetch = it)
            }

            changedOrDuplicateReadUrls.add(episode.url)

            episode
        }

        policy.requireStableCatalog(removingItems = removedEpisodes.isNotEmpty())
        suspend fun persistCatalog(current: Anime): List<Episode> {
            val addedEpisodes = episodeRepository.syncEpisodes(
                episodesToAdd = updatedToAdd,
                episodesToUpdate = updatedEpisodes.map {
                    it.toEpisodeUpdate().copy(
                        animeId = null,
                        url = null,
                        seen = null,
                        bookmark = null,
                        fillermark = true.takeIf { _ ->
                            permitsLegacyInheritance &&
                                it.fillermark &&
                                dbEpisodesByUrl[it.url]?.fillermark == false
                        },
                        lastSecondSeen = null,
                        totalSeconds = null,
                        version = null,
                    )
                },
                episodeIdsToDelete = removedEpisodes.map { it.id },
            )
            // Also sets this anime as updated since episodes were changed.
            // Note that last_update actually represents last time the episode list changed at all
            val calendarUpdated = updateAnime.awaitUpdateFetchIntervalAndLastUpdate(current, now, fetchWindow)
            if (refresh != null) check(calendarUpdated)

            return addedEpisodes.filterNot { it.url in changedOrDuplicateReadUrls }
        }
        if (refresh == null) return CatalogRefreshResult(persistCatalog(anime), emptyList())

        val accepted = refresh.write(checkChildren = true) {
            if (getEpisodesByAnimeId.await(anime.id) != dbEpisodes) throw CatalogRefreshExpired()
            val added = persistCatalog(animeQueries.getAnimeById(anime.id, AnimeMapper::mapAnime).executeAsOne())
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
