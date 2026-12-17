package aniyomi.domain.sync.causal

data class CatalogAdmissionPreview(
    val scope: SyncScope,
    val stack: Stack,
    val identity: SecondaryContentIdentity,
    val editionName: String,
    val itemName: String?,
    val fingerprint: String,
    val knownInCloud: Boolean = false,
)
