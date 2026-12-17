package eu.kanade.domain.entries.anime.interactor

import aniyomi.domain.sync.causal.CatalogMutationPolicy
import eu.kanade.domain.entries.anime.model.toDomainAnime
import eu.kanade.tachiyomi.animesource.AnimeSource
import eu.kanade.tachiyomi.animesource.model.SAnime
import tachiyomi.domain.entries.anime.interactor.NetworkToLocalAnime
import tachiyomi.domain.entries.anime.model.Anime
import tachiyomi.domain.entries.anime.model.NoSeasonsException
import tachiyomi.domain.entries.anime.model.toAnimeUpdate
import tachiyomi.domain.entries.anime.repository.AnimeRepository
import tachiyomi.domain.items.season.interactor.GetAnimeSeasonsByParentId
import tachiyomi.domain.items.season.interactor.ShouldUpdateDbSeason
import tachiyomi.domain.items.season.service.SeasonRecognition
import tachiyomi.source.local.entries.anime.isLocal
import java.time.ZonedDateTime

class SyncSeasonsWithSource(
    private val updateAnime: UpdateAnime,
    private val animeRepository: AnimeRepository,
    private val networkToLocalAnime: NetworkToLocalAnime,
    private val shouldUpdateDbSeason: ShouldUpdateDbSeason,
    private val getAnimeSeasonsByParentId: GetAnimeSeasonsByParentId,
) {
    suspend fun await(
        rawSourceSeasons: List<SAnime>,
        anime: Anime,
        source: AnimeSource,
        manualFetch: Boolean = false,
        fetchWindow: Pair<Long, Long> = Pair(0, 0),
    ): List<Anime> {
        val policy = CatalogMutationPolicy.capture()
        val legacyMode = policy.permitsLegacyPersonalInheritance
        if (rawSourceSeasons.isEmpty() && !source.isLocal()) {
            throw NoSeasonsException()
        }

        val now = ZonedDateTime.now()

        val sourceSeasons = rawSourceSeasons
            .distinctBy { it.url }
            .mapIndexed { i, sAnime ->
                networkToLocalAnime.await(sAnime.toDomainAnime(source.id))
                    .copy(parentId = anime.id, seasonSourceOrder = i.toLong())
            }

        val dbSeasons = getAnimeSeasonsByParentId.await(anime.id)
        val managedSeasonIds = if (legacyMode) {
            emptySet()
        } else {
            animeRepository.getManagedSeasonLocalIds(
                sourceSeasons.map { it.id } + dbSeasons.map { it.anime.id },
            )
        }

        val newSeasons = mutableListOf<Anime>()
        val updatedSeasons = mutableListOf<Anime>()
        val titleOnlyUpdates = mutableListOf<tachiyomi.domain.entries.anime.model.AnimeUpdate>()
        val removedSeasons = if (legacyMode) {
            dbSeasons.filterNot { dbSeason ->
                sourceSeasons.any { sourceSeason ->
                    dbSeason.anime.url == sourceSeason.url
                }
            }
        } else {
            emptyList()
        }

        for (sourceSeason in sourceSeasons) {
            var season = sourceSeason

            // Recognize season number for the season
            val seasonNumber = SeasonRecognition.parseSeasonNumber(
                anime.title,
                season.title,
                season.seasonNumber,
            )
            season = season.copy(seasonNumber = seasonNumber)

            val dbSeason = dbSeasons.find { it.anime.url == season.url }?.anime
            if (season.id in managedSeasonIds) {
                // Preserve causal SEASON_PARENT / SEASON_ORDER / conflict / cycle projections.
                if (dbSeason != null && dbSeason.title != season.title) {
                    titleOnlyUpdates.add(
                        tachiyomi.domain.entries.anime.model.AnimeUpdate(
                            id = season.id,
                            title = season.title,
                        ),
                    )
                }
            } else if (dbSeason == null) {
                newSeasons.add(season)
            } else {
                if (shouldUpdateDbSeason.await(dbSeason, season)) {
                    val toChangeSeason = dbSeason.copy(
                        title = season.title,
                        seasonNumber = season.seasonNumber,
                        seasonSourceOrder = season.seasonSourceOrder,
                    )
                    updatedSeasons.add(toChangeSeason)
                }
            }
        }

        // Return if there's nothing to add, delete, or update to avoid unnecessary db transactions.
        if (newSeasons.isEmpty() &&
            removedSeasons.isEmpty() &&
            updatedSeasons.isEmpty() &&
            titleOnlyUpdates.isEmpty()
        ) {
            if (manualFetch || anime.fetchInterval == 0 || anime.nextUpdate < fetchWindow.first) {
                updateAnime.awaitUpdateFetchInterval(
                    anime,
                    now,
                    fetchWindow,
                )
            }
            return sourceSeasons
        }

        policy.requireStableCatalog(removingItems = false)
        if (removedSeasons.isNotEmpty()) {
            val toDeleteIds = removedSeasons.map { it.id }
            animeRepository.removeParentIdByIds(toDeleteIds)
        }

        val toUpdate = newSeasons.map { it.toAnimeUpdate() } +
            updatedSeasons.map { it.toAnimeUpdate() } +
            titleOnlyUpdates

        policy.requireStableCatalog(removingItems = false)
        if (toUpdate.isNotEmpty()) {
            updateAnime.awaitAll(toUpdate)
        }

        updateAnime.awaitUpdateLastUpdate(anime.id)

        return sourceSeasons
    }
}
