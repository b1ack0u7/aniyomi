package aniyomi.domain.sync.causal

data class SeasonProjectionSnapshot(
    val localId: Long,
    val parentId: String?,
    val number: String?,
    val status: String,
)

data class SeasonCyclePreview(
    val scope: SyncScope,
    val childId: String,
    val parent: Value.SeasonParentValue,
    val members: Set<String>,
    val basis: Set<String>,
    val editions: List<OrganizationEdition>,
    val state: SyncState,
    val context: Map<String, Long>,
)
