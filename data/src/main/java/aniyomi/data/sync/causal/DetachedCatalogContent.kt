package aniyomi.data.sync.causal

data class DetachedCatalogContent(
    val editionLocalId: Long,
    val itemUrl: String,
    val name: String,
    val completed: Boolean,
    val bookmark: Boolean,
    val position: Long,
    val filler: Boolean,
    val historyAt: Long?,
)
