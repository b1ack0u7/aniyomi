package tachiyomi.domain.history.anime.model

import aniyomi.domain.sync.causal.SecondaryContentIdentity
import tachiyomi.domain.entries.anime.model.AnimeCover
import tachiyomi.domain.history.model.HistoryEntryIdentity
import java.util.Date

data class AnimeHistoryWithRelations(
    val id: Long,
    val episodeId: Long,
    val animeId: Long,
    val title: String,
    val episodeNumber: Double,
    val seenAt: Date?,
    val coverData: AnimeCover,
    val identity: HistoryEntryIdentity? = null,
    val contentIdentity: SecondaryContentIdentity? = null,
)
