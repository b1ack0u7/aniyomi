package aniyomi.domain.sync.causal

data class SyncState(
    val registers: Map<FieldRef, RegisterState<Value>>,
    val editionCycles: Map<String, String>,
    val itemCycles: Map<String, CycleRef>,
    val blockedEditions: Set<String>,
    val editionAliases: Map<String, String>,
    val itemAliases: Map<String, String>,
    val appliedOperationIds: Set<String>,
    val pendingOperationIds: Set<String>,
    val rejected: Map<String, String>,
    val organization: OrganizationState,
    val history: HistoryState,
    val editions: Map<String, List<Candidate<DeclareEdition>>> = emptyMap(),
    val items: Map<String, List<Candidate<DeclareItem>>> = emptyMap(),
)

object SyncReducer {
    fun reduce(operations: Collection<Operation>, cancelledOperationIds: Set<String> = emptySet()): SyncState =
        withIdentityHashMemo { reduceWithoutIdentityMemo(operations, cancelledOperationIds, indexed = true) }

    fun reduceForOpening(
        operations: List<Operation>,
        cancelledOperationIds: Set<String>,
        checkCurrent: () -> Unit,
    ): SyncState = withIdentityHashMemo {
        checkCurrent()
        val progress = OpeningProgress(checkCurrent)
        reduceWithoutIdentityMemo(progress.view(operations), cancelledOperationIds, indexed = true, progress = progress)
            .also { checkCurrent() }
    }

    private class OpeningProgress(private val checkCurrent: () -> Unit) {
        private var sinceCheck = 0

        fun step() {
            if (++sinceCheck >= 64) {
                sinceCheck = 0
                checkCurrent()
            }
        }

        fun <T> view(rows: List<T>): List<T> = object : AbstractList<T>() {
            override val size get() = rows.size
            override fun get(index: Int): T {
                step()
                return rows[index]
            }
        }
    }

    internal fun reduceByReplay(operations: Collection<Operation>, cancelledOperationIds: Set<String> = emptySet()) =
        withIdentityHashMemo { reduceWithoutIdentityMemo(operations, cancelledOperationIds, indexed = false) }

    fun reviewedEditionId(payload: Payload): String? = when (payload) {
        is DeclareEdition -> payload.key.id
        is DeclareItem -> payload.key.editionId
        is SetFavorite -> payload.editionId
        is SetMembership -> payload.editionId
        is SetMemberships -> payload.editionId
        is SetCompletion -> payload.editionId
        is SetBookmark -> payload.editionId
        is SetFiller -> payload.editionId
        is Advance -> payload.editionId
        is Reposition -> payload.editionId
        is SelectContinue -> payload.editionId
        is ResetProgress -> payload.editionId
        is RecordActivity -> payload.item.editionId
        is SetSeasonParent -> payload.editionId.takeIf { payload.parentId == null }
        is ResolveConflict -> payload.field.takeUnless {
            it.kind in ORGANIZATION_FIELDS && it.kind != Field.MEMBERSHIP
        }?.editionId
        is ImportDecision -> payload.activity?.item?.editionId ?: payload.field?.takeIf { field ->
            field.kind !in ORGANIZATION_FIELDS ||
                field.kind == Field.MEMBERSHIP ||
                field.kind == Field.SEASON_PARENT &&
                (payload.choice as? Value.SeasonParentValue)?.let { it.parentId == null } == true
        }?.editionId
        else -> null
    }

    private val REVIEWED_CATEGORY_CONFLICT_FIELDS = setOf(
        Field.CATEGORY_NAME,
        Field.CATEGORY_DELETED,
        Field.CATEGORY_ORDER,
    )

    fun reviewedCategoryDependency(payload: Payload): Boolean = when (payload) {
        is CreateCategory, is EditCategory, is DeleteCategory, is AssociateCategories, is SetCategoryOrder -> true
        is ImportDecision -> payload.field?.kind in REVIEWED_CATEGORY_CONFLICT_FIELDS
        is ResolveConflict -> payload.field.kind in REVIEWED_CATEGORY_CONFLICT_FIELDS
        else -> false
    }

    fun reviewedOpeningCategoryDependency(payload: Payload): Boolean = reviewedCategoryDependency(payload) ||
        when (payload) {
            is SetMembership, is SetMemberships -> true
            else -> false
        }

    fun isReviewedMembershipDecision(payload: Payload): Boolean = when (payload) {
        is ImportDecision -> payload.field?.kind == Field.MEMBERSHIP
        is ResolveConflict -> payload.field.kind == Field.MEMBERSHIP
        else -> false
    }

    private fun reviewedAppliedEditionMatch(editionId: String, payload: Payload): Boolean =
        reviewedEditionId(payload) == editionId ||
            reviewedOpeningCategoryDependency(payload) ||
            isReviewedMembershipDecision(payload) ||
            (payload is ClearHistory && (payload.scope.editionId == null || payload.scope.editionId == editionId)) ||
            (payload is RedactedActivity && payload.editionId == editionId)

    /**
     * Projects a title when the caller has indexed its complete admitted history and verified the global checkpoint.
     * Use full replay if pending operations or changes outside this title can affect its projection.
     */
    fun projectReviewedEdition(
        editionId: String,
        applied: List<Operation>,
        additions: List<Operation>,
        checkpoint: Map<String, Long>,
        cancelledOperationIds: Set<String> = emptySet(),
        contextTips: Map<Dot, Map<String, Long>>? = null,
    ): SyncState? = withIdentityHashMemo {
        val stream = applied.firstOrNull() ?: additions.firstOrNull()
        fun fits(operation: Operation): Boolean = stream != null &&
            operation.collectionId == stream.collectionId &&
            operation.stack == stream.stack &&
            operation.dataEpoch == stream.dataEpoch &&
            reviewedAppliedEditionMatch(editionId, operation.payload)

        val index = AppliedOperations()
        val accepted = applied.toMutableList()
        val prefix = checkpoint.toMutableMap()
        for (previous in applied) {
            if (!fits(previous) || previous.sequence > (prefix[previous.deviceId] ?: 0)) {
                return@withIdentityHashMemo null
            }
            index.add(previous)
        }
        for (operation in additions) {
            if (reviewedEditionId(operation.payload) != editionId ||
                !fits(operation) ||
                reviewedCategoryDependency(operation.payload) ||
                operation.operationId in index.byId ||
                !isCausallyAdmissible(operation, prefix, index, contextTips) ||
                operation.origin == Origin.INCOGNITO
            ) {
                return@withIdentityHashMemo null
            }
            try {
                operation.validate()
            } catch (_: IllegalArgumentException) {
                return@withIdentityHashMemo null
            }
            if (SemanticValidator.referenceProblem(operation, accepted, index) != null ||
                SemanticValidator.semanticError(operation, accepted, cancelledOperationIds, index) != null
            ) {
                return@withIdentityHashMemo null
            }
            index.add(operation)
            accepted += operation
            prefix[operation.deviceId] = operation.sequence
        }
        val projected = project(accepted, cancelledOperationIds)
        if (projected.history.suppressedOperationIds.any { it !in projected.history.redactedOperationIds } ||
            projected.history.invalidActivities.isNotEmpty()
        ) {
            return@withIdentityHashMemo null
        }
        scopedReviewedProjection(editionId, projected).copy(appliedOperationIds = index.byId.keys.toSortedSet())
    }

    private fun isCausallyAdmissible(
        operation: Operation,
        prefix: Map<String, Long>,
        index: AppliedOperations,
        contextTips: Map<Dot, Map<String, Long>>?,
    ): Boolean {
        if (operation.sequence != (prefix[operation.deviceId] ?: 0L) + 1L) return false
        if ((operation.context[operation.deviceId] ?: 0L) != operation.sequence - 1L) return false
        if (operation.context == prefix) return true
        // Without caller-verified global tip contexts, dots on other editions cannot be checked for closure.
        if (contextTips == null) return false
        for ((device, sequence) in operation.context) {
            if (sequence < 0L || sequence > (prefix[device] ?: 0L)) return false
            if (sequence == 0L) continue
            val dot = Dot(device, operation.stack, sequence)
            val tipContext = index.byDot[dot]?.context ?: contextTips[dot] ?: return false
            if (!tipContext.all { (writer, required) -> (operation.context[writer] ?: 0L) >= required }) {
                return false
            }
        }
        return true
    }

    interface ReviewedEditionSession {
        fun append(additions: List<Operation>, checkpoint: Map<String, Long>): Boolean
        fun project(): SyncState?
    }

    /** Keeps one title's admission index within a caller-owned transaction; discard after any failed append. */
    fun reviewedEditionSession(
        editionId: String,
        applied: List<Operation>,
        checkpoint: Map<String, Long>,
        cancelledOperationIds: Set<String> = emptySet(),
    ): ReviewedEditionSession? = withIdentityHashMemo {
        var stream = applied.firstOrNull()
        fun fits(operation: Operation): Boolean = stream?.let {
            operation.collectionId == it.collectionId &&
                operation.stack == it.stack &&
                operation.dataEpoch == it.dataEpoch &&
                reviewedAppliedEditionMatch(editionId, operation.payload)
        } == true

        val index = AppliedOperations()
        val accepted = applied.toMutableList()
        val prefix = checkpoint.toMutableMap()
        val historyImports = applied.mapNotNullTo(mutableSetOf()) {
            (it.payload as? ImportDecision)?.takeIf { decision -> decision.activity != null }?.let { decision ->
                decision.importSourceId to decision.decisionId
            }
        }
        for (previous in applied) {
            if (!fits(previous) || previous.sequence > (prefix[previous.deviceId] ?: 0)) {
                return@withIdentityHashMemo null
            }
            index.add(previous)
        }
        object : ReviewedEditionSession {
            private var usable = true
            private var dirty = true
            private var cached: SyncState? = null

            override fun append(additions: List<Operation>, checkpoint: Map<String, Long>): Boolean =
                withIdentityHashMemo {
                    if (!usable || prefix != checkpoint) {
                        usable = false
                        return@withIdentityHashMemo false
                    }
                    var checkHistory = false
                    for (operation in additions) {
                        if (stream == null) stream = operation
                        if (reviewedEditionId(operation.payload) != editionId ||
                            !fits(operation) ||
                            reviewedCategoryDependency(operation.payload) ||
                            operation.operationId in index.byId ||
                            operation.context != prefix ||
                            operation.origin == Origin.INCOGNITO
                        ) {
                            usable = false
                            return@withIdentityHashMemo false
                        }
                        try {
                            operation.validate()
                        } catch (_: IllegalArgumentException) {
                            usable = false
                            return@withIdentityHashMemo false
                        }
                        if (SemanticValidator.referenceProblem(operation, accepted, index) != null ||
                            SemanticValidator.semanticError(operation, accepted, cancelledOperationIds, index) != null
                        ) {
                            usable = false
                            return@withIdentityHashMemo false
                        }
                        when (val payload = operation.payload) {
                            is DeclareEdition, is DeclareItem -> Unit
                            is ImportDecision -> {
                                val receipt = payload.importSourceId to payload.decisionId
                                checkHistory = checkHistory || payload.activity != null || receipt in historyImports
                                if (payload.activity != null) historyImports += receipt
                            }
                            else -> checkHistory = true
                        }
                        index.add(operation)
                        accepted += operation
                        prefix[operation.deviceId] = operation.sequence
                        dirty = true
                    }
                    // History collisions can suppress a prefix that a later chunk would otherwise hide.
                    !checkHistory || project() != null
                }

            override fun project(): SyncState? = withIdentityHashMemo {
                if (!usable) return@withIdentityHashMemo null
                if (!dirty) return@withIdentityHashMemo cached
                val projected = SyncReducer.project(accepted, cancelledOperationIds)
                if (projected.history.suppressedOperationIds.any { it !in projected.history.redactedOperationIds } ||
                    projected.history.invalidActivities.isNotEmpty()
                ) {
                    usable = false
                    return@withIdentityHashMemo null
                }
                scopedReviewedProjection(
                    editionId,
                    projected,
                ).copy(appliedOperationIds = index.byId.keys.toSortedSet()).also {
                    cached = it
                    dirty = false
                }
            }
        }
    }

    private fun scopedReviewedProjection(editionId: String, state: SyncState): SyncState {
        // Other titles' memberships contribute to global category deletion and conflict information.
        val organization = state.organization.copy(
            registers = state.organization.registers.filterKeys {
                it.kind != Field.MEMBERSHIP || it.editionId == editionId
            },
            membershipSelectionHeads = state.organization.membershipSelectionHeads.filterKeys { it == editionId },
        )
        val history = state.history.copy(
            importDecisions = emptyMap(),
            importDecisionHashes = emptyMap(),
        )
        return state.copy(
            registers = state.registers.filterKeys { it.kind != Field.MEMBERSHIP || it.editionId == editionId },
            editionCycles = state.editionCycles.filterKeys { it == editionId },
            organization = organization,
            history = history,
        )
    }

    private fun reduceWithoutIdentityMemo(
        operations: Collection<Operation>,
        cancelledOperationIds: Set<String>,
        indexed: Boolean,
        progress: OpeningProgress? = null,
    ): SyncState {
        require(operations.none { it.operationId in cancelledOperationIds && it.payload !is RedactedActivity }) {
            "Cancellation requires a technical projection"
        }
        val byId = linkedMapOf<String, Operation>()
        operations.forEach { operation ->
            val previous = byId.putIfAbsent(operation.operationId, operation)
            require(previous == null || previous == operation) { "operation-id-collision" }
        }
        val unique = byId.values
        val dots = hashSetOf<Dot>()
        require(unique.all { dots.add(it.dot) }) { "dot-collision" }
        val first = unique.firstOrNull()
        require(
            first == null ||
                unique.all {
                    it.collectionId == first.collectionId && it.stack == first.stack && it.dataEpoch == first.dataEpoch
                },
        ) { "mixed-stream" }
        val rejected = sortedMapOf<String, String>()
        val remaining = unique.filter { operation ->
            progress?.step()
            try {
                operation.validate()
                require(operation.origin != Origin.INCOGNITO) { "private-operation" }
                true
            } catch (error: IllegalArgumentException) {
                rejected[operation.operationId] = error.message ?: "invalid-operation"
                false
            }
        }.associateBy { it.operationId }.toMutableMap()
        val applied = mutableListOf<Operation>()
        val prefix = mutableMapOf<String, Long>()
        val queue = if (indexed) CausalReplayQueue(remaining.values, prefix) else null
        val appliedIndex = if (indexed) AppliedOperations() else null
        while (true) {
            val ready = queue?.nextWave() ?: remaining.values.filter { operation ->
                operation.context.all { (device, sequence) -> (prefix[device] ?: 0) >= sequence } &&
                    operation.sequence == (prefix[operation.deviceId] ?: 0) + 1
            }.sortedBy { it.operationId }
            if (ready.isEmpty()) break
            var progressed = false
            ready.forEach { operation ->
                progress?.step()
                val referenceProblem = SemanticValidator.referenceProblem(operation, applied, appliedIndex)
                if (referenceProblem?.error == "pending-reference") {
                    queue?.waitForReference(operation, referenceProblem.identity)
                    return@forEach
                }
                progressed = true
                remaining.remove(operation.operationId)
                val error = referenceProblem?.error
                    ?: SemanticValidator.semanticError(operation, applied, cancelledOperationIds, appliedIndex)
                if (error != null) {
                    rejected[operation.operationId] = error
                } else {
                    applied += operation
                    if (queue != null) appliedIndex?.add(operation, queue::acceptedProof)
                    prefix[operation.deviceId] = operation.sequence
                    queue?.accepted(operation)
                }
            }
            if (!progressed) break
        }
        val pendingByDot = remaining.values.associateBy { it.dot }
        if (indexed) {
            cyclicOperations(pendingByDot, progress).forEach { rejected[it] = "causal-cycle" }
        } else {
            fun cyclic(operation: Operation, path: Set<String>): Boolean {
                if (operation.operationId in path) return true
                return operation.context.any { (device, sequence) ->
                    val dependency = pendingByDot[Dot(device, operation.stack, sequence)]
                    dependency != null && cyclic(dependency, path + operation.operationId)
                }
            }
            remaining.values.filter { cyclic(it, emptySet()) }.forEach {
                rejected[it.operationId] = "causal-cycle"
            }
        }
        rejected.keys.forEach(remaining::remove)
        return project(applied, cancelledOperationIds, progress).copy(
            appliedOperationIds = applied.mapTo(sortedSetOf()) { it.operationId },
            pendingOperationIds = remaining.keys.toSortedSet(),
            rejected = rejected,
        )
    }

    private fun cyclicOperations(
        pendingByDot: Map<Dot, Operation>,
        progress: OpeningProgress?,
    ): Set<String> {
        val reachesCycle = mutableMapOf<String, Boolean>()
        val active = mutableSetOf<String>()
        val path = ArrayDeque<Pair<String, Iterator<Dot>>>()
        fun visit(operation: Operation) {
            active += operation.operationId
            val dependencies = operation.context.asSequence()
                .map { (device, sequence) -> Dot(device, operation.stack, sequence) }
            path.addLast(operation.operationId to dependencies.iterator())
        }
        pendingByDot.values.forEach { operation ->
            if (operation.operationId in reachesCycle) return@forEach
            visit(operation)
            while (path.isNotEmpty()) {
                progress?.step()
                val (id, dependencies) = path.last()
                if (!dependencies.hasNext()) {
                    reachesCycle[id] = false
                    active.remove(id)
                    path.removeLast()
                    continue
                }
                val dependency = pendingByDot[dependencies.next()] ?: continue
                val dependencyId = dependency.operationId
                if (dependencyId in active || reachesCycle[dependencyId] == true) {
                    path.forEach { (ancestor, _) -> reachesCycle[ancestor] = true }
                    active.clear()
                    path.clear()
                } else if (dependencyId !in reachesCycle) {
                    visit(dependency)
                }
            }
        }
        return reachesCycle.filterValues { it }.keys
    }

    private class CausalReplayQueue(operations: Collection<Operation>, private val prefix: Map<String, Long>) {
        private val byDot = operations.associateByTo(mutableMapOf()) { it.dot }
        private val dependencies = mutableMapOf<Dot, MutableList<Operation>>()
        private val missingCounts = mutableMapOf<String, Int>()
        private val ready = mutableListOf<Operation>()
        private val waitingForReferences = mutableMapOf<ReferenceIdentity, MutableList<Operation>>()
        private val waitingForCanonicalReferences = mutableListOf<Operation>()

        init {
            operations.filter { it.sequence == 1L }.forEach { operation ->
                byDot.remove(operation.dot)
                watch(operation)
            }
        }

        private fun watch(operation: Operation) {
            val missing = operation.context.filter { (device, sequence) -> (prefix[device] ?: 0) < sequence }
            if (missing.isEmpty()) {
                ready += operation
            } else {
                missingCounts[operation.operationId] = missing.size
                missing.forEach { (device, sequence) ->
                    dependencies.getOrPut(Dot(device, operation.stack, sequence)) { mutableListOf() } += operation
                }
            }
        }

        fun accepted(operation: Operation) {
            dependencies.remove(operation.dot).orEmpty().forEach { waiting ->
                val count = missingCounts.getValue(waiting.operationId)
                if (count == 1) {
                    missingCounts.remove(waiting.operationId)
                    ready += waiting
                } else {
                    missingCounts[waiting.operationId] = count - 1
                }
            }
            byDot.remove(operation.dot.copy(sequence = operation.sequence + 1))?.let(::watch)
        }

        // A new tip or proof becomes eligible in the next sorted wave, even when found in the middle of this one.
        fun nextWave(): List<Operation> = ready.sortedBy { it.operationId }.also { ready.clear() }

        fun waitForReference(operation: Operation, identity: ReferenceIdentity?) {
            if (identity == null) {
                waitingForCanonicalReferences += operation
            } else {
                waitingForReferences.getOrPut(identity) { mutableListOf() } += operation
            }
        }

        fun acceptedProof(identity: ReferenceIdentity?) {
            if (identity == null) {
                waitingForReferences.values.forEach(ready::addAll)
                waitingForReferences.clear()
            } else {
                ready.addAll(waitingForReferences.remove(identity).orEmpty())
            }
            ready.addAll(waitingForCanonicalReferences)
            waitingForCanonicalReferences.clear()
        }
    }

    // Preserved for reflection-based contract tests (`CanonicalIdentityFastPathTest`, `HashMemoPerformanceTest`).
    @Suppress("unused")
    private fun canonicalize(operations: List<Operation>): CanonicalOperations =
        AliasTopology.canonicalize(operations)

    // Preserved for reflection-based contract test (`IdentityLookupDemandIndexTest`).
    @Suppress("unused")
    private fun semanticError(
        operation: Operation,
        applied: List<Operation>,
        cancelledOperationIds: Set<String>,
    ): String? = SemanticValidator.semanticError(operation, applied, cancelledOperationIds, null)

    internal fun project(
        rawOperations: List<Operation>,
        cancelledOperationIds: Set<String> = emptySet(),
    ): SyncState = project(rawOperations, cancelledOperationIds, progress = null)

    private fun project(
        rawOperations: List<Operation>,
        cancelledOperationIds: Set<String>,
        progress: OpeningProgress?,
    ): SyncState {
        val raw = progress?.view(rawOperations) ?: rawOperations
        val importHashes = HashMap<String, String>()
        for (operation in raw) {
            val decision = operation.payload as? ImportDecision ?: continue
            importHashes[operation.operationId] = SyncWire.payloadHash(decision)
        }
        val normalized = AliasTopology.canonicalize(raw)
        val operations = progress?.view(normalized.operations) ?: normalized.operations
        val editionAliases = normalized.editions
        val itemAliases = normalized.items
        fun edition(id: String) = editionAliases[id] ?: id
        fun item(id: String) = itemAliases[id] ?: id

        val editionIds = HashSet<String>()
        val items = LinkedHashMap<String, String>()
        val editionResets = HashMap<String, MutableList<Operation>>()
        val itemResets = HashMap<Pair<String, String>, MutableList<Operation>>()

        for (op in operations) {
            when (val p = op.payload) {
                is DeclareEdition -> editionIds.add(edition(p.key.id))
                is DeclareItem -> {
                    val parent = edition(p.key.editionId)
                    editionIds.add(parent)
                    items[item(p.key.id)] = parent
                }
                is SetFavorite -> editionIds.add(edition(p.editionId))
                is SetBookmark -> editionIds.add(edition(p.editionId))
                is SetFiller -> editionIds.add(edition(p.editionId))
                is Advance -> {
                    val parent = edition(p.editionId)
                    editionIds.add(parent)
                    items[item(p.itemId)] = parent
                }
                is Reposition -> {
                    val parent = edition(p.editionId)
                    editionIds.add(parent)
                    items[item(p.itemId)] = parent
                }
                is SetCompletion -> {
                    val parent = edition(p.editionId)
                    editionIds.add(parent)
                    items[item(p.itemId)] = parent
                }
                is SelectContinue -> {
                    val parent = edition(p.editionId)
                    editionIds.add(parent)
                    items[item(p.itemId)] = parent
                }
                is ResetProgress -> {
                    val parent = edition(p.editionId)
                    editionIds.add(parent)
                    val child = p.itemId
                    if (child == null) {
                        editionResets.getOrPut(parent) { mutableListOf() }.add(op)
                    } else {
                        val canonChild = item(child)
                        items[canonChild] = parent
                        itemResets.getOrPut(parent to canonChild) { mutableListOf() }.add(op)
                    }
                }
                is ImportDecision -> p.field?.let { field ->
                    val parent = field.editionId?.let(::edition)
                    if (parent != null) {
                        editionIds.add(parent)
                        field.itemId?.let { child ->
                            items[item(child)] = parent
                        }
                    }
                }
                else -> Unit
            }
        }

        val first = operations.firstOrNull()
        val editionCycles = editionIds.associateWith { id ->
            progress?.step()
            var current = ProgressCycles.editionRoot(first!!.collectionId, first.stack, id)
            val bases = editionResets[id].orEmpty().mapTo(hashSetOf()) {
                (it.payload as ResetProgress).base.editionCycleId
            }
            repeat(bases.size) {
                if (current !in bases) return@repeat
                current = ProgressCycles.editionSuccessor(first.collectionId, first.stack, id, current)
            }
            current
        }
        val itemCycles = items.mapValues { (id, parent) ->
            progress?.step()
            val title = editionCycles.getValue(parent)
            var current = ProgressCycles.itemRoot(title, id)
            val bases = itemResets[parent to id].orEmpty().mapNotNullTo(hashSetOf()) {
                (it.payload as ResetProgress).base.takeIf { base -> base.editionCycleId == title }?.itemCycleId
            }
            repeat(bases.size) {
                if (current !in bases) return@repeat
                current = ProgressCycles.itemSuccessor(
                    first!!.collectionId,
                    first.stack,
                    parent,
                    id,
                    CycleRef(title, current),
                )
            }
            CycleRef(title, current)
        }

        val writes = LinkedHashMap<FieldRef, MutableList<RegisterWrite<Value>>>()
        fun write(field: FieldRef, operation: Operation, value: Value, basis: Set<String> = operation.basis) {
            writes.getOrPut(field) { mutableListOf() }.add(RegisterWrite(operation, value, basis))
        }
        for (op in operations) {
            when (val p = op.payload) {
                is SetFavorite -> write(FieldRef(Field.FAVORITE, edition(p.editionId)), op, Value.BooleanValue(p.value))
                is SetBookmark -> write(
                    FieldRef(Field.BOOKMARK, edition(p.editionId), item(p.itemId)),
                    op,
                    Value.BooleanValue(p.value),
                )
                is SetFiller -> write(
                    FieldRef(Field.FILLER, edition(p.editionId), item(p.itemId)),
                    op,
                    Value.BooleanValue(p.value),
                )
                is SetCompletion -> if (p.cycle == itemCycles[item(p.itemId)]) {
                    write(
                        FieldRef(Field.COMPLETION, edition(p.editionId), item(p.itemId), cycle = p.cycle),
                        op,
                        Value.BooleanValue(p.value),
                    )
                }
                is Advance -> if (p.cycle == itemCycles[item(p.itemId)]) {
                    write(
                        FieldRef(Field.POSITION, edition(p.editionId), item(p.itemId), cycle = p.cycle),
                        op,
                        Value.PositionValue(p.position, p.branchId),
                    )
                    write(
                        FieldRef(
                            Field.CONTINUE,
                            edition(p.editionId),
                            cycle = CycleRef(p.cycle.editionCycleId, "continue"),
                        ),
                        op,
                        Value.NullableIdValue(item(p.itemId)),
                        p.continuationBasis,
                    )
                }
                is Reposition -> if (p.cycle == itemCycles[item(p.itemId)]) {
                    write(
                        FieldRef(Field.POSITION, edition(p.editionId), item(p.itemId), cycle = p.cycle),
                        op,
                        Value.PositionValue(p.position, p.branchId),
                    )
                    write(
                        FieldRef(
                            Field.CONTINUE,
                            edition(p.editionId),
                            cycle = CycleRef(p.cycle.editionCycleId, "continue"),
                        ),
                        op,
                        Value.NullableIdValue(item(p.itemId)),
                        p.continuationBasis,
                    )
                }
                is SelectContinue -> if (p.cycle == itemCycles[item(p.itemId)]) {
                    write(
                        FieldRef(
                            Field.CONTINUE,
                            edition(p.editionId),
                            cycle = CycleRef(p.cycle.editionCycleId, "continue"),
                        ),
                        op,
                        Value.NullableIdValue(item(p.itemId)),
                    )
                }
                is ResolveConflict -> if (ProgressReducer.activeField(p.field, editionCycles, itemCycles)) {
                    write(p.field, op, p.choice)
                }
                is ImportDecision -> if (p.field != null &&
                    p.choice != null &&
                    ProgressReducer.activeField(p.field, editionCycles, itemCycles)
                ) {
                    write(p.field, op, p.choice, p.previewBasis)
                }
                else -> Unit
            }
        }

        val lineages by lazy(LazyThreadSafetyMode.NONE) { ProgressLineages(operations) }
        val registers = writes.mapValuesTo(LinkedHashMap(writes.size * 2)) { (field, entries) ->
            val register = reduceRegister(field, entries, importHashes)
            if (field.kind == Field.POSITION) {
                ProgressReducer.consolidateProgress(field, register, lineages)
            } else {
                register
            }
        }
        val activeEditionResetIds = editionResets.mapValues { (parent, resets) ->
            resets.mapNotNull { operation ->
                val reset = operation.payload as ResetProgress
                val successor = ProgressCycles.editionSuccessor(
                    operation.collectionId,
                    operation.stack,
                    parent,
                    reset.base.editionCycleId,
                )
                if (successor == editionCycles[parent]) operation.operationId else null
            }
        }
        for ((child, cycle) in itemCycles) {
            val parent = items.getValue(child)
            val titleResets = activeEditionResetIds[parent].orEmpty()
            val childResets = itemResets[parent to child].orEmpty()
            if (titleResets.isEmpty() && childResets.isEmpty()) continue
            val resetIds = titleResets.toSortedSet()
            for (operation in childResets) {
                val reset = operation.payload as ResetProgress
                if (reset.base.editionCycleId == cycle.editionCycleId &&
                    ProgressCycles.itemSuccessor(
                        operation.collectionId,
                        operation.stack,
                        parent,
                        child,
                        reset.base,
                    ) == cycle.itemCycleId
                ) {
                    resetIds.add(operation.operationId)
                }
            }
            if (resetIds.isNotEmpty()) {
                val positionField = FieldRef(Field.POSITION, parent, child, cycle = cycle)
                val initialPosition = when (first!!.stack) {
                    Stack.MANGA -> Position.Pages(0)
                    Stack.ANIME -> Position.Milliseconds(0)
                }
                registers.putIfAbsent(
                    positionField,
                    registerState(
                        positionField,
                        listOf(
                            Candidate<Value>(
                                Value.PositionValue(initialPosition, ProgressCycles.forwardBranch(cycle)),
                                resetIds,
                                setOf(ProgressCycles.forwardBranch(cycle)),
                            ),
                        ),
                    ),
                )
                val completionField = FieldRef(Field.COMPLETION, parent, child, cycle = cycle)
                registers.putIfAbsent(
                    completionField,
                    registerState(completionField, listOf(Candidate<Value>(Value.BooleanValue(false), resetIds))),
                )
            }
        }

        val organization = OrganizationReducer.reduce(operations, editionAliases, itemAliases, importHashes)
        registers.putAll(organization.registers)
        val history = HistoryReducer.reduce(
            operations,
            editionAliases,
            itemAliases,
            importHashes,
            cancelledOperationIds,
        )
        val blocked = sortedSetOf<String>()
        for ((field, register) in registers) {
            if (register.conflictId != null && field.kind in CONTENT_CONFLICT_FIELDS) {
                field.editionId?.let(blocked::add)
            }
        }

        val editionDeclarations = LinkedHashMap<String, MutableMap<DeclareEdition, MutableSet<String>>>()
        val itemDeclarations = LinkedHashMap<String, MutableMap<DeclareItem, MutableSet<String>>>()
        for (op in operations) {
            when (val p = op.payload) {
                is DeclareEdition -> {
                    editionDeclarations
                        .getOrPut(edition(p.key.id)) { LinkedHashMap() }
                        .getOrPut(p) { sortedSetOf() }
                        .add(op.operationId)
                }
                is DeclareItem -> {
                    itemDeclarations
                        .getOrPut(item(p.key.id)) { LinkedHashMap() }
                        .getOrPut(p) { sortedSetOf() }
                        .add(op.operationId)
                }
                else -> Unit
            }
        }
        val editionsMap = editionDeclarations.mapValues { (_, byMeta) ->
            byMeta.map { (metadata, sources) -> Candidate(metadata, sources) }
                .sortedWith(CandidateProvenanceComparator)
        }
        val itemsMap = itemDeclarations.mapValues { (_, byMeta) ->
            byMeta.map { (metadata, sources) -> Candidate(metadata, sources) }
                .sortedWith(CandidateProvenanceComparator)
        }

        return SyncState(
            registers = registers,
            editionCycles = editionCycles,
            itemCycles = itemCycles,
            blockedEditions = blocked,
            editionAliases = editionAliases,
            itemAliases = itemAliases,
            appliedOperationIds = emptySet(),
            pendingOperationIds = emptySet(),
            rejected = emptyMap(),
            organization = organization,
            history = history,
            editions = editionsMap,
            items = itemsMap,
        )
    }

    private val CONTENT_CONFLICT_FIELDS = setOf(
        Field.POSITION,
        Field.COMPLETION,
        Field.BOOKMARK,
        Field.FILLER,
        Field.FAVORITE,
        Field.CONTINUE,
    )
}
