package aniyomi.data.sync.causal

import aniyomi.domain.sync.causal.BackupImportPreview
import aniyomi.domain.sync.causal.BackupImportSource
import aniyomi.domain.sync.causal.EditionKey
import aniyomi.domain.sync.causal.ItemKey
import aniyomi.domain.sync.causal.LocalIncorporationJob
import aniyomi.domain.sync.causal.Stack
import aniyomi.domain.sync.causal.SyncScope
import aniyomi.domain.sync.causal.SyncState
import aniyomi.domain.sync.causal.identityHash
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

internal interface BackupImportStore {
    fun jobs(): List<IncorporationStoredJob>
    fun save(job: IncorporationStoredJob)
    fun manifest(source: String): Set<String>
    fun accept(source: String, entity: String)
    fun observations(): Set<String>
    fun observe(observation: String)
    fun projections(): Map<String, String>
    fun hasFieldProjections(): Boolean = projections().keys.any { it.startsWith("field:") }
    fun hasCategoryOrderProjection(): Boolean = "category-order" in projections()
    fun hasMembershipProjections(): Boolean = projections().keys.any { it.startsWith("memberships:") }
    fun hasSeasonProjections(): Boolean = projections().keys.any { it.startsWith("season:") }
    fun projected(field: String, fingerprint: String)
}

@Serializable
internal data class BackupImportPlan(
    val source: BackupImportSource,
    val units: List<IncorporationUnit>,
    val recover: Set<String>,
    val barriers: Map<String, Set<String>>,
    val localJob: String,
    val sparseFields: Set<String>? = null,
)

internal class BackupImportEngine(
    private val scope: SyncScope,
    private val stack: Stack,
    private val engine: DurableSyncEngine,
) {
    private val localEngine = LocalIncorporationEngine(scope, stack, engine)
    private val tracker = BackupImportProjectionTracker(scope, stack, engine, localEngine)
    private val planner = BackupImportPlanner(scope, stack, engine, localEngine, tracker)
    private val executor = BackupImportExecutor(scope, stack, engine, localEngine, planner, tracker)

    fun preview(
        store: SyncStore,
        local: IncorporationStore,
        imports: BackupImportStore,
        source: BackupImportSource,
        isCurrent: () -> Boolean,
    ): BackupImportPreview = planner.preview(store, local, imports, source, isCurrent)

    fun start(
        store: SyncStore,
        local: IncorporationStore,
        imports: BackupImportStore,
        preview: BackupImportPreview,
        recover: Set<String>,
        isCurrent: () -> Boolean,
    ): LocalIncorporationJob = executor.start(store, local, imports, preview, recover, isCurrent)

    fun jobs(imports: BackupImportStore): List<LocalIncorporationJob> = executor.jobs(imports)

    fun resume(
        store: SyncStore,
        local: IncorporationStore,
        imports: BackupImportStore,
        id: String,
        batchSize: Int,
        isCurrent: () -> Boolean,
    ): LocalIncorporationJob = executor.resume(store, local, imports, id, batchSize, isCurrent)

    internal fun resumeAll(
        store: SyncStore,
        local: IncorporationStore,
        imports: BackupImportStore,
        id: String,
        isCurrent: () -> Boolean,
    ): LocalIncorporationJob = executor.resumeAll(store, local, imports, id, isCurrent)

    internal fun rememberProjectedFields(
        store: SyncStore,
        local: IncorporationStore,
        imports: BackupImportStore,
        fields: List<ProjectedField>,
    ) = tracker.rememberProjectedFields(store, local, imports, fields)

    internal fun rememberProjectedOrganization(
        store: SyncStore,
        local: IncorporationStore,
        imports: BackupImportStore,
        state: SyncState,
        includeSeasons: Boolean,
        reviewedTitles: List<Long>?,
    ) = tracker.rememberProjectedOrganization(store, local, imports, state, includeSeasons, reviewedTitles)
}

internal fun scrubBackupImportPlan(plan: String, state: SyncState, scope: SyncScope, stack: Stack): String {
    if (state.history.barriers.isEmpty() || plan.isEmpty()) return plan
    val barriers = HistoryBarrierIndex(state)
    val decoded = Json.decodeFromString<BackupImportPlan>(plan)
    var changed = false
    val scrubbedTitles = decoded.source.titles.map { title ->
        val edition = EditionKey(scope.collectionId, stack, title.sourceId, title.url).id
        var itemsChanged = false
        val scrubbedItems = title.items.map { item ->
            val child = ItemKey(edition, item.url).id
            if (item.historyUtcMs.isNotEmpty() && barriers.isSuppressed(edition, child)) {
                val applicable = if (decoded.recover.isNotEmpty()) {
                    val canonicalEdition = state.editionAliases[edition] ?: edition
                    val canonicalItem = state.itemAliases[child] ?: child
                    state.history.barriers.entries.mapNotNullTo(HashSet()) { (opId, barrier) ->
                        val bEd = barrier.editionId?.let { state.editionAliases[it] ?: it }
                        val bIt = barrier.itemId?.let { state.itemAliases[it] ?: it }
                        if ((bEd == null || bEd == canonicalEdition) && (bIt == null || bIt == canonicalItem)) {
                            opId
                        } else {
                            null
                        }
                    }
                } else {
                    emptySet()
                }
                val kept = if (decoded.recover.isEmpty()) {
                    emptyList()
                } else {
                    item.historyUtcMs.filter { utc ->
                        val historyId = identityHash("backup-history", edition, child, utc.toString())
                        historyId in decoded.recover && decoded.barriers[historyId] == applicable
                    }
                }
                if (kept.size != item.historyUtcMs.size) {
                    itemsChanged = true
                    changed = true
                    item.copy(historyUtcMs = kept)
                } else {
                    item
                }
            } else {
                item
            }
        }
        if (itemsChanged) title.copy(items = scrubbedItems) else title
    }
    if (!changed) return plan
    return Json.encodeToString(decoded.copy(source = decoded.source.copy(titles = scrubbedTitles)))
}
