package aniyomi.domain.sync.causal

internal class StringDisjointSet {
    private val parent = HashMap<String, String>()

    val isEmpty: Boolean get() = parent.isEmpty()

    fun add(value: String) {
        parent.putIfAbsent(value, value)
    }

    fun find(value: String): String {
        var root = value
        var next = parent[root] ?: return value
        while (next != root) {
            root = next
            next = parent[root] ?: break
        }
        var current = value
        while (current != root) {
            val upper = parent[current] ?: break
            parent[current] = root
            current = upper
        }
        return root
    }

    fun union(left: String, right: String): String {
        add(left)
        add(right)
        val leftRoot = find(left)
        val rightRoot = find(right)
        if (leftRoot == rightRoot) return leftRoot
        val root = minOf(leftRoot, rightRoot)
        val child = if (root == leftRoot) rightRoot else leftRoot
        parent[child] = root
        return root
    }

    fun toSortedMap(): Map<String, String> {
        if (parent.isEmpty()) return emptyMap()
        val result = sortedMapOf<String, String>()
        for (key in parent.keys) {
            result[key] = find(key)
        }
        return result
    }
}

internal data class CanonicalOperations(
    val operations: List<Operation>,
    val editions: Map<String, String>,
    val items: Map<String, String>,
)

internal object AliasTopology {
    fun isIdentityRemapping(payload: Payload): Boolean = payload is AliasEdition || payload is AliasItem

    fun aliases(edges: List<Pair<String, String>>): Map<String, String> {
        if (edges.isEmpty()) return emptyMap()
        val dsu = StringDisjointSet()
        for ((left, right) in edges) {
            dsu.union(left, right)
        }
        return dsu.toSortedMap()
    }

    fun canonicalize(operations: List<Operation>): CanonicalOperations {
        if (operations.isEmpty()) return CanonicalOperations(emptyList(), emptyMap(), emptyMap())
        val needsIdentityRemapping = operations.any { isIdentityRemapping(it.payload) }
        if (!needsIdentityRemapping) return CanonicalOperations(operations.toList(), emptyMap(), emptyMap())

        val first = operations.first()
        val editionDsu = StringDisjointSet()
        val editions = HashSet<String>()
        val keys = mutableListOf<ItemKey>()
        val aliasItemOps = mutableListOf<AliasItem>()
        val redactedWithItem = mutableListOf<RedactedActivity>()
        val parents = HashMap<String, String>()
        val titleResetsByBase = HashMap<String, MutableList<ResetProgress>>()
        val itemResets = mutableListOf<ResetProgress>()

        for (operation in operations) {
            when (val p = operation.payload) {
                is DeclareEdition -> editions += p.key.id
                is DeclareItem -> {
                    editions += p.key.editionId
                    keys += p.key
                    parents[p.key.id] = p.key.editionId
                }
                is AliasEdition -> {
                    editionDsu.union(p.from.id, p.to.id)
                    editions += p.from.id
                    editions += p.to.id
                }
                is AliasItem -> {
                    aliasItemOps += p
                    keys += p.from
                    keys += p.to
                    parents[p.from.id] = p.from.editionId
                    parents[p.to.id] = p.to.editionId
                }
                is SetFavorite -> editions += p.editionId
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
                    if (p.itemId == null) {
                        titleResetsByBase.getOrPut(p.base.editionCycleId) { mutableListOf() }.add(p)
                    } else {
                        itemResets.add(p)
                    }
                }
                is RecordActivity -> {
                    keys += p.item
                    parents[p.item.id] = p.item.editionId
                }
                is ImportDecision -> {
                    p.activity?.item?.let { itemKey ->
                        keys += itemKey
                        parents[itemKey.id] = itemKey.editionId
                    }
                }
                is RedactedActivity -> {
                    p.editionId?.let { parent ->
                        p.itemId?.let { child ->
                            parents[child] = parent
                            redactedWithItem += p
                        }
                    }
                }
                else -> Unit
            }
        }
        editions += parents.values

        val editionAliases = editionDsu.toSortedMap()
        fun edition(id: String): String = editionAliases[id] ?: id

        val itemDsu = StringDisjointSet()
        for (marker in redactedWithItem) {
            val parent = requireNotNull(marker.editionId)
            val child = requireNotNull(marker.itemId)
            val canonical = itemIdentity(edition(parent), requireNotNull(marker.itemUrlHash))
            if (child != canonical) itemDsu.union(child, canonical)
        }
        for (alias in aliasItemOps) {
            itemDsu.union(alias.from.id, alias.to.id)
        }
        for (key in keys) {
            val canonical = ItemKey(edition(key.editionId), key.url).id
            if (key.id != canonical) itemDsu.union(key.id, canonical)
        }
        val itemAliases = itemDsu.toSortedMap()
        fun item(id: String): String = itemAliases[id] ?: id

        val titleCycles = HashMap<String, MutableSet<String>>(editions.size * 2)
        val cycles = HashMap<String, String>(editions.size * 2 + parents.size * 2)
        for (id in editions) {
            val rawRoot = ProgressCycles.editionRoot(first.collectionId, first.stack, id)
            titleCycles[id] = mutableSetOf(rawRoot)
            cycles[rawRoot] = ProgressCycles.editionRoot(first.collectionId, first.stack, edition(id))
        }

        if (titleResetsByBase.isNotEmpty()) {
            val queue = ArrayDeque<String>()
            for (baseCycle in titleResetsByBase.keys) {
                if (baseCycle in cycles) queue.addLast(baseCycle)
            }
            while (queue.isNotEmpty()) {
                val baseCycle = queue.removeFirst()
                val canonicalBase = cycles[baseCycle] ?: continue
                val matchingResets = titleResetsByBase[baseCycle] ?: continue
                for (reset in matchingResets) {
                    val raw = ProgressCycles.editionSuccessor(
                        first.collectionId,
                        first.stack,
                        reset.editionId,
                        baseCycle,
                    )
                    titleCycles.getOrPut(reset.editionId) { mutableSetOf() }.add(raw)
                    if (raw !in cycles) {
                        cycles[raw] = ProgressCycles.editionSuccessor(
                            first.collectionId,
                            first.stack,
                            edition(reset.editionId),
                            canonicalBase,
                        )
                        if (raw in titleResetsByBase) {
                            queue.addLast(raw)
                        }
                    }
                }
            }
        }

        for ((child, parent) in parents) {
            val canonicalChild = item(child)
            for (title in titleCycles[parent].orEmpty()) {
                cycles[ProgressCycles.itemRoot(title, child)] = ProgressCycles.itemRoot(
                    cycles[title] ?: title,
                    canonicalChild,
                )
            }
        }

        if (itemResets.isNotEmpty()) {
            val itemResetsByBaseItem = HashMap<String, MutableList<ResetProgress>>()
            for (reset in itemResets) {
                if (reset.base.editionCycleId in cycles) {
                    itemResetsByBaseItem.getOrPut(reset.base.itemCycleId) { mutableListOf() }.add(reset)
                }
            }
            val queue = ArrayDeque<String>()
            for (baseItem in itemResetsByBaseItem.keys) {
                if (baseItem in cycles) queue.addLast(baseItem)
            }
            while (queue.isNotEmpty()) {
                val baseItemCycle = queue.removeFirst()
                val canonicalBaseItem = cycles[baseItemCycle] ?: continue
                val matchingResets = itemResetsByBaseItem[baseItemCycle] ?: continue
                for (reset in matchingResets) {
                    val title = cycles[reset.base.editionCycleId] ?: continue
                    val child = requireNotNull(reset.itemId)
                    val raw = ProgressCycles.itemSuccessor(
                        first.collectionId,
                        first.stack,
                        reset.editionId,
                        child,
                        reset.base,
                    )
                    if (raw !in cycles) {
                        cycles[raw] = ProgressCycles.itemSuccessor(
                            first.collectionId,
                            first.stack,
                            edition(reset.editionId),
                            item(child),
                            CycleRef(title, canonicalBaseItem),
                        )
                        if (raw in itemResetsByBaseItem) {
                            queue.addLast(raw)
                        }
                    }
                }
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
            is Value.SeasonParentValue -> value.copy(parentId = value.parentId?.let(::edition))
            is Value.IdsValue -> if (originalField.kind == Field.SEASON_ORDER) {
                value.copy(ids = value.ids.map(::edition).distinct())
            } else {
                value
            }
            else -> value
        }

        val normalizedOperations = operations.map { operation ->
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
        }
        return CanonicalOperations(normalizedOperations, editionAliases, itemAliases)
    }
}
