package aniyomi.data.sync.causal

import aniyomi.domain.sync.causal.AliasEdition
import aniyomi.domain.sync.causal.AliasItem
import aniyomi.domain.sync.causal.ClearHistory
import aniyomi.domain.sync.causal.ConflictedMembershipSummary
import aniyomi.domain.sync.causal.ConflictedSeasonSummary
import aniyomi.domain.sync.causal.ConflictedTitleSummary
import aniyomi.domain.sync.causal.Field
import aniyomi.domain.sync.causal.FieldRef
import aniyomi.domain.sync.causal.ImportDecision
import aniyomi.domain.sync.causal.ItemKey
import aniyomi.domain.sync.causal.PersistencePoint
import aniyomi.domain.sync.causal.RecordActivity
import aniyomi.domain.sync.causal.RedactedActivity
import aniyomi.domain.sync.causal.Stack
import aniyomi.domain.sync.causal.StackConflictSummary
import aniyomi.domain.sync.causal.SyncState
import aniyomi.domain.sync.causal.Value

internal class LocalProjectionMaterializer(
    private val stack: Stack,
    private val failpoint: (PersistencePoint) -> Unit,
    private val reduce: (List<Event>, Set<String>) -> SyncState,
    private val cancelledIds: (SyncStore) -> Set<String>,
    private val redact: (SyncStore, SyncState?, List<Event>) -> Unit,
) {
    internal data class ValidatedBindings(
        val bindings: List<Binding>,
        val itemParentsByLocalId: Map<Long, Long>,
    )

    internal fun validatedBindings(store: SyncStore): ValidatedBindings {
        if (store is BulkSyncStore) {
            val editions = store.validEditionBindings()
            val validEditionMap = HashMap<String, Binding>(editions.size * 2)
            val result = ArrayList<Binding>(editions.size)
            for (candidate in editions) {
                val binding = candidate.binding
                if (binding.localId != null && fingerprint(candidate.localUrl) == binding.fingerprint) {
                    validEditionMap[binding.stableId] = binding
                    result.add(binding)
                }
            }
            val items = store.validItemBindings()
            val itemParents = HashMap<Long, Long>(items.size * 2)
            for (candidate in items) {
                val binding = candidate.binding
                val localId = binding.localId ?: continue
                val parent = binding.parentId?.let(validEditionMap::get) ?: continue
                if (candidate.localParentId == parent.localId &&
                    fingerprint(candidate.localUrl) == binding.fingerprint
                ) {
                    result.add(binding)
                    itemParents[localId] = candidate.localParentId
                }
            }
            return ValidatedBindings(result, itemParents)
        }
        val validEditions = HashMap<String, Boolean>()
        val list = store.bindings().filter { valid(store, it, validEditions) }
        return ValidatedBindings(list, emptyMap())
    }

    fun validBindings(store: SyncStore): List<Binding> = validatedBindings(store).bindings

    internal fun validItemBindingsByIds(store: SyncStore, stableIds: Collection<String>): List<Binding> {
        if (stableIds.isEmpty()) return emptyList()
        if (store is BulkSyncStore) {
            val itemCandidates = store.validItemBindingsByIds(stableIds)
            if (itemCandidates.isEmpty()) return emptyList()
            val parentEditionIds = itemCandidates.mapNotNullTo(LinkedHashSet()) { it.binding.parentId }
            if (parentEditionIds.isEmpty()) return emptyList()
            val editionCandidates = store.validEditionBindingsByIds(parentEditionIds)
            val validEditionMap = HashMap<String, Binding>(editionCandidates.size * 2)
            for (candidate in editionCandidates) {
                val binding = candidate.binding
                if (binding.localId != null && fingerprint(candidate.localUrl) == binding.fingerprint) {
                    validEditionMap[binding.stableId] = binding
                }
            }
            val result = ArrayList<Binding>(itemCandidates.size)
            for (candidate in itemCandidates) {
                val binding = candidate.binding
                if (binding.localId == null) continue
                val parent = binding.parentId?.let(validEditionMap::get) ?: continue
                if (candidate.localParentId == parent.localId &&
                    fingerprint(candidate.localUrl) == binding.fingerprint
                ) {
                    result.add(binding)
                }
            }
            return result
        }
        val validEditions = HashMap<String, Boolean>()
        return stableIds.distinct().mapNotNull { id ->
            store.binding("item", id)?.takeIf { valid(store, it, validEditions) }
        }
    }

    private fun validatedBindingsByCandidates(
        store: BulkSyncStore,
        candidateList: List<Binding>,
    ): ValidatedBindings {
        val candidateEditionIds = LinkedHashSet<String>()
        val candidateItemIds = LinkedHashSet<String>()
        val candidateItemParentIds = LinkedHashSet<String>()
        for (binding in candidateList) {
            when (binding.kind) {
                "edition" -> candidateEditionIds.add(binding.stableId)
                "item" -> {
                    candidateItemIds.add(binding.stableId)
                    binding.parentId?.let(candidateItemParentIds::add)
                }
            }
        }
        val itemCandidates = if (candidateItemIds.isEmpty()) {
            emptyList()
        } else {
            store.validItemBindingsByIds(candidateItemIds)
        }
        val requiredEditionIds = LinkedHashSet<String>(
            candidateEditionIds.size + candidateItemParentIds.size + itemCandidates.size,
        )
        requiredEditionIds.addAll(candidateEditionIds)
        requiredEditionIds.addAll(candidateItemParentIds)
        for (candidate in itemCandidates) {
            candidate.binding.parentId?.let(requiredEditionIds::add)
        }
        val editionCandidates = if (requiredEditionIds.isEmpty()) {
            emptyList()
        } else {
            store.validEditionBindingsByIds(requiredEditionIds)
        }
        val validEditionMap = HashMap<String, Binding>(editionCandidates.size * 2)
        val result = ArrayList<Binding>(candidateEditionIds.size + itemCandidates.size)
        for (candidate in editionCandidates) {
            val binding = candidate.binding
            if (binding.localId != null && fingerprint(candidate.localUrl) == binding.fingerprint) {
                validEditionMap[binding.stableId] = binding
                if (binding.stableId in candidateEditionIds) {
                    result.add(binding)
                }
            }
        }
        val itemParents = HashMap<Long, Long>(itemCandidates.size * 2)
        for (candidate in itemCandidates) {
            val binding = candidate.binding
            val localId = binding.localId ?: continue
            val parent = binding.parentId?.let(validEditionMap::get) ?: continue
            if (candidate.localParentId == parent.localId &&
                fingerprint(candidate.localUrl) == binding.fingerprint
            ) {
                result.add(binding)
                itemParents[localId] = candidate.localParentId
            }
        }
        return ValidatedBindings(result, itemParents)
    }

    fun boundEditionIds(store: SyncStore, snapshot: SyncState): Set<String> {
        if (store is BulkSyncStore) {
            return store.validEditionBindings()
                .asSequence()
                .filter { it.binding.localId != null && fingerprint(it.localUrl) == it.binding.fingerprint }
                .mapTo(mutableSetOf()) { snapshot.editionAliases[it.binding.stableId] ?: it.binding.stableId }
        }
        val validEditions = HashMap<String, Boolean>()
        return store.bindings()
            .filter { it.kind == "edition" && valid(store, it, validEditions) }
            .mapTo(mutableSetOf()) { snapshot.editionAliases[it.stableId] ?: it.stableId }
    }

    fun snapshotRequiresIncorporation(store: SyncStore, snapshot: SyncState): Boolean {
        val bindings = validBindings(store)
        val boundEditions = HashSet<String>(bindings.size)
        val boundItems = HashSet<String>(bindings.size)
        for (binding in bindings) {
            if (binding.kind == "edition") {
                boundEditions.add(snapshot.editionAliases[binding.stableId] ?: binding.stableId)
            } else if (binding.kind == "item") {
                boundItems.add(snapshot.itemAliases[binding.stableId] ?: binding.stableId)
            }
        }
        return snapshot.editions.keys.any { it !in boundEditions } ||
            snapshot.items.keys.any { it !in boundItems }
    }

    fun validateSnapshotLocalProjection(
        store: SyncStore,
        incoming: SyncState?,
        current: SyncState,
        capturedBindings: List<Binding>?,
        categoryBindings: Map<String, Long?>,
        prevalidatedBindings: ValidatedBindings? = null,
    ) {
        val titles = store.snapshotLocalTitles().associateBy { it.id }
        val items = HashMap<Long, IncorporationLocalItem>()
        for (title in titles.values) {
            for (item in title.items) {
                items[item.id] = item
            }
        }
        val bindings = when {
            prevalidatedBindings != null -> prevalidatedBindings.bindings
            capturedBindings != null && !(store is BulkSyncStore && capturedBindings.size > 16) -> {
                val validEditions = HashMap<String, Boolean>()
                capturedBindings.filter { valid(store, it, validEditions) }
            }
            capturedBindings == null -> validBindings(store)
            else -> {
                val validList = validBindings(store)
                val capturedKeys = capturedBindings.mapTo(HashSet(capturedBindings.size * 2)) { it.kind to it.stableId }
                validList.filter { (it.kind to it.stableId) in capturedKeys }
            }
        }
        val editionBindingsById = HashMap<String, MutableList<Binding>>()
        val itemBindingsById = HashMap<String, MutableList<Binding>>()
        for (binding in bindings) {
            when (binding.kind) {
                "edition" -> {
                    val canonical = current.editionAliases[binding.stableId] ?: binding.stableId
                    editionBindingsById.getOrPut(canonical) { mutableListOf() }.add(binding)
                }
                "item" -> {
                    val canonical = current.itemAliases[binding.stableId] ?: binding.stableId
                    itemBindingsById.getOrPut(canonical) { mutableListOf() }.add(binding)
                }
            }
        }

        fun checkRegister(field: FieldRef, value: Value, allowDefault: Boolean) {
            val id = field.itemId ?: field.editionId
            val targets = if (field.itemId == null) {
                editionBindingsById[id].orEmpty()
            } else {
                itemBindingsById[id].orEmpty()
            }
            for (binding in targets) {
                val localId = requireNotNull(binding.localId)
                val actual = when (field.kind) {
                    Field.FAVORITE -> titles[localId]?.favorite
                    Field.COMPLETION -> items[localId]?.completed
                    Field.BOOKMARK -> items[localId]?.bookmark
                    Field.FILLER -> items[localId]?.filler
                    Field.POSITION -> items[localId]?.position
                    else -> null
                }
                val expected = when (value) {
                    is Value.BooleanValue -> value.value
                    is Value.PositionValue -> when (val position = value.position) {
                        is aniyomi.domain.sync.causal.Position.Pages -> position.pageIndex
                        is aniyomi.domain.sync.causal.Position.Milliseconds -> position.positionMs
                    }
                    else -> null
                }
                require(
                    actual == null ||
                        expected == null ||
                        actual == expected ||
                        allowDefault &&
                        (actual == false || actual == 0L),
                ) {
                    "Local content differs; review local incorporation before snapshot recovery"
                }
            }
        }
        current.registers.forEach { (field, register) -> register.value?.let { checkRegister(field, it, false) } }
        val categories = store.snapshotLocalCategories().associateBy { it.id }
        val localCategoryByCanonical = HashMap<String, Long>(categoryBindings.size * 2)
        val categoryValuesByCanonical = HashMap<String, MutableSet<Long>>(categoryBindings.size * 2)
        for ((key, localId) in categoryBindings) {
            val canonical = current.organization.aliases[key] ?: key
            if (localId != null) {
                categoryValuesByCanonical.getOrPut(canonical) { hashSetOf() }.add(localId)
                if (localId in categories && canonical !in localCategoryByCanonical) {
                    localCategoryByCanonical[canonical] = localId
                }
            }
        }
        val seasonStatuses = if (stack == Stack.ANIME) store.seasonStatuses() else emptyMap()
        fun editionLocalIds(id: String) = editionBindingsById[id].orEmpty().mapNotNull { it.localId }

        current.organization.registers.forEach { (field, register) ->
            val value = register.value ?: return@forEach
            val category = field.categoryId?.let(localCategoryByCanonical::get)
            val matches = when (field.kind) {
                Field.CATEGORY_NAME -> current.organization.categoryDeleted(requireNotNull(field.categoryId)) ||
                    field.categoryId in current.organization.pendingCategoryIds ||
                    category != null &&
                    categories[category]?.name == (value as Value.TextValue).value
                Field.CATEGORY_DELETED -> value != Value.BooleanValue(true) ||
                    categoryValuesByCanonical[field.categoryId].orEmpty().none { it in categories }
                Field.CATEGORY_ORDER -> (value as Value.IdsValue).ids.map {
                    current.organization.aliases[it] ?: it
                }.distinct().withIndex().all { (index, id) ->
                    localCategoryByCanonical[id]?.let { categories[it]?.order == index.toLong() } != false
                }
                Field.MEMBERSHIP ->
                    category == null ||
                        editionLocalIds(requireNotNull(field.editionId)).all {
                            val member = category in titles[it]?.categories.orEmpty()
                            member == (value as Value.BooleanValue).value ||
                                current.organization.categoryDeleted(requireNotNull(field.categoryId))
                        }
                Field.SEASON_PARENT -> {
                    val parent = value as Value.SeasonParentValue
                    seasonStatuses[field.editionId] != "applied" ||
                        editionLocalIds(requireNotNull(field.editionId)).all {
                            val local = titles[it]
                            local == null ||
                                local.parent == parent.parentId?.let { id ->
                                    editionLocalIds(id).singleOrNull()
                                } &&
                                local.seasonNumber == parent.number
                        }
                }
                Field.SEASON_ORDER -> (value as Value.IdsValue).ids.withIndex().all { (index, id) ->
                    editionLocalIds(current.editionAliases[id] ?: id).all {
                        titles[it]?.seasonOrder == index.toLong()
                    }
                }
                else -> true
            }
            require(matches) { "Local organization differs; review local incorporation before snapshot recovery" }
        }

        incoming?.registers?.filterKeys { it !in current.registers }?.forEach { (field, register) ->
            register.value?.let { checkRegister(field, it, true) }
        }
    }

    fun rebuild(
        store: SyncStore,
        snapshot: SyncState? = null,
        events: List<Event> = store.events(),
        reviewedBindings: List<Binding>? = null,
        indexedProjection: Boolean = false,
        capturedBindings: List<Binding>? = null,
        prevalidatedBindings: ValidatedBindings? = null,
    ): SyncState {
        val state = snapshot ?: reduce(events, cancelledIds(store))
        if (events.any {
                it.status != "applied" &&
                    (
                        it.decoded.payload is ClearHistory ||
                            it.decoded.payload is AliasEdition ||
                            it.decoded.payload is AliasItem
                        ) &&
                    it.decoded.operationId in state.appliedOperationIds
            }
        ) {
            store.historyBarrierApplied()
        }
        if (state.history.barriers.isNotEmpty()) {
            store.scrubIncorporationHistory(state)
        }
        events.forEach { event ->
            val id = event.decoded.operationId
            val status = when (id) {
                in state.appliedOperationIds -> "applied"
                in state.rejected -> "rejected"
                else -> "pending"
            }
            if (event.status != status) store.status(id, status)
        }
        if (store.deferProjection) {
            events.filter { it.decoded.operationId in state.appliedOperationIds }
                .groupBy { it.decoded.deviceId }.forEach { (device, applied) ->
                    store.checkpoint(device, applied.maxOf { it.decoded.sequence })
                }
            failpoint(PersistencePoint.CHECKPOINT)
            if (!indexedProjection) store.rememberFullState(state)
            return state
        }
        val projectionEditions = store.projectionEditions
        val bindings = resolveProjectionBindings(
            store,
            reviewedBindings,
            capturedBindings,
            projectionEditions,
            prevalidatedBindings,
        )
        val bindingTargets = HashMap<String, MutableList<Binding>>(bindings.size * 2)
        for (binding in bindings) {
            val aliases = if (binding.kind == "edition") state.editionAliases else state.itemAliases
            val canonical = aliases[binding.stableId] ?: binding.stableId
            bindingTargets.getOrPut(canonical) { mutableListOf() }.add(binding)
        }
        val projectedFields = mutableListOf<ProjectedField>()
        state.registers.forEach { (field, register) ->
            val id = field.itemId ?: field.editionId ?: return@forEach
            val kind = if (field.itemId == null) "edition" else "item"
            val value = register.value ?: return@forEach
            val targets = bindingTargets[id] ?: return@forEach
            for (target in targets) {
                if (target.kind != kind) continue
                val localId = requireNotNull(target.localId)
                store.project(field.kind, localId, value)
                projectedFields += ProjectedField(field, localId, value)
            }
        }
        store.rememberBackupProjections(projectedFields)
        val hasItemBindings = bindings.any { it.kind == "item" }
        val preservedHistoryRows = if (hasItemBindings) {
            val ownedHistoryItems = HashSet<String>()
            for (event in events) {
                if (event.decoded.operationId !in state.appliedOperationIds) continue
                val itemId = when (val payload = event.decoded.payload) {
                    is RecordActivity -> payload.item.id
                    is ImportDecision -> payload.activity?.item?.id
                    is RedactedActivity -> payload.itemId
                    else -> null
                } ?: continue
                ownedHistoryItems.add(state.itemAliases[itemId] ?: itemId)
            }
            val eligibleHistoryItems = state.history.eligibleActivities.values
                .mapTo(HashSet()) { state.itemAliases[it.item.id] ?: it.item.id }
            val preserved = bindings.filter {
                it.kind == "item" && (state.itemAliases[it.stableId] ?: it.stableId) in eligibleHistoryItems
            }.mapNotNull { it.localId }
            val ineligibleOwnedItems = bindings.filter {
                it.kind == "item" &&
                    (state.itemAliases[it.stableId] ?: it.stableId) in ownedHistoryItems &&
                    (state.itemAliases[it.stableId] ?: it.stableId) !in eligibleHistoryItems
            }.mapNotNull { it.localId }.distinct()
            if (ineligibleOwnedItems.isNotEmpty()) {
                if (store is BulkSyncStore) {
                    store.clearHistoryBatch(ineligibleOwnedItems)
                } else {
                    ineligibleOwnedItems.forEach { store.clearHistory(null, it) }
                }
            }
            preserved
        } else {
            emptyList()
        }
        if (state.history.barriers.isNotEmpty()) {
            applyHistoryBarriers(store, state, bindings, bindingTargets, preservedHistoryRows)
        }
        if (hasItemBindings) {
            val maxHistoryByItem = HashMap<String, Long>()
            for (activity in state.history.eligibleActivities.values) {
                val itemId = state.itemAliases[activity.item.id] ?: activity.item.id
                if (itemId !in bindingTargets) continue
                val prev = maxHistoryByItem[itemId]
                if (prev == null || activity.occurredAtUtcMs > prev) {
                    maxHistoryByItem[itemId] = activity.occurredAtUtcMs
                }
            }
            maxHistoryByItem.forEach { (itemId, maxOccurredAt) ->
                bindingTargets[itemId].orEmpty().forEach {
                    if (it.kind == "item") store.history(requireNotNull(it.localId), maxOccurredAt)
                }
            }
        }
        val editionBindings = bindings.filter { it.kind == "edition" }
        val scoped = reviewedBindings != null
        if (!scoped || editionBindings.isNotEmpty()) {
            store.projectCategories(state, editionBindings, events, membershipsOnly = scoped)
        }
        if (!store.deferSeasons) {
            if (indexedProjection) {
                store.projectDetachedSeasons(state, editionBindings)
            } else if (!scoped) {
                store.projectSeasons(state, editionBindings)
            }
        }
        store.rememberBackupOrganizationProjection(
            state,
            !store.deferSeasons && (!scoped || indexedProjection),
            editionBindings.mapNotNull { it.localId }.takeIf { scoped },
        )
        failpoint(PersistencePoint.PROJECTION)
        if (!indexedProjection) {
            events.filter { it.decoded.operationId in state.appliedOperationIds }
                .groupBy { it.decoded.deviceId }.forEach { (device, applied) ->
                    store.checkpoint(device, applied.maxOf { it.decoded.sequence })
                }
            store.rememberFullState(state)
        }
        failpoint(PersistencePoint.CHECKPOINT)
        return state
    }

    private fun resolveProjectionBindings(
        store: SyncStore,
        reviewedBindings: List<Binding>?,
        capturedBindings: List<Binding>?,
        projectionEditions: Set<Long>?,
        prevalidatedBindings: ValidatedBindings? = null,
    ): List<Binding> {
        if (prevalidatedBindings != null && reviewedBindings == null) {
            if (projectionEditions == null) return prevalidatedBindings.bindings
            return prevalidatedBindings.bindings.filter { binding ->
                when (binding.kind) {
                    "edition" -> binding.localId in projectionEditions
                    "item" -> {
                        val parentId = prevalidatedBindings.itemParentsByLocalId[binding.localId]
                            ?: binding.localId?.let(store::item)?.parent
                        parentId in projectionEditions
                    }
                    else -> true
                }
            }
        }
        val candidateList = reviewedBindings ?: capturedBindings
        if (candidateList != null && !(store is BulkSyncStore && candidateList.size > 16)) {
            val validEditions = HashMap<String, Boolean>()
            return candidateList.filter { binding ->
                valid(store, binding, validEditions) &&
                    (
                        projectionEditions == null ||
                            when (binding.kind) {
                                "edition" -> binding.localId in projectionEditions
                                "item" -> binding.localId?.let(store::item)?.parent in projectionEditions
                                else -> true
                            }
                        )
            }
        }
        val validated = if (candidateList != null && store is BulkSyncStore) {
            validatedBindingsByCandidates(store, candidateList)
        } else {
            validatedBindings(store)
        }
        val selected = if (candidateList != null && store !is BulkSyncStore) {
            val keys = candidateList.mapTo(HashSet(candidateList.size * 2)) { it.kind to it.stableId }
            validated.bindings.filter { (it.kind to it.stableId) in keys }
        } else {
            validated.bindings
        }
        if (projectionEditions == null) return selected
        return selected.filter { binding ->
            when (binding.kind) {
                "edition" -> binding.localId in projectionEditions
                "item" -> {
                    val parentId = validated.itemParentsByLocalId[binding.localId]
                        ?: binding.localId?.let(store::item)?.parent
                    parentId in projectionEditions
                }
                else -> true
            }
        }
    }

    private fun applyHistoryBarriers(
        store: SyncStore,
        state: SyncState,
        bindings: List<Binding>,
        bindingTargets: Map<String, List<Binding>>,
        preservedHistoryRows: List<Long>,
    ) {
        val preservedSet = preservedHistoryRows.toHashSet()
        val hasGlobalBarrier = state.history.barriers.values.any { it.editionId == null }
        if (hasGlobalBarrier) {
            val toClear = bindings.filter {
                it.kind == "item" && it.localId != null && it.localId !in preservedSet
            }.mapNotNull { it.localId }.distinct()
            if (toClear.isNotEmpty()) {
                if (store is BulkSyncStore) {
                    store.clearHistoryBatch(toClear)
                } else {
                    toClear.forEach { store.clearHistory(null, it, preservedHistoryRows) }
                }
            }
            return
        }
        val editionLocalIds = LinkedHashSet<Long>()
        val itemLocalIds = LinkedHashSet<Long>()
        for (barrier in state.history.barriers.values) {
            val rawEdition = barrier.editionId ?: continue
            val canonicalEdition = state.editionAliases[rawEdition] ?: rawEdition
            if (barrier.itemId == null) {
                bindingTargets[canonicalEdition].orEmpty().forEach {
                    if (it.kind == "edition") it.localId?.let(editionLocalIds::add)
                }
            } else {
                val canonicalItem = state.itemAliases[barrier.itemId] ?: barrier.itemId
                bindingTargets[canonicalItem].orEmpty().forEach {
                    if (it.kind == "item") {
                        val localId = it.localId
                        if (localId != null && localId !in preservedSet) itemLocalIds.add(localId)
                    }
                }
            }
        }
        for (editionLocalId in editionLocalIds) {
            if (store is BulkSyncStore && preservedHistoryRows.size > 900) {
                val candidates = store.historyCandidateItems(editionLocalId, null).filter { it !in preservedSet }
                if (candidates.isNotEmpty()) store.clearHistoryBatch(candidates)
            } else {
                store.clearHistory(editionLocalId, null, preservedHistoryRows)
            }
        }
        if (itemLocalIds.isNotEmpty()) {
            if (store is BulkSyncStore) {
                store.clearHistoryBatch(itemLocalIds)
            } else {
                itemLocalIds.forEach { store.clearHistory(null, it, preservedHistoryRows) }
            }
        }
    }

    fun conflictSummary(
        store: SyncStore,
        state: SyncState,
        migrationReviewCount: Int,
    ): StackConflictSummary {
        class EditionAccumulator {
            var count = 0
            val items = HashSet<String>()
            var hasTitleLevel = false
        }
        val contentByEdition = LinkedHashMap<String, EditionAccumulator>()
        for ((field, register) in state.registers) {
            if (register.conflictId == null || field.kind !in CONTENT_CONFLICT_FIELDS) continue
            val editionId = field.editionId ?: continue
            val acc = contentByEdition.getOrPut(editionId) { EditionAccumulator() }
            acc.count++
            val itemId = field.itemId
            if (itemId == null) {
                acc.hasTitleLevel = true
            } else {
                acc.items.add(itemId)
            }
        }
        var categoryConflictCount = 0
        val membershipFields = mutableListOf<FieldRef>()
        val seasonRegisterConflicts = LinkedHashMap<String, Int>()
        for ((field, register) in state.organization.registers) {
            if (register.conflictId == null) continue
            when (field.kind) {
                Field.CATEGORY_NAME, Field.CATEGORY_DELETED, Field.CATEGORY_ORDER -> categoryConflictCount++
                Field.MEMBERSHIP -> {
                    categoryConflictCount++
                    membershipFields.add(field)
                }
                Field.SEASON_PARENT, Field.SEASON_ORDER -> if (stack == Stack.ANIME) {
                    val editionId = field.editionId ?: continue
                    seasonRegisterConflicts[editionId] = (seasonRegisterConflicts[editionId] ?: 0) + 1
                }
                else -> Unit
            }
        }
        val cycleEditionIds = if (stack == Stack.ANIME) {
            state.organization.seasonCycles.flatten().toSet()
        } else {
            emptySet()
        }
        val seasonConflictCount = if (stack == Stack.ANIME) {
            seasonRegisterConflicts.values.sum() + state.organization.seasonCycles.size
        } else {
            0
        }
        val allSeasonEditionIds = seasonRegisterConflicts.keys + cycleEditionIds
        val membershipEditionIds = membershipFields.mapNotNull { it.editionId }
        val conflictedEditionIds = contentByEdition.keys + allSeasonEditionIds + membershipEditionIds
        val resolvedTitles = resolveConflictedEditionTitles(store, state, conflictedEditionIds)
        val categoryBindings = if (membershipFields.isNotEmpty()) store.categoryBindings() else emptyMap()
        val membershipConflicts = membershipFields.mapNotNull { field ->
            val editionId = field.editionId ?: return@mapNotNull null
            val rawCategoryId = field.categoryId ?: return@mapNotNull null
            val canonicalCategoryId = state.organization.aliases[rawCategoryId] ?: rawCategoryId
            val categoryLocalId = categoryBindings[canonicalCategoryId] ?: categoryBindings[rawCategoryId]
            val categoryName = (
                state.organization.registers[FieldRef(Field.CATEGORY_NAME, categoryId = canonicalCategoryId)]
                    ?.value as? Value.TextValue
                )?.value
                ?: categoryLocalId?.let { store.associationCategory(it)?.name }
                ?: canonicalCategoryId
            val resolved = resolvedTitles[editionId]
            val titleName = resolved?.second
                ?: state.editions[editionId]?.firstOrNull()?.value?.name
                ?: editionId
            ConflictedMembershipSummary(
                field = field,
                editionStableId = editionId,
                editionLocalId = resolved?.first,
                titleName = titleName,
                categoryStableId = canonicalCategoryId,
                categoryLocalId = categoryLocalId,
                categoryName = categoryName,
            )
        }.sortedWith(compareBy({ it.categoryName }, { it.titleName }, { it.editionStableId }, { it.categoryStableId }))

        val contentConflicts = contentByEdition.entries.map { (editionId, acc) ->
            val resolved = resolvedTitles[editionId]
            val titleName = resolved?.second
                ?: state.editions[editionId]?.firstOrNull()?.value?.name
                ?: editionId
            ConflictedTitleSummary(
                editionStableId = editionId,
                editionLocalId = resolved?.first,
                titleName = titleName,
                conflictCount = acc.count,
                affectedItemCount = acc.items.size,
                hasTitleLevelConflict = acc.hasTitleLevel,
            )
        }.sortedWith(compareBy({ it.titleName }, { it.editionStableId }))

        val seasonConflicts = if (stack == Stack.ANIME) {
            allSeasonEditionIds.map { editionId ->
                val resolved = resolvedTitles[editionId]
                val titleName = resolved?.second
                    ?: state.editions[editionId]?.firstOrNull()?.value?.name
                    ?: editionId
                val isCycle = editionId in cycleEditionIds
                val regCount = seasonRegisterConflicts[editionId] ?: 0
                ConflictedSeasonSummary(
                    editionStableId = editionId,
                    editionLocalId = resolved?.first,
                    titleName = titleName,
                    isCycle = isCycle,
                    conflictCount = maxOf(1, regCount),
                )
            }.sortedWith(compareBy({ it.titleName }, { it.editionStableId }))
        } else {
            emptyList()
        }

        return StackConflictSummary(
            stack = stack,
            contentConflicts = contentConflicts,
            categoryConflictCount = categoryConflictCount,
            seasonConflictCount = seasonConflictCount,
            migrationReviewCount = migrationReviewCount,
            seasonConflicts = seasonConflicts,
            membershipConflicts = membershipConflicts,
        )
    }

    fun patchConflictSummary(
        store: SyncStore,
        previous: StackConflictSummary,
        updatedEditions: Map<String, SyncState>,
    ): StackConflictSummary {
        if (updatedEditions.isEmpty()) return previous
        val touchedIds = updatedEditions.keys
        val keptContent = previous.contentConflicts.filter { it.editionStableId !in touchedIds }
        val keptMembership = previous.membershipConflicts.filter { it.editionStableId !in touchedIds }
        val nonMembershipCategoryConflicts = previous.categoryConflictCount - previous.membershipConflicts.size

        class EditionAccumulator {
            var count = 0
            val items = HashSet<String>()
            var hasTitleLevel = false
        }
        val newContentByEdition = LinkedHashMap<String, Pair<SyncState, EditionAccumulator>>()
        val newMembershipFields = mutableListOf<Pair<SyncState, FieldRef>>()
        for ((editionId, state) in updatedEditions) {
            val acc = EditionAccumulator()
            for ((field, register) in state.registers) {
                if (register.conflictId == null || field.kind !in CONTENT_CONFLICT_FIELDS) continue
                if (field.editionId != editionId) continue
                acc.count++
                val itemId = field.itemId
                if (itemId == null) {
                    acc.hasTitleLevel = true
                } else {
                    acc.items.add(itemId)
                }
            }
            if (acc.count > 0) newContentByEdition[editionId] = state to acc
            for ((field, register) in state.organization.registers) {
                if (register.conflictId == null) continue
                if (field.kind == Field.MEMBERSHIP && field.editionId == editionId) {
                    newMembershipFields.add(state to field)
                }
            }
        }
        val newConflictedEditionIds = newContentByEdition.keys +
            newMembershipFields.mapNotNull { it.second.editionId }
        val resolvedTitles = if (newConflictedEditionIds.isNotEmpty()) {
            resolveConflictedEditionTitlesBatch(store, updatedEditions, newConflictedEditionIds)
        } else {
            emptyMap()
        }
        val categoryBindings = if (newMembershipFields.isNotEmpty()) store.categoryBindings() else emptyMap()
        val addedMembership = newMembershipFields.mapNotNull { (state, field) ->
            val editionId = field.editionId ?: return@mapNotNull null
            val rawCategoryId = field.categoryId ?: return@mapNotNull null
            val canonicalCategoryId = state.organization.aliases[rawCategoryId] ?: rawCategoryId
            val categoryLocalId = categoryBindings[canonicalCategoryId] ?: categoryBindings[rawCategoryId]
            val categoryName = (
                state.organization.registers[FieldRef(Field.CATEGORY_NAME, categoryId = canonicalCategoryId)]
                    ?.value as? Value.TextValue
                )?.value
                ?: categoryLocalId?.let { store.associationCategory(it)?.name }
                ?: canonicalCategoryId
            val resolved = resolvedTitles[editionId]
            val titleName = resolved?.second
                ?: state.editions[editionId]?.firstOrNull()?.value?.name
                ?: editionId
            ConflictedMembershipSummary(
                field = field,
                editionStableId = editionId,
                editionLocalId = resolved?.first,
                titleName = titleName,
                categoryStableId = canonicalCategoryId,
                categoryLocalId = categoryLocalId,
                categoryName = categoryName,
            )
        }
        val addedContent = newContentByEdition.entries.map { (editionId, pair) ->
            val (state, acc) = pair
            val resolved = resolvedTitles[editionId]
            val titleName = resolved?.second
                ?: state.editions[editionId]?.firstOrNull()?.value?.name
                ?: editionId
            ConflictedTitleSummary(
                editionStableId = editionId,
                editionLocalId = resolved?.first,
                titleName = titleName,
                conflictCount = acc.count,
                affectedItemCount = acc.items.size,
                hasTitleLevelConflict = acc.hasTitleLevel,
            )
        }
        val allContent = (keptContent + addedContent)
            .sortedWith(compareBy({ it.titleName }, { it.editionStableId }))
        val allMembership = (keptMembership + addedMembership)
            .sortedWith(
                compareBy({
                    it.categoryName
                }, { it.titleName }, { it.editionStableId }, { it.categoryStableId }),
            )
        return previous.copy(
            contentConflicts = allContent,
            categoryConflictCount = nonMembershipCategoryConflicts + allMembership.size,
            membershipConflicts = allMembership,
        )
    }

    private fun resolveConflictedEditionTitlesBatch(
        store: SyncStore,
        statesByEdition: Map<String, SyncState>,
        canonicalIds: Set<String>,
    ): Map<String, Pair<Long, String>> {
        if (canonicalIds.isEmpty()) return emptyMap()
        val candidateIds = LinkedHashSet<String>(canonicalIds.size * 2)
        val canonicalByCandidate = HashMap<String, String>(canonicalIds.size * 2)
        for (editionId in canonicalIds) {
            candidateIds.add(editionId)
            canonicalByCandidate[editionId] = editionId
            val state = statesByEdition[editionId] ?: continue
            if (state.editionAliases.isNotEmpty()) {
                for ((alias, root) in state.editionAliases) {
                    if (root == editionId) {
                        candidateIds.add(alias)
                        canonicalByCandidate.putIfAbsent(alias, editionId)
                    }
                }
            }
        }
        val rows = if (store is BulkSyncStore) {
            store.boundEditionTitles(candidateIds)
        } else {
            store.bindings().mapNotNull { binding ->
                if (binding.kind == "edition" && binding.stableId in candidateIds && binding.localId != null) {
                    val canonical = canonicalByCandidate[binding.stableId] ?: binding.stableId
                    val name = statesByEdition[canonical]?.editions?.get(canonical)
                        ?.firstOrNull()?.value?.name.orEmpty()
                    BoundEditionTitle(binding.stableId, binding.localId, name)
                } else {
                    null
                }
            }
        }
        val resolved = HashMap<String, Pair<Long, String>>(canonicalIds.size * 2)
        for (row in rows) {
            val canonical = canonicalByCandidate[row.stableId] ?: row.stableId
            if (row.stableId == canonical || canonical !in resolved) {
                resolved[canonical] = row.localId to row.title
            }
        }
        return resolved
    }

    internal fun resolveConflictedEditionTitles(
        store: SyncStore,
        state: SyncState,
        canonicalIds: Set<String>,
    ): Map<String, Pair<Long, String>> {
        if (canonicalIds.isEmpty()) return emptyMap()
        val candidateIds = HashSet<String>(canonicalIds.size * 2)
        candidateIds.addAll(canonicalIds)
        if (state.editionAliases.isNotEmpty()) {
            for ((alias, root) in state.editionAliases) {
                if (root in canonicalIds) candidateIds.add(alias)
            }
        }
        val rows = if (store is BulkSyncStore) {
            store.boundEditionTitles(candidateIds)
        } else {
            store.bindings().mapNotNull { binding ->
                if (binding.kind == "edition" && binding.stableId in candidateIds && binding.localId != null) {
                    val name = state.editions[state.editionAliases[binding.stableId] ?: binding.stableId]
                        ?.firstOrNull()?.value?.name.orEmpty()
                    BoundEditionTitle(binding.stableId, binding.localId, name)
                } else {
                    null
                }
            }
        }
        val resolved = HashMap<String, Pair<Long, String>>(canonicalIds.size * 2)
        for (row in rows) {
            val canonical = state.editionAliases[row.stableId] ?: row.stableId
            if (row.stableId == canonical || canonical !in resolved) {
                resolved[canonical] = row.localId to row.title
            }
        }
        return resolved
    }

    fun valid(
        store: SyncStore,
        binding: Binding,
        validEditions: MutableMap<String, Boolean>? = null,
    ): Boolean {
        val id = binding.localId ?: return false
        return when (binding.kind) {
            "edition" -> validEditions?.get(binding.stableId) ?: run {
                val ok = store.edition(id)?.let {
                    it.source == binding.sourceId && fingerprint(it.url) == binding.fingerprint
                } == true
                validEditions?.put(binding.stableId, ok)
                ok
            }
            "item" -> {
                val parentId = binding.parentId ?: return false
                val parent = store.binding("edition", parentId) ?: return false
                valid(store, parent, validEditions) &&
                    store.item(id)?.let {
                        it.parent == parent.localId && fingerprint(it.url) == binding.fingerprint
                    } == true
            }
            else -> false
        }
    }

    private fun fingerprint(url: String) = ItemKey("fingerprint", url).urlHash

    private companion object {
        val CONTENT_CONFLICT_FIELDS = setOf(
            Field.POSITION,
            Field.COMPLETION,
            Field.BOOKMARK,
            Field.FILLER,
            Field.FAVORITE,
            Field.CONTINUE,
        )
    }
}
