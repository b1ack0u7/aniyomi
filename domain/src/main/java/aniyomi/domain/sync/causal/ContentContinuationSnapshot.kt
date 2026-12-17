package aniyomi.domain.sync.causal

data class ContentContinuationItem(
    val key: ItemKey,
    val localId: Long,
    val name: String,
    val generation: Long,
)

/** Read-only catalogue observation; it cannot authorize a decision or admit an identity. */
data class ContentContinuationSnapshot(
    val scope: SyncScope,
    val edition: EditionKey,
    val editionLocalId: Long,
    val editionGeneration: Long,
    val state: SyncState,
    val context: Map<String, Long>,
    val continuationItems: Map<String, List<ContentContinuationItem>>,
    val catalogUnadmitted: Boolean,
    val owner: String? = null,
    val fullCollection: Boolean = false,
)

data class ContentContinuationRevision(
    val scope: SyncScope,
    val nativeRevision: Long,
    val causalRevision: Long,
    val migrationThrough: Long?,
    val migrationComplete: Boolean,
    val pending: Boolean,
    val nextSequence: Long?,
    val deliveryBaseline: Long?,
    val deliveryRevision: Long?,
    val deliverySnapshot: String?,
    val deliveryHash: String?,
)
