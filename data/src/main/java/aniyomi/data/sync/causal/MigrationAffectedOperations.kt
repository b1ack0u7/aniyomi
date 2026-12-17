package aniyomi.data.sync.causal

import aniyomi.domain.sync.causal.Advance
import aniyomi.domain.sync.causal.AliasEdition
import aniyomi.domain.sync.causal.AliasItem
import aniyomi.domain.sync.causal.ClearHistory
import aniyomi.domain.sync.causal.DeclareEdition
import aniyomi.domain.sync.causal.DeclareItem
import aniyomi.domain.sync.causal.ImportDecision
import aniyomi.domain.sync.causal.MigrationContinuityAffected
import aniyomi.domain.sync.causal.Payload
import aniyomi.domain.sync.causal.RecordActivity
import aniyomi.domain.sync.causal.RedactedActivity
import aniyomi.domain.sync.causal.Reposition
import aniyomi.domain.sync.causal.ResetProgress
import aniyomi.domain.sync.causal.SetBookmark
import aniyomi.domain.sync.causal.SetCompletion
import aniyomi.domain.sync.causal.SetFiller

internal fun migrationAffected(payloads: List<Payload>): MigrationContinuityAffected {
    if (payloads.isEmpty()) return MigrationContinuityAffected()
    val editionIds = mutableSetOf<String>()
    val itemIds = mutableSetOf<String>()
    var topology = false
    for (payload in payloads) {
        when (payload) {
            is DeclareEdition -> editionIds += payload.key.id
            is DeclareItem -> {
                editionIds += payload.key.editionId
                itemIds += payload.key.id
            }
            is AliasEdition -> {
                editionIds += payload.from.id
                editionIds += payload.to.id
                topology = true
            }
            is AliasItem -> {
                itemIds += payload.from.id
                itemIds += payload.to.id
                topology = true
            }
            is SetCompletion -> {
                editionIds += payload.editionId
                itemIds += payload.itemId
            }
            is SetBookmark -> {
                editionIds += payload.editionId
                itemIds += payload.itemId
            }
            is SetFiller -> {
                editionIds += payload.editionId
                itemIds += payload.itemId
            }
            is Advance -> {
                editionIds += payload.editionId
                itemIds += payload.itemId
            }
            is Reposition -> {
                editionIds += payload.editionId
                itemIds += payload.itemId
            }
            is ResetProgress -> {
                editionIds += payload.editionId
                payload.itemId?.let { itemIds += it }
            }
            is ImportDecision -> {
                payload.field?.editionId?.let { editionIds += it }
                payload.field?.itemId?.let { itemIds += it }
            }
            is RecordActivity -> {
                editionIds += payload.item.editionId
                itemIds += payload.item.id
            }
            is ClearHistory -> {
                val ed = payload.scope.editionId
                val it = payload.scope.itemId
                if (ed == null && it == null) {
                    topology = true
                } else {
                    ed?.let { editionIds += it }
                    it?.let { itemIds += it }
                }
            }
            is RedactedActivity -> topology = true
            else -> Unit
        }
    }
    return MigrationContinuityAffected(
        editionIds = editionIds,
        itemIds = itemIds,
        observedEditionIds = editionIds,
        topologyChanged = topology,
    )
}

internal fun MigrationContinuityAffected.withAliases(aliases: List<Payload>): MigrationContinuityAffected {
    if (isEmpty || aliases.isEmpty()) return this
    val editionAdj = HashMap<String, MutableList<String>>()
    val itemAdj = HashMap<String, MutableList<String>>()
    for (alias in aliases) {
        when (alias) {
            is AliasEdition -> {
                editionAdj.getOrPut(alias.from.id) { mutableListOf() }.add(alias.to.id)
                editionAdj.getOrPut(alias.to.id) { mutableListOf() }.add(alias.from.id)
            }
            is AliasItem -> {
                itemAdj.getOrPut(alias.from.id) { mutableListOf() }.add(alias.to.id)
                itemAdj.getOrPut(alias.to.id) { mutableListOf() }.add(alias.from.id)
            }
            else -> Unit
        }
    }
    val expandedEditions = expandComponent(editionIds, editionAdj)
    val expandedItems = expandComponent(itemIds, itemAdj)
    val expandedObserved = expandComponent(observedEditionIds, editionAdj)
    return copy(
        editionIds = expandedEditions,
        itemIds = expandedItems,
        observedEditionIds = expandedObserved,
    )
}

private fun expandComponent(seeds: Set<String>, adj: Map<String, List<String>>): Set<String> {
    if (seeds.isEmpty() || adj.isEmpty()) return seeds
    val visited = HashSet<String>(seeds.size * 2)
    val queue = ArrayDeque<String>(seeds.size)
    for (seed in seeds) {
        if (visited.add(seed)) queue.addLast(seed)
    }
    while (queue.isNotEmpty()) {
        val current = queue.removeFirst()
        for (neighbor in adj[current].orEmpty()) {
            if (visited.add(neighbor)) queue.addLast(neighbor)
        }
    }
    return visited
}
