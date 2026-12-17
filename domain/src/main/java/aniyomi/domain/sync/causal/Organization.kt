package aniyomi.domain.sync.causal

data class OrganizationState(
    val registers: Map<FieldRef, RegisterState<Value>>,
    val aliases: Map<String, String>,
    val categoryConflicts: Map<String, Set<String>>,
    val seasonCycles: Set<Set<String>>,
    val pendingCategoryIds: Set<String>,
    val pendingSeasonParents: Set<String>,
    val membershipSelectionHeads: Map<String, Set<String>> = emptyMap(),
) {
    private val membershipsByEdition: Map<String, Set<String>> by lazy(LazyThreadSafetyMode.PUBLICATION) {
        val deletedCategories = HashSet<String>()
        for ((field, state) in registers) {
            if (field.kind == Field.CATEGORY_DELETED && state.value == Value.BooleanValue(true)) {
                field.categoryId?.let { deletedCategories.add(aliases[it] ?: it) }
            }
        }
        val result = HashMap<String, MutableSet<String>>()
        for ((field, state) in registers) {
            if (field.kind == Field.MEMBERSHIP && state.value == Value.BooleanValue(true)) {
                val editionId = field.editionId ?: continue
                val categoryId = field.categoryId ?: continue
                if ((aliases[categoryId] ?: categoryId) !in deletedCategories) {
                    result.getOrPut(editionId) { linkedSetOf() }.add(categoryId)
                }
            }
        }
        result
    }

    fun categoryDeleted(categoryId: String): Boolean =
        registers[FieldRef(Field.CATEGORY_DELETED, categoryId = aliases[categoryId] ?: categoryId)]
            ?.value == Value.BooleanValue(true)

    val effectiveSeasonParents: Map<String, String>
        get() {
            if (registers.isEmpty()) return emptyMap()
            val cyclic = if (seasonCycles.isEmpty()) emptySet() else seasonCycles.flatten().toHashSet()
            val result = HashMap<String, String>()
            for ((field, state) in registers) {
                if (field.kind != Field.SEASON_PARENT) continue
                val child = requireNotNull(field.editionId)
                val parent = (state.value as? Value.SeasonParentValue)?.parentId
                if (parent != null && child !in cyclic) {
                    result[child] = parent
                }
            }
            return result
        }

    fun memberships(editionId: String): Set<String> = membershipsByEdition[editionId].orEmpty()
}

object OrganizationReducer {
    fun reduce(
        operations: List<Operation>,
        editionAliases: Map<String, String> = emptyMap(),
        itemAliases: Map<String, String> = emptyMap(),
        importPayloadHashes: Map<String, String> = emptyMap(),
    ): OrganizationState {
        val stream = operations.firstOrNull()
        if (stream != null) {
            require(
                operations.all {
                    it.collectionId == stream.collectionId &&
                        it.stack == stream.stack &&
                        it.dataEpoch == stream.dataEpoch
                },
            )
        }
        val aliases = categoryAliases(operations)
        fun category(id: String) = aliases[id] ?: id
        fun edition(id: String) = editionAliases[id] ?: id
        val writes = LinkedHashMap<FieldRef, MutableList<RegisterWrite<Value>>>()
        fun write(field: FieldRef, operation: Operation, value: Value, basis: Set<String> = operation.basis) {
            writes.getOrPut(field) { mutableListOf() }.add(RegisterWrite(operation, value, basis))
        }
        fun touch(id: String, operation: Operation, deleted: Boolean = false) {
            write(FieldRef(Field.CATEGORY_DELETED, categoryId = category(id)), operation, Value.BooleanValue(deleted))
        }
        val membershipCategories = HashMap<String, MutableSet<String>>()
        for (operation in operations) {
            when (val payload = operation.payload) {
                is SetMembership -> {
                    membershipCategories.getOrPut(edition(payload.editionId)) { hashSetOf() }
                        .add(category(payload.categoryId))
                }
                is SetMemberships -> {
                    val set = membershipCategories.getOrPut(edition(payload.editionId)) { hashSetOf() }
                    for (catId in payload.categoryIds) {
                        set.add(category(catId))
                    }
                }
                is ImportDecision -> payload.field?.takeIf { it.kind == Field.MEMBERSHIP }?.let { field ->
                    membershipCategories.getOrPut(edition(requireNotNull(field.editionId))) { hashSetOf() }
                        .add(category(requireNotNull(field.categoryId)))
                }
                is ResolveConflict -> payload.field.takeIf { it.kind == Field.MEMBERSHIP }?.let { field ->
                    membershipCategories.getOrPut(edition(requireNotNull(field.editionId))) { hashSetOf() }
                        .add(category(requireNotNull(field.categoryId)))
                }
                else -> Unit
            }
        }
        for (operation in operations) {
            when (val payload = operation.payload) {
                is CreateCategory -> {
                    touch(payload.categoryId, operation)
                    write(
                        FieldRef(Field.CATEGORY_NAME, categoryId = category(payload.categoryId)),
                        operation,
                        Value.TextValue(payload.name),
                    )
                }
                is EditCategory -> {
                    touch(payload.categoryId, operation)
                    write(
                        FieldRef(Field.CATEGORY_NAME, categoryId = category(payload.categoryId)),
                        operation,
                        Value.TextValue(payload.name),
                    )
                }
                is DeleteCategory -> touch(payload.categoryId, operation, deleted = true)
                is SetMembership -> {
                    touch(payload.categoryId, operation)
                    write(
                        FieldRef(
                            Field.MEMBERSHIP,
                            editionId = edition(payload.editionId),
                            categoryId = category(payload.categoryId),
                        ),
                        operation,
                        Value.BooleanValue(payload.member),
                    )
                }
                is SetMemberships -> {
                    val selected = payload.categoryIds.mapTo(hashSetOf(), ::category)
                    selected.forEach { touch(it, operation) }
                    membershipCategories[edition(payload.editionId)].orEmpty().forEach { categoryId ->
                        write(
                            FieldRef(Field.MEMBERSHIP, editionId = edition(payload.editionId), categoryId = categoryId),
                            operation,
                            Value.BooleanValue(categoryId in selected),
                        )
                    }
                }
                is SetCategoryOrder -> write(
                    FieldRef(Field.CATEGORY_ORDER),
                    operation,
                    Value.IdsValue(payload.categoryIds.map(::category).distinct()),
                )
                is SetSeasonParent -> write(
                    FieldRef(Field.SEASON_PARENT, editionId = edition(payload.editionId)),
                    operation,
                    Value.SeasonParentValue(payload.parentId?.let(::edition), payload.number),
                )
                is SetSeasonOrder -> write(
                    FieldRef(Field.SEASON_ORDER, editionId = edition(payload.parentId)),
                    operation,
                    Value.IdsValue(payload.editionIds.map(::edition).distinct()),
                )
                else -> Unit
            }
        }
        for (operation in operations) {
            val field: FieldRef
            val value: Value
            val basis: Set<String>
            when (val payload = operation.payload) {
                is ResolveConflict -> {
                    field = payload.field
                    value = payload.choice
                    basis = operation.basis
                }
                is ImportDecision -> {
                    field = payload.field ?: continue
                    value = payload.choice ?: continue
                    basis = payload.previewBasis
                }
                else -> continue
            }
            if (field.kind in ORGANIZATION_FIELDS) {
                val canonicalField = field.copy(
                    categoryId = field.categoryId?.let(::category),
                    editionId = field.editionId?.let(::edition),
                    itemId = field.itemId?.let { itemAliases[it] ?: it },
                )
                val canonicalValue = when {
                    canonicalField.kind == Field.SEASON_PARENT && value is Value.SeasonParentValue ->
                        value.copy(parentId = value.parentId?.let(::edition))
                    canonicalField.kind == Field.SEASON_ORDER && value is Value.IdsValue ->
                        Value.IdsValue(value.ids.map(::edition).distinct())
                    canonicalField.kind == Field.CATEGORY_ORDER && value is Value.IdsValue ->
                        Value.IdsValue(value.ids.map(::category).distinct())
                    else -> value
                }
                write(canonicalField, operation, canonicalValue, basis)
            }
        }
        val registers = writes.mapValues { (field, values) -> reduceRegister(field, values, importPayloadHashes) }
        val categoryConflicts = LinkedHashMap<String, MutableSet<String>>()
        for ((field, state) in registers) {
            val catId = field.categoryId ?: continue
            val conflictId = state.conflictId ?: continue
            categoryConflicts.getOrPut(catId) { linkedSetOf() }.add(conflictId)
        }
        val declaredCategories = HashSet<String>()
        val declaredEditions = HashSet<String>()
        val referencedCategories = HashSet<String>()
        for (field in writes.keys) {
            field.categoryId?.let { referencedCategories.add(it) }
        }
        for (operation in operations) {
            when (val payload = operation.payload) {
                is CreateCategory -> declaredCategories.add(category(payload.categoryId))
                is SetCategoryOrder -> {
                    for (catId in payload.categoryIds) {
                        referencedCategories.add(category(catId))
                    }
                }
                is DeclareEdition -> declaredEditions.add(edition(payload.key.id))
                else -> Unit
            }
        }
        val pendingCategories = referencedCategories - declaredCategories
        val parents = HashMap<String, String>()
        val parentIds = HashSet<String>()
        for ((field, state) in registers) {
            if (field.kind != Field.SEASON_PARENT) continue
            val parent = (state.value as? Value.SeasonParentValue)?.parentId ?: continue
            parents[requireNotNull(field.editionId)] = parent
            parentIds.add(parent)
        }
        val selectionOpsByEdition = LinkedHashMap<String, MutableList<Operation>>()
        for (operation in operations) {
            val payload = operation.payload as? SetMemberships ?: continue
            selectionOpsByEdition.getOrPut(edition(payload.editionId)) { mutableListOf() }.add(operation)
        }
        val membershipSelectionHeads = LinkedHashMap<String, Set<String>>(selectionOpsByEdition.size * 2)
        for ((editionId, selectionOps) in selectionOpsByEdition) {
            val replaced = HashSet<String>(selectionOps.size * 2)
            for (op in selectionOps) {
                replaced.addAll(op.basis)
            }
            val heads = sortedSetOf<String>()
            for (op in selectionOps) {
                if (op.operationId !in replaced) {
                    heads.add(op.operationId)
                }
            }
            if (heads.isNotEmpty()) {
                membershipSelectionHeads[editionId] = heads
            }
        }
        return OrganizationState(
            registers = registers,
            aliases = aliases,
            categoryConflicts = categoryConflicts,
            seasonCycles = seasonCycles(parents),
            pendingCategoryIds = pendingCategories,
            pendingSeasonParents = parentIds - declaredEditions,
            membershipSelectionHeads = membershipSelectionHeads,
        )
    }

    private fun categoryAliases(operations: List<Operation>): Map<String, String> {
        val dsu = StringDisjointSet()
        for (operation in operations) {
            val association = operation.payload as? AssociateCategories ?: continue
            val iterator = association.categoryIds.iterator()
            if (!iterator.hasNext()) continue
            val first = iterator.next()
            dsu.add(first)
            while (iterator.hasNext()) {
                dsu.union(first, iterator.next())
            }
        }
        return dsu.toSortedMap()
    }

    private fun seasonCycles(parents: Map<String, String>): Set<Set<String>> {
        if (parents.isEmpty()) return emptySet()
        val cycles = mutableSetOf<Set<String>>()
        parents.keys.forEach { start ->
            val path = mutableListOf<String>()
            val visited = hashSetOf<String>()
            var next: String? = start
            while (next != null && visited.add(next)) {
                path.add(next)
                next = parents[next]
            }
            if (next != null) cycles.add(path.drop(path.indexOf(next)).toSet())
        }
        return cycles
    }
}

val CATEGORY_CONFLICT_FIELDS: Set<Field> = setOf(
    Field.CATEGORY_NAME,
    Field.CATEGORY_DELETED,
    Field.CATEGORY_ORDER,
    Field.MEMBERSHIP,
)

internal val ORGANIZATION_FIELDS = setOf(
    Field.CATEGORY_NAME,
    Field.CATEGORY_DELETED,
    Field.MEMBERSHIP,
    Field.CATEGORY_ORDER,
    Field.SEASON_PARENT,
    Field.SEASON_ORDER,
)

@kotlinx.serialization.Serializable
data class HistoryActivity(
    val activityId: String,
    val item: ItemKey,
    val cycle: CycleRef,
    val occurredAtUtcMs: Long,
    val checkpoint: Long,
    val observedBarriers: Set<String>,
    val editionName: String,
    val itemName: String,
    val provenance: Set<String>,
    val importSources: Set<String>,
)

@kotlinx.serialization.Serializable
data class HistoryState(
    val eligibleActivities: Map<String, HistoryActivity>,
    val barriers: Map<String, HistoryScope>,
    val redactedOperationIds: Set<String>,
    val redactedActivityIds: Set<String>,
    val suppressedOperationIds: Set<String>,
    val invalidActivities: Set<String>,
    val importDecisions: Map<String, Set<String>>,
    val importDecisionHashes: Map<String, Map<String, Set<String>>>,
    val importConflicts: Set<String>,
)

object HistoryReducer {
    fun reduce(
        operations: List<Operation>,
        editionAliases: Map<String, String> = emptyMap(),
        itemAliases: Map<String, String> = emptyMap(),
        importPayloadHashes: Map<String, String> = emptyMap(),
        cancelledOperationIds: Set<String> = emptySet(),
    ): HistoryState {
        val stream = operations.firstOrNull()
        if (stream != null) {
            require(
                operations.all {
                    it.collectionId == stream.collectionId &&
                        it.stack == stream.stack &&
                        it.dataEpoch == stream.dataEpoch
                },
            )
        }
        fun edition(id: String) = editionAliases[id] ?: id
        fun item(id: String) = itemAliases[id] ?: id

        val barriers = LinkedHashMap<String, HistoryScope>()
        val globalBarriers = HashSet<String>()
        val barriersByEdition = HashMap<String, MutableList<String>>()
        val barriersByItem = HashMap<Pair<String, String>, MutableList<String>>()
        val barriersByItemOnly = HashMap<String, MutableList<String>>()

        val redactions = HashSet<String>()
        val redactedActivities = HashSet<String>()
        val invalid = HashSet<String>()
        val importHashes = LinkedHashMap<String, MutableMap<String, MutableSet<String>>>()
        val allRecords = mutableListOf<Triple<Operation, RecordActivity, ImportDecision?>>()

        for (operation in operations) {
            when (val payload = operation.payload) {
                is ClearHistory -> {
                    val scope = payload.scope
                    barriers[operation.operationId] = scope
                    val scopedEdition = scope.editionId?.let(::edition)
                    val scopedItem = scope.itemId?.let(::item)
                    when {
                        scopedEdition == null && scopedItem == null -> globalBarriers.add(operation.operationId)
                        scopedEdition != null && scopedItem == null ->
                            barriersByEdition.getOrPut(scopedEdition) { mutableListOf() }.add(operation.operationId)
                        scopedEdition != null && scopedItem != null ->
                            barriersByItem.getOrPut(scopedEdition to scopedItem) { mutableListOf() }
                                .add(operation.operationId)
                        else -> barriersByItemOnly.getOrPut(requireNotNull(scopedItem)) { mutableListOf() }
                            .add(operation.operationId)
                    }
                }
                is RedactedActivity -> {
                    redactions.add(payload.originalOperationId)
                    if (operation.operationId !in cancelledOperationIds) {
                        redactedActivities.add(payload.activityId)
                        if (payload.invalidActivity) {
                            invalid.add(payload.activityId)
                        }
                        payload.importSourceId?.let { source ->
                            importHashes
                                .getOrPut(source) { LinkedHashMap() }
                                .getOrPut(requireNotNull(payload.decisionId)) { linkedSetOf() }
                                .add(requireNotNull(payload.decisionHash))
                        }
                    }
                }
                is RecordActivity -> {
                    allRecords.add(Triple(operation, payload, null))
                }
                is ImportDecision -> {
                    val hash = importPayloadHashes[operation.operationId] ?: SyncWire.payloadHash(payload)
                    importHashes
                        .getOrPut(payload.importSourceId) { LinkedHashMap() }
                        .getOrPut(payload.decisionId) { linkedSetOf() }
                        .add(hash)
                    payload.activity?.let { activity ->
                        allRecords.add(Triple(operation, activity, payload))
                    }
                }
                else -> Unit
            }
        }

        val imports = importHashes.mapValues { (_, decisions) -> decisions.keys }
        val conflictingImports = HashSet<Pair<String, String>>()
        val importConflicts = HashSet<String>()
        for ((source, decisions) in importHashes) {
            for ((decision, hashes) in decisions) {
                if (hashes.size > 1) {
                    conflictingImports.add(source to decision)
                    importConflicts.add(identityHash("import-conflict", source, decision))
                }
            }
        }

        val records = LinkedHashMap<String, MutableList<Triple<Operation, RecordActivity, ImportDecision?>>>()
        for (entry in allRecords) {
            val (operation, activity, decision) = entry
            if (operation.operationId !in redactions &&
                (decision == null || (decision.importSourceId to decision.decisionId) !in conflictingImports)
            ) {
                records.getOrPut(activity.activityId) { mutableListOf() }.add(entry)
            }
        }

        fun coversAllBarriers(observed: Set<String>, editionId: String, itemId: String): Boolean {
            val edList = barriersByEdition[editionId]
            val itemList = barriersByItem[editionId to itemId]
            val itemOnlyList = if (barriersByItemOnly.isEmpty()) null else barriersByItemOnly[itemId]
            val minNeeded = globalBarriers.size +
                (edList?.size ?: 0) +
                (itemList?.size ?: 0) +
                (itemOnlyList?.size ?: 0)
            if (minNeeded == 0) return true
            if (observed.size < minNeeded) return false
            if (globalBarriers.isNotEmpty() && !globalBarriers.all { it in observed }) return false
            if (edList != null && !edList.all { it in observed }) return false
            if (itemList != null && !itemList.all { it in observed }) return false
            if (itemOnlyList != null && !itemOnlyList.all { it in observed }) return false
            return true
        }

        val eligible = LinkedHashMap<String, HistoryActivity>()
        val eligibleOperationIds = HashSet<String>()
        for ((activityId, checkpoints) in records) {
            if (activityId in invalid) continue
            val first = checkpoints.first().second
            val canonicalEdition = edition(first.item.editionId)
            val canonicalItem = item(first.item.id)
            val firstCycle = first.cycle
            val firstObserved = first.observedBarriers
            var identityMatches = true
            for (index in 1 until checkpoints.size) {
                val record = checkpoints[index].second
                if (edition(record.item.editionId) != canonicalEdition ||
                    item(record.item.id) != canonicalItem ||
                    record.cycle != firstCycle ||
                    record.observedBarriers != firstObserved
                ) {
                    identityMatches = false
                    break
                }
            }
            if (!identityMatches) {
                invalid.add(activityId)
                continue
            }
            var recovered = false
            var hasInception = false
            var lastCheckpoint = Long.MIN_VALUE
            for ((_, record, decision) in checkpoints) {
                if (record.checkpoint == 0L || decision != null) hasInception = true
                if (decision?.recoverHistory == true &&
                    coversAllBarriers(decision.previewBasis, canonicalEdition, canonicalItem)
                ) {
                    recovered = true
                }
                if (record.checkpoint > lastCheckpoint) lastCheckpoint = record.checkpoint
            }
            val visible = recovered ||
                (
                    activityId !in redactedActivities &&
                        hasInception &&
                        coversAllBarriers(firstObserved, canonicalEdition, canonicalItem)
                    )
            if (!visible) continue

            var newestRecord: RecordActivity? = null
            var newestCollision = false
            for ((_, record, _) in checkpoints) {
                if (record.checkpoint == lastCheckpoint) {
                    if (newestRecord == null) {
                        newestRecord = record
                    } else if (newestRecord != record) {
                        newestCollision = true
                        break
                    }
                }
            }
            if (newestCollision || newestRecord == null) {
                invalid.add(activityId)
                continue
            }
            val provenance = HashSet<String>(checkpoints.size * 2)
            val importSources = HashSet<String>()
            for ((op, _, decision) in checkpoints) {
                provenance.add(op.operationId)
                eligibleOperationIds.add(op.operationId)
                decision?.importSourceId?.let { importSources.add(it) }
            }
            eligible[activityId] = HistoryActivity(
                activityId = activityId,
                item = newestRecord.item,
                cycle = newestRecord.cycle,
                occurredAtUtcMs = newestRecord.occurredAtUtcMs,
                checkpoint = lastCheckpoint,
                observedBarriers = firstObserved,
                editionName = newestRecord.editionName,
                itemName = newestRecord.itemName,
                provenance = provenance,
                importSources = importSources,
            )
        }

        val suppressed = HashSet<String>(allRecords.size * 2 + redactions.size)
        for ((op, _, _) in allRecords) {
            if (op.operationId !in eligibleOperationIds) {
                suppressed.add(op.operationId)
            }
        }
        suppressed.addAll(redactions)
        return HistoryState(
            eligibleActivities = eligible,
            barriers = barriers,
            redactedOperationIds = redactions,
            redactedActivityIds = redactedActivities,
            suppressedOperationIds = suppressed,
            invalidActivities = invalid,
            importDecisions = imports,
            importDecisionHashes = importHashes,
            importConflicts = importConflicts,
        )
    }
}
