package aniyomi.domain.sync.causal

/** Local presentation and exact member identities captured for one explicit association decision. */
data class AssociationMember(val localId: Long, val sourceId: Long, val url: String, val title: String)

data class AssociationCategory(
    val localId: Long,
    val name: String,
    val order: Long,
    val flags: Long,
    val hidden: Boolean,
    val members: Set<AssociationMember>,
    val localIdentity: String = "",
)

data class CategoryAssociationPreview(
    val scope: SyncScope,
    val categoryIds: Set<String>,
    val bindings: Map<String, Long?>,
    val organization: OrganizationState,
    val categories: List<AssociationCategory>,
    val retainedLocalId: Long,
    val basis: Set<String>,
)

data class CategoryDeletionPreview(
    val scope: SyncScope,
    val categoryId: String,
    val bindings: Map<String, Long?>,
    val organization: OrganizationState,
    val category: AssociationCategory,
    val basis: Set<String>,
)
