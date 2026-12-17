package aniyomi.domain.sync.causal

data class IncorporationItem(val stableId: String, val name: String, val url: String)

data class IncorporationEntry(
    val stableId: String,
    val name: String,
    val sourceId: Long,
    val url: String,
    val localId: Long?,
    val matching: Boolean,
    val items: List<IncorporationItem>,
    val details: List<String> = emptyList(),
    val incorporated: Boolean = false,
)

data class IncorporationCategoryProposal(val localName: String, val sharedName: String)

data class IncorporationCategory(
    val stableId: String,
    val localId: Long?,
    val name: String,
    val order: Long,
    val retained: Boolean = false,
)

data class LocalIncorporationPreview(
    val scope: SyncScope,
    val stack: Stack,
    val fingerprint: String,
    val entries: List<IncorporationEntry>,
    val discrepancies: List<SyncDiscrepancy>,
    val categoryAssociations: List<IncorporationCategoryProposal>,
    val excludedCount: Int,
    val categoryIdentities: Map<Long, String>,
    val exclusions: List<String> = emptyList(),
    val categories: List<IncorporationCategory> = emptyList(),
    val canRestoreAutomatically: Boolean = false,
)

enum class LocalIncorporationStatus { RUNNING, COMPLETE, STALE }

data class LocalIncorporationJob(
    val jobId: String,
    val scope: SyncScope,
    val stack: Stack,
    val completed: Int,
    val total: Int,
    val status: LocalIncorporationStatus,
    val message: String? = null,
    val automaticRestore: Boolean = false,
)
