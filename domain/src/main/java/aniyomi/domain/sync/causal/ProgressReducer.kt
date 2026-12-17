package aniyomi.domain.sync.causal

import kotlinx.serialization.Serializable

/** An atomic action stays distinct even when its displayed value is consolidated. */
data class RegisterWrite<T>(
    val operation: Operation,
    val value: T,
    val basis: Set<String> = operation.basis,
)

@Serializable
data class Candidate<T>(
    val value: T,
    val provenance: Set<String>,
    val intentBranches: Set<String> = emptySet(),
)

@Serializable
data class RegisterState<T>(val candidates: List<Candidate<T>>, val conflictId: String?) {
    val value: T? get() = candidates.singleOrNull()?.value
    val provenance: Set<String> get() = candidates.flatMapTo(linkedSetOf()) { it.provenance }
}

internal object CandidateProvenanceComparator : Comparator<Candidate<*>> {
    override fun compare(left: Candidate<*>, right: Candidate<*>): Int =
        compareProvenance(left.provenance, right.provenance)

    fun compareProvenance(left: Set<String>, right: Set<String>): Int {
        if (left === right) return 0
        if (left.isEmpty()) return if (right.isEmpty()) 0 else -1
        if (right.isEmpty()) return 1
        if (left.size == 1 && right.size == 1) {
            return left.first().compareTo(right.first())
        }
        val leftIter = left.iterator()
        val rightIter = right.iterator()
        var leftStr = leftIter.next()
        var rightStr = rightIter.next()
        var leftPos = 0
        var rightPos = 0
        var leftSep = -1
        var rightSep = -1

        while (true) {
            var leftDone = false
            var leftChar = 0
            while (true) {
                when (leftSep) {
                    -1 -> {
                        if (leftPos < leftStr.length) {
                            leftChar = leftStr[leftPos++].code
                            break
                        } else if (leftIter.hasNext()) {
                            leftSep = 0
                            leftChar = ','.code
                            break
                        } else {
                            leftDone = true
                            break
                        }
                    }
                    0 -> {
                        leftSep = 1
                        leftChar = ' '.code
                        break
                    }
                    else -> {
                        leftSep = -1
                        leftStr = leftIter.next()
                        leftPos = 0
                    }
                }
            }

            var rightDone = false
            var rightChar = 0
            while (true) {
                when (rightSep) {
                    -1 -> {
                        if (rightPos < rightStr.length) {
                            rightChar = rightStr[rightPos++].code
                            break
                        } else if (rightIter.hasNext()) {
                            rightSep = 0
                            rightChar = ','.code
                            break
                        } else {
                            rightDone = true
                            break
                        }
                    }
                    0 -> {
                        rightSep = 1
                        rightChar = ' '.code
                        break
                    }
                    else -> {
                        rightSep = -1
                        rightStr = rightIter.next()
                        rightPos = 0
                    }
                }
            }

            if (leftDone && rightDone) return 0
            if (leftDone) return -1
            if (rightDone) return 1
            if (leftChar != rightChar) return leftChar - rightChar
        }
    }
}

fun <T> reduceRegister(
    field: FieldRef,
    writes: List<RegisterWrite<T>>,
    importPayloadHashes: Map<String, String> = emptyMap(),
): RegisterState<T> {
    val replaced = HashSet<String>(writes.size * 2)
    val importedIntents = HashMap<String, MutableList<String>>()
    for (write in writes) {
        replaced.addAll(write.basis)
        if (write.operation.payload is ImportDecision) {
            val hash = importPayloadHashes[write.operation.operationId] ?: SyncWire.payloadHash(write.operation.payload)
            importedIntents.getOrPut(hash) { mutableListOf() }.add(write.operation.operationId)
        }
    }
    for (ids in importedIntents.values) {
        if (ids.any { it in replaced }) replaced.addAll(ids)
    }
    val byValue = LinkedHashMap<T, MutableSet<String>>()
    for (write in writes) {
        if (write.operation.operationId !in replaced) {
            byValue.getOrPut(write.value) { sortedSetOf() }.add(write.operation.operationId)
        }
    }
    val candidates = byValue.map { (value, sources) -> Candidate(value, sources) }
        .sortedWith(CandidateProvenanceComparator)
    return registerState(field, candidates)
}

internal fun <T> registerState(field: FieldRef, candidates: List<Candidate<T>>): RegisterState<T> {
    val conflict = if (candidates.size > 1) {
        val ids = candidates.flatMap { it.provenance }.sorted()
        identityHash(
            "aniyomi-sync/v1/conflict",
            field.kind.name,
            field.editionId.orEmpty(),
            field.itemId.orEmpty(),
            field.categoryId.orEmpty(),
            field.cycle?.editionCycleId.orEmpty(),
            field.cycle?.itemCycleId.orEmpty(),
            *ids.toTypedArray(),
        )
    } else {
        null
    }
    return RegisterState(candidates, conflict)
}

object ProgressCycles {
    fun editionRoot(collectionId: String, stack: Stack, editionId: String): String = identityHash(
        "aniyomi-sync/v1/edition-cycle",
        collectionId,
        stack.name,
        editionId,
        "root",
    )

    fun itemRoot(editionCycleId: String, itemId: String): String = identityHash(
        "aniyomi-sync/v1/item-cycle",
        editionCycleId,
        itemId,
        "root",
    )

    fun editionSuccessor(collectionId: String, stack: Stack, editionId: String, base: String): String = identityHash(
        "aniyomi-sync/v1/edition-cycle",
        collectionId,
        stack.name,
        editionId,
        base,
    )

    fun itemSuccessor(
        collectionId: String,
        stack: Stack,
        editionId: String,
        itemId: String,
        base: CycleRef,
    ): String = identityHash(
        "aniyomi-sync/v1/item-cycle",
        collectionId,
        stack.name,
        editionId,
        itemId,
        base.editionCycleId,
        base.itemCycleId,
    )

    fun importBranch(sourceId: String, decisionId: String): String = identityHash(
        "aniyomi-sync/v1/import-branch",
        sourceId,
        decisionId,
    )

    fun forwardBranch(cycle: CycleRef): String = identityHash(
        "aniyomi-sync/v1/forward",
        cycle.editionCycleId,
        cycle.itemCycleId,
    )
}

internal class ProgressLineages(operations: List<Operation>) {
    private val byId = operations.associateBy { it.operationId }
    private val memo = HashMap<String, Set<String>>()
    val backwardBranches: Set<String> by lazy(LazyThreadSafetyMode.NONE) {
        operations.mapNotNullTo(hashSetOf()) {
            when (val payload = it.payload) {
                is Reposition -> payload.branchId
                is ImportDecision -> (payload.choice as? Value.PositionValue)?.branchId
                else -> null
            }
        }
    }

    fun forOperation(id: String): Set<String> {
        memo[id]?.let { return it }
        val operation = byId[id] ?: return emptySet()
        val path = ArrayDeque<Operation>()
        path.addLast(operation)
        while (path.isNotEmpty()) {
            val current = path.last()
            val payload = current.payload
            val unresolved = if (payload is Advance) {
                current.basis.firstNotNullOfOrNull { basis ->
                    if (basis in memo) null else byId[basis]
                }
            } else {
                null
            }
            if (unresolved != null) {
                // Every basis was observed before admission, so this walk cannot revisit an active operation.
                path.addLast(unresolved)
                continue
            }
            memo[current.operationId] = when (payload) {
                is Reposition -> setOf(payload.branchId)
                is Advance -> current.basis.flatMapTo(hashSetOf()) { memo[it].orEmpty() }
                    .ifEmpty { setOf(payload.branchId) }
                is ResolveConflict -> (payload.choice as? Value.PositionValue)?.let { setOf(it.branchId) }.orEmpty()
                is ImportDecision -> (payload.choice as? Value.PositionValue)?.let { setOf(it.branchId) }.orEmpty()
                else -> emptySet()
            }
            path.removeLast()
        }
        return memo.getValue(id)
    }
}

internal object ProgressReducer {
    fun positionScalar(position: Position): Long = when (position) {
        is Position.Pages -> position.pageIndex
        is Position.Milliseconds -> position.positionMs
    }

    fun activeField(
        field: FieldRef,
        editions: Map<String, String>,
        items: Map<String, CycleRef>,
    ): Boolean = when (field.kind) {
        Field.POSITION, Field.COMPLETION -> field.cycle == items[field.itemId]
        Field.CONTINUE -> field.cycle?.editionCycleId == editions[field.editionId]
        else -> true
    }

    fun consolidateProgress(
        field: FieldRef,
        register: RegisterState<Value>,
        lineages: ProgressLineages,
    ): RegisterState<Value> {
        val branched = register.candidates.map { candidate ->
            candidate.copy(intentBranches = candidate.provenance.flatMapTo(sortedSetOf(), lineages::forOperation))
        }
        val grouped = LinkedHashMap<Position, MutableList<Candidate<Value>>>()
        for (candidate in branched) {
            grouped.getOrPut((candidate.value as Value.PositionValue).position) { mutableListOf() }.add(candidate)
        }
        val equalPositions = grouped.values.map { equal ->
            if (equal.size == 1) {
                equal.first()
            } else {
                val representative = equal.minBy { (it.value as Value.PositionValue).branchId }
                Candidate(
                    representative.value,
                    equal.flatMapTo(sortedSetOf()) { it.provenance },
                    equal.flatMapTo(sortedSetOf()) { it.intentBranches },
                )
            }
        }.sortedWith(CandidateProvenanceComparator)
        if (equalPositions.size < 2) return registerState(field, equalPositions)
        val firstBranches = equalPositions.first().intentBranches
        val sameBranches = equalPositions.all { it.intentBranches == firstBranches }
        val onlyForward = equalPositions.none { candidate ->
            candidate.intentBranches.any { it in lineages.backwardBranches }
        }
        if (!sameBranches && !onlyForward) return registerState(field, equalPositions)
        val maximum = equalPositions.maxBy { positionScalar((it.value as Value.PositionValue).position) }
        val maximumValue = maximum.value as Value.PositionValue
        if (equalPositions.any { (it.value as Value.PositionValue).position::class != maximumValue.position::class }) {
            return registerState(field, equalPositions)
        }
        return registerState(
            field,
            listOf(
                Candidate(
                    maximum.value,
                    register.provenance,
                    branched.flatMapTo(sortedSetOf()) {
                        it.intentBranches
                    },
                ),
            ),
        )
    }

    fun knownCycle(
        operation: Operation,
        visible: List<Operation>,
        editionId: String,
        itemId: String?,
        cycle: CycleRef,
    ): Boolean {
        val resets = visible.mapNotNull { (it.payload as? ResetProgress)?.takeIf { r -> r.editionId == editionId } }
        return knownCycleFromResets(operation, resets, editionId, itemId, cycle)
    }

    fun knownCycleFromResets(
        operation: Operation,
        resets: List<ResetProgress>,
        editionId: String,
        itemId: String?,
        cycle: CycleRef,
    ): Boolean {
        val titleBases = HashSet<String>()
        for (reset in resets) {
            if (reset.itemId == null) titleBases.add(reset.base.editionCycleId)
        }
        var title = ProgressCycles.editionRoot(operation.collectionId, operation.stack, editionId)
        repeat(titleBases.size) {
            if (title == cycle.editionCycleId || title !in titleBases) return@repeat
            title = ProgressCycles.editionSuccessor(operation.collectionId, operation.stack, editionId, title)
        }
        if (title != cycle.editionCycleId) return false
        if (itemId == null) return true
        val itemBases = HashSet<String>()
        for (reset in resets) {
            if (reset.itemId == itemId && reset.base.editionCycleId == title) {
                itemBases.add(reset.base.itemCycleId)
            }
        }
        var item = ProgressCycles.itemRoot(title, itemId)
        repeat(itemBases.size) {
            if (item == cycle.itemCycleId || item !in itemBases) return@repeat
            item = ProgressCycles.itemSuccessor(
                operation.collectionId,
                operation.stack,
                editionId,
                itemId,
                CycleRef(title, item),
            )
        }
        return item == cycle.itemCycleId
    }
}
