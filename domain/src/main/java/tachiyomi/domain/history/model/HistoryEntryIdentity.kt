package tachiyomi.domain.history.model

data class HistoryEntryIdentity(val sourceId: Long, val editionUrl: String, val itemUrl: String? = null)
