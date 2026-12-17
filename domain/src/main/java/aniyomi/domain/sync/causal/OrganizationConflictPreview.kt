package aniyomi.domain.sync.causal

data class OrganizationConflictPreview(
    val scope: SyncScope,
    val field: FieldRef,
    val candidates: List<Value>,
    val conflictId: String,
    val basis: Set<String>,
    val bindings: Map<String, Long?>,
    val state: SyncState,
    val context: Map<String, Long>,
    val categories: List<AssociationCategory> = emptyList(),
    val membershipTitle: String? = null,
    val membershipEditionLocalId: Long? = null,
    val operationOrigins: Map<String, ConflictOperationOrigin> = emptyMap(),
)
