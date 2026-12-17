package aniyomi.domain.sync.causal

import kotlinx.serialization.Serializable

@Serializable
data class HistoryClearBinding(
    val kind: String,
    val stableId: String,
    val localId: Long?,
    val sourceId: Long?,
    val parentId: String?,
    val fingerprint: String,
)

/** Frozen technical intent; contains no historical names, URLs or dates. */
@Serializable
data class HistoryClearPreview(
    val scope: SyncScope,
    val stack: Stack,
    val target: HistoryScope,
    val context: Map<String, Long>,
    val bindings: List<HistoryClearBinding>,
)
