package tachiyomi.domain.history.manga.model

import aniyomi.domain.sync.causal.SecondaryContentIdentity
import tachiyomi.domain.entries.manga.model.MangaCover
import tachiyomi.domain.history.model.HistoryEntryIdentity
import java.util.Date

data class MangaHistoryWithRelations(
    val id: Long,
    val chapterId: Long,
    val mangaId: Long,
    val title: String,
    val chapterNumber: Double,
    val readAt: Date?,
    val readDuration: Long,
    val coverData: MangaCover,
    val identity: HistoryEntryIdentity? = null,
    val contentIdentity: SecondaryContentIdentity? = null,
)
