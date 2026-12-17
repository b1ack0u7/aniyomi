package aniyomi.domain.sync.causal

enum class SyncDiscrepancySource {
    LOCAL_CURRENT,
    RETAINED_PENDING,
    BACKUP_CONTRIBUTION,
    CATEGORY_ASSOCIATION,
}

sealed interface SyncDisplayValue {
    data class BooleanVal(val value: Boolean) : SyncDisplayValue
    data class TextVal(val value: String) : SyncDisplayValue
    data class PositionVal(val position: Position, val branchId: String? = null) : SyncDisplayValue
    data class ContinueVal(val itemStableId: String?, val itemName: String? = null) : SyncDisplayValue
    data class IdsVal(val ids: List<String>, val names: List<String> = emptyList()) : SyncDisplayValue
    data class SeasonParentVal(
        val parentStableId: String?,
        val parentName: String? = null,
        val number: String? = null,
    ) : SyncDisplayValue
    data class CategoryVal(val stableId: String, val name: String) : SyncDisplayValue

    companion object {
        fun fromValue(
            value: Value,
            editionNames: Map<String, String> = emptyMap(),
            itemNames: Map<String, String> = emptyMap(),
            categoryNames: Map<String, String> = emptyMap(),
        ): SyncDisplayValue = when (value) {
            is Value.BooleanValue -> BooleanVal(value.value)
            is Value.TextValue -> TextVal(value.value)
            is Value.PositionValue -> PositionVal(value.position, value.branchId)
            is Value.NullableIdValue -> ContinueVal(value.id, value.id?.let(itemNames::get))
            is Value.IdsValue -> IdsVal(
                ids = value.ids,
                names = value.ids.map { id -> editionNames[id] ?: categoryNames[id] ?: id },
            )
            is Value.SeasonParentValue -> SeasonParentVal(
                parentStableId = value.parentId,
                parentName = value.parentId?.let(editionNames::get),
                number = value.number,
            )
        }
    }
}

data class SyncDiscrepancy(
    val source: SyncDiscrepancySource,
    val subjectName: String,
    val field: Field? = null,
    val localValue: SyncDisplayValue,
    val sharedValues: List<SyncDisplayValue>,
    val itemName: String? = null,
    val editionStableId: String? = null,
    val itemStableId: String? = null,
    val categoryStableId: String? = null,
)
