package eu.kanade.domain.sync

import aniyomi.data.sync.causal.CatalogRefreshObservation
import aniyomi.data.sync.causal.catalogEditionIdentity
import aniyomi.data.sync.causal.catalogEligibility
import aniyomi.data.sync.causal.catalogItemIdentities
import aniyomi.data.sync.causal.validateCatalogRefreshEdition
import aniyomi.domain.sync.causal.CatalogMutationPolicy
import aniyomi.domain.sync.causal.SecondaryContentIdentity
import eu.kanade.tachiyomi.animesource.model.AnimeUpdateStrategy
import eu.kanade.tachiyomi.animesource.model.SAnime
import eu.kanade.tachiyomi.source.model.SManga
import eu.kanade.tachiyomi.source.model.UpdateStrategy
import tachiyomi.data.Database
import tachiyomi.data.handlers.anime.AnimeDatabaseHandler
import tachiyomi.data.handlers.manga.MangaDatabaseHandler
import tachiyomi.domain.entries.anime.model.Anime
import tachiyomi.domain.entries.manga.model.Manga
import tachiyomi.domain.library.service.LibraryPreferences.Companion.ENTRY_HAS_UNVIEWED
import tachiyomi.domain.library.service.LibraryPreferences.Companion.ENTRY_NON_COMPLETED
import tachiyomi.domain.library.service.LibraryPreferences.Companion.ENTRY_NON_VIEWED
import tachiyomi.domain.library.service.LibraryPreferences.Companion.ENTRY_OUTSIDE_RELEASE_PERIOD
import tachiyomi.mi.data.AnimeDatabase
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.get

data class CatalogRefreshResult<T>(
    val items: List<T>,
    val identities: List<SecondaryContentIdentity>,
)

class CatalogRefreshExpired : IllegalStateException("Catalog refresh context expired")

private inline fun ensureCatalogCurrent(check: () -> Unit) {
    try {
        check()
    } catch (_: IllegalArgumentException) {
        throw CatalogRefreshExpired()
    } catch (_: IllegalStateException) {
        throw CatalogRefreshExpired()
    }
}

data class CatalogUpdateRestrictions(
    val settings: Set<String>,
    val windowUpperBound: Long,
) {
    internal fun state(
        alwaysUpdate: Boolean,
        initialized: Boolean,
        completed: Boolean,
        nextUpdate: Long?,
        loadCompletion: () -> List<Boolean>,
    ): CatalogUpdateEligibility {
        val completion = if (initialized && (ENTRY_HAS_UNVIEWED in settings || ENTRY_NON_VIEWED in settings)) {
            loadCompletion()
        } else {
            emptyList()
        }
        return CatalogUpdateEligibility(
            alwaysUpdate = alwaysUpdate,
            noOutstandingItems = !initialized || ENTRY_HAS_UNVIEWED !in settings || completion.all { it },
            hasStarted = !initialized ||
                ENTRY_NON_VIEWED !in settings ||
                completion.isEmpty() ||
                completion.any { it },
            statusAllowed = !initialized || ENTRY_NON_COMPLETED !in settings || !completed,
            releasePeriodAllowed = !initialized ||
                ENTRY_OUTSIDE_RELEASE_PERIOD !in settings ||
                (nextUpdate ?: 0) <= windowUpperBound,
        )
    }
}

internal data class CatalogUpdateEligibility(
    val alwaysUpdate: Boolean,
    val noOutstandingItems: Boolean,
    val hasStarted: Boolean,
    val statusAllowed: Boolean,
    val releasePeriodAllowed: Boolean,
) {
    val allowed: Boolean
        get() = alwaysUpdate && noOutstandingItems && hasStarted && statusAllowed && releasePeriodAllowed
}

private fun Database.catalogUpdateEligibility(id: Long, rules: CatalogUpdateRestrictions?): CatalogUpdateEligibility? {
    if (rules == null) return null
    val row = checkNotNull(mangaQueries.getMangaById(id).executeAsOneOrNull())
    return rules.state(
        alwaysUpdate = row.remote_update_strategy == UpdateStrategy.ALWAYS_UPDATE,
        initialized = row.state_initialized,
        completed = row.remote_status.toInt() == SManga.COMPLETED,
        nextUpdate = row.state_next_update,
    ) {
        chapterQueries.getChaptersByMangaId(id, 1L).executeAsList().map { it.user_read }
    }
}

private fun AnimeDatabase.catalogUpdateEligibility(
    id: Long,
    rules: CatalogUpdateRestrictions?,
): CatalogUpdateEligibility? {
    if (rules == null) return null
    val row = checkNotNull(animeQueries.getAnimeById(id).executeAsOneOrNull())
    return rules.state(
        alwaysUpdate = row.remote_update_strategy == AnimeUpdateStrategy.ALWAYS_UPDATE,
        initialized = row.state_initialized,
        completed = row.remote_status.toInt() == SAnime.COMPLETED,
        nextUpdate = row.state_next_update,
    ) {
        episodeQueries.getEpisodesByAnimeId(id).executeAsList().map { it.user_seen }
    }
}

class MangaCatalogRefresh private constructor(
    private val handler: MangaDatabaseHandler,
    val observed: CatalogRefreshObservation,
    private val isCurrent: () -> Boolean,
    val policy: CatalogMutationPolicy,
    private val restrictions: CatalogUpdateRestrictions?,
    private var eligibility: CatalogUpdateEligibility?,
) {
    suspend fun <T> write(checkChildren: Boolean = false, block: suspend Database.() -> T): T {
        val (result, nextEligibility) = handler.await(inTransaction = true) {
            validateAtSink(this)
            ensureCatalogCurrent {
                if (checkChildren) check(catalogItemIdentities(observed.edition) == observed.children)
            }
            val result = block()
            ensureCatalogCurrent { validateCatalogRefreshEdition(observed) }
            requireCurrent()
            result to catalogUpdateEligibility(observed.edition.editionId, restrictions)
        }
        eligibility = nextEligibility
        return result
    }

    internal fun validateAtSink(database: Database) {
        requireCurrent()
        ensureCatalogCurrent {
            database.validateCatalogRefreshEdition(observed)
            check(database.catalogUpdateEligibility(observed.edition.editionId, restrictions) == eligibility)
        }
    }

    internal fun requireCurrent() {
        if (!isCurrent()) throw CatalogRefreshExpired()
        ensureCatalogCurrent { policy.requireStableCatalog(removingItems = false) }
    }

    companion object {
        suspend fun observe(
            candidate: Manga,
            isCurrent: () -> Boolean,
            libraryUpdate: Boolean = false,
            eligibleCategories: (Set<Long>) -> Boolean = { true },
            requestedCategory: Pair<Long, String>? = null,
            restrictions: CatalogUpdateRestrictions? = null,
        ): MangaCatalogRefresh? {
            val handler = Injekt.get<MangaDatabaseHandler>()
            val policy = CatalogMutationPolicy.capture()
            val (observed, updateEligibility) = handler.await(inTransaction = true) {
                val row = mangaQueries.getMangaById(candidate.id).executeAsOneOrNull()
                    ?: return@await null
                if (!isCurrent() || row.source_id != candidate.source || row.remote_url != candidate.url) {
                    return@await null
                }
                val edition = catalogEditionIdentity(candidate.id, candidate.source, candidate.url)
                val eligibility = if (libraryUpdate) {
                    if (!row.favorite) return@await null
                    catalogEligibility(candidate.id, row.favorite, row.date_added)
                } else {
                    null
                }
                if (eligibility != null && !eligibleCategories(eligibility.categories.keys)) return@await null
                requestedCategory?.let { (id, identity) ->
                    val current = syncCategoryReferencesQueries.categoryReferenceIdentity(id).executeAsOneOrNull()
                    if (current?.identity != identity) return@await null
                }
                val updateEligibility = catalogUpdateEligibility(candidate.id, restrictions)
                if (updateEligibility?.allowed == false) return@await null
                val observed = CatalogRefreshObservation(edition, catalogItemIdentities(edition), eligibility)
                if (runCatching { validateCatalogRefreshEdition(observed) }.isFailure) return@await null
                observed to updateEligibility
            } ?: return null
            return MangaCatalogRefresh(
                handler,
                observed,
                { isCurrent() && (observed.libraryEligibility?.categories?.keys?.let(eligibleCategories) ?: true) },
                policy,
                restrictions,
                updateEligibility,
            )
        }
    }
}

class AnimeCatalogRefresh private constructor(
    private val handler: AnimeDatabaseHandler,
    val observed: CatalogRefreshObservation,
    private val isCurrent: () -> Boolean,
    val policy: CatalogMutationPolicy,
    private val restrictions: CatalogUpdateRestrictions?,
    private var eligibility: CatalogUpdateEligibility?,
) {
    suspend fun <T> write(checkChildren: Boolean = false, block: suspend AnimeDatabase.() -> T): T {
        val (result, nextEligibility) = handler.await(inTransaction = true) {
            validateAtSink(this)
            ensureCatalogCurrent {
                if (checkChildren) check(catalogItemIdentities(observed.edition) == observed.children)
            }
            val result = block()
            ensureCatalogCurrent { validateCatalogRefreshEdition(observed) }
            requireCurrent()
            result to catalogUpdateEligibility(observed.edition.editionId, restrictions)
        }
        eligibility = nextEligibility
        return result
    }

    internal fun validateAtSink(database: AnimeDatabase) {
        requireCurrent()
        ensureCatalogCurrent {
            database.validateCatalogRefreshEdition(observed)
            check(database.catalogUpdateEligibility(observed.edition.editionId, restrictions) == eligibility)
        }
    }

    internal fun requireCurrent() {
        if (!isCurrent()) throw CatalogRefreshExpired()
        ensureCatalogCurrent { policy.requireStableCatalog(removingItems = false) }
    }

    companion object {
        suspend fun observe(
            candidate: Anime,
            isCurrent: () -> Boolean,
            libraryUpdate: Boolean = false,
            eligibleCategories: (Set<Long>) -> Boolean = { true },
            requestedCategory: Pair<Long, String>? = null,
            restrictions: CatalogUpdateRestrictions? = null,
        ): AnimeCatalogRefresh? {
            val handler = Injekt.get<AnimeDatabaseHandler>()
            val policy = CatalogMutationPolicy.capture()
            val (observed, updateEligibility) = handler.await(inTransaction = true) {
                val row = animeQueries.getAnimeById(candidate.id).executeAsOneOrNull()
                    ?: return@await null
                if (!isCurrent() || row.source_id != candidate.source || row.remote_url != candidate.url) {
                    return@await null
                }
                val edition = catalogEditionIdentity(candidate.id, candidate.source, candidate.url)
                val eligibility = if (libraryUpdate) {
                    if ((!row.favorite && row.parent_id == null) ||
                        row.parent_id != candidate.parentId
                    ) {
                        return@await null
                    }
                    catalogEligibility(candidate.id, candidate.parentId, row.favorite, row.date_added)
                } else {
                    null
                }
                if (eligibility != null && !eligibleCategories(eligibility.categories.keys)) return@await null
                requestedCategory?.let { (id, identity) ->
                    val current = syncCategoryReferencesQueries.categoryReferenceIdentity(id).executeAsOneOrNull()
                    if (current?.identity != identity) return@await null
                }
                val updateEligibility = catalogUpdateEligibility(candidate.id, restrictions)
                if (updateEligibility?.allowed == false) return@await null
                val observed = CatalogRefreshObservation(edition, catalogItemIdentities(edition), eligibility)
                if (runCatching { validateCatalogRefreshEdition(observed) }.isFailure) return@await null
                observed to updateEligibility
            } ?: return null
            return AnimeCatalogRefresh(
                handler,
                observed,
                { isCurrent() && (observed.libraryEligibility?.categories?.keys?.let(eligibleCategories) ?: true) },
                policy,
                restrictions,
                updateEligibility,
            )
        }
    }
}
