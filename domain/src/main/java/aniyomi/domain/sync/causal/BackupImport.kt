package aniyomi.domain.sync.causal

import kotlinx.serialization.Serializable

@Serializable
data class BackupImportEdition(val sourceId: Long, val url: String)

@Serializable
data class BackupImportItem(
    val url: String,
    val name: String,
    val completed: Boolean,
    val bookmark: Boolean,
    val position: Long,
    val filler: Boolean? = null,
    val historyUtcMs: List<Long> = emptyList(),
    val includeProgress: Boolean = true,
    val catalogAvailable: Boolean = true,
)

@Serializable
data class BackupImportTitle(
    val sourceId: Long,
    val url: String,
    val name: String,
    val favorite: Boolean,
    val items: List<BackupImportItem>,
    val categories: List<Long>,
    val parent: BackupImportEdition? = null,
    val seasonNumber: String? = null,
    val seasonOrder: Long = 0,
    val sourceName: String = "Source $sourceId",
    val includeFavorite: Boolean = true,
    val includeSeason: Boolean = true,
    val includeCategories: Boolean = true,
)

@Serializable
data class BackupImportCategory(val id: Long, val name: String, val order: Long)

@Serializable
data class BackupImportSource(
    val importSourceId: String,
    val stack: Stack,
    val titles: List<BackupImportTitle>,
    val categories: List<BackupImportCategory>,
    val exclusions: List<String> = emptyList(),
    val categoriesPresent: Boolean = true,
    val seasonsPresent: Boolean = true,
)

data class BackupImportHistory(
    val id: String,
    val title: String,
    val item: String,
    val occurredAtUtcMs: Long,
    val barriers: Set<String>,
    val sourceId: Long = 0,
    val titleUrl: String = "",
    val itemUrl: String = "",
)

data class BackupImportPreview(
    val source: BackupImportSource,
    val scope: SyncScope,
    val stack: Stack,
    val fingerprint: String,
    val entries: List<IncorporationEntry>,
    val discrepancies: List<SyncDiscrepancy>,
    val categories: List<IncorporationCategory>,
    val exclusions: List<String>,
    val recoverableHistory: List<BackupImportHistory>,
    val localPreview: LocalIncorporationPreview,
)

enum class BackupImportConstraint { FILE_CATEGORIES, LOCAL_ORGANIZATION, FILE_ORGANIZATION }

class BackupImportConstraintException(val constraint: BackupImportConstraint) : IllegalArgumentException()
