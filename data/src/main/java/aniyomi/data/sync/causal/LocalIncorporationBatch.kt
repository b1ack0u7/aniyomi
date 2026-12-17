package aniyomi.data.sync.causal
import aniyomi.domain.sync.causal.CycleRef
import aniyomi.domain.sync.causal.DeclareEdition
import aniyomi.domain.sync.causal.DeclareItem
import aniyomi.domain.sync.causal.EditionKey
import aniyomi.domain.sync.causal.Field
import aniyomi.domain.sync.causal.ImportDecision
import aniyomi.domain.sync.causal.ItemKey
import aniyomi.domain.sync.causal.ProgressCycles
import aniyomi.domain.sync.causal.RecordActivity
import aniyomi.domain.sync.causal.Stack
import aniyomi.domain.sync.causal.SyncScope
import aniyomi.domain.sync.causal.SyncState
import aniyomi.domain.sync.causal.Value
import aniyomi.domain.sync.causal.identityHash
import java.util.IdentityHashMap
internal class IncorporationStateCache {
    private val itemsByEditionCache = IdentityHashMap<SyncState, Map<String, List<DeclareItem>>>()
    private val personalRefsCache = IdentityHashMap<SyncState, Set<String>>()
    private val personalStateCache = IdentityHashMap<SyncState, SparsePersonalState>()

    fun personalState(state: SyncState): SparsePersonalState =
        personalStateCache.getOrPut(state) { SparsePersonalState(state) }

    fun itemsByEdition(state: SyncState): Map<String, List<DeclareItem>> =
        itemsByEditionCache.getOrPut(state) {
            val byEdition = HashMap<String, MutableList<DeclareItem>>()
            val seen = HashSet<String>()
            for (candidates in state.items.values) {
                for (candidate in candidates) {
                    val item = candidate.value
                    if (seen.add(item.key.id)) {
                        byEdition.getOrPut(item.key.editionId) { mutableListOf() }.add(item)
                    }
                }
            }
            byEdition
        }

    fun personalStateItemReferences(state: SyncState): Set<String> =
        personalRefsCache.getOrPut(state) { aniyomi.data.sync.causal.personalStateItemReferences(state) }
}

internal class LocalIncorporationBatch(
    private val scope: SyncScope,
    private val stack: Stack,
    private val engine: DurableSyncEngine,
    private val planner: LocalIncorporationPlanner,
) {
    private val importSource = identityHash(
        "local-incorporation-source",
        scope.collectionId,
        stack.name,
        scope.deviceId,
    )
    private fun key(title: IncorporationLocalTitle) = EditionKey(scope.collectionId, stack, title.source, title.url)
    private fun decisionId(id: String) = identityHash("local-incorporation-decision", id)
    private fun command(id: String, payload: aniyomi.domain.sync.causal.Payload) =
        StableReviewedOperation(identityHash("local-incorporation-operation", id), payload)
    private fun root(edition: String, item: String): CycleRef {
        val title = ProgressCycles.editionRoot(scope.collectionId, stack, edition)
        return CycleRef(title, ProgressCycles.itemRoot(title, item))
    }
    fun incorporate(
        store: SyncStore,
        local: IncorporationStore,
        stableId: String,
        plan: IncorporationPlan,
        contributions: List<IncorporationFrozenTitle>,
        job: String,
        isCurrent: () -> Boolean,
        stateCache: IncorporationStateCache = IncorporationStateCache(),
    ): Boolean {
        if (contributions.isEmpty()) return false
        val omitCache = HashMap<Long, Boolean>()
        val omitForSource: (Long) -> Boolean = { sourceId ->
            omitCache.getOrPut(sourceId) { planner.omitProgressForSource(sourceId) }
        }
        val effectiveContributions = contributions.map { frozen ->
            if (omitForSource(frozen.title.source)) {
                frozen.copy(title = frozen.title.copy(items = emptyList()))
            } else {
                frozen
            }
        }
        val editionKey = key(effectiveContributions.first().title)
        val omitProgress = omitForSource(editionKey.sourceId)
        val current = { check(isCurrent()) { "Incorporation context expired" } }
        val completed = engine.writeLocalIncorporationBatch(store, current, editionKey) { batch ->
            val snapshot = batch.state
            val personal = if (plan.sparseItems) stateCache.personalState(snapshot) else null
            val contributionFields = effectiveContributions.map { frozen ->
                val selected = if (plan.sparseItems) {
                    planner.fields(
                        snapshot,
                        frozen.title,
                        frozen.categories,
                        frozen.skipFalseCategoryIds,
                        personal,
                    )
                } else {
                    planner.rawFields(frozen.title, frozen.categories, frozen.skipFalseCategoryIds)
                }
                frozen to selected
            }
            val representedHistory = snapshot.history.eligibleActivities.values.map {
                (snapshot.itemAliases[it.item.id] ?: it.item.id) to it.occurredAtUtcMs
            }.toSet()
            val declaration = snapshot.editions.values.flatten().map { it.value }
                .filter { it.key.id == stableId }.minWithOrNull(PREFERRED_EDITION_DECLARATION)
                ?: effectiveContributions.first().title.let { DeclareEdition(key(it), it.name, it.sourceName) }
            val localId = local.materialize(declaration)
            val wasBoundBefore = store.binding("edition", stableId)?.localId == localId
            val titleImported = local.incorporated(stableId, localId)
            val requiredItems = contributionFields.flatMap { (frozen, selectedFields) ->
                personalItemReferences(selectedFields) +
                    frozen.title.items.filter { (it.history ?: 0) > 0 }.map { ItemKey(stableId, it.url).id }
            }.toSet()
            val declarations = sequence {
                if (snapshot.editions.values.flatten().none { it.value.key.id == stableId }) {
                    yield(command("$job:edition:$stableId", declaration))
                }
                val children = effectiveContributions.asSequence().flatMap { it.title.items }.distinctBy { it.url }
                    .filter {
                        !plan.sparseItems || ItemKey(stableId, it.url).id in requiredItems
                    }
                children.forEach { child ->
                    val childKey = ItemKey(stableId, child.url)
                    if (childKey.id !in snapshot.items) {
                        yield(command("$job:item:${childKey.id}", DeclareItem(childKey, child.name)))
                    }
                }
            }
            declarations.chunked(COMMANDS_PER_CHUNK).forEach(batch::authorStable)
            batch.bindEdition(declaration.key, localId)
            if (!omitProgress) {
                suppressUnboundLegacyHistory(local, localId, snapshot, scope, stack)
            }
            val sharedState = batch.state
            val selectedItems = if (plan.sparseItems) {
                stateCache.personalStateItemReferences(sharedState) + requiredItems
            } else {
                null
            }
            val sharedItems = if (omitProgress) {
                emptyList()
            } else {
                stateCache.itemsByEdition(sharedState)[stableId].orEmpty()
                    .filter {
                        selectedItems == null || (sharedState.itemAliases[it.key.id] ?: it.key.id) in selectedItems
                    }
            }
            val itemsById = sharedItems.associateBy { it.key.id }
            val materialized = sharedItems.associate { item ->
                current()
                val childId = local.materialize(item, localId)
                batch.bindItem(item.key, childId)
                item.key.id to childId
            }
            val newIds = materialized.filter { (id, childId) -> !local.incorporated(id, childId, "item") }.keys
            val observations by lazy {
                val ids = store.reviewedProjection.events(stableId).map { it.operationId }
                if (store is BulkSyncStore) {
                    store.eventsByIds(ids).values.toList()
                } else {
                    ids.mapNotNull { store.eventById(it) }
                }
            }
            val representedCache = RepresentedCache()
            val decisions = sequence {
                contributionFields.forEach { (frozen, selectedFields) ->
                    val original = frozen.title
                    val originalItems = original.items.associateBy { ItemKey(stableId, it.url).id }
                    selectedFields.forEach { (field, value) ->
                        val needed = if (original.fieldMask != null) {
                            true
                        } else {
                            when (field.kind) {
                                Field.FAVORITE -> {
                                    !titleImported ||
                                        !planner.represented(snapshot, field, value, observations, representedCache)
                                }
                                Field.MEMBERSHIP -> {
                                    !local.incorporated("membership:$stableId:${field.categoryId}", localId) ||
                                        !planner.represented(snapshot, field, value, observations, representedCache)
                                }
                                Field.CONTINUE -> {
                                    val converged = wasBoundBefore &&
                                        titleImported &&
                                        planner.normalizedField(snapshot, field) in snapshot.registers
                                    !converged &&
                                        (
                                            (value as Value.NullableIdValue).id in newIds ||
                                                !planner.represented(
                                                    snapshot,
                                                    field,
                                                    value,
                                                    observations,
                                                    representedCache,
                                                )
                                            )
                                }
                                else -> {
                                    field.itemId in newIds ||
                                        !planner.represented(snapshot, field, value, observations, representedCache)
                                }
                            }
                        }
                        if (needed) {
                            val id = if (field.kind == Field.POSITION) {
                                val child = originalItems.getValue(requireNotNull(field.itemId))
                                "${field.itemId}:position:${child.position}"
                            } else {
                                "$stableId:${field.kind}:${field.itemId}:${field.categoryId}:$value"
                            }
                            val observation = decisionId("$job:$id")
                            val rawChoice = if (value is Value.PositionValue) {
                                value.copy(branchId = ProgressCycles.importBranch(importSource, observation))
                            } else {
                                value
                            }
                            val canonicalField = planner.normalizedField(snapshot, field)
                            val choice = planner.normalizedValue(snapshot, field, rawChoice)
                            yield(
                                command(
                                    "$job:decision:$id",
                                    ImportDecision(importSource, observation, emptySet(), canonicalField, choice),
                                ),
                            )
                        }
                    }
                    original.items.forEach { child ->
                        val timestamp = child.history?.takeIf { it > 0 }
                        val itemKey = ItemKey(stableId, child.url)
                        val canonical = snapshot.itemAliases[itemKey.id] ?: itemKey.id
                        if (timestamp != null &&
                            !incorporationHistorySuppressed(snapshot, stableId, itemKey.id) &&
                            (canonical to timestamp) !in representedHistory
                        ) {
                            val observation = decisionId("${itemKey.id}:legacy-history:${child.history}")
                            yield(
                                command(
                                    "$job:history:${itemKey.id}:${child.history}",
                                    ImportDecision(
                                        importSource,
                                        observation,
                                        emptySet(),
                                        activity = RecordActivity(
                                            identityHash("local-incorporation-activity", importSource, observation),
                                            itemKey,
                                            root(stableId, itemKey.id),
                                            timestamp,
                                            0,
                                            emptySet(),
                                            declaration.name,
                                            itemsById.getValue(itemKey.id).name,
                                        ),
                                    ),
                                ),
                            )
                        }
                    }
                }
            }
            decisions.chunked(COMMANDS_PER_CHUNK).forEach(batch::authorStable)
            store.deferSeasons = true
            store.projectionEditions = setOf(localId)
            localId to materialized
        } ?: return false
        local.complete(stableId, completed.first)
        if (completed.second.isNotEmpty()) {
            local.completeBatch("item", completed.second.entries.map { (id, childId) -> id to childId })
        }
        contributions.flatMap { it.categories.values }.distinct().forEach { category ->
            local.complete("membership:$stableId:$category", completed.first)
        }
        return true
    }
    private companion object {
        const val COMMANDS_PER_CHUNK = 128
    }
}
