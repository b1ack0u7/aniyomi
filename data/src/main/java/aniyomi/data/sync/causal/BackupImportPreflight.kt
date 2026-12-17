package aniyomi.data.sync.causal

import aniyomi.domain.sync.causal.BackupImportConstraint
import aniyomi.domain.sync.causal.BackupImportConstraintException
import aniyomi.domain.sync.causal.Field
import aniyomi.domain.sync.causal.ImportDecision
import aniyomi.domain.sync.causal.Operation
import aniyomi.domain.sync.causal.Origin
import aniyomi.domain.sync.causal.Payload
import aniyomi.domain.sync.causal.Stack
import aniyomi.domain.sync.causal.StoredOperation
import aniyomi.domain.sync.causal.SyncScope
import aniyomi.domain.sync.causal.SyncState
import aniyomi.domain.sync.causal.Value

internal fun requireBackupImportPayload(
    scope: SyncScope,
    stack: Stack,
    store: SyncStore,
    payload: Payload,
    constraint: BackupImportConstraint,
) {
    val fast = WireValidation.isValidFastPayload(scope, stack, payload)
    if (fast != null) {
        if (!fast) throw BackupImportConstraintException(constraint)
        return
    }
    val valid = runCatching {
        StoredOperation.create(
            Operation(
                scope.collectionId, stack, scope.dataEpoch, scope.deviceId, Long.MAX_VALUE,
                "f".repeat(64), payload,
                store.checkpoints() + (scope.deviceId to (Long.MAX_VALUE - 1)),
                (payload as? ImportDecision)?.previewBasis.orEmpty(), origin = Origin.IMPORT,
            ),
        )
    }.isSuccess
    if (!valid) throw BackupImportConstraintException(constraint)
}

internal data class BackupImportSeasonObservation(
    val editionId: String,
    val value: Value.SeasonParentValue,
    val constraint: BackupImportConstraint,
)

internal fun requireBackupSeasonGraph(
    state: SyncState,
    observations: List<BackupImportSeasonObservation>,
) {
    if (observations.isEmpty()) return
    fun canonical(id: String) = state.editionAliases[id] ?: id
    fun normalized(value: Value.SeasonParentValue) =
        value.copy(parentId = value.parentId?.let(::canonical))
    val choices = state.organization.registers.filterKeys {
        it.kind == Field.SEASON_PARENT
    }.map { (field, register) ->
        canonical(requireNotNull(field.editionId)) to register.candidates.mapNotNull {
            (it.value as? Value.SeasonParentValue)?.let(::normalized)
        }.toMutableSet()
    }.toMap().toMutableMap()
    val parents = state.organization.effectiveSeasonParents.map { (child, parent) ->
        canonical(child) to canonical(parent)
    }.toMap().toMutableMap()
    val cycles = state.organization.seasonCycles.map { cycle -> cycle.map(::canonical).toSet() }.toMutableList()
    observations.forEach { observation ->
        val child = canonical(observation.editionId)
        val value = normalized(observation.value)
        val current = choices.getOrPut(child) { mutableSetOf() }
        if (value in current) return@forEach
        val visited = mutableSetOf<String>()
        var ancestor = value.parentId
        while (ancestor != null && visited.add(ancestor)) {
            if (ancestor == child) throw BackupImportConstraintException(observation.constraint)
            ancestor = parents[ancestor]
        }
        current.add(value)
        if (current.size == 1 && value.parentId != null) {
            parents[child] = requireNotNull(value.parentId)
        } else {
            parents.remove(child)
        }
        cycles.filter { child in it }.forEach { cycle ->
            cycle.filter { it != child }.forEach { member ->
                choices[member]?.singleOrNull()?.parentId?.let { parents[member] = it }
            }
        }
        cycles.removeAll { child in it }
    }
}
