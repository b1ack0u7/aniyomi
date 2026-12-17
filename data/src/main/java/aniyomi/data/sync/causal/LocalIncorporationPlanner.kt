package aniyomi.data.sync.causal

import aniyomi.domain.sync.causal.BackupImportConstraint
import aniyomi.domain.sync.causal.CreateCategory
import aniyomi.domain.sync.causal.CycleRef
import aniyomi.domain.sync.causal.DeclareEdition
import aniyomi.domain.sync.causal.DeclareItem
import aniyomi.domain.sync.causal.EditCategory
import aniyomi.domain.sync.causal.EditionKey
import aniyomi.domain.sync.causal.Field
import aniyomi.domain.sync.causal.FieldRef
import aniyomi.domain.sync.causal.ImportDecision
import aniyomi.domain.sync.causal.IncorporationCategory
import aniyomi.domain.sync.causal.IncorporationCategoryProposal
import aniyomi.domain.sync.causal.IncorporationEntry
import aniyomi.domain.sync.causal.IncorporationItem
import aniyomi.domain.sync.causal.ItemKey
import aniyomi.domain.sync.causal.LocalIncorporationPreview
import aniyomi.domain.sync.causal.LocalIncorporationStatus
import aniyomi.domain.sync.causal.Payload
import aniyomi.domain.sync.causal.Position
import aniyomi.domain.sync.causal.ProgressCycles
import aniyomi.domain.sync.causal.RegisterState
import aniyomi.domain.sync.causal.SecondaryContentIdentity
import aniyomi.domain.sync.causal.Stack
import aniyomi.domain.sync.causal.SyncDiscrepancy
import aniyomi.domain.sync.causal.SyncDiscrepancySource
import aniyomi.domain.sync.causal.SyncDisplayValue
import aniyomi.domain.sync.causal.SyncScope
import aniyomi.domain.sync.causal.SyncState
import aniyomi.domain.sync.causal.Value
import aniyomi.domain.sync.causal.identityHash
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.text.Normalizer
import java.util.IdentityHashMap
import java.util.Locale

@Serializable
internal data class IncorporationLocalItem(
    val id: Long,
    val url: String,
    val name: String,
    val completed: Boolean,
    val bookmark: Boolean,
    val position: Long,
    val filler: Boolean? = null,
    val history: Long? = null,
)

@Serializable
internal data class IncorporationLocalTitle(
    val id: Long,
    val source: Long,
    val url: String,
    val name: String,
    val favorite: Boolean,
    val items: List<IncorporationLocalItem>,
    val categories: List<Long>,
    val parent: Long? = null,
    val seasonNumber: String? = null,
    val seasonOrder: Long = 0,
    val sourceName: String = "Source $source",
    val seasonProjectionSuppressed: Boolean = false,
    val fieldMask: Set<String>? = null,
)

@Serializable
internal data class IncorporationLocalCategory(val id: Long, val name: String, val order: Long)

@Serializable
internal data class IncorporationPlan(
    val editions: List<String>,
    val categories: Map<Long, String>,
    val units: List<IncorporationUnit>,
    val seasons: List<IncorporationSeason>,
    val categoryOrders: List<List<String>>,
    val snapshots: List<IncorporationFrozenTitle>,
    val categorySnapshots: List<IncorporationFrozenCategory>,
    val seasonOrders: List<IncorporationSeasonOrder>,
    val automaticRestore: Boolean = false,
    val sparseItems: Boolean = false,
)

@Serializable
internal data class IncorporationFrozenTitle(
    val title: IncorporationLocalTitle,
    val categories: Map<Long, String>,
    val skipFalseCategoryIds: Set<String> = emptySet(),
)

@Serializable
internal data class IncorporationFrozenCategory(
    val localId: Long,
    val generation: Long,
    val stableId: String,
    val name: String,
    val order: Long,
    val retiredLocalId: Long? = null,
)

@Serializable
internal data class IncorporationUnit(val kind: String, val id: String)

@Serializable
internal data class IncorporationSeasonOrder(val parentId: String, val editions: List<String>)

@Serializable
internal data class IncorporationSeason(
    val editionId: String,
    val parentId: String?,
    val number: String?,
    val order: Long,
)

internal data class IncorporationStoredJob(
    val id: String,
    val plan: String,
    val expected: String,
    val completed: Int,
    val total: Int,
    val status: String,
)

internal interface IncorporationStore {
    fun assertScopeOwnership()
    fun approved(): Boolean
    fun hasPendingBackupImport(): Boolean
    fun findEdition(key: EditionKey): Long? = null
    fun receiptIds(): Set<String>
    fun revision(): Long
    fun generation(kind: String, id: Long): Long?
    fun generations(kind: String, ids: Collection<Long>): Map<Long, Long> = if (ids.isEmpty()) {
        emptyMap()
    } else {
        ids.distinct().mapNotNull { id -> generation(kind, id)?.let { id to it } }.toMap()
    }
    fun titles(): List<IncorporationLocalTitle>
    fun titlesByIds(ids: Collection<Long>): List<IncorporationLocalTitle> =
        if (ids.isEmpty()) emptyList() else titles().filter { it.id in ids }
    fun title(id: Long): IncorporationLocalTitle? = null
    fun categories(): List<IncorporationLocalCategory>
    fun includeCategoryOrder(): Boolean = true
    fun scopedEditionIds(): Set<String>? = null
    fun categorySortProjections(): Map<String, String> = emptyMap()
    fun invalidationToken(): String = revision().toString()
    fun catalogAdmission(identity: SecondaryContentIdentity): CatalogAdmissionRows? = null
    fun jobs(): List<IncorporationStoredJob>
    fun planRevision(id: String): Long? = null
    fun job(id: String): IncorporationStoredJob? = null
    fun saveJob(job: IncorporationStoredJob)
    fun saveJobProgress(job: IncorporationStoredJob) = saveJob(job)
    fun incorporated(stableId: String, localId: Long, kind: String = "edition"): Boolean
    fun complete(stableId: String, localId: Long, kind: String = "edition")
    fun completeBatch(kind: String, entries: List<Pair<String, Long>>) {
        for ((stableId, localId) in entries) {
            complete(stableId, localId, kind)
        }
    }
    fun materialize(edition: DeclareEdition): Long
    fun materialize(item: DeclareItem, parent: Long): Long
    fun materializeItems(parent: Long, items: List<DeclareItem>): Map<String, Long> =
        items.associate { it.key.url to materialize(it, parent) }
    fun isUntouchedBrowseStub(localId: Long): Boolean = false
    fun isTitleInitialized(localId: Long): Boolean = true
    fun alignEditionUrl(localId: Long, url: String) = Unit
    fun findItem(parent: Long, url: String): Long? = null
    fun findItems(parent: Long): Map<String, Long>? = null
    fun alignItemUrl(localId: Long, url: String) = Unit
    fun suppressHistory(localItemIds: List<Long>) = Unit
    fun mergeAndDeleteCategory(retiredLocalId: Long, retainedLocalId: Long) = Unit
}

internal fun <T> selectContinuationCandidate(
    items: List<T>,
    position: (T) -> Long,
    completed: (T) -> Boolean,
    historyTimestamp: (T) -> Long?,
): T? {
    val withPosition = items.filter { position(it) > 0 }
    if (withPosition.isEmpty()) return null
    val withHistory = withPosition.filter { historyTimestamp(it) != null }
    if (withHistory.isNotEmpty()) {
        return withHistory.withIndex()
            .maxWithOrNull(
                compareBy({ requireNotNull(historyTimestamp(it.value)) }, { position(it.value) }, { it.index }),
            )?.value
    }
    return withPosition.filter { !completed(it) }.withIndex()
        .maxWithOrNull(compareBy({ position(it.value) }, { it.index }))?.value
        ?: withPosition.withIndex().maxWithOrNull(compareBy({ position(it.value) }, { it.index }))?.value
}

internal fun normalizeCategoryName(name: String): String =
    Normalizer.normalize(name.trim(), Normalizer.Form.NFKC).lowercase(Locale.ROOT)

internal fun categorySortProjectionKey(localId: Long): String = "category-sort:$localId"
internal fun categorySortProjectionValue(generation: Long, sort: Long): String = "$generation:$sort"

internal fun incorporationHistorySuppressed(state: SyncState, editionId: String, itemId: String): Boolean {
    if (state.history.barriers.isEmpty()) return false
    val edition = state.editionAliases[editionId] ?: editionId
    val item = state.itemAliases[itemId] ?: itemId
    return state.history.barriers.values.any { barrier ->
        (barrier.editionId == null || (state.editionAliases[barrier.editionId] ?: barrier.editionId) == edition) &&
            (barrier.itemId == null || (state.itemAliases[barrier.itemId] ?: barrier.itemId) == item)
    }
}

internal class HistoryBarrierIndex(private val state: SyncState) {
    private val hasGlobal: Boolean
    private val editionBarriers: Set<String>
    private val wildcardItemBarriers: Set<String>
    private val scopedItemBarriers: Map<String, Set<String>>

    init {
        var global = false
        val editions = HashSet<String>()
        val wildcardItems = HashSet<String>()
        val scoped = HashMap<String, MutableSet<String>>()
        for (barrier in state.history.barriers.values) {
            val edition = barrier.editionId?.let { state.editionAliases[it] ?: it }
            val item = barrier.itemId?.let { state.itemAliases[it] ?: it }
            when {
                edition == null && item == null -> global = true
                edition != null && item == null -> editions.add(edition)
                edition == null && item != null -> wildcardItems.add(item)
                edition != null && item != null -> scoped.getOrPut(edition) { HashSet() }.add(item)
            }
        }
        hasGlobal = global
        editionBarriers = editions
        wildcardItemBarriers = wildcardItems
        scopedItemBarriers = scoped
    }

    fun isSuppressed(editionId: String, itemId: String): Boolean {
        if (hasGlobal || state.history.barriers.isEmpty()) return hasGlobal
        val edition = state.editionAliases[editionId] ?: editionId
        if (edition in editionBarriers) return true
        val item = state.itemAliases[itemId] ?: itemId
        if (item in wildcardItemBarriers) return true
        return scopedItemBarriers[edition]?.contains(item) == true
    }
}

internal class IncorporationStateIndex(val state: SyncState) {
    val itemsByEdition: Map<String, List<DeclareItem>>
    val registersByEdition: Map<String, List<Map.Entry<FieldRef, RegisterState<Value>>>>
    val orgRegistersByEdition: Map<String, List<Map.Entry<FieldRef, RegisterState<Value>>>>
    val eligibleHistoryCountByEdition: Map<String, Int>
    private val itemFieldRegisters: Map<Triple<Field, String, String?>, List<RegisterState<Value>>>
    val categoryNamesByName: Map<String, List<String>>

    init {
        val items = HashMap<String, MutableList<DeclareItem>>()
        val seenItems = HashSet<String>()
        for (candidates in state.items.values) {
            for (candidate in candidates) {
                val decl = candidate.value
                if (seenItems.add(decl.key.id)) {
                    items.getOrPut(decl.key.editionId) { mutableListOf() }.add(decl)
                }
            }
        }
        itemsByEdition = items

        val regsByEdition = HashMap<String, MutableList<Map.Entry<FieldRef, RegisterState<Value>>>>()
        val itemFields = HashMap<Triple<Field, String, String?>, MutableList<RegisterState<Value>>>()
        for (entry in state.registers.entries) {
            val f = entry.key
            val editionId = f.editionId ?: continue
            regsByEdition.getOrPut(editionId) { mutableListOf() }.add(entry)
            if (f.kind == Field.POSITION || f.kind == Field.COMPLETION || f.kind == Field.CONTINUE) {
                itemFields.getOrPut(Triple(f.kind, editionId, f.itemId)) { mutableListOf() }.add(entry.value)
            }
        }
        registersByEdition = regsByEdition
        itemFieldRegisters = itemFields

        val catNames = HashMap<String, MutableList<String>>()
        val orgByEdition = HashMap<String, MutableList<Map.Entry<FieldRef, RegisterState<Value>>>>()
        for (entry in state.organization.registers.entries) {
            val field = entry.key
            field.editionId?.let { ed ->
                orgByEdition.getOrPut(ed) { mutableListOf() }.add(entry)
            }
            if (field.kind == Field.CATEGORY_NAME && field.categoryId != null) {
                val text = (entry.value.value as? Value.TextValue)?.value ?: continue
                catNames.getOrPut(text) { mutableListOf() }.add(field.categoryId!!)
            }
        }
        val historyCounts = HashMap<String, Int>()
        for (activity in state.history.eligibleActivities.values) {
            val ed = activity.item.editionId
            historyCounts[ed] = (historyCounts[ed] ?: 0) + 1
        }
        orgRegistersByEdition = orgByEdition
        eligibleHistoryCountByEdition = historyCounts
        categoryNamesByName = catNames
    }

    fun fieldCandidates(canonical: FieldRef): List<Value> {
        val direct = state.registers[canonical] ?: state.organization.registers[canonical]
        if (direct != null) return direct.candidates.map { it.value }
        if (canonical.kind != Field.POSITION &&
            canonical.kind != Field.COMPLETION &&
            canonical.kind != Field.CONTINUE
        ) {
            return emptyList()
        }
        val editionId = canonical.editionId ?: return emptyList()
        return itemFieldRegisters[Triple(canonical.kind, editionId, canonical.itemId)].orEmpty()
            .flatMap { it.candidates }
            .map { it.value }
    }
}

internal class RepresentedCache {
    private val byEvents = IdentityHashMap<List<Event>, IdentityHashMap<SyncState, Map<FieldRef, List<Value>>>>()

    fun getOrPut(
        events: List<Event>,
        state: SyncState,
        build: () -> Map<FieldRef, List<Value>>,
    ): Map<FieldRef, List<Value>> =
        byEvents.getOrPut(events) { IdentityHashMap() }.getOrPut(state, build)
}

internal class LocalIncorporationPlanner(
    private val scope: SyncScope,
    private val stack: Stack,
    private val engine: DurableSyncEngine,
    internal val omitProgressForSource: (Long) -> Boolean = { false },
) {
    init {
        require(WireValidation.isValidToken(scope.collectionId)) { "Invalid collection id" }
        require(WireValidation.isValidToken(scope.dataEpoch)) { "Invalid data epoch" }
        require(WireValidation.isValidToken(scope.deviceId)) { "Invalid device id" }
    }

    fun key(title: IncorporationLocalTitle) = EditionKey(scope.collectionId, stack, title.source, title.url)

    fun root(editionId: String, itemId: String): CycleRef {
        val editionRoot = ProgressCycles.editionRoot(scope.collectionId, stack, editionId)
        return CycleRef(editionRoot, ProgressCycles.itemRoot(editionRoot, itemId))
    }

    fun valid(edition: EditionKey, name: String): Boolean =
        WireValidation.isValidDeclareEdition(scope, stack, edition, name)

    fun validItem(editionId: String, item: IncorporationLocalItem): Boolean =
        WireValidation.isValidDeclareItem(
            editionId,
            ItemKey(editionId, item.url),
            item.name,
            item.position.toInt().coerceAtLeast(0),
        ) &&
            item.position >= 0

    fun revisionFingerprint(local: IncorporationStore): String = local.invalidationToken().let {
        "revision-v1:" + identityHash(scope.collectionId, scope.dataEpoch, scope.deviceId, stack.name, it)
    }

    fun fingerprint(store: SyncStore, local: IncorporationStore): String = identityHash(
        "aniyomi-sync/v1/local-incorporation",
        scope.collectionId,
        scope.dataEpoch,
        scope.deviceId,
        stack.name,
        local.revision().toString(),
        store.eventFingerprint(),
        store.bindings().sortedBy { it.stableId }.joinToString(),
    )

    fun normalizedField(state: SyncState, field: FieldRef): FieldRef {
        val edition = field.editionId?.let { state.editionAliases[it] ?: it }
        val item = field.itemId?.let { state.itemAliases[it] ?: it }
        val category = field.categoryId?.let { state.organization.aliases[it] ?: it }
        val cycle = field.cycle?.let { cycle ->
            CycleRef(
                if (field.editionId != null && field.editionId != edition) {
                    ProgressCycles.editionRoot(scope.collectionId, stack, edition!!)
                } else {
                    cycle.editionCycleId
                },
                if (field.itemId != null && field.itemId != item) {
                    ProgressCycles.itemRoot(
                        if (field.editionId != null && field.editionId != edition) {
                            ProgressCycles.editionRoot(scope.collectionId, stack, edition!!)
                        } else {
                            cycle.editionCycleId
                        },
                        item!!,
                    )
                } else {
                    cycle.itemCycleId
                },
            )
        }
        return field.copy(editionId = edition, itemId = item, categoryId = category, cycle = cycle)
    }

    fun normalizedValue(state: SyncState, field: FieldRef, value: Value): Value = when (value) {
        is Value.IdsValue -> when (field.kind) {
            Field.CATEGORY_ORDER -> Value.IdsValue(
                value.ids.map { state.organization.aliases[it] ?: it }.distinct(),
            )
            Field.SEASON_ORDER -> Value.IdsValue(value.ids.map { state.editionAliases[it] ?: it }.distinct())
            else -> value
        }
        is Value.NullableIdValue -> Value.NullableIdValue(value.id?.let { state.itemAliases[it] ?: it })
        is Value.SeasonParentValue -> value.copy(parentId = value.parentId?.let { state.editionAliases[it] ?: it })
        else -> value
    }

    fun sameLegacyValue(observed: Value, known: Value): Boolean {
        if (observed !is Value.PositionValue || known !is Value.PositionValue) return observed == known
        val observedPosition = observed.position
        val knownPosition = known.position
        return when {
            observedPosition is Position.Pages && knownPosition is Position.Pages ->
                observedPosition.pageIndex == knownPosition.pageIndex
            observedPosition is Position.Milliseconds && knownPosition is Position.Milliseconds ->
                observedPosition.positionMs == knownPosition.positionMs &&
                    (observedPosition.durationMs == null || observedPosition.durationMs == knownPosition.durationMs)
            else -> observed == known
        }
    }

    fun fields(
        state: SyncState,
        title: IncorporationLocalTitle,
        categories: Map<Long, String>,
        skipFalseCategoryIds: Set<String> = emptySet(),
        personal: SparsePersonalState? = null,
    ): List<Pair<FieldRef, Value>> {
        val raw = rawFields(title, categories, skipFalseCategoryIds)
        val mask = title.fieldMask
        return if (mask != null) {
            raw.filter { it.first.toString() in mask }
        } else {
            (personal ?: SparsePersonalState(state)).select(raw)
        }
    }

    fun rawFields(
        title: IncorporationLocalTitle,
        categories: Map<Long, String>,
        skipFalseCategoryIds: Set<String> = emptySet(),
    ): List<Pair<FieldRef, Value>> {
        val id = key(title).id
        val fields = mutableListOf<Pair<FieldRef, Value>>(
            FieldRef(Field.FAVORITE, id) to Value.BooleanValue(title.favorite),
        )
        val continuationItem = selectContinuationCandidate(
            title.items,
            position = { it.position },
            completed = { it.completed },
            historyTimestamp = { it.history },
        )
        title.items.forEach { child ->
            val childId = ItemKey(id, child.url).id
            fields += FieldRef(Field.COMPLETION, id, childId, cycle = root(id, childId)) to
                Value.BooleanValue(child.completed)
            fields += FieldRef(Field.BOOKMARK, id, childId) to Value.BooleanValue(child.bookmark)
            fields += FieldRef(Field.POSITION, id, childId, cycle = root(id, childId)) to Value.PositionValue(
                if (stack == Stack.MANGA) Position.Pages(child.position) else Position.Milliseconds(child.position),
                ProgressCycles.forwardBranch(root(id, childId)),
            )
            if (stack == Stack.ANIME && child.filler != null) {
                fields += FieldRef(Field.FILLER, id, childId) to Value.BooleanValue(child.filler)
            }
        }
        if (continuationItem != null) {
            val childId = ItemKey(id, continuationItem.url).id
            fields += FieldRef(
                Field.CONTINUE,
                id,
                cycle = CycleRef(ProgressCycles.editionRoot(scope.collectionId, stack, id), "continue"),
            ) to Value.NullableIdValue(childId)
        }
        val membershipByCategoryId = LinkedHashMap<String, Boolean>(categories.size)
        val titleCategories = if (title.categories.size > 4) title.categories.toHashSet() else null
        categories.forEach { (localId, categoryId) ->
            val present = if (titleCategories != null) localId in titleCategories else localId in title.categories
            val previous = membershipByCategoryId[categoryId]
            membershipByCategoryId[categoryId] = (previous == true) || present
        }
        membershipByCategoryId.forEach { (categoryId, present) ->
            if (present || categoryId !in skipFalseCategoryIds) {
                fields += FieldRef(Field.MEMBERSHIP, id, categoryId = categoryId) to Value.BooleanValue(present)
            }
        }
        return fields
    }

    private fun buildRepresentedMap(state: SyncState, events: List<Event>): Map<FieldRef, List<Value>> {
        val result = HashMap<FieldRef, MutableList<Value>>()
        fun add(fieldRef: FieldRef, value: Value) {
            val canonical = normalizedField(state, fieldRef)
            val normalized = normalizedValue(state, fieldRef, value)
            result.getOrPut(canonical) { mutableListOf() }.add(normalized)
        }
        for (event in events) {
            if (event.decoded.operationId !in state.appliedOperationIds) continue
            when (val payload = event.decoded.payload) {
                is CreateCategory -> {
                    add(
                        FieldRef(Field.CATEGORY_NAME, categoryId = payload.categoryId),
                        Value.TextValue(payload.name),
                    )
                    add(
                        FieldRef(Field.CATEGORY_DELETED, categoryId = payload.categoryId),
                        Value.BooleanValue(false),
                    )
                }
                is EditCategory -> {
                    add(
                        FieldRef(Field.CATEGORY_NAME, categoryId = payload.categoryId),
                        Value.TextValue(payload.name),
                    )
                }
                is ImportDecision -> {
                    val fieldRef = payload.field ?: continue
                    val value = payload.choice ?: continue
                    add(fieldRef, value)
                }
                else -> Unit
            }
        }
        return result
    }

    private fun representedMap(
        state: SyncState,
        events: List<Event>,
        cache: RepresentedCache?,
    ): Map<FieldRef, List<Value>> = if (cache != null) {
        cache.getOrPut(events, state) { buildRepresentedMap(state, events) }
    } else {
        buildRepresentedMap(state, events)
    }

    fun represented(
        state: SyncState,
        field: FieldRef,
        value: Value,
        events: List<Event>,
        cache: RepresentedCache? = null,
    ): Boolean {
        val canonical = normalizedField(state, field)
        val normalized = normalizedValue(state, field, value)
        val reg = state.registers[canonical] ?: state.organization.registers[canonical]
        if (reg != null) {
            if (reg.candidates.any { sameLegacyValue(normalized, it.value) }) return true
            if (field.kind !in setOf(Field.POSITION, Field.COMPLETION, Field.CONTINUE)) return false
        }
        val currentCycle = when (field.kind) {
            Field.CONTINUE -> state.editionCycles[canonical.editionId]?.let { CycleRef(it, "continue") }
            Field.POSITION, Field.COMPLETION -> canonical.itemId?.let { state.itemCycles[it] }
            else -> null
        }
        if (currentCycle != null && field.cycle == currentCycle && reg == null) return false
        return representedMap(state, events, cache)[canonical].orEmpty().any { sameLegacyValue(normalized, it) }
    }

    private fun eligibleTitles(
        state: SyncState,
        titles: List<IncorporationLocalTitle>,
        barriers: HistoryBarrierIndex,
        omitProgress: (Long) -> Boolean,
    ): List<IncorporationLocalTitle> = buildList(titles.size) {
        val childParents = if (stack == Stack.ANIME) {
            titles.mapNotNullTo(HashSet()) { it.parent }
        } else {
            emptySet()
        }
        for (title in titles) {
            val edition = key(title)
            if (!valid(edition, title.name)) continue
            if (omitProgress(title.source)) {
                val hasOrganization = title.favorite ||
                    title.categories.isNotEmpty() ||
                    (
                        stack == Stack.ANIME &&
                            (title.parent != null || title.seasonNumber != null || title.id in childParents)
                        ) ||
                    edition.id in state.editions
                if (!hasOrganization) continue
                add(title.copy(items = emptyList()))
                continue
            }
            val filteredItems = buildList(title.items.size) {
                for (child in title.items) {
                    if (!validItem(edition.id, child)) continue
                    val itemId = ItemKey(edition.id, child.url).id
                    add(if (barriers.isSuppressed(edition.id, itemId)) child.copy(history = null) else child)
                }
            }
            add(title.copy(items = filteredItems))
        }
    }

    private data class CategoryResolution(
        val identities: Map<Long, String>,
        val activeCategories: List<IncorporationLocalCategory>,
        val retiredRemoteToRetained: Map<Long, Long>,
        val retiredByRetained: Map<Long, Long>,
        val remoteOnlyCategoryIds: Set<String>,
    )

    private fun resolveCategoryIdentities(
        snapshot: SyncState,
        local: IncorporationStore,
        cats: List<IncorporationLocalCategory>,
        bindings: Map<String, Long?>,
        retainedCategoryByLocal: Map<Long, String>,
        sharedCategories: Set<String>,
    ): CategoryResolution {
        val catsById = cats.associateBy { it.id }
        val bindingsByLocal = HashMap<Long, String>()
        for ((stableId, localId) in bindings) {
            if (localId != null) bindingsByLocal[localId] = stableId
        }
        val eligibleRemoteByNormName = HashMap<String, MutableList<Pair<String, Long?>>>()
        for (stableId in sharedCategories) {
            if (snapshot.organization.categoryDeleted(stableId)) continue
            if (stableId in snapshot.organization.pendingCategoryIds) continue
            val reg = snapshot.organization.registers[FieldRef(Field.CATEGORY_NAME, categoryId = stableId)] ?: continue
            if (reg.conflictId != null || reg.candidates.size != 1) continue
            val remoteName = (reg.value as? Value.TextValue)?.value ?: continue
            val normName = normalizeCategoryName(remoteName)
            if (normName.isEmpty()) continue
            val boundLocalId = bindings[stableId]
            if (boundLocalId != null) {
                if (boundLocalId in retainedCategoryByLocal) continue
                if (local.incorporated("category:$stableId", boundLocalId, "category")) continue
            }
            eligibleRemoteByNormName.getOrPut(normName) { mutableListOf() }.add(stableId to boundLocalId)
        }
        val unboundLocalByNormName = HashMap<String, MutableList<IncorporationLocalCategory>>()
        for (cat in cats) {
            if (cat.id in bindingsByLocal || cat.id in retainedCategoryByLocal) continue
            val normName = normalizeCategoryName(cat.name)
            if (normName.isEmpty()) continue
            unboundLocalByNormName.getOrPut(normName) { mutableListOf() }.add(cat)
        }
        val matchedUnboundToStable = HashMap<Long, String>()
        val retiredRemoteToRetained = HashMap<Long, Long>()
        val retiredByRetained = HashMap<Long, Long>()
        val matchedStableIds = HashSet<String>()
        for ((normName, localGroup) in unboundLocalByNormName) {
            if (localGroup.size != 1) continue
            val remoteGroup = eligibleRemoteByNormName[normName] ?: continue
            if (remoteGroup.size != 1) continue
            val localCat = localGroup.single()
            val (remoteStableId, boundLocalId) = remoteGroup.single()
            matchedUnboundToStable[localCat.id] = remoteStableId
            matchedStableIds += remoteStableId
            if (boundLocalId != null && boundLocalId != localCat.id && boundLocalId in catsById) {
                retiredRemoteToRetained[boundLocalId] = localCat.id
                retiredByRetained[localCat.id] = boundLocalId
            }
        }
        val identities = cats.associate { category ->
            val id = bindingsByLocal[category.id]
                ?: retainedCategoryByLocal[category.id]
                ?: matchedUnboundToStable[category.id]
                ?: identityHash("category", scope.collectionId, scope.deviceId, category.id.toString())
            category.id to id
        }
        val activeCategories = cats.filter { it.id !in retiredRemoteToRetained }
        val activeIdentities = activeCategories.associate { it.id to identities.getValue(it.id) }
        require(activeIdentities.values.distinct().size == activeIdentities.size) { "Category identities collide" }
        require(retiredRemoteToRetained.all { (retired, retained) -> identities[retired] == identities[retained] }) {
            "Category identities collide"
        }
        val remoteOnlyCategoryIds = bindings.entries.mapNotNullTo(HashSet()) { (stableId, localId) ->
            stableId.takeIf {
                localId != null &&
                    stableId !in matchedStableIds &&
                    localId !in retainedCategoryByLocal &&
                    !local.incorporated("category:$stableId", localId, "category")
            }
        }
        return CategoryResolution(
            identities,
            activeCategories,
            retiredRemoteToRetained,
            retiredByRetained,
            remoteOnlyCategoryIds,
        )
    }

    fun preview(store: SyncStore, local: IncorporationStore, isCurrent: () -> Boolean): LocalIncorporationPreview {
        local.assertScopeOwnership()
        require(!local.hasPendingBackupImport()) { "Finish or resolve the pending backup import first" }
        check(isCurrent()) { "Incorporation context expired" }
        val snapshot = engine.state(store)
        val stateIndex = IncorporationStateIndex(snapshot)
        val barriers = HistoryBarrierIndex(snapshot)
        val omitCache = HashMap<Long, Boolean>()
        val omitProgress: (Long) -> Boolean = { sourceId ->
            omitCache.getOrPut(sourceId) { omitProgressForSource(sourceId) }
        }
        val events by lazy { store.events() }
        val all = local.titles()
        val titles = eligibleTitles(snapshot, all, barriers, omitProgress)
        val titlesByLocalId = titles.associateBy { it.id }
        val localById = titles.associateBy { key(it).id }
        val cats = local.categories()
        val catsById = cats.associateBy { it.id }
        val sharedEditions = snapshot.editions.mapValues { it.value.first().value }
        val editionBindings = store.bindings().asSequence()
            .filter { it.kind == "edition" }
            .associate { it.stableId to it.localId }
        val bindings = store.categoryBindings()
        val sharedCategories = snapshot.organization.registers.filterKeys { it.kind == Field.CATEGORY_NAME }
            .keys.mapNotNull { it.categoryId }.toHashSet()

        val pendingPlans = local.jobs()
            .filter { it.status != LocalIncorporationStatus.COMPLETE.name }
            .map { Json.decodeFromString<IncorporationPlan>(it.plan) }
        val pendingById = pendingPlans.flatMap { it.snapshots }.map { frozen ->
            if (omitProgress(frozen.title.source)) {
                frozen.copy(title = frozen.title.copy(items = emptyList()))
            } else {
                frozen
            }
        }.groupBy { key(it.title).id }

        val scoped = local.scopedEditionIds()
        val scopedSharedKeys = if (scoped != null) {
            val scopedCanonical = scoped.mapTo(HashSet()) { snapshot.editionAliases[it] ?: it }
            sharedEditions.keys.filter { id ->
                id in scoped || (snapshot.editionAliases[id] ?: id) in scopedCanonical
            }
        } else {
            sharedEditions.keys
        }
        val allIds = (localById.keys + scopedSharedKeys + pendingById.keys).sorted()

        val editionNames = HashMap<String, String>(localById.size + sharedEditions.size + pendingById.size)
        val itemNames = HashMap<String, String>()
        for ((id, title) in localById) {
            editionNames[id] = title.name
            for (item in title.items) {
                itemNames[ItemKey(id, item.url).id] = item.name
            }
        }
        for ((id, decl) in sharedEditions) {
            editionNames.putIfAbsent(id, decl.name)
        }
        if (scoped != null) {
            val allIdSet = allIds.toHashSet()
            val allCanonical = allIds.mapTo(HashSet()) { snapshot.editionAliases[it] ?: it }
            for ((edId, decls) in stateIndex.itemsByEdition) {
                if (edId in allIdSet || (snapshot.editionAliases[edId] ?: edId) in allCanonical) {
                    for (decl in decls) {
                        itemNames.putIfAbsent(decl.key.id, decl.name)
                        snapshot.itemAliases[decl.key.id]?.let { itemNames.putIfAbsent(it, decl.name) }
                    }
                }
            }
        } else {
            for (decls in stateIndex.itemsByEdition.values) {
                for (decl in decls) {
                    itemNames.putIfAbsent(decl.key.id, decl.name)
                    snapshot.itemAliases[decl.key.id]?.let { itemNames.putIfAbsent(it, decl.name) }
                }
            }
        }
        for ((id, frozenList) in pendingById) {
            for (frozen in frozenList) {
                editionNames.putIfAbsent(id, frozen.title.name)
                for (item in frozen.title.items) {
                    itemNames.putIfAbsent(ItemKey(id, item.url).id, item.name)
                }
            }
        }
        val categoryNames = HashMap<String, String>(cats.size + stateIndex.categoryNamesByName.size)
        for ((name, ids) in stateIndex.categoryNamesByName) {
            for (catId in ids) {
                categoryNames[catId] = name
            }
        }

        val pendingCategories = pendingPlans.flatMap { it.categorySnapshots }
        val retainedCategoryByLocal = pendingCategories.associate { it.localId to it.stableId }
        val categoryResolution = resolveCategoryIdentities(
            snapshot,
            local,
            cats,
            bindings,
            retainedCategoryByLocal,
            sharedCategories,
        )
        val identities = categoryResolution.identities
        val activeCats = categoryResolution.activeCategories
        for (category in activeCats) {
            categoryNames.putIfAbsent(identities.getValue(category.id), category.name)
        }

        val discrepancies = mutableListOf<SyncDiscrepancy>()
        val personal = SparsePersonalState(snapshot)
        val representedCache = RepresentedCache()
        val entries = allIds.map { id ->
            check(isCurrent()) { "Incorporation context expired" }
            val title = localById[id]
            val declaration = sharedEditions[id]
            val retainedTitles = pendingById[id].orEmpty()
            val editionKey = declaration?.key ?: title?.let(::key) ?: key(retainedTitles.first().title)
            val sharedItems = stateIndex.itemsByEdition[id].orEmpty()
            val details = mutableListOf<String>()
            val skipFalse = if (title != null && editionBindings[id] != title.id) {
                categoryResolution.remoteOnlyCategoryIds
            } else {
                emptySet()
            }
            val rawCurrentFields = if (title != null) rawFields(title, identities, skipFalse) else emptyList()
            val boundConverged = title != null &&
                title.fieldMask == null &&
                retainedTitles.isEmpty() &&
                editionBindings[id] == title.id &&
                local.incorporated(id, title.id)
            val currentFields = if (title != null) {
                personal.select(rawCurrentFields, title.fieldMask).filterNot { (field, _) ->
                    boundConverged &&
                        field.kind == Field.CONTINUE &&
                        normalizedField(snapshot, field) in snapshot.registers
                }
            } else {
                emptyList()
            }
            val currentValuesByField = rawCurrentFields.groupBy({ it.first }, { it.second })

            if (title != null) {
                details += "Local favorite=${title.favorite}"
                details += "Local categories=${title.categories.mapNotNull { catsById[it]?.name }.sorted()}"
                if (stack == Stack.ANIME && (title.parent != null || title.seasonNumber != null)) {
                    val parent = title.parent?.let { titlesByLocalId[it] }
                    val field = FieldRef(Field.SEASON_PARENT, id)
                    val value = Value.SeasonParentValue(parent?.let(::key)?.id, title.seasonNumber)
                    val sharedValues = snapshot.organization.registers[field]?.candidates.orEmpty().map { it.value }
                    if (sharedValues.any { it != value }) {
                        discrepancies += SyncDiscrepancy(
                            SyncDiscrepancySource.LOCAL_CURRENT,
                            title.name,
                            Field.SEASON_PARENT,
                            SyncDisplayValue.fromValue(value, editionNames, itemNames, categoryNames),
                            sharedValues.map { SyncDisplayValue.fromValue(it, editionNames, itemNames, categoryNames) },
                            editionStableId = id,
                        )
                    }
                    val seasonLabel = parent?.let { "${it.name} (${it.url})" } ?: title.parent
                    details += "Local season=$seasonLabel/${title.seasonNumber}"
                }
                for (child in title.items) {
                    details += "${child.name}: completed=${child.completed}; bookmark=${child.bookmark}; " +
                        "position=${child.position}" +
                        (if (child.filler != null) "; filler=${child.filler}" else "") +
                        (child.history?.takeIf { it > 0 }?.let { "; legacy history UTC=$it" } ?: "")
                }
                if (snapshot.editionCycles[id] != null && snapshot.editionCycles[id] != root(id, "").editionCycleId) {
                    details += "Legacy progress belongs to the root cycle; later resets remain effective."
                }
                for ((field, value) in currentFields) {
                    val values = stateIndex.fieldCandidates(normalizedField(snapshot, field))
                    val norm = normalizedValue(snapshot, field, value)
                    if (values.any { !sameLegacyValue(norm, it) }) {
                        discrepancies += SyncDiscrepancy(
                            SyncDiscrepancySource.LOCAL_CURRENT,
                            title.name,
                            field.kind,
                            SyncDisplayValue.fromValue(value, editionNames, itemNames, categoryNames),
                            values.map { SyncDisplayValue.fromValue(it, editionNames, itemNames, categoryNames) },
                            itemName = field.itemId?.let { itemNames[it] },
                            editionStableId = id,
                            itemStableId = field.itemId,
                        )
                    }
                }
            } else {
                for ((field, register) in stateIndex.registersByEdition[id].orEmpty()) {
                    details += "${field.kind}: ${register.candidates.map { it.value }}"
                }
                details += "Eligible history: ${stateIndex.eligibleHistoryCountByEdition[id] ?: 0}"
                for ((field, register) in stateIndex.orgRegistersByEdition[id].orEmpty()) {
                    details += "${field.kind}: ${register.candidates.map { it.value }}"
                }
            }

            for (frozen in retainedTitles) {
                val previous = frozen.title
                details += "Retained favorite=${previous.favorite}"
                for (child in previous.items) {
                    details += "Retained ${child.name}: completed=${child.completed}; bookmark=${child.bookmark}; " +
                        "position=${child.position}; filler=${child.filler}; history UTC=${child.history}"
                }
                val retainedFields = fields(
                    snapshot,
                    previous,
                    frozen.categories,
                    frozen.skipFalseCategoryIds,
                    personal,
                )
                for ((field, value) in retainedFields) {
                    val current = currentValuesByField[field].orEmpty()
                    val sharedValues = stateIndex.fieldCandidates(normalizedField(snapshot, field))
                    if ((current + sharedValues).any { !sameLegacyValue(value, it) }) {
                        discrepancies += SyncDiscrepancy(
                            SyncDiscrepancySource.RETAINED_PENDING,
                            previous.name,
                            field.kind,
                            SyncDisplayValue.fromValue(value, editionNames, itemNames, categoryNames),
                            (current + sharedValues).map {
                                SyncDisplayValue.fromValue(it, editionNames, itemNames, categoryNames)
                            },
                            itemName = field.itemId?.let { itemNames[it] },
                            editionStableId = id,
                            itemStableId = field.itemId,
                        )
                    }
                }
            }

            val itemMap = LinkedHashMap<String, IncorporationItem>()
            title?.items?.forEach { item ->
                val itemId = ItemKey(id, item.url).id
                itemMap.putIfAbsent(itemId, IncorporationItem(itemId, item.name, item.url))
            }
            sharedItems.forEach { decl ->
                itemMap.putIfAbsent(decl.key.id, IncorporationItem(decl.key.id, decl.name, decl.key.url))
            }

            IncorporationEntry(
                id,
                title?.name ?: declaration?.name ?: retainedTitles.first().title.name,
                editionKey.sourceId,
                editionKey.url,
                title?.id,
                title != null && declaration != null,
                itemMap.values.toList(),
                details,
                title != null &&
                    local.incorporated(id, title.id) &&
                    if (title.fieldMask != null) {
                        currentFields.isEmpty()
                    } else {
                        currentFields.all { (f, v) -> represented(snapshot, f, v, events, representedCache) }
                    },
            )
        }

        val exclusions =
            all.filter { it.source != 0L && !valid(key(it), it.name) }.map { "Invalid title: ${it.name}" } +
                all.flatMap { title ->
                    val edition = key(title)
                    if (title.source == 0L || !valid(edition, title.name) || omitProgress(title.source)) {
                        emptyList()
                    } else {
                        title.items.filter { !validItem(edition.id, it) }
                            .map { "Invalid child in ${title.name}: ${it.name}" }
                    }
                }

        for (category in activeCats) {
            val id = identities.getValue(category.id)
            listOf(
                FieldRef(Field.CATEGORY_NAME, categoryId = id) to Value.TextValue(category.name),
                FieldRef(Field.CATEGORY_DELETED, categoryId = id) to Value.BooleanValue(false),
            ).forEach { (field, value) ->
                val sharedValues = snapshot.organization.registers[field]?.candidates.orEmpty().map { it.value }
                if (sharedValues.any { it != value }) {
                    discrepancies += SyncDiscrepancy(
                        SyncDiscrepancySource.LOCAL_CURRENT,
                        category.name,
                        field.kind,
                        SyncDisplayValue.fromValue(value, editionNames, itemNames, categoryNames),
                        sharedValues.map { SyncDisplayValue.fromValue(it, editionNames, itemNames, categoryNames) },
                        categoryStableId = id,
                    )
                }
            }
        }

        val proposals = activeCats.flatMap { category ->
            val targetId = identities[category.id]
            stateIndex.categoryNamesByName[category.name].orEmpty()
                .filter { it != targetId }
                .map { IncorporationCategoryProposal(category.name, category.name) }
        }

        for (retainedSeason in pendingPlans.flatMap { it.seasons }.distinct()) {
            val shared = snapshot.organization.registers[FieldRef(Field.SEASON_PARENT, retainedSeason.editionId)]
                ?.candidates.orEmpty().map { it.value }
            discrepancies += SyncDiscrepancy(
                SyncDiscrepancySource.RETAINED_PENDING,
                editionNames[retainedSeason.editionId] ?: retainedSeason.editionId,
                Field.SEASON_PARENT,
                SyncDisplayValue.fromValue(
                    Value.SeasonParentValue(retainedSeason.parentId, retainedSeason.number),
                    editionNames,
                    itemNames,
                    categoryNames,
                ),
                shared.map { SyncDisplayValue.fromValue(it, editionNames, itemNames, categoryNames) },
                editionStableId = retainedSeason.editionId,
            )
        }
        for (retainedOrder in pendingPlans.flatMap { it.categoryOrders }.distinct()) {
            val shared = snapshot.organization.registers[FieldRef(Field.CATEGORY_ORDER)]
                ?.candidates.orEmpty().map { it.value }
            discrepancies += SyncDiscrepancy(
                SyncDiscrepancySource.RETAINED_PENDING,
                "Categories",
                Field.CATEGORY_ORDER,
                SyncDisplayValue.fromValue(Value.IdsValue(retainedOrder), editionNames, itemNames, categoryNames),
                shared.map { SyncDisplayValue.fromValue(it, editionNames, itemNames, categoryNames) },
            )
        }
        for (retainedOrder in pendingPlans.flatMap { it.seasonOrders }.distinct()) {
            val shared = snapshot.organization.registers[FieldRef(Field.SEASON_ORDER, retainedOrder.parentId)]
                ?.candidates.orEmpty().map { it.value }
            discrepancies += SyncDiscrepancy(
                SyncDiscrepancySource.RETAINED_PENDING,
                editionNames[retainedOrder.parentId] ?: retainedOrder.parentId,
                Field.SEASON_ORDER,
                SyncDisplayValue.fromValue(
                    Value.IdsValue(retainedOrder.editions),
                    editionNames,
                    itemNames,
                    categoryNames,
                ),
                shared.map { SyncDisplayValue.fromValue(it, editionNames, itemNames, categoryNames) },
                editionStableId = retainedOrder.parentId,
            )
        }

        if (local.includeCategoryOrder()) {
            val categoryOrder = activeCats.sortedWith(compareBy({ it.order }, { it.id }))
                .map { identities.getValue(it.id) }
            val sharedOrder = snapshot.organization.registers[FieldRef(Field.CATEGORY_ORDER)]
                ?.candidates.orEmpty().map { it.value }
            if (sharedOrder.any { it != Value.IdsValue(categoryOrder) }) {
                discrepancies += SyncDiscrepancy(
                    SyncDiscrepancySource.LOCAL_CURRENT,
                    "Categories",
                    Field.CATEGORY_ORDER,
                    SyncDisplayValue.fromValue(Value.IdsValue(categoryOrder), editionNames, itemNames, categoryNames),
                    sharedOrder.map { SyncDisplayValue.fromValue(it, editionNames, itemNames, categoryNames) },
                )
            }
        }

        check(isCurrent()) { "Incorporation context expired" }
        var totalRawItems = 0
        var eligibleRawItems = 0
        for (t in all) {
            if (!omitProgress(t.source)) totalRawItems += t.items.size
        }
        for (t in titles) {
            eligibleRawItems += t.items.size
        }
        val invalidParentItems = all.sumOf { t ->
            if (!omitProgress(t.source) && !valid(key(t), t.name)) t.items.size else 0
        }
        val skippedOmittedTitles = all.count { t ->
            valid(key(t), t.name) && omitProgress(t.source) && titlesByLocalId[t.id] == null
        }
        val excludedCount = (all.size - skippedOmittedTitles - titles.size) +
            (totalRawItems - invalidParentItems - eligibleRawItems)

        val currentCategories = activeCats.map {
            IncorporationCategory(identities.getValue(it.id), it.id, it.name, it.order)
        }
        val pendingCategoryList = pendingCategories.map {
            IncorporationCategory(it.stableId, it.localId, it.name, it.order)
        }
        val orderList = (snapshot.organization.registers[FieldRef(Field.CATEGORY_ORDER)]?.value as? Value.IdsValue)?.ids
            .orEmpty()
        val orderIndex = orderList.withIndex().associate { it.value to it.index.toLong() }
        val sortProjections = local.categorySortProjections()
        val localCategoryById = cats.associateBy { it.id }
        val sharedCategoryList = sharedCategories.mapNotNull { id ->
            val name =
                (
                    snapshot.organization.registers[
                        FieldRef(
                            Field.CATEGORY_NAME,
                            categoryId = id,
                        ),
                    ]?.value as? Value.TextValue
                    )
                    ?.value ?: return@mapNotNull null
            val localId = bindings[id]
            val projectedOrder = orderIndex[id] ?: localId?.let(localCategoryById::get)?.let { localCat ->
                val projected = sortProjections[categorySortProjectionKey(localCat.id)]
                val generation = local.generation("category", localCat.id)
                if (projected != null &&
                    generation != null &&
                    projected == categorySortProjectionValue(generation, localCat.order)
                ) {
                    localCat.order
                } else {
                    null
                }
            } ?: 0L
            IncorporationCategory(id, localId, name, projectedOrder)
        }
        val canRestoreAutomatically = all.none { it.source != 0L } &&
            pendingPlans.isEmpty() &&
            discrepancies.isEmpty() &&
            currentCategories.all { category ->
                category in sharedCategoryList && !snapshot.organization.categoryDeleted(category.stableId)
            }

        val omittedSources = all.filter { omitProgress(it.source) }.map { it.source }.distinct().sorted()
        val previewFingerprint = when {
            scoped == null && omittedSources.isEmpty() -> identityHash(
                fingerprint(store, local),
                identities.toSortedMap().toString(),
                pendingPlans.toString(),
            )
            scoped == null -> identityHash(
                fingerprint(store, local),
                identities.toSortedMap().toString(),
                pendingPlans.toString(),
                "omitted:$omittedSources",
            )
            omittedSources.isEmpty() -> identityHash(
                fingerprint(store, local),
                identities.toSortedMap().toString(),
                pendingPlans.toString(),
                scoped.sorted().toString(),
            )
            else -> identityHash(
                fingerprint(store, local),
                identities.toSortedMap().toString(),
                pendingPlans.toString(),
                scoped.sorted().toString(),
                "omitted:$omittedSources",
            )
        }

        return LocalIncorporationPreview(
            scope,
            stack,
            previewFingerprint,
            entries,
            discrepancies,
            proposals,
            excludedCount,
            identities,
            exclusions,
            (currentCategories + pendingCategoryList + sharedCategoryList).distinct(),
            canRestoreAutomatically = canRestoreAutomatically,
        )
    }

    fun buildStartPlan(
        store: SyncStore,
        local: IncorporationStore,
        preview: LocalIncorporationPreview,
        verifiedPreview: Boolean = false,
        isCurrent: () -> Boolean,
    ): Pair<IncorporationPlan, List<IncorporationStoredJob>> {
        if (!verifiedPreview) {
            val current = preview(store, local, isCurrent)
            require(current == preview) { "Local incorporation preview changed; review again" }
        }
        val snapshot = engine.state(store)
        val barriers = HistoryBarrierIndex(snapshot)
        val omitCache = HashMap<Long, Boolean>()
        val omitProgress: (Long) -> Boolean = { sourceId ->
            omitCache.getOrPut(sourceId) { omitProgressForSource(sourceId) }
        }
        val events by lazy { store.events() }
        val titles = eligibleTitles(snapshot, local.titles(), barriers, omitProgress)
        val titlesByLocalId = titles.associateBy { it.id }
        val localById = titles.associateBy { key(it).id }
        val previousJobs = local.jobs().filter { it.status != LocalIncorporationStatus.COMPLETE.name }
        val previousPlans = previousJobs.map { Json.decodeFromString<IncorporationPlan>(it.plan) }
        val editionBindings = store.bindings().asSequence()
            .filter { it.kind == "edition" }
            .associate { it.stableId to it.localId }
        val categories = local.categories()
        val categoryBindings = store.categoryBindings()
        val retainedCategoryByLocal = previousPlans.flatMap { it.categorySnapshots }
            .associate { it.localId to it.stableId }
        val sharedCategories = snapshot.organization.registers.filterKeys { it.kind == Field.CATEGORY_NAME }
            .keys.mapNotNull { it.categoryId }.toHashSet()
        val categoryResolution = resolveCategoryIdentities(
            snapshot,
            local,
            categories,
            categoryBindings,
            retainedCategoryByLocal,
            sharedCategories,
        )
        val activeCategories = categoryResolution.activeCategories

        val snapshots = (
            previousPlans.flatMap { it.snapshots }.map { frozen ->
                if (omitProgress(frozen.title.source)) {
                    frozen.copy(title = frozen.title.copy(items = emptyList()))
                } else {
                    frozen
                }
            } +
                titles.map { title ->
                    val id = key(title).id
                    val skipFalse = if (editionBindings[id] == title.id) {
                        emptySet()
                    } else {
                        categoryResolution.remoteOnlyCategoryIds
                    }
                    IncorporationFrozenTitle(title, preview.categoryIdentities, skipFalse)
                }
            ).distinct()
        val representedCache = RepresentedCache()
        val representedPresence = activeCategories.filter { category ->
            val id = preview.categoryIdentities.getValue(category.id)
            categoryBindings[id] == category.id &&
                category.id !in categoryResolution.retiredByRetained &&
                represented(
                    snapshot,
                    FieldRef(Field.CATEGORY_DELETED, categoryId = id),
                    Value.BooleanValue(false),
                    events,
                    representedCache,
                )
        }.mapTo(mutableSetOf(), IncorporationLocalCategory::id)
        val newCategorySnapshots = activeCategories.filterNot { category ->
            val name = FieldRef(Field.CATEGORY_NAME, categoryId = preview.categoryIdentities.getValue(category.id))
            category.id in representedPresence &&
                represented(snapshot, name, Value.TextValue(category.name), events, representedCache)
        }.map { category ->
            IncorporationFrozenCategory(
                category.id,
                requireNotNull(local.generation("category", category.id)),
                preview.categoryIdentities.getValue(category.id),
                category.name,
                category.order,
                retiredLocalId = categoryResolution.retiredByRetained[category.id],
            )
        }
        val categorySnapshots = (previousPlans.flatMap { it.categorySnapshots } + newCategorySnapshots)
            .distinct()
            .filter { category ->
                category.retiredLocalId != null ||
                    !local.incorporated("category:${category.stableId}", category.localId, "category") ||
                    local.generation("category", category.localId) != category.generation ||
                    !represented(
                        snapshot,
                        FieldRef(Field.CATEGORY_NAME, categoryId = category.stableId),
                        Value.TextValue(category.name),
                        events,
                        representedCache,
                    ) ||
                    !represented(
                        snapshot,
                        FieldRef(Field.CATEGORY_DELETED, categoryId = category.stableId),
                        Value.BooleanValue(false),
                        events,
                        representedCache,
                    )
            }
        val order = activeCategories.sortedWith(compareBy({ it.order }, { it.id }))
            .map { preview.categoryIdentities.getValue(it.id) }
        val orderField = FieldRef(Field.CATEGORY_ORDER)
        val sharedOrder = snapshot.organization.registers[orderField]
        val projectedRanks = (sharedOrder?.value as? Value.IdsValue)?.ids.orEmpty()
            .map { snapshot.organization.aliases[it] ?: it }.distinct()
            .withIndex().associate { (index, id) -> id to index.toLong() }
        val sortProjections = local.categorySortProjections()
        val projectedOrder = activeCategories.all { category ->
            val id = preview.categoryIdentities.getValue(category.id)
            val canonicalId = snapshot.organization.aliases[id] ?: id
            val projected = sortProjections[categorySortProjectionKey(category.id)]
            val matches = if (projected == null) {
                val rank = projectedRanks[canonicalId] ?: 0L.takeIf { sharedOrder == null }
                category.order == rank
            } else {
                val generation = requireNotNull(local.generation("category", category.id))
                projected == categorySortProjectionValue(generation, category.order)
            }
            category.id in representedPresence && matches
        }
        val includeOrder = local.includeCategoryOrder() &&
            !projectedOrder &&
            !represented(snapshot, orderField, Value.IdsValue(order), events, representedCache)
        val categoryOrders = (
            previousPlans.flatMap { it.categoryOrders } +
                if (includeOrder) listOf(order) else emptyList()
            )
            .filter { it.isNotEmpty() }
            .distinct()
            .filter {
                !local.incorporated("category-order:${identityHash(it.toString())}", -1, "work") ||
                    !represented(snapshot, orderField, Value.IdsValue(it), events, representedCache)
            }

        val observedSeasons = if (stack == Stack.ANIME) {
            titles.filter {
                !it.seasonProjectionSuppressed && (it.parent != null || it.seasonNumber != null)
            }.map { title ->
                val parent = title.parent?.let { parentId ->
                    titlesByLocalId[parentId] ?: local.title(parentId)?.takeIf { p -> valid(key(p), p.name) }
                }
                IncorporationSeason(
                    key(title).id,
                    parent?.let(::key)?.id,
                    title.seasonNumber,
                    title.seasonOrder,
                )
            }
        } else {
            emptyList()
        }
        val seasons = (previousPlans.flatMap { it.seasons } + observedSeasons).distinct().filter {
            val localId = localById[it.editionId]?.id ?: store.binding("edition", it.editionId)?.localId
            localId == null || !local.incorporated("season:${identityHash(it.toString())}", localId)
        }
        val currentSeasonOrders = observedSeasons.mapNotNull { it.parentId }.distinct().map { parent ->
            val children = observedSeasons.filter { it.parentId == parent }
                .sortedWith(compareBy({ it.order }, { it.editionId })).map { it.editionId }.distinct()
            IncorporationSeasonOrder(parent, children)
        }
        val seasonOrders = (previousPlans.flatMap { it.seasonOrders } + currentSeasonOrders).distinct().filter {
            !local.incorporated("season-order:${identityHash(it.toString())}", -1, "work") ||
                !represented(
                    snapshot,
                    FieldRef(Field.SEASON_ORDER, it.parentId),
                    Value.IdsValue(it.editions),
                    events,
                    representedCache,
                )
        }
        val representedHistory = snapshot.history.eligibleActivities.values.mapTo(HashSet()) {
            (snapshot.itemAliases[it.item.id] ?: it.item.id) to it.occurredAtUtcMs
        }
        val editionUnits = preview.entries.filter { entry ->
            val title = localById[entry.stableId]
            !entry.incorporated ||
                (
                    title != null &&
                        title.items.any { child ->
                            val ts = child.history?.takeIf { it > 0 } ?: return@any false
                            val canonicalItem = snapshot.itemAliases[ItemKey(entry.stableId, child.url).id]
                                ?: ItemKey(entry.stableId, child.url).id
                            (canonicalItem to ts) !in representedHistory
                        }
                    )
        }.map { IncorporationUnit("edition", it.stableId) }
        val units = categorySnapshots.map { IncorporationUnit("category", it.stableId) }.distinct() +
            categoryOrders.indices.map { IncorporationUnit("category-order", it.toString()) } +
            editionUnits +
            seasons.indices.map { IncorporationUnit("season", it.toString()) } +
            seasonOrders.indices.map { IncorporationUnit("season-order", it.toString()) }

        val personal = SparsePersonalState(snapshot)
        val sparseSnapshots = snapshots.map { frozen ->
            val editionId = key(frozen.title).id
            val required = personalItemReferences(
                fields(snapshot, frozen.title, frozen.categories, frozen.skipFalseCategoryIds, personal),
            ) + frozen.title.items.filter { (it.history ?: 0L) > 0L }.map { ItemKey(editionId, it.url).id }
            val trimmed = frozen.title.items.filter { child -> ItemKey(editionId, child.url).id in required }
            if (trimmed.size == frozen.title.items.size) {
                frozen
            } else {
                frozen.copy(title = frozen.title.copy(items = trimmed))
            }
        }
        val plan = IncorporationPlan(
            preview.entries.map { it.stableId },
            preview.categoryIdentities,
            units,
            seasons,
            categoryOrders,
            sparseSnapshots,
            categorySnapshots,
            seasonOrders,
            automaticRestore = preview.canRestoreAutomatically,
            sparseItems = true,
        )
        validatePlan(store, plan, snapshot)
        return plan to previousJobs
    }

    fun validatePlan(store: SyncStore, plan: IncorporationPlan, snapshot: SyncState) {
        val checkpoint = store.checkpoints()
        val validationStore = object : SyncStore by store {
            override fun checkpoints() = checkpoint
        }
        fun validate(payload: Payload) = requireBackupImportPayload(
            scope,
            stack,
            validationStore,
            payload,
            aniyomi.domain.sync.causal.BackupImportConstraint.LOCAL_ORGANIZATION,
        )
        val seenEditions = HashSet<String>()
        for (frozen in plan.snapshots) {
            val title = frozen.title
            val edition = key(title)
            if (seenEditions.add(edition.id)) {
                validate(DeclareEdition(edition, title.name, title.sourceName))
            }
            for (child in title.items) {
                val childKey = ItemKey(edition.id, child.url)
                validate(DeclareItem(childKey, child.name))
                val position = if (stack == Stack.MANGA) {
                    Position.Pages(child.position)
                } else {
                    Position.Milliseconds(child.position)
                }
                validate(
                    ImportDecision(
                        importSource(scope, stack),
                        identityHash("local-incorporation-decision", "validate:${childKey.id}:position"),
                        emptySet(),
                        FieldRef(Field.POSITION, edition.id, childKey.id, cycle = root(edition.id, childKey.id)),
                        Value.PositionValue(
                            position,
                            ProgressCycles.importBranch(importSource(scope, stack), "preflight"),
                        ),
                    ),
                )
            }
        }
        for (cat in plan.categorySnapshots) {
            validate(
                ImportDecision(
                    importSource(scope, stack),
                    identityHash("local-incorporation-decision", "validate:${cat.stableId}:name"),
                    emptySet(),
                    FieldRef(Field.CATEGORY_NAME, categoryId = cat.stableId),
                    Value.TextValue(cat.name),
                ),
            )
        }
        for (order in plan.categoryOrders) {
            validate(
                ImportDecision(
                    importSource(scope, stack),
                    identityHash("local-incorporation-decision", "validate:category-order:${order.size}"),
                    emptySet(),
                    FieldRef(Field.CATEGORY_ORDER),
                    Value.IdsValue(order),
                ),
            )
        }
        for (season in plan.seasons) {
            validate(
                ImportDecision(
                    importSource(scope, stack),
                    identityHash("local-incorporation-decision", "validate:${season.editionId}:season"),
                    emptySet(),
                    FieldRef(Field.SEASON_PARENT, season.editionId),
                    Value.SeasonParentValue(season.parentId, season.number),
                ),
            )
        }
        requireBackupSeasonGraph(
            snapshot,
            plan.seasons.map {
                BackupImportSeasonObservation(
                    it.editionId,
                    Value.SeasonParentValue(it.parentId, it.number),
                    BackupImportConstraint.LOCAL_ORGANIZATION,
                )
            },
        )
        for (order in plan.seasonOrders) {
            validate(
                ImportDecision(
                    importSource(scope, stack),
                    identityHash("local-incorporation-decision", "validate:season-order:${order.parentId}"),
                    emptySet(),
                    FieldRef(Field.SEASON_ORDER, order.parentId),
                    Value.IdsValue(order.editions),
                ),
            )
        }
        snapshot.hashCode()
    }

    companion object {
        fun importSource(scope: SyncScope, stack: Stack): String = identityHash(
            "local-incorporation-source",
            scope.collectionId,
            stack.name,
            scope.deviceId,
        )
    }
}
