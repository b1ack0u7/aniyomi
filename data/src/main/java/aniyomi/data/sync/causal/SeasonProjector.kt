package aniyomi.data.sync.causal

import aniyomi.domain.sync.causal.Field
import aniyomi.domain.sync.causal.FieldRef
import aniyomi.domain.sync.causal.SyncScope
import aniyomi.domain.sync.causal.SyncState
import aniyomi.domain.sync.causal.Value
import tachiyomi.mi.data.AnimeDatabase

internal fun projectDetachedSeasons(db: AnimeDatabase, scope: SyncScope, state: SyncState, bindings: List<Binding>) {
    bindings.forEach { binding ->
        val register = state.organization.registers[FieldRef(Field.SEASON_PARENT, binding.stableId)] ?: return@forEach
        val value = register.value as? Value.SeasonParentValue
        check(value?.parentId == null) { "A linked season requires full projection" }
        val localId = requireNotNull(binding.localId)
        db.sync_seasonQueries.projectSeason(
            parentId = null,
            seasonNumber = value?.number?.toDoubleOrNull()?.takeIf { it.isFinite() } ?: -1.0,
            seasonOrder = 0,
            localId = localId,
        )
        db.sync_seasonQueries.putSeasonProjection(
            scope.collectionId,
            scope.dataEpoch,
            binding.stableId,
            localId,
            null,
            value?.number,
            if (value == null) "conflict" else "applied",
        )
    }
}

internal fun projectSeasons(db: AnimeDatabase, scope: SyncScope, state: SyncState, bindings: List<Binding>) {
    fun canonical(id: String) = state.editionAliases[id] ?: id
    val editions = bindings.filter { it.kind == "edition" }.groupBy { canonical(it.stableId) }
    val organization = state.organization
    val cyclic = organization.seasonCycles.flatten().toSet()
    db.sync_seasonQueries.markSeasonProjectionsStale(scope.collectionId, scope.dataEpoch)
    val plans = organization.registers.filterKeys { it.kind == Field.SEASON_PARENT }.flatMap { (field, register) ->
        val child = requireNotNull(field.editionId)
        val value = register.value as? Value.SeasonParentValue
        editions[child].orEmpty().map { binding ->
            val parentBindings = value?.parentId?.let { editions[it] }.orEmpty()
            val parent = parentBindings.mapNotNull { it.localId }.distinct().singleOrNull()
            val status = when {
                value == null -> "conflict"
                child in cyclic -> "cycle"
                value.parentId != null &&
                    (parent == null || value.parentId in organization.pendingSeasonParents) -> "pending"
                else -> "applied"
            }
            val order = value?.parentId?.let { parentId ->
                organization.registers[FieldRef(Field.SEASON_ORDER, editionId = parentId)]?.value as? Value.IdsValue
            }?.ids?.indexOf(child)?.takeIf { it >= 0 }?.toLong() ?: 0L
            SeasonPlan(
                child,
                requireNotNull(binding.localId),
                if (status == "applied") parent else null,
                value,
                order,
                status,
            )
        }
    }
    val orderedPlans = plans.sortedBy { it.localId }
    if (orderedPlans.isEmpty()) return
    val parents = db.sync_seasonQueries.getAnimeParentLinks().executeAsList()
        .associateTo(HashMap()) { it.id to it.parent_id }
    orderedPlans.forEach { plan ->
        if (plan.parentId != null) {
            parents[plan.localId] = plan.parentId
        } else {
            parents.remove(plan.localId)
        }
    }
    val cyclicLocalIds = HashSet<Long>()
    val visited = HashSet<Long>(parents.size * 2)
    for (start in parents.keys) {
        if (start in visited) continue
        val path = mutableListOf<Long>()
        val pathIndex = HashMap<Long, Int>()
        var current: Long? = start
        while (current != null && current !in visited) {
            val cycleStart = pathIndex[current]
            if (cycleStart != null) {
                for (i in cycleStart until path.size) {
                    cyclicLocalIds.add(path[i])
                }
                break
            }
            pathIndex[current] = path.size
            path.add(current)
            current = parents[current]
        }
        visited.addAll(path)
    }
    orderedPlans.forEach { plan ->
        val localCycle = plan.localId in cyclicLocalIds
        db.sync_seasonQueries.projectSeason(
            parentId = if (localCycle) null else plan.parentId,
            seasonNumber = plan.value?.number?.toDoubleOrNull()?.takeIf { it.isFinite() } ?: -1.0,
            seasonOrder = plan.order,
            localId = plan.localId,
        )
        db.sync_seasonQueries.putSeasonProjection(
            scope.collectionId,
            scope.dataEpoch,
            plan.editionId,
            plan.localId,
            plan.value?.parentId,
            plan.value?.number,
            if (localCycle) "cycle" else plan.status,
        )
    }
}

private data class SeasonPlan(
    val editionId: String,
    val localId: Long,
    val parentId: Long?,
    val value: Value.SeasonParentValue?,
    val order: Long,
    val status: String,
)
