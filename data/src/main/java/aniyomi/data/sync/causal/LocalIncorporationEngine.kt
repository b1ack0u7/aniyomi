package aniyomi.data.sync.causal

import aniyomi.domain.sync.causal.EditionKey
import aniyomi.domain.sync.causal.FieldRef
import aniyomi.domain.sync.causal.ItemKey
import aniyomi.domain.sync.causal.LocalIncorporationJob
import aniyomi.domain.sync.causal.LocalIncorporationPreview
import aniyomi.domain.sync.causal.Payload
import aniyomi.domain.sync.causal.RemoteLibraryMaterialization
import aniyomi.domain.sync.causal.Stack
import aniyomi.domain.sync.causal.StoredOperation
import aniyomi.domain.sync.causal.SyncScope
import aniyomi.domain.sync.causal.SyncState
import aniyomi.domain.sync.causal.Value
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

internal fun readIncorporationPlan(
    totalLength: Long,
    readChunk: (start: Long, size: Long) -> ByteArray,
): String {
    require(totalLength >= 0) { "Negative incorporation plan length: $totalLength" }
    if (totalLength == 0L) return ""
    val chunkSize = 256L * 1024L
    val out = ByteArray(totalLength.toInt())
    var offset = 0L
    while (offset < totalLength) {
        val nextSize = minOf(chunkSize, totalLength - offset)
        val chunk = readChunk(offset + 1L, nextSize)
        check(chunk.size.toLong() == nextSize) {
            "Truncated incorporation plan chunk at offset $offset: expected $nextSize bytes, got ${chunk.size}"
        }
        chunk.copyInto(out, destinationOffset = offset.toInt())
        offset += nextSize
    }
    return out.decodeToString()
}

internal class LocalIncorporationEngine(
    scope: SyncScope,
    stack: Stack,
    engine: DurableSyncEngine,
    omitProgressForSource: (Long) -> Boolean = { false },
) {
    private val planner = LocalIncorporationPlanner(scope, stack, engine, omitProgressForSource)
    private val executor = LocalIncorporationExecutor(scope, stack, engine, planner, omitProgressForSource)

    fun preview(store: SyncStore, local: IncorporationStore, isCurrent: () -> Boolean): LocalIncorporationPreview =
        planner.preview(store, local, isCurrent)

    fun start(
        store: SyncStore,
        local: IncorporationStore,
        preview: LocalIncorporationPreview,
        isCurrent: () -> Boolean,
    ): LocalIncorporationJob = executor.start(store, local, preview, isCurrent)

    fun jobs(local: IncorporationStore): List<LocalIncorporationJob> = executor.jobs(local)

    fun resume(
        store: SyncStore,
        local: IncorporationStore,
        id: String,
        batchSize: Int,
        isCurrent: () -> Boolean,
    ): LocalIncorporationJob = executor.resume(store, local, id, batchSize, isCurrent)

    fun materializeRemote(
        store: SyncStore,
        local: IncorporationStore,
        batchSize: Int,
        isCurrent: () -> Boolean,
    ): RemoteLibraryMaterialization = executor.materializeRemote(store, local, batchSize, isCurrent)

    // Retained with exact signature for reflection in LocalIncorporationAuthorLookupTest.
    @Suppress("unused")
    private fun author(store: SyncStore, payload: Payload, id: String): StoredOperation =
        executor.author(store, payload, id)

    internal fun fields(
        state: SyncState,
        title: IncorporationLocalTitle,
        categories: Map<Long, String>,
        skipFalseCategoryIds: Set<String> = emptySet(),
        personal: SparsePersonalState? = null,
    ): List<Pair<FieldRef, Value>> = planner.fields(state, title, categories, skipFalseCategoryIds, personal)

    internal fun rawFields(
        title: IncorporationLocalTitle,
        categories: Map<Long, String>,
        skipFalseCategoryIds: Set<String> = emptySet(),
    ): List<Pair<FieldRef, Value>> = planner.rawFields(title, categories, skipFalseCategoryIds)

    internal fun represented(state: SyncState, field: FieldRef, value: Value, events: List<Event>): Boolean =
        planner.represented(state, field, value, events)
}

internal fun suppressUnboundLegacyHistory(
    local: IncorporationStore,
    localId: Long,
    state: SyncState,
    scope: SyncScope,
    stack: Stack,
) {
    if (state.history.barriers.isEmpty()) return
    val title = local.title(localId) ?: return
    val edition = EditionKey(scope.collectionId, stack, title.source, title.url)
    val barriers = HistoryBarrierIndex(state)
    val suppressed = title.items.mapNotNull { item ->
        val itemKey = ItemKey(edition.id, item.url)
        if (item.history != null && barriers.isSuppressed(edition.id, itemKey.id)) item.id else null
    }
    if (suppressed.isNotEmpty()) local.suppressHistory(suppressed)
}

internal fun scrubIncorporationPlan(plan: String, state: SyncState, scope: SyncScope, stack: Stack): String {
    if (state.history.barriers.isEmpty() || plan.isEmpty()) return plan
    val barriers = HistoryBarrierIndex(state)
    val decoded = Json.decodeFromString<IncorporationPlan>(plan)
    var changed = false
    val snapshots = decoded.snapshots.map { frozen ->
        val title = frozen.title
        val edition = EditionKey(scope.collectionId, stack, title.source, title.url)
        var itemsChanged = false
        val items = title.items.map { child ->
            if (child.history != null && barriers.isSuppressed(edition.id, ItemKey(edition.id, child.url).id)) {
                itemsChanged = true
                changed = true
                child.copy(history = null)
            } else {
                child
            }
        }
        if (itemsChanged) frozen.copy(title = title.copy(items = items)) else frozen
    }
    if (!changed) return plan
    return Json.encodeToString(decoded.copy(snapshots = snapshots))
}

internal fun clearProcessedIncorporationHistory(
    plan: IncorporationPlan,
    editionId: String?,
    scope: SyncScope,
    stack: Stack,
): IncorporationPlan {
    if (editionId == null) return plan
    var changed = false
    val snapshots = plan.snapshots.map { frozen ->
        val title = frozen.title
        if (EditionKey(scope.collectionId, stack, title.source, title.url).id == editionId &&
            title.items.any { it.history != null }
        ) {
            changed = true
            frozen.copy(title = title.copy(items = title.items.map { it.copy(history = null) }))
        } else {
            frozen
        }
    }
    return if (changed) plan.copy(snapshots = snapshots) else plan
}
