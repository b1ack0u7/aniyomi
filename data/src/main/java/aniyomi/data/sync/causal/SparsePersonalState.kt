package aniyomi.data.sync.causal

import aniyomi.domain.sync.causal.Field
import aniyomi.domain.sync.causal.FieldRef
import aniyomi.domain.sync.causal.Position
import aniyomi.domain.sync.causal.SyncState
import aniyomi.domain.sync.causal.Value

internal class SparsePersonalState(
    private val state: SyncState,
    additionalFields: List<FieldRef> = emptyList(),
) {
    private val known = (state.registers.keys + state.organization.registers.keys + additionalFields)
        .mapTo(mutableSetOf(), ::identity)

    private fun identity(field: FieldRef) = field.copy(
        editionId = field.editionId?.let { state.editionAliases[it] ?: it },
        itemId = field.itemId?.let { state.itemAliases[it] ?: it },
        categoryId = field.categoryId?.let { state.organization.aliases[it] ?: it },
        cycle = null,
    )

    fun select(
        fields: List<Pair<FieldRef, Value>>,
        explicitMask: Set<String>? = null,
    ): List<Pair<FieldRef, Value>> = fields.filter { (field, value) ->
        field.kind == Field.FAVORITE ||
            explicitMask?.let { field.toString() in it || "${field.kind}:*" in it } == true ||
            identity(field) in known ||
            when (value) {
                is Value.BooleanValue -> value.value
                is Value.PositionValue -> when (val position = value.position) {
                    is Position.Pages -> position.pageIndex > 0
                    is Position.Milliseconds -> position.positionMs > 0
                }
                is Value.NullableIdValue -> value.id != null
                else -> true
            }
    }
}

internal fun personalItemReferences(fields: List<Pair<FieldRef, Value>>): Set<String> = fields.mapNotNullTo(
    mutableSetOf(),
) { (field, value) ->
    field.itemId ?: (value as? Value.NullableIdValue)?.id?.takeIf { field.kind == Field.CONTINUE }
}

internal fun personalStateItemReferences(state: SyncState): Set<String> = buildSet {
    state.registers.forEach { (field, register) ->
        register.candidates.forEach { candidate ->
            val value = candidate.value
            val meaningful = when (value) {
                is Value.BooleanValue -> value.value
                is Value.PositionValue -> when (val position = value.position) {
                    is Position.Pages -> position.pageIndex > 0
                    is Position.Milliseconds -> position.positionMs > 0
                }
                is Value.NullableIdValue -> value.id != null
                else -> true
            }
            if (meaningful) {
                field.itemId?.let(::add)
                if (field.kind == Field.CONTINUE) (value as? Value.NullableIdValue)?.id?.let(::add)
            }
        }
    }
    state.history.eligibleActivities.values.forEach { add(state.itemAliases[it.item.id] ?: it.item.id) }
}
