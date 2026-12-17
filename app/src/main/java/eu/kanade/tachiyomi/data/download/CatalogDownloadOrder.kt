package eu.kanade.tachiyomi.data.download

import aniyomi.data.sync.causal.validateSecondaryPhysicalObservation
import aniyomi.domain.sync.causal.CategoryReferenceSafety
import aniyomi.domain.sync.causal.ContentSessions
import aniyomi.domain.sync.causal.ItemKey
import aniyomi.domain.sync.causal.SecondaryContentIdentity
import aniyomi.domain.sync.causal.Stack
import kotlinx.serialization.Serializable
import tachiyomi.core.common.preference.CategoryPreferenceWitness
import tachiyomi.data.Database
import tachiyomi.data.handlers.anime.AnimeDatabaseHandler
import tachiyomi.data.handlers.manga.MangaDatabaseHandler
import tachiyomi.domain.download.service.DownloadPreferences
import tachiyomi.mi.data.AnimeDatabase

/** An accepted public order keeps the original row lifetimes even after a binding is installed. */
@Serializable
data class CatalogDownloadOrder(
    val source: Long,
    val editionUrlHash: String,
    val itemUrlHash: String,
    val editionGeneration: Long,
    val itemGeneration: Long,
) {
    fun matches(source: Long, editionUrl: String, itemUrl: String): Boolean =
        this.source == source &&
            editionUrlHash == fingerprint(editionUrl) &&
            itemUrlHash == fingerprint(itemUrl)

    internal companion object {
        fun from(identity: SecondaryContentIdentity): CatalogDownloadOrder = CatalogDownloadOrder(
            identity.sourceId,
            fingerprint(identity.url),
            fingerprint(requireNotNull(identity.itemUrl)),
            requireNotNull(identity.editionGeneration),
            requireNotNull(identity.itemGeneration),
        )

        fun fingerprint(url: String): String = ItemKey("fingerprint", url).urlHash
    }
}

internal class CatalogDownloadAuthorization(private val preferences: DownloadPreferences) {
    suspend fun enqueueManga(
        handler: MangaDatabaseHandler,
        observed: List<SecondaryContentIdentity>,
        isCurrent: () -> Boolean,
        validateEdition: Database.() -> Unit,
        enqueue: (Set<Long>) -> Boolean,
    ): Boolean = handler.await(inTransaction = true) {
        val edition = observed.firstOrNull() ?: return@await false
        if (mangaQueries.getMangaById(edition.editionId).executeAsOneOrNull()?.favorite != true) {
            return@await false
        }
        if (syncQueries.legacyHistoryDeletionBlocked(edition.editionId, null).executeAsOne() != 0L ||
            syncQueries.legacyHistoryIdentityBlocked(
                edition.sourceId,
                CatalogDownloadOrder.fingerprint(edition.url),
            ).executeAsOne() != 0L
        ) {
            return@await false
        }
        if (!validObservation { validateSecondaryPhysicalObservation(observed) }) return@await false
        admit(Stack.MANGA, isCurrent) {
            val categories = categoryQueries.getCategoriesByMangaId(edition.editionId).executeAsList().map { it.id }
            if (!preferences.downloadNewChapters().get() ||
                !categoryMatches(
                    categories,
                    preferences.downloadNewChapterCategories().get(),
                    preferences.downloadNewChapterCategoriesExclude().get(),
                )
            ) {
                return@admit false
            }
            val ids = observed.mapTo(mutableSetOf()) { it.itemId }
            if (preferences.downloadNewUnreadChaptersOnly().get()) {
                val items = chapterQueries.getChaptersByMangaId(edition.editionId, 0L).executeAsList()
                val completed = items.asSequence()
                    .filter { it.user_read && it.remote_chapter_number >= 0.0 }
                    .map { it.remote_chapter_number }
                    .toSet()
                items.filter { it.remote_chapter_number in completed }.forEach { ids.remove(it.id) }
            }
            ids.isNotEmpty() && validObservation { validateEdition() } && isCurrent() && enqueue(ids)
        }
    }

    suspend fun enqueueAnime(
        handler: AnimeDatabaseHandler,
        observed: List<SecondaryContentIdentity>,
        isCurrent: () -> Boolean,
        validateEdition: AnimeDatabase.() -> Unit,
        enqueue: (Set<Long>) -> Boolean,
    ): Boolean = handler.await(inTransaction = true) {
        val edition = observed.firstOrNull() ?: return@await false
        if (animeQueries.getAnimeById(edition.editionId).executeAsOneOrNull()?.favorite != true) {
            return@await false
        }
        if (syncQueries.legacyHistoryDeletionBlocked(edition.editionId, null).executeAsOne() != 0L ||
            syncQueries.legacyHistoryIdentityBlocked(
                edition.sourceId,
                CatalogDownloadOrder.fingerprint(edition.url),
            ).executeAsOne() != 0L
        ) {
            return@await false
        }
        if (!validObservation { validateSecondaryPhysicalObservation(observed) }) return@await false
        admit(Stack.ANIME, isCurrent) {
            val categories = categoryQueries.getCategoriesByAnimeId(edition.editionId).executeAsList().map { it.id }
            if (!preferences.downloadNewEpisodes().get() ||
                !categoryMatches(
                    categories,
                    preferences.downloadNewEpisodeCategories().get(),
                    preferences.downloadNewEpisodeCategoriesExclude().get(),
                )
            ) {
                return@admit false
            }
            val ids = observed.mapTo(mutableSetOf()) { it.itemId }
            val unseenOnly = preferences.downloadNewUnseenEpisodesOnly().get()
            val includeFiller = preferences.downloadFillermarkedItems().get()
            if (unseenOnly || !includeFiller) {
                val items = episodeQueries.getEpisodesByAnimeId(edition.editionId).executeAsList()
                if (!includeFiller) items.filter { it.user_fillermark }.forEach { ids.remove(it.id) }
                val completed = items.asSequence()
                    .filter { it.user_seen && it.remote_episode_number >= 0.0 }
                    .map { it.remote_episode_number }
                    .toSet()
                if (unseenOnly) {
                    items.filter { it.remote_episode_number in completed }.forEach { ids.remove(it.id) }
                }
            }
            ids.isNotEmpty() && validObservation { validateEdition() } && isCurrent() && enqueue(ids)
        }
    }

    private inline fun validObservation(validate: () -> Unit): Boolean = try {
        validate()
        true
    } catch (_: IllegalArgumentException) {
        false
    } catch (_: IllegalStateException) {
        false
    }

    private fun categoryMatches(categories: List<Long>, included: Set<String>, excluded: Set<String>): Boolean {
        val allowed = included.mapTo(mutableSetOf()) { it.toLongOrNull() ?: return false }
        val denied = excluded.mapTo(mutableSetOf()) { it.toLongOrNull() ?: return false }
        val ids = categories.ifEmpty { listOf(0L) }
        return ids.none { it in denied } && (allowed.isEmpty() || ids.any { it in allowed })
    }

    private fun admit(stack: Stack, isCurrent: () -> Boolean, enqueue: () -> Boolean): Boolean =
        synchronized(CategoryPreferenceWitness.lock) {
            synchronized(ContentSessions) {
                synchronized(CategoryReferenceSafety) {
                    // SQLite serializes this admission with binding writers. Publish only after queue persistence.
                    if (ContentSessions.provider != null || !CategoryReferenceSafety.allowed(stack) || !isCurrent()) {
                        false
                    } else {
                        enqueue()
                    }
                }
            }
        }
}

internal suspend fun MangaDatabaseHandler.catalogOrderCurrent(
    order: CatalogDownloadOrder,
    editionId: Long,
    itemId: Long,
): Boolean = await(inTransaction = true) {
    val edition = mangaQueries.getMangaById(editionId).executeAsOneOrNull() ?: return@await false
    val item = chapterQueries.getChapterById(itemId).executeAsOneOrNull() ?: return@await false
    item.manga_id == editionId &&
        order.matches(edition.source_id, edition.remote_url, item.remote_url) &&
        syncIncorporationQueries.generation("edition", editionId).executeAsOneOrNull() == order.editionGeneration &&
        syncIncorporationQueries.generation("item", itemId).executeAsOneOrNull() == order.itemGeneration
}

internal suspend fun AnimeDatabaseHandler.catalogOrderCurrent(
    order: CatalogDownloadOrder,
    editionId: Long,
    itemId: Long,
): Boolean = await(inTransaction = true) {
    val edition = animeQueries.getAnimeById(editionId).executeAsOneOrNull() ?: return@await false
    val item = episodeQueries.getEpisodeById(itemId).executeAsOneOrNull() ?: return@await false
    item.anime_id == editionId &&
        order.matches(edition.source_id, edition.remote_url, item.remote_url) &&
        syncIncorporationQueries.generation("edition", editionId).executeAsOneOrNull() == order.editionGeneration &&
        syncIncorporationQueries.generation("item", itemId).executeAsOneOrNull() == order.itemGeneration
}
