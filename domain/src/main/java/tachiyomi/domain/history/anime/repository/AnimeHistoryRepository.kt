package tachiyomi.domain.history.anime.repository

import kotlinx.coroutines.flow.Flow
import tachiyomi.domain.history.anime.model.AnimeHistory
import tachiyomi.domain.history.anime.model.AnimeHistoryUpdate
import tachiyomi.domain.history.anime.model.AnimeHistoryWithRelations
import tachiyomi.domain.history.model.HistoryEntryIdentity

interface AnimeHistoryRepository {

    fun getAnimeHistory(query: String): Flow<List<AnimeHistoryWithRelations>>

    suspend fun getLastAnimeHistory(): AnimeHistoryWithRelations?

    suspend fun resetAnimeHistory(historyId: Long)

    suspend fun getHistoryByAnimeId(animeId: Long): List<AnimeHistory>

    suspend fun resetHistoryByAnimeId(animeId: Long)

    suspend fun deleteHistoryByAnimeId(animeId: Long)

    suspend fun clearLegacyHistory(
        editionId: Long?,
        historyId: Long?,
        itemId: Long?,
        deleteRows: Boolean,
        expectedIdentity: HistoryEntryIdentity? = null,
        isCurrent: () -> Boolean,
    ): Boolean

    suspend fun deleteAllAnimeHistory(): Boolean

    suspend fun upsertAnimeHistory(historyUpdate: AnimeHistoryUpdate)
}
