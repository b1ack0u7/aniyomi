package aniyomi.data.sync.causal

import aniyomi.domain.sync.causal.SecondaryContentIdentity

data class CatalogRefreshObservation(
    val edition: SecondaryContentIdentity,
    val children: List<SecondaryContentIdentity>,
    val libraryEligibility: CatalogLibraryEligibility?,
)

data class CatalogLibraryEligibility(
    val favorite: Boolean,
    val dateAdded: Long,
    val parentId: Long?,
    val parent: SecondaryContentIdentity?,
    val categories: Map<Long, String>,
)
