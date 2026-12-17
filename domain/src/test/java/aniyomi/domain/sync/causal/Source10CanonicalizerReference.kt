package aniyomi.domain.sync.causal

/** Frozen pre-fast-path body: SHA-256 7a7f25d564d50caec393ad95243d08aedc9ec9251b0b91cdf344f42230a1574b. */
internal object Source10CanonicalizerReference {
    data class CanonicalOperations(
        val operations: List<Operation>,
        val editions: Map<String, String>,
        val items: Map<String, String>,
    )

    fun canonicalize(operations: List<Operation>): CanonicalOperations {
        if (operations.isEmpty()) return CanonicalOperations(emptyList(), emptyMap(), emptyMap())
        val first = operations.first()
        val editionEdges = operations.mapNotNull { (it.payload as? AliasEdition)?.let { p -> p.from.id to p.to.id } }
        val editionAliases = aliases(editionEdges)
        fun edition(id: String) = editionAliases[id] ?: id
        val keys = operations.flatMap { operation ->
            when (val p = operation.payload) {
                is DeclareItem -> listOf(p.key)
                is AliasItem -> listOf(p.from, p.to)
                is RecordActivity -> listOf(p.item)
                is ImportDecision -> listOfNotNull(p.activity?.item)
                else -> emptyList()
            }
        }
        val retainedItemEdges = operations.mapNotNull { operation ->
            val marker = operation.payload as? RedactedActivity ?: return@mapNotNull null
            val parent = marker.editionId ?: return@mapNotNull null
            val child = requireNotNull(marker.itemId)
            val canonical = itemIdentity(edition(parent), requireNotNull(marker.itemUrlHash))
            if (child == canonical) null else child to canonical
        }
        val itemEdges = retainedItemEdges +
            operations.mapNotNull { (it.payload as? AliasItem)?.let { p -> p.from.id to p.to.id } } +
            keys.mapNotNull { key ->
                val canonical = ItemKey(edition(key.editionId), key.url).id
                if (key.id == canonical) null else key.id to canonical
            }
        val itemAliases = aliases(itemEdges)
        fun item(id: String) = itemAliases[id] ?: id
        val parents = keys.associate { it.id to it.editionId }.toMutableMap()
        val editions = editionEdges.flatMap { listOf(it.first, it.second) }.toMutableSet()
        operations.forEach { operation ->
            when (val p = operation.payload) {
                is DeclareEdition -> editions += p.key.id
                is SetFavorite -> editions += p.editionId
                is DeclareItem -> editions += p.key.editionId
                is Advance -> {
                    editions += p.editionId
                    parents[p.itemId] = p.editionId
                }
                is Reposition -> {
                    editions += p.editionId
                    parents[p.itemId] = p.editionId
                }
                is SetCompletion -> {
                    editions += p.editionId
                    parents[p.itemId] = p.editionId
                }
                is SelectContinue -> {
                    editions += p.editionId
                    parents[p.itemId] = p.editionId
                }
                is ResetProgress -> {
                    editions += p.editionId
                    p.itemId?.let { parents[it] = p.editionId }
                }
                is RedactedActivity -> p.editionId?.let { parent ->
                    p.itemId?.let { parents[it] = parent }
                }
                else -> Unit
            }
        }
        editions += parents.values
        val titleCycles = editions.associateWith { id ->
            mutableSetOf(ProgressCycles.editionRoot(first.collectionId, first.stack, id))
        }.toMutableMap()
        val cycles = mutableMapOf<String, String>()
        titleCycles.forEach { (id, roots) ->
            cycles[roots.single()] = ProgressCycles.editionRoot(first.collectionId, first.stack, edition(id))
        }
        val resets = operations.mapNotNull { it.payload as? ResetProgress }
        repeat(resets.size + 1) {
            resets.filter { it.itemId == null }.forEach { reset ->
                val base = cycles[reset.base.editionCycleId] ?: return@forEach
                val raw = ProgressCycles.editionSuccessor(
                    first.collectionId,
                    first.stack,
                    reset.editionId,
                    reset.base.editionCycleId,
                )
                cycles[raw] = ProgressCycles.editionSuccessor(
                    first.collectionId,
                    first.stack,
                    edition(reset.editionId),
                    base,
                )
                titleCycles.getOrPut(reset.editionId) { mutableSetOf() } += raw
            }
        }
        parents.forEach { (child, parent) ->
            titleCycles[parent].orEmpty().forEach { title ->
                cycles[ProgressCycles.itemRoot(title, child)] = ProgressCycles.itemRoot(
                    cycles[title] ?: title,
                    item(child),
                )
            }
        }
        repeat(resets.size + 1) {
            resets.filter { it.itemId != null }.forEach { reset ->
                val title = cycles[reset.base.editionCycleId] ?: return@forEach
                val baseItem = cycles[reset.base.itemCycleId] ?: return@forEach
                val child = requireNotNull(reset.itemId)
                val raw = ProgressCycles.itemSuccessor(
                    first.collectionId,
                    first.stack,
                    reset.editionId,
                    child,
                    reset.base,
                )
                cycles[raw] = ProgressCycles.itemSuccessor(
                    first.collectionId,
                    first.stack,
                    edition(reset.editionId),
                    item(child),
                    CycleRef(title, baseItem),
                )
            }
        }
        fun cycle(value: CycleRef) = CycleRef(
            cycles[value.editionCycleId] ?: value.editionCycleId,
            cycles[value.itemCycleId] ?: value.itemCycleId,
        )
        fun branch(id: String, previous: CycleRef): String = if (id == ProgressCycles.forwardBranch(previous)) {
            ProgressCycles.forwardBranch(cycle(previous))
        } else {
            id
        }
        fun field(value: FieldRef) = value.copy(
            editionId = value.editionId?.let(::edition),
            itemId = value.itemId?.let(::item),
            cycle = value.cycle?.let(::cycle),
        )
        fun value(value: Value, originalField: FieldRef): Value = when (value) {
            is Value.PositionValue -> value.copy(branchId = branch(value.branchId, requireNotNull(originalField.cycle)))
            is Value.NullableIdValue -> if (originalField.kind == Field.CONTINUE) {
                value.copy(id = value.id?.let(::item))
            } else {
                value
            }
            else -> value
        }
        return CanonicalOperations(
            operations.map { operation ->
                val payload = when (val p = operation.payload) {
                    is SetFavorite -> p.copy(editionId = edition(p.editionId))
                    is SetBookmark -> p.copy(editionId = edition(p.editionId), itemId = item(p.itemId))
                    is SetFiller -> p.copy(editionId = edition(p.editionId), itemId = item(p.itemId))
                    is SetCompletion -> p.copy(
                        editionId = edition(p.editionId),
                        itemId = item(p.itemId),
                        cycle = cycle(p.cycle),
                    )
                    is Advance -> p.copy(
                        editionId = edition(p.editionId),
                        itemId = item(p.itemId),
                        cycle = cycle(p.cycle),
                        branchId = branch(p.branchId, p.cycle),
                    )
                    is Reposition -> p.copy(
                        editionId = edition(p.editionId),
                        itemId = item(p.itemId),
                        cycle = cycle(p.cycle),
                    )
                    is SelectContinue -> p.copy(
                        editionId = edition(p.editionId),
                        itemId = item(p.itemId),
                        cycle = cycle(p.cycle),
                    )
                    is RecordActivity -> p.copy(cycle = cycle(p.cycle))
                    is RedactedActivity -> p.copy(validation = p.validation?.let { it.copy(cycle = cycle(it.cycle)) })
                    is ResetProgress -> p.copy(
                        editionId = edition(p.editionId),
                        itemId = p.itemId?.let(::item),
                        base = cycle(p.base),
                    )
                    is ResolveConflict -> p.copy(field = field(p.field), choice = value(p.choice, p.field))
                    is ImportDecision -> if (p.field != null && p.choice != null) {
                        p.copy(field = field(p.field), choice = value(p.choice, p.field))
                    } else {
                        p
                    }
                    else -> p
                }
                operation.copy(payload = payload)
            },
            editionAliases,
            itemAliases,
        )
    }

    private fun aliases(edges: List<Pair<String, String>>): Map<String, String> {
        val result = mutableMapOf<String, String>()
        edges.forEach { (left, right) ->
            val leftRoot = result[left] ?: left
            val rightRoot = result[right] ?: right
            val root = minOf(leftRoot, rightRoot)
            result.keys.toList().filter {
                result[it] == leftRoot || result[it] == rightRoot
            }.forEach { result[it] = root }
            result[left] = root
            result[right] = root
        }
        return result.toSortedMap()
    }
}
