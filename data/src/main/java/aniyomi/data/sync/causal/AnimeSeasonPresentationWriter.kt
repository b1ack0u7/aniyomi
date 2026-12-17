package aniyomi.data.sync.causal

import aniyomi.domain.sync.causal.EditionKey
import aniyomi.domain.sync.causal.ItemKey
import aniyomi.domain.sync.causal.SecondaryContentIdentity
import aniyomi.domain.sync.causal.SyncScope
import eu.kanade.tachiyomi.animesource.model.FetchType
import tachiyomi.data.handlers.anime.AnimeDatabaseHandler
import tachiyomi.domain.entries.anime.model.ObservedAnime
import tachiyomi.domain.items.season.interactor.SeasonPresentation
import tachiyomi.mi.data.AnimeDatabase
import dataanime.Anime as AnimeRow

class AnimeSeasonPresentationWriter(private val handler: AnimeDatabaseHandler) {
    data class Observation internal constructor(
        val identity: SecondaryContentIdentity,
        val title: String,
        val flags: Long,
        val favorite: Boolean,
        val fetchType: FetchType,
        private val bindings: Set<SyncBindingSnapshot>,
    ) {
        fun sameLifetime(other: Observation): Boolean = identity == other.identity && bindings == other.bindings

        fun matchesRendered(id: Long, sourceId: Long, url: String, title: String, flags: Long, mask: Long): Boolean =
            identity.editionId == id &&
                identity.sourceId == sourceId &&
                identity.url == url &&
                this.title == title &&
                this.flags and mask == flags and mask

        fun matchesTarget(scope: SyncScope?, edition: EditionKey?): Boolean {
            // The local columns remain local when the provider is absent, including for previously bound rows.
            if (scope == null) return edition == null
            val current = bindings.filter { it.collectionId == scope.collectionId && it.dataEpoch == scope.dataEpoch }
            if (edition == null) return bindings.isEmpty()
            return edition.sourceId == identity.sourceId &&
                edition.url == identity.url &&
                edition.collectionId == scope.collectionId &&
                current.any {
                    it.stableId == edition.id &&
                        it.sourceId == identity.sourceId &&
                        it.urlFingerprint == ItemKey("fingerprint", identity.url).urlHash
                }
        }

        internal fun matches(other: Observation, mask: Long): Boolean =
            copy(flags = flags and mask) == other.copy(flags = other.flags and mask)
    }

    data class Candidates(val eligible: List<Observation>, val excluded: Int)

    suspend fun observe(id: Long, isCurrent: () -> Boolean): Observation = handler.await(inTransaction = true) {
        check(isCurrent())
        val row = requireNotNull(animeQueries.getAnimeById(id).executeAsOneOrNull())
        observeRow(row).also { check(isCurrent()) }
    }

    suspend fun candidates(
        donor: Observation,
        mask: Long,
        isPublic: (Long) -> Boolean,
        isCurrent: () -> Boolean,
    ): Candidates =
        handler.await(inTransaction = true) {
            check(isCurrent())
            validate(donor, mask)
            val favorites = animeQueries.getFavorites().executeAsList()
            val eligible = favorites.filter { it.remote_fetch_type == FetchType.Seasons && isPublic(it.source_id) }
                .map { observeRow(it) }
            check(isCurrent())
            Candidates(eligible, favorites.size - eligible.size)
        }

    suspend fun <T> withObservedDonor(
        donor: Observation,
        mask: Long,
        isCurrent: () -> Boolean,
        commit: () -> T,
    ): T = handler.await(inTransaction = true) {
        check(isCurrent())
        validate(donor, mask)
        check(isCurrent())
        commit()
    }

    suspend fun apply(
        donor: Observation,
        destinations: List<Observation>,
        value: SeasonPresentation,
        isCurrent: () -> Boolean,
    ) {
        require(
            destinations.isNotEmpty() &&
                destinations.distinctBy {
                    it.identity.editionId
                }.size == destinations.size,
        )
        require(value.mask and SeasonPresentation.ALL_MASK == value.mask)
        handler.await(inTransaction = true) {
            check(isCurrent())
            validate(donor, value.mask)
            destinations.forEach { destination ->
                require(destination.favorite)
                validate(destination, value.mask)
            }
            check(isCurrent())
            val flag = value.bits and value.mask
            destinations.forEach { destination ->
                if (destination.flags and value.mask != flag) {
                    sync_seasonQueries.updateLocalSeasonFlags(
                        mask = value.mask,
                        flag = flag,
                        localId = destination.identity.editionId,
                    )
                }
            }
            check(isCurrent())
        }
    }

    suspend fun initializeDefaults(
        observed: ObservedAnime,
        value: SeasonPresentation,
        isCurrent: () -> Boolean,
    ): Long? {
        val anime = observed.anime
        val generation = observed.editionGeneration ?: return null
        return handler.await(inTransaction = true) {
            if (!isCurrent()) return@await null
            val row = animeQueries.getAnimeById(anime.id).executeAsOneOrNull() ?: return@await null
            val currentGeneration = syncIncorporationQueries.generation("edition", row.id).executeAsOneOrNull()
            if (currentGeneration != generation ||
                row.favorite ||
                row.source_id != anime.source ||
                row.remote_url != anime.url ||
                row.user_season_flags and value.mask != anime.seasonFlags and value.mask ||
                !isCurrent()
            ) {
                return@await null
            }
            val applied = row.user_season_flags and value.mask.inv() or value.bits
            if (applied != row.user_season_flags) {
                sync_seasonQueries.updateLocalSeasonFlags(mask = value.mask, flag = value.bits, localId = row.id)
                check(isCurrent())
            }
            applied
        }
    }

    private fun AnimeDatabase.observeRow(row: AnimeRow): Observation {
        val generation = requireNotNull(syncIncorporationQueries.generation("edition", row.id).executeAsOneOrNull())
        val bindings = syncQueries.getBindingSnapshotsForLocal("edition", row.id).toSet()
        val identity = SecondaryContentIdentity(row.id, row.source_id, row.remote_url, editionGeneration = generation)
        return Observation(
            identity,
            row.remote_title,
            row.user_season_flags,
            row.favorite,
            row.remote_fetch_type,
            bindings,
        )
    }

    private fun AnimeDatabase.validate(expected: Observation, mask: Long) {
        val row = requireNotNull(animeQueries.getAnimeById(expected.identity.editionId).executeAsOneOrNull())
        require(row.remote_fetch_type == FetchType.Seasons && expected.matches(observeRow(row), mask)) {
            "Displayed anime presentation changed"
        }
    }
}
