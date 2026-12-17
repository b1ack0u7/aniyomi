package aniyomi.domain.sync.causal

data class SeasonConflictPreview(
    val scope: SyncScope,
    val field: FieldRef,
    val candidates: List<Value>,
    val conflictId: String,
    val basis: Set<String>,
    val editions: List<OrganizationEdition>,
    val state: SyncState,
    val context: Map<String, Long>,
    val operationOrigins: Map<String, ConflictOperationOrigin> = emptyMap(),
)

data class SeasonConflictResult(val operation: StoredOperation, val state: SyncState, val statuses: Map<String, String>)
