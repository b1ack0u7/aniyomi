package aniyomi.domain.sync.causal

internal data class ReferenceIdentity(val id: String, val item: Boolean)

internal data class ReferenceProblem(val error: String, val identity: ReferenceIdentity? = null)

private data class ItemProofEntry(
    val itemId: String,
    val urlHash: String?,
    val operation: Operation,
)

private class EditionItemAliasIndex(private val canonEd: String) {
    private val itemDsu = StringDisjointSet()
    private val provedCanonicalItems = HashSet<String>()
    private val proofOpsByCanonicalItem = HashMap<String, MutableList<Operation>>()
    private val addedOpIds = HashSet<String>()

    fun addEntry(
        entry: ItemProofEntry,
        derivedItemToSourceRoot: HashMap<String, String>,
    ) {
        val urlHash = entry.urlHash
        if (urlHash != null) {
            val derived = itemIdentity(canonEd, urlHash)
            derivedItemToSourceRoot[derived] = canonEd
            if (entry.itemId != derived) {
                val oldRoot1 = itemDsu.find(entry.itemId)
                val oldRoot2 = itemDsu.find(derived)
                val newRoot = itemDsu.union(entry.itemId, derived)
                mergeBucket(oldRoot1, oldRoot2, newRoot)
            } else {
                itemDsu.add(entry.itemId)
            }
        } else {
            itemDsu.add(entry.itemId)
        }
        val root = itemDsu.find(entry.itemId)
        provedCanonicalItems.add(root)
        if (addedOpIds.add(entry.operation.operationId)) {
            proofOpsByCanonicalItem.getOrPut(root) { mutableListOf() }.add(entry.operation)
        }
    }

    fun addAliasItem(
        alias: AliasItem,
        operation: Operation,
        derivedItemToSourceRoot: HashMap<String, String>,
    ) {
        val fromDerived = itemIdentity(canonEd, alias.from.urlHash)
        val toDerived = itemIdentity(canonEd, alias.to.urlHash)
        derivedItemToSourceRoot[fromDerived] = canonEd
        derivedItemToSourceRoot[toDerived] = canonEd

        unionWithBuckets(alias.from.id, alias.to.id)
        if (alias.from.id != fromDerived) unionWithBuckets(alias.from.id, fromDerived)
        if (alias.to.id != toDerived) unionWithBuckets(alias.to.id, toDerived)

        val root = itemDsu.find(alias.from.id)
        provedCanonicalItems.add(root)
        if (addedOpIds.add(operation.operationId)) {
            proofOpsByCanonicalItem.getOrPut(root) { mutableListOf() }.add(operation)
        }
    }

    private fun unionWithBuckets(a: String, b: String) {
        val r1 = itemDsu.find(a)
        val r2 = itemDsu.find(b)
        if (r1 == r2) {
            itemDsu.add(a)
            return
        }
        val newRoot = itemDsu.union(a, b)
        mergeBucket(r1, r2, newRoot)
    }

    private fun mergeBucket(oldRoot1: String, oldRoot2: String, newRoot: String) {
        if (oldRoot1 == oldRoot2) return
        val wasProved = oldRoot1 in provedCanonicalItems || oldRoot2 in provedCanonicalItems
        if (wasProved) {
            provedCanonicalItems.add(newRoot)
        }
        val list1 = if (oldRoot1 != newRoot) proofOpsByCanonicalItem.remove(oldRoot1) else null
        val list2 = if (oldRoot2 != newRoot) proofOpsByCanonicalItem.remove(oldRoot2) else null
        if (list1 != null || list2 != null) {
            val target = proofOpsByCanonicalItem.getOrPut(newRoot) { mutableListOf() }
            list1?.let(target::addAll)
            list2?.let(target::addAll)
        }
    }

    fun isProved(itemId: String): Boolean = itemDsu.find(itemId) in provedCanonicalItems

    fun proofOpsFor(itemId: String): List<Operation> = proofOpsByCanonicalItem[itemDsu.find(itemId)].orEmpty()
}

internal class AppliedOperations {
    val byId = HashMap<String, Operation>()
    val byDot = HashMap<Dot, Operation>()

    private val editionDsu = StringDisjointSet()
    private val provedCanonicalEditions = HashSet<String>()
    private val aliasedEditionRoots = HashSet<String>()
    private val rawEditionsByRoot = HashMap<String, MutableList<String>>()
    private val aliasEditionOpsByRoot = HashMap<String, MutableList<Operation>>()
    private val allAliasEditionOps = mutableListOf<Operation>()

    private val itemDsu = StringDisjointSet()
    private val itemParentsByBaseItem = HashMap<String, MutableSet<String>>()
    private val itemProofOpsByItemId = HashMap<String, Operation>()
    private val seenProofItemIds = HashSet<String>()
    private val itemProofDetailsByRawEdition = HashMap<String, MutableList<ItemProofEntry>>()
    private val aliasItemOpsByRawEdition = HashMap<String, MutableList<Operation>>()
    private val editionItemIndexCache = HashMap<String, EditionItemAliasIndex>()
    private val derivedItemToSourceRoot = HashMap<String, String>()

    private val resetsByRawEdition = HashMap<String, MutableList<Operation>>()
    private val backwardsBranches = HashMap<String, MutableList<Operation>>()
    private val activities = HashMap<String, MutableList<Operation>>()
    private val contentOpsByRawEdition = HashMap<String, MutableList<Operation>>()
    private val membershipOpsByRawEdition = HashMap<String, MutableList<Operation>>()

    val categoryLifecycleOps = mutableListOf<Operation>()
    val associateCategoryOps = mutableListOf<Operation>()
    private val categoryDsu = StringDisjointSet()
    private val categoryClassMembers = HashMap<String, MutableSet<String>>()
    private val deletedCategoryRoots = HashSet<String>()
    private val categoryDeletionOpsByRaw = HashMap<String, MutableList<Operation>>()
    private val categoryLifecycleOpsByRaw = HashMap<String, MutableList<Operation>>()
    val seasonParentOps = mutableListOf<Operation>()
    val seasonOps = mutableListOf<Operation>()
    val organizationOps = mutableListOf<Operation>()

    var hasCategoryDeletions = false
        private set
    var remapsIdentities = false
        private set
    private var hasItemAliases = false

    fun add(operation: Operation, acceptedProof: ((ReferenceIdentity?) -> Unit)? = null) {
        byId[operation.operationId] = operation
        byDot[operation.dot] = operation
        val payload = operation.payload

        if (payload is AliasEdition) {
            remapsIdentities = true
            acceptedProof?.invoke(null)

            val r1 = editionDsu.find(payload.from.id)
            val r2 = editionDsu.find(payload.to.id)
            val newRoot = editionDsu.union(payload.from.id, payload.to.id)
            if (r1 != newRoot) aliasedEditionRoots.remove(r1)
            if (r2 != newRoot) aliasedEditionRoots.remove(r2)
            aliasedEditionRoots.add(newRoot)

            if (r1 != r2) {
                val list1 = rawEditionsByRoot.remove(r1) ?: mutableListOf(r1)
                val list2 = rawEditionsByRoot.remove(r2) ?: mutableListOf(r2)
                val merged = if (list1.size >= list2.size) {
                    list1.addAll(list2)
                    list1
                } else {
                    list2.addAll(list1)
                    list2
                }
                rawEditionsByRoot[newRoot] = merged

                val ops1 = aliasEditionOpsByRoot.remove(r1)
                val ops2 = aliasEditionOpsByRoot.remove(r2)
                val targetOps = aliasEditionOpsByRoot.getOrPut(newRoot) { mutableListOf() }
                ops1?.let(targetOps::addAll)
                ops2?.let(targetOps::addAll)
            } else {
                rawEditionsByRoot.getOrPut(newRoot) { mutableListOf(newRoot) }
            }
            aliasEditionOpsByRoot.getOrPut(newRoot) { mutableListOf() }.add(operation)
            allAliasEditionOps.add(operation)

            editionItemIndexCache.remove(r1)
            editionItemIndexCache.remove(r2)
            editionItemIndexCache.remove(newRoot)

            provedCanonicalEditions.remove(r1)
            provedCanonicalEditions.remove(r2)
            provedCanonicalEditions.add(newRoot)
            acceptedProof?.invoke(ReferenceIdentity(payload.from.id, item = false))
            acceptedProof?.invoke(ReferenceIdentity(payload.to.id, item = false))
        } else if (payload is DeclareEdition) {
            val root = editionDsu.find(payload.key.id)
            if (provedCanonicalEditions.add(root)) {
                acceptedProof?.invoke(ReferenceIdentity(payload.key.id, item = false))
                if (root != payload.key.id) {
                    acceptedProof?.invoke(ReferenceIdentity(root, item = false))
                }
            }
        }

        if (payload is AliasItem) {
            remapsIdentities = true
            hasItemAliases = true
            acceptedProof?.invoke(null)

            val r1 = itemDsu.find(payload.from.id)
            val r2 = itemDsu.find(payload.to.id)
            val newRoot = itemDsu.union(payload.from.id, payload.to.id)
            if (r1 != r2) {
                val p1 = if (r1 != newRoot) itemParentsByBaseItem.remove(r1) else null
                val p2 = if (r2 != newRoot) itemParentsByBaseItem.remove(r2) else null
                if (p1 != null || p2 != null) {
                    val target = itemParentsByBaseItem.getOrPut(newRoot) { mutableSetOf() }
                    p1?.let(target::addAll)
                    p2?.let(target::addAll)
                }
            }
            itemProofOpsByItemId.putIfAbsent(payload.from.id, operation)
            itemProofOpsByItemId.putIfAbsent(payload.to.id, operation)
            aliasItemOpsByRawEdition.getOrPut(payload.from.editionId) { mutableListOf() }.add(operation)

            val canonEd = editionDsu.find(payload.from.editionId)
            editionItemIndexCache[canonEd]?.addAliasItem(payload, operation, derivedItemToSourceRoot)
        }

        recordItemProofs(operation, payload, acceptedProof)

        val deletedCategoryId = when (payload) {
            is DeleteCategory -> payload.categoryId
            is ResolveConflict -> if (payload.field.kind == Field.CATEGORY_DELETED &&
                payload.choice == Value.BooleanValue(true)
            ) {
                payload.field.categoryId
            } else {
                null
            }
            is ImportDecision -> if (payload.field?.kind == Field.CATEGORY_DELETED &&
                payload.choice == Value.BooleanValue(true)
            ) {
                payload.field.categoryId
            } else {
                null
            }
            else -> null
        }
        if (deletedCategoryId != null) {
            hasCategoryDeletions = true
            categoryDsu.add(deletedCategoryId)
            val root = categoryDsu.find(deletedCategoryId)
            categoryClassMembers.getOrPut(root) { hashSetOf(root) }.add(deletedCategoryId)
            deletedCategoryRoots.add(root)
            categoryDeletionOpsByRaw.getOrPut(deletedCategoryId) { mutableListOf() }.add(operation)
        }
        if (isCategoryLifecycleOp(payload)) {
            categoryLifecycleOps += operation
            when (payload) {
                is CreateCategory -> indexCategoryLifecycleOp(payload.categoryId, operation)
                is EditCategory -> indexCategoryLifecycleOp(payload.categoryId, operation)
                is DeleteCategory -> indexCategoryLifecycleOp(payload.categoryId, operation)
                is SetMembership -> indexCategoryLifecycleOp(payload.categoryId, operation)
                is SetMemberships -> payload.categoryIds.forEach { indexCategoryLifecycleOp(it, operation) }
                is ResolveConflict -> payload.field.categoryId?.let { indexCategoryLifecycleOp(it, operation) }
                is ImportDecision -> payload.field?.categoryId?.let { indexCategoryLifecycleOp(it, operation) }
                else -> Unit
            }
        }
        if (payload is AssociateCategories) {
            associateCategoryOps += operation
            val iter = payload.categoryIds.iterator()
            if (iter.hasNext()) {
                val first = iter.next()
                ensureCategoryClassMember(first)
                while (iter.hasNext()) {
                    val next = iter.next()
                    ensureCategoryClassMember(next)
                    val leftRoot = categoryDsu.find(first)
                    val rightRoot = categoryDsu.find(next)
                    if (leftRoot != rightRoot) {
                        val mergedRoot = categoryDsu.union(leftRoot, rightRoot)
                        val absorbedRoot = if (mergedRoot == leftRoot) rightRoot else leftRoot
                        val mergedSet = categoryClassMembers.getOrPut(mergedRoot) { hashSetOf(mergedRoot) }
                        categoryClassMembers.remove(absorbedRoot)?.let(mergedSet::addAll)
                        if (deletedCategoryRoots.remove(absorbedRoot)) {
                            deletedCategoryRoots.add(mergedRoot)
                        }
                    }
                }
            }
        }
        if (isSeasonParentOp(payload)) seasonParentOps += operation
        if (isSeasonOp(payload)) seasonOps += operation
        if (isOrganizationOp(payload)) organizationOps += operation

        contentEditionId(payload)?.let { edition ->
            contentOpsByRawEdition.getOrPut(edition) { mutableListOf() } += operation
        }
        if (payload is AliasItem) {
            contentOpsByRawEdition.getOrPut(payload.from.editionId) { mutableListOf() } += operation
        } else if (payload is RecordActivity) {
            contentOpsByRawEdition.getOrPut(payload.item.editionId) { mutableListOf() } += operation
        } else if (payload is RedactedActivity) {
            payload.editionId?.let { contentOpsByRawEdition.getOrPut(it) { mutableListOf() } += operation }
        } else if (payload is ImportDecision) {
            payload.activity?.item?.editionId?.let {
                contentOpsByRawEdition.getOrPut(it) { mutableListOf() } +=
                    operation
            }
        }

        when (payload) {
            is SetMembership -> membershipOpsByRawEdition.getOrPut(payload.editionId) { mutableListOf() } += operation
            is SetMemberships -> membershipOpsByRawEdition.getOrPut(payload.editionId) { mutableListOf() } += operation
            is ResolveConflict -> if (payload.field.kind == Field.MEMBERSHIP) {
                payload.field.editionId?.let { membershipOpsByRawEdition.getOrPut(it) { mutableListOf() } += operation }
            }
            is ImportDecision -> if (payload.field?.kind == Field.MEMBERSHIP) {
                payload.field.editionId?.let { membershipOpsByRawEdition.getOrPut(it) { mutableListOf() } += operation }
            }
            is ResetProgress -> resetsByRawEdition.getOrPut(payload.editionId) { mutableListOf() } += operation
            is Reposition -> backwardsBranches.getOrPut(payload.branchId) { mutableListOf() } += operation
            is RecordActivity -> activities.getOrPut(payload.activityId) { mutableListOf() } += operation
            is RedactedActivity -> activities.getOrPut(payload.activityId) { mutableListOf() } += operation
            else -> Unit
        }
        if (payload is ImportDecision) {
            (payload.choice as? Value.PositionValue)?.branchId?.let { branch ->
                backwardsBranches.getOrPut(branch) { mutableListOf() } += operation
            }
        }
    }

    private fun recordItemProofs(
        operation: Operation,
        payload: Payload,
        acceptedProof: ((ReferenceIdentity?) -> Unit)?,
    ) {
        when (payload) {
            is DeclareItem -> addSingleItemProof(
                operation,
                payload.key.editionId,
                payload.key.id,
                payload.key.urlHash,
                acceptedProof,
            )
            is AliasItem -> {
                addSingleItemProof(
                    operation,
                    payload.from.editionId,
                    payload.from.id,
                    payload.from.urlHash,
                    acceptedProof,
                    skipCacheUpdate = true,
                )
                addSingleItemProof(
                    operation,
                    payload.to.editionId,
                    payload.to.id,
                    payload.to.urlHash,
                    acceptedProof,
                    skipCacheUpdate = true,
                )
            }
            is RecordActivity -> addSingleItemProof(
                operation,
                payload.item.editionId,
                payload.item.id,
                payload.item.urlHash,
                acceptedProof,
            )
            is ImportDecision -> payload.activity?.item?.let {
                addSingleItemProof(operation, it.editionId, it.id, it.urlHash, acceptedProof)
            }
            is RedactedActivity -> {
                val parent = payload.editionId
                val child = payload.itemId
                if (parent != null && child != null) {
                    addSingleItemProof(operation, parent, child, payload.itemUrlHash, acceptedProof)
                }
            }
            else -> Unit
        }
    }

    private fun addSingleItemProof(
        operation: Operation,
        parent: String,
        child: String,
        urlHash: String?,
        acceptedProof: ((ReferenceIdentity?) -> Unit)?,
        skipCacheUpdate: Boolean = false,
    ) {
        val baseRoot = itemDsu.find(child)
        val parents = itemParentsByBaseItem.getOrPut(baseRoot) { mutableSetOf() }
        if (parents.add(parent)) {
            acceptedProof?.invoke(ReferenceIdentity(child, item = true))
        }
        if (seenProofItemIds.add(child)) {
            itemProofOpsByItemId[child] = operation
            val entry = ItemProofEntry(child, urlHash, operation)
            itemProofDetailsByRawEdition.getOrPut(parent) { mutableListOf() }.add(entry)
            val canonEd = editionDsu.find(parent)
            if (canonEd in aliasedEditionRoots) {
                if (!skipCacheUpdate) {
                    editionItemIndexCache[canonEd]?.addEntry(entry, derivedItemToSourceRoot)
                }
                if (urlHash != null) {
                    val derived = itemIdentity(canonEd, urlHash)
                    derivedItemToSourceRoot[derived] = canonEd
                    if (derived != child) {
                        acceptedProof?.invoke(ReferenceIdentity(derived, item = true))
                    }
                }
            }
        }
    }

    fun canonicalEdition(editionId: String): String = editionDsu.find(editionId)

    fun isEditionProved(editionId: String): Boolean = editionDsu.find(editionId) in provedCanonicalEditions

    fun isEditionAliased(editionId: String): Boolean = editionDsu.find(editionId) in aliasedEditionRoots

    fun checkItemTarget(editionId: String, itemId: String): ReferenceProblem? {
        val canonTargetEd = editionDsu.find(editionId)
        if (canonTargetEd !in provedCanonicalEditions) {
            return ReferenceProblem("pending-reference", ReferenceIdentity(canonTargetEd, item = false))
        }
        if (canonTargetEd !in aliasedEditionRoots) {
            val baseCanonItem = itemDsu.find(itemId)
            val parents = itemParentsByBaseItem[baseCanonItem]
            if (parents != null && parents.isNotEmpty()) {
                for (parent in parents) {
                    if (editionDsu.find(parent) != canonTargetEd) {
                        return SemanticValidator.wrongItemParent
                    }
                }
                return null
            }
            val otherRoot = derivedItemToSourceRoot[itemId]
            if (otherRoot != null && editionDsu.find(otherRoot) == otherRoot) {
                return SemanticValidator.wrongItemParent
            }
            return ReferenceProblem("pending-reference", ReferenceIdentity(itemId, item = true))
        }
        val itemIndex = itemIndexForAliasedEdition(canonTargetEd)
        if (itemIndex.isProved(itemId)) {
            val baseParents = itemParentsByBaseItem[itemDsu.find(itemId)]
            if (baseParents != null) {
                for (parent in baseParents) {
                    if (editionDsu.find(parent) != canonTargetEd) {
                        return SemanticValidator.wrongItemParent
                    }
                }
            }
            return null
        }
        val baseParents = itemParentsByBaseItem[itemDsu.find(itemId)]
        if (baseParents != null && baseParents.isNotEmpty()) {
            return SemanticValidator.wrongItemParent
        }
        val otherRoot = derivedItemToSourceRoot[itemId]
        if (otherRoot != null && editionDsu.find(otherRoot) == otherRoot && otherRoot != canonTargetEd) {
            return SemanticValidator.wrongItemParent
        }
        return ReferenceProblem("pending-reference", ReferenceIdentity(itemId, item = true))
    }

    private fun itemIndexForAliasedEdition(canonEd: String): EditionItemAliasIndex {
        editionItemIndexCache[canonEd]?.let { return it }
        val built = EditionItemAliasIndex(canonEd)
        val rawEditions = rawEditionsByRoot[canonEd]
        if (rawEditions != null) {
            for (rawEd in rawEditions) {
                val entries = itemProofDetailsByRawEdition[rawEd]
                if (entries != null) {
                    for (entry in entries) {
                        built.addEntry(entry, derivedItemToSourceRoot)
                    }
                }
                val aliasOps = aliasItemOpsByRawEdition[rawEd]
                if (aliasOps != null) {
                    for (op in aliasOps) {
                        built.addAliasItem(op.payload as AliasItem, op, derivedItemToSourceRoot)
                    }
                }
            }
        }
        editionItemIndexCache[canonEd] = built
        return built
    }

    fun resetsForEditionClass(editionId: String): List<ResetProgress> {
        val canonEd = editionDsu.find(editionId)
        val rawEditions = rawEditionsByRoot[canonEd]
        if (rawEditions == null) {
            return resetsByRawEdition[editionId].orEmpty().map { it.payload as ResetProgress }
        }
        val result = mutableListOf<ResetProgress>()
        for (rawEd in rawEditions) {
            val ops = resetsByRawEdition[rawEd] ?: continue
            for (op in ops) {
                result.add(op.payload as ResetProgress)
            }
        }
        return result
    }

    fun hasActiveActivity(activityId: String, cancelledOperationIds: Set<String>): Boolean {
        val list = activities[activityId] ?: return false
        for (previous in list) {
            when (val p = previous.payload) {
                is RecordActivity -> if (p.activityId == activityId) return true
                is RedactedActivity -> if (previous.operationId !in cancelledOperationIds &&
                    p.activityId == activityId
                ) {
                    return true
                }
                else -> Unit
            }
        }
        return false
    }

    fun hasBackwardBranch(
        editionId: String,
        itemId: String,
        cycle: CycleRef,
        primary: FieldRef?,
        branch: String,
    ): Boolean {
        val list = backwardsBranches[branch] ?: return false
        for (previous in list) {
            when (val prior = previous.payload) {
                is Reposition -> if (prior.editionId == editionId &&
                    prior.itemId == itemId &&
                    prior.cycle == cycle &&
                    prior.branchId == branch
                ) {
                    return true
                }
                is ImportDecision -> if (prior.field == primary &&
                    (prior.choice as? Value.PositionValue)?.branchId == branch
                ) {
                    return true
                }
                else -> Unit
            }
        }
        return false
    }

    private fun ensureCategoryClassMember(rawCategoryId: String) {
        categoryDsu.add(rawCategoryId)
        val root = categoryDsu.find(rawCategoryId)
        categoryClassMembers.getOrPut(root) { hashSetOf(root) }.add(rawCategoryId)
    }

    private fun indexCategoryLifecycleOp(rawCategoryId: String, operation: Operation) {
        ensureCategoryClassMember(rawCategoryId)
        categoryLifecycleOpsByRaw.getOrPut(rawCategoryId) { mutableListOf() }.add(operation)
    }

    fun hasCategoryDeletionInClasses(rawCategoryIds: Collection<String>): Boolean {
        if (!hasCategoryDeletions) return false
        for (id in rawCategoryIds) {
            if (categoryDsu.find(id) in deletedCategoryRoots) return true
        }
        return false
    }

    fun hasVisibleCategoryDeletionInReviewedBasis(
        operation: Operation,
        rawCategoryIds: Collection<String>,
        reviewed: Set<String>,
    ): Boolean {
        if (!hasCategoryDeletions || reviewed.isEmpty()) return false
        val visitedRoots = HashSet<String>(rawCategoryIds.size * 2)
        for (id in rawCategoryIds) {
            val root = categoryDsu.find(id)
            if (root !in deletedCategoryRoots || !visitedRoots.add(root)) continue
            val members = categoryClassMembers[root]
            if (members != null) {
                for (member in members) {
                    val deletions = categoryDeletionOpsByRaw[member] ?: continue
                    for (deletion in deletions) {
                        if (deletion.operationId in reviewed && seen(operation, deletion)) return true
                    }
                }
            } else {
                val deletions = categoryDeletionOpsByRaw[id] ?: continue
                for (deletion in deletions) {
                    if (deletion.operationId in reviewed && seen(operation, deletion)) return true
                }
            }
        }
        return false
    }

    private fun addCategoryLifecycleOpsForClasses(
        rawCategoryIds: Collection<String>,
        out: MutableSet<Operation>,
    ) {
        val visitedRoots = HashSet<String>(rawCategoryIds.size * 2)
        for (id in rawCategoryIds) {
            val root = categoryDsu.find(id)
            if (!visitedRoots.add(root)) continue
            val members = categoryClassMembers[root]
            if (members != null) {
                for (member in members) {
                    categoryLifecycleOpsByRaw[member]?.let(out::addAll)
                }
            } else {
                categoryLifecycleOpsByRaw[id]?.let(out::addAll)
            }
        }
        out.addAll(associateCategoryOps)
    }

    // Each accepted tip includes the causal requirements of its own accepted prefix.
    fun isClosed(operation: Operation): Boolean = operation.context.all { (device, sequence) ->
        val tip = byDot[Dot(device, operation.stack, sequence)]
        tip == null || tip.context.all { (writer, required) -> (operation.context[writer] ?: 0) >= required }
    }

    fun semanticWindow(operation: Operation, references: Set<String>): List<Operation>? {
        val payload = operation.payload
        return when {
            payload is CreateCategory ||
                payload is EditCategory ||
                payload is SetMembership ||
                payload is SetMemberships ||
                payload is AssociateCategories -> {
                val touched = when (payload) {
                    is CreateCategory -> listOf(payload.categoryId)
                    is EditCategory -> listOf(payload.categoryId)
                    is SetMembership -> listOf(payload.categoryId)
                    is SetMemberships -> payload.categoryIds
                    is AssociateCategories -> payload.categoryIds
                    else -> emptyList()
                }
                val scoped = LinkedHashSet<Operation>()
                if (payload is AssociateCategories && references.isNotEmpty()) {
                    references.mapNotNullTo(scoped, byId::get)
                }
                addCategoryLifecycleOpsForClasses(touched, scoped)
                scoped.filter { seen(operation, it) }
            }
            payload is SetSeasonParent -> {
                if (payload.parentId == null) {
                    emptyList()
                } else if (!remapsIdentities) {
                    seasonParentOps.filter { seen(operation, it) }
                } else {
                    buildSet {
                        addAll(seasonParentOps)
                        addAll(allAliasEditionOps)
                    }.filter { seen(operation, it) }
                }
            }
            payload is ResolveConflict -> {
                val field = payload.field
                when {
                    field.kind == Field.SEASON_PARENT || field.kind == Field.SEASON_ORDER -> {
                        buildSet {
                            references.mapNotNullTo(this, byId::get)
                            addAll(seasonOps)
                            if (remapsIdentities) addAll(allAliasEditionOps)
                        }.filter { seen(operation, it) }
                    }
                    field.kind == Field.MEMBERSHIP && field.editionId != null -> {
                        buildSet {
                            references.mapNotNullTo(this, byId::get)
                            addAll(associateCategoryOps)
                            addForEditionClass(field.editionId, membershipOpsByRawEdition, this)
                            if (remapsIdentities) {
                                val canonEd = editionDsu.find(field.editionId)
                                aliasEditionOpsByRoot[canonEd]?.let(::addAll)
                            }
                        }.filter { seen(operation, it) }
                    }
                    field.kind in ORGANIZATION_FIELDS -> {
                        buildSet {
                            references.mapNotNullTo(this, byId::get)
                            addAll(organizationOps)
                            if (remapsIdentities) addAll(allAliasEditionOps)
                        }.filter { seen(operation, it) }
                    }
                    else -> {
                        val targetEdition = field.editionId ?: return null
                        buildSet {
                            references.mapNotNullTo(this, byId::get)
                            addForEditionClass(targetEdition, contentOpsByRawEdition, this)
                            if (remapsIdentities) {
                                val canonEd = editionDsu.find(targetEdition)
                                aliasEditionOpsByRoot[canonEd]?.let(::addAll)
                            }
                        }.filter { seen(operation, it) }
                    }
                }
            }
            payload is ImportDecision && payload.field?.kind in ORGANIZATION_FIELDS -> {
                buildSet {
                    if (payload.field?.kind == Field.SEASON_PARENT) {
                        addAll(seasonParentOps)
                        if (remapsIdentities) addAll(allAliasEditionOps)
                    }
                    activityValidation(payload)?.observedBarriers?.mapNotNullTo(this, byId::get)
                }.filter { seen(operation, it) }
            }
            else -> {
                val edition = SyncReducer.reviewedEditionId(payload)
                    ?: activityValidation(payload)?.editionId
                    ?: return null
                val windowSet = LinkedHashSet<Operation>()
                for (id in references) {
                    byId[id]?.let(windowSet::add)
                }
                addForEditionClass(edition, resetsByRawEdition, windowSet)
                if (payload is Advance) {
                    backwardsBranches[payload.branchId]?.let(windowSet::addAll)
                }
                val activity = activityValidation(payload)
                if (activity != null) {
                    for (barrierId in activity.observedBarriers) {
                        byId[barrierId]?.let(windowSet::add)
                    }
                    activity.startOperationId?.let { byId[it] }?.let(windowSet::add)
                    if (!activity.imported && activity.checkpoint == 0L) {
                        activities[activity.activityId]?.let(windowSet::addAll)
                    }
                }
                if (remapsIdentities) {
                    val canonEd = editionDsu.find(edition)
                    aliasEditionOpsByRoot[canonEd]?.let(windowSet::addAll)
                    if (activity != null) {
                        for (barrierId in activity.observedBarriers) {
                            val barrierEd = (byId[barrierId]?.payload as? ClearHistory)?.scope?.editionId
                            if (barrierEd != null) {
                                aliasEditionOpsByRoot[editionDsu.find(barrierEd)]?.let(windowSet::addAll)
                            }
                        }
                    }
                    if (canonEd in aliasedEditionRoots || hasItemAliases) {
                        addForEditionClass(edition, aliasItemOpsByRawEdition, windowSet)
                        addItemProofOpsForWindow(operation, windowSet, canonEd)
                    }
                }
                windowSet.filter { seen(operation, it) }
            }
        }
    }

    private fun addForEditionClass(
        editionId: String,
        byRawEdition: Map<String, List<Operation>>,
        target: MutableCollection<Operation>,
    ) {
        val canonEd = editionDsu.find(editionId)
        val rawEditions = rawEditionsByRoot[canonEd]
        if (rawEditions != null) {
            for (rawEd in rawEditions) {
                byRawEdition[rawEd]?.let(target::addAll)
            }
        } else {
            byRawEdition[editionId]?.let(target::addAll)
        }
    }

    private fun addItemProofOpsForWindow(
        operation: Operation,
        windowSet: MutableSet<Operation>,
        primaryCanonEd: String,
    ) {
        val itemIds = HashSet<String>()
        collectItemIds(operation.payload, itemIds)
        val snapshot = windowSet.toList()
        for (op in snapshot) {
            collectItemIds(op.payload, itemIds)
        }
        val primaryIndex = if (primaryCanonEd in
            aliasedEditionRoots
        ) {
            itemIndexForAliasedEdition(primaryCanonEd)
        } else {
            null
        }
        for (itemId in itemIds) {
            if (primaryIndex != null) {
                val proofOps = primaryIndex.proofOpsFor(itemId)
                if (proofOps.isNotEmpty()) {
                    windowSet.addAll(proofOps)
                    continue
                }
            }
            itemProofOpsByItemId[itemId]?.let(windowSet::add)
        }
    }

    private fun collectItemIds(payload: Payload, out: MutableSet<String>) {
        when (payload) {
            is DeclareItem -> out.add(payload.key.id)
            is AliasItem -> {
                out.add(payload.from.id)
                out.add(payload.to.id)
            }
            is SetBookmark -> out.add(payload.itemId)
            is SetFiller -> out.add(payload.itemId)
            is SetCompletion -> out.add(payload.itemId)
            is Advance -> out.add(payload.itemId)
            is Reposition -> out.add(payload.itemId)
            is SelectContinue -> out.add(payload.itemId)
            is ResetProgress -> payload.itemId?.let(out::add)
            is RecordActivity -> out.add(payload.item.id)
            is RedactedActivity -> payload.itemId?.let(out::add)
            is ClearHistory -> payload.scope.itemId?.let(out::add)
            is ResolveConflict -> {
                payload.field.itemId?.let(out::add)
                if (payload.field.kind == Field.CONTINUE) {
                    (payload.choice as? Value.NullableIdValue)?.id?.let(out::add)
                }
            }
            is ImportDecision -> {
                payload.field?.itemId?.let(out::add)
                if (payload.field?.kind == Field.CONTINUE) {
                    (payload.choice as? Value.NullableIdValue)?.id?.let(out::add)
                }
                payload.activity?.item?.id?.let(out::add)
            }
            else -> Unit
        }
    }
}

internal object SemanticValidator {
    val wrongItemParent = ReferenceProblem("wrong-item-parent")
    private val pendingCanonicalReference = ReferenceProblem("pending-reference")

    private val FIELD_BASIS_KINDS = setOf(
        Field.FAVORITE,
        Field.COMPLETION,
        Field.BOOKMARK,
        Field.FILLER,
        Field.POSITION,
        Field.CONTINUE,
    )

    private val CATEGORY_REVISION_FIELDS = setOf(Field.CATEGORY_NAME, Field.CATEGORY_DELETED)
    private val IMPORT_CYCLE_FIELDS = setOf(Field.POSITION, Field.COMPLETION, Field.CONTINUE)

    fun referenceProblem(
        operation: Operation,
        applied: List<Operation>,
        index: AppliedOperations?,
    ): ReferenceProblem? {
        val requiredEditions = requiredEditions(operation.payload)
        val target = fieldOrScopeTarget(operation.payload)
        if (requiredEditions.isEmpty() && target == null) return null

        if (index != null) {
            // AliasEdition/AliasItem itself has target == null (AliasEdition has requiredEditions == empty).
            for (ed in requiredEditions) {
                if (!index.isEditionProved(ed)) {
                    val canon = index.canonicalEdition(ed)
                    return ReferenceProblem("pending-reference", ReferenceIdentity(canon, item = false))
                }
            }
            if (target == null) return null
            return index.checkItemTarget(target.first, target.second)
        }

        val canonical = AliasTopology.canonicalize(applied + operation)
        fun edition(id: String) = canonical.editions[id] ?: id
        fun item(id: String) = canonical.items[id] ?: id
        val provedEditions = applied.flatMap { editionProofs(it.payload) }.mapTo(hashSetOf(), ::edition)
        if (requiredEditions.any { edition(it) !in provedEditions }) return pendingCanonicalReference
        if (target == null) return null
        val targetCanonicalItem = item(target.second)
        val proofs = applied.flatMap { itemProofs(it.payload) }.filter { (_, child) ->
            item(child) == targetCanonicalItem
        }
        if (proofs.isEmpty()) return pendingCanonicalReference
        val targetCanonicalEdition = edition(target.first)
        return wrongItemParent.takeIf { proofs.any { (parent, _) -> edition(parent) != targetCanonicalEdition } }
    }

    fun semanticError(
        operation: Operation,
        applied: List<Operation>,
        cancelledOperationIds: Set<String>,
        index: AppliedOperations?,
    ): String? {
        if (index == null) {
            try {
                operation.validate()
            } catch (error: IllegalArgumentException) {
                return error.message ?: "invalid-operation"
            }
        }
        if (operation.origin == Origin.INCOGNITO) return "private-operation"
        val known by lazy(LazyThreadSafetyMode.NONE) { index?.byId ?: applied.associateBy { it.operationId } }
        val extraBasis = when (val payload = operation.payload) {
            is Advance -> payload.continuationBasis
            is Reposition -> payload.continuationBasis
            is AssociateCategories -> payload.previewBasis
            is ImportDecision -> payload.previewBasis
            else -> emptySet()
        }
        val references = operation.basis + extraBasis
        if (references.any { id -> known[id]?.let { seen(operation, it) } != true }) return "unobserved-basis"
        if (index != null) {
            if (!index.isClosed(operation)) return "nonclosed-context"
            if (canFastPassIndexed(operation, index, known)) return null
        }
        val window = index?.semanticWindow(operation, references)
        val visible = window ?: applied.filter { seen(operation, it) }
        if (index == null &&
            visible.any { previous ->
                previous.context.any { (device, sequence) -> (operation.context[device] ?: 0) < sequence }
            }
        ) {
            return "nonclosed-context"
        }
        val canonical = AliasTopology.canonicalize(visible + operation)
        val normalized = canonical.operations
        val normalizedOperation = normalized.last()
        val normalizedVisible = normalized.dropLast(1)
        val payload = normalizedOperation.payload
        val visibleById by lazy(LazyThreadSafetyMode.NONE) {
            normalizedVisible.associateBy { it.operationId }
        }
        val primary = primaryField(payload)

        validateCategoryOperation(payload, operation, normalizedVisible, index) { known }?.let { return it }
        validateFieldAndContinuationBasis(payload, operation, normalizedOperation, primary) { visibleById }
            ?.let { return it }
        validateActivityOperation(
            payload,
            canonical,
            normalizedVisible,
            { visibleById },
            index,
            cancelledOperationIds,
        )?.let { return it }
        validateSeasonCycle(payload, canonical, visible, normalizedVisible)?.let { return it }
        if (payload is ImportDecision) {
            validateImportCycle(payload, normalizedOperation, normalizedVisible, index)?.let { return it }
        }
        if (payload is ResolveConflict) {
            validateConflictResolution(
                payload,
                operation,
                canonical,
                window,
                visible,
                normalizedVisible,
                cancelledOperationIds,
            )?.let { return it }
        }
        validateProgressOperation(
            payload,
            operation,
            normalizedOperation,
            normalizedVisible,
            primary,
            { visibleById },
            index,
        )?.let { return it }
        return null
    }

    private fun canFastPassIndexed(
        operation: Operation,
        index: AppliedOperations,
        known: Map<String, Operation>,
    ): Boolean {
        val fastPass = when (val p = operation.payload) {
            is DeclareEdition,
            is DeclareItem,
            is AliasEdition,
            is AliasItem,
            is ClearHistory,
            is DeleteCategory,
            is SetCategoryOrder,
            is SetSeasonOrder,
            -> true
            is SetFavorite, is SetBookmark, is SetFiller -> operation.basis.isEmpty()
            is CreateCategory ->
                !index.hasCategoryDeletions ||
                    operation.basis.isEmpty() ||
                    !index.hasCategoryDeletionInClasses(listOf(p.categoryId))
            is EditCategory ->
                !index.hasCategoryDeletions ||
                    operation.basis.isEmpty() ||
                    !index.hasCategoryDeletionInClasses(listOf(p.categoryId))
            is SetMembership ->
                !index.hasCategoryDeletions ||
                    operation.basis.isEmpty() ||
                    !index.hasCategoryDeletionInClasses(listOf(p.categoryId))
            is SetMemberships ->
                !index.hasCategoryDeletions ||
                    operation.basis.isEmpty() ||
                    !index.hasCategoryDeletionInClasses(p.categoryIds)
            is ImportDecision ->
                p.activity == null &&
                    p.field?.kind in ORGANIZATION_FIELDS &&
                    p.field?.kind != Field.SEASON_PARENT
            else -> false
        }
        if (fastPass) return true
        val touched = when (val p = operation.payload) {
            is CreateCategory -> listOf(p.categoryId)
            is EditCategory -> listOf(p.categoryId)
            is SetMembership -> listOf(p.categoryId)
            is SetMemberships -> p.categoryIds
            else -> return false
        }
        val reviewed = reviewedBasis(operation.basis, known)
        return !index.hasVisibleCategoryDeletionInReviewedBasis(operation, touched, reviewed)
    }

    private fun reviewedBasis(basis: Set<String>, known: Map<String, Operation>): Set<String> {
        val reviewed = HashSet<String>(basis.size * 2)
        val queue = ArrayDeque<String>(basis.size)
        for (id in basis) {
            if (reviewed.add(id)) queue.addLast(id)
        }
        while (queue.isNotEmpty()) {
            val id = queue.removeFirst()
            val parents = known[id]?.basis ?: continue
            for (parent in parents) {
                if (reviewed.add(parent)) queue.addLast(parent)
            }
        }
        return reviewed
    }

    private fun validateCategoryOperation(
        payload: Payload,
        operation: Operation,
        normalizedVisible: List<Operation>,
        index: AppliedOperations?,
        known: () -> Map<String, Operation>,
    ): String? {
        val touchedCategories = when (payload) {
            is CreateCategory -> setOf(payload.categoryId)
            is EditCategory -> setOf(payload.categoryId)
            is SetMembership -> setOf(payload.categoryId)
            is SetMemberships -> payload.categoryIds
            else -> emptySet()
        }
        if (touchedCategories.isNotEmpty() && (index == null || index.hasCategoryDeletions)) {
            val categoryOps = normalizedVisible.filter { isCategoryLifecycleOp(it.payload) }
            val organization = OrganizationReducer.reduce(categoryOps)
            val reviewed = reviewedBasis(operation.basis, known())
            if (touchedCategories.any { id ->
                    val category = organization.aliases[id] ?: id
                    organization.registers[FieldRef(Field.CATEGORY_DELETED, categoryId = category)]
                        ?.candidates?.any { candidate ->
                            candidate.value == Value.BooleanValue(true) && candidate.provenance.any { it in reviewed }
                        } == true
                }
            ) {
                return "category-deleted"
            }
        }
        if (payload is AssociateCategories) {
            val categoryOps = normalizedVisible.filter { isCategoryLifecycleOp(it.payload) }
            val organization = OrganizationReducer.reduce(categoryOps)
            val reviewed = reviewedBasis(payload.previewBasis, known())
            val categories = payload.categoryIds.mapTo(hashSetOf()) { organization.aliases[it] ?: it }
            val revisions = organization.registers.filterKeys {
                it.categoryId in categories && it.kind in CATEGORY_REVISION_FIELDS
            }
            if (categories.any { category ->
                    FieldRef(Field.CATEGORY_NAME, categoryId = category) !in revisions
                } ||
                revisions.values.any { register -> !reviewed.containsAll(register.provenance) }
            ) {
                return "incomplete-category-preview"
            }
        }
        return null
    }

    private fun validateFieldAndContinuationBasis(
        payload: Payload,
        operation: Operation,
        normalizedOperation: Operation,
        primary: FieldRef?,
        visibleById: () -> Map<String, Operation>,
    ): String? {
        if (primary != null && operation.basis.isNotEmpty() && primary.kind in FIELD_BASIS_KINDS) {
            val byId = visibleById()
            if (operation.basis.any { id ->
                    val source = byId[id]?.payload
                    source == null ||
                        (
                            primary !in writtenFields(source) &&
                                !resetProvidesField(source, primary, normalizedOperation)
                            )
                }
            ) {
                return "wrong-field-basis"
            }
        }
        val continuationBasis = when (payload) {
            is Advance -> payload.continuationBasis
            is Reposition -> payload.continuationBasis
            else -> emptySet()
        }
        if (continuationBasis.isNotEmpty()) {
            val byId = visibleById()
            val continuation = primary?.copy(
                kind = Field.CONTINUE,
                itemId = null,
                cycle = primary.cycle?.let { CycleRef(it.editionCycleId, "continue") },
            )
            if (continuationBasis.any { id ->
                    val source = byId[id]?.payload
                    source == null || continuation !in writtenFields(source)
                }
            ) {
                return "wrong-continuation-basis"
            }
        }
        return null
    }

    private fun validateActivityOperation(
        payload: Payload,
        canonical: CanonicalOperations,
        normalizedVisible: List<Operation>,
        visibleById: () -> Map<String, Operation>,
        index: AppliedOperations?,
        cancelledOperationIds: Set<String>,
    ): String? {
        val activity = activityValidation(payload) ?: return null
        if (activity.observedBarriers.isNotEmpty()) {
            val byId = visibleById()
            if (activity.observedBarriers.any { id ->
                    val barrier = byId[id]?.payload as? ClearHistory
                    barrier == null ||
                        (
                            barrier.scope.editionId != null &&
                                (canonical.editions[barrier.scope.editionId] ?: barrier.scope.editionId) !=
                                (canonical.editions[activity.editionId] ?: activity.editionId)
                            ) ||
                        (
                            barrier.scope.itemId != null &&
                                (canonical.items[barrier.scope.itemId] ?: barrier.scope.itemId) !=
                                (canonical.items[activity.itemId] ?: activity.itemId)
                            )
                }
            ) {
                return "unobserved-history-barrier"
            }
        }
        if (activity.imported) return null
        if (activity.checkpoint > 0) {
            val start = visibleById()[activity.startOperationId]?.payload
            val initial = start?.let(::activityValidation)?.takeIf { !it.imported }
            val legacyMarker = (start as? RedactedActivity)?.takeIf { it.validation == null }
            if (initial == null && legacyMarker?.activityId != activity.activityId) return "unknown-activity-start"
            if (initial != null &&
                (
                    initial.checkpoint != 0L ||
                        initial.activityId != activity.activityId ||
                        (canonical.items[initial.itemId] ?: initial.itemId) !=
                        (canonical.items[activity.itemId] ?: activity.itemId) ||
                        initial.cycle != activity.cycle ||
                        initial.observedBarriers != activity.observedBarriers
                    )
            ) {
                return "changed-activity-identity"
            }
        } else {
            val hasActivity = {
                normalizedVisible.any { previous ->
                    when (val p = previous.payload) {
                        is RecordActivity -> p.activityId == activity.activityId
                        is RedactedActivity ->
                            previous.operationId !in cancelledOperationIds &&
                                p.activityId == activity.activityId
                        else -> false
                    }
                }
            }
            val reused = if (index != null) {
                index.hasActiveActivity(activity.activityId, cancelledOperationIds) && hasActivity()
            } else {
                hasActivity()
            }
            if (reused) return "reused-activity-id"
        }
        return null
    }

    private fun validateSeasonCycle(
        payload: Payload,
        canonical: CanonicalOperations,
        visible: List<Operation>,
        normalizedVisible: List<Operation>,
    ): String? {
        fun edition(id: String) = canonical.editions[id] ?: id
        val seasonEdge = when (payload) {
            is SetSeasonParent -> edition(payload.editionId) to payload.parentId?.let(::edition)
            is ImportDecision -> if (payload.field?.kind == Field.SEASON_PARENT) {
                edition(requireNotNull(payload.field.editionId)) to
                    (payload.choice as Value.SeasonParentValue).parentId?.let(::edition)
            } else {
                null
            }
            is ResolveConflict -> if (payload.field.kind == Field.SEASON_PARENT) {
                edition(requireNotNull(payload.field.editionId)) to
                    (payload.choice as Value.SeasonParentValue).parentId?.let(::edition)
            } else {
                null
            }
            else -> null
        }
        if (seasonEdge?.second == null) return null
        val seasonParentOps = normalizedVisible.filter { isSeasonParentOp(it.payload) }
        val parents = if (seasonParentOps.isEmpty()) {
            emptyMap()
        } else {
            val rawHashes = if (canonical.editions.isEmpty() && canonical.items.isEmpty()) {
                emptyMap()
            } else {
                visible.mapNotNull { op ->
                    (op.payload as? ImportDecision)?.takeIf { it.field?.kind == Field.SEASON_PARENT }
                        ?.let { op.operationId to SyncWire.payloadHash(it) }
                }.toMap()
            }
            OrganizationReducer.reduce(seasonParentOps, canonical.editions, canonical.items, rawHashes)
                .effectiveSeasonParents
        }
        val visited = mutableSetOf<String>()
        var ancestor = seasonEdge.second
        while (ancestor != null && visited.add(ancestor)) {
            if (ancestor == seasonEdge.first) return "known-season-cycle"
            ancestor = parents[ancestor]
        }
        return null
    }

    private fun validateImportCycle(
        payload: ImportDecision,
        normalizedOperation: Operation,
        normalizedVisible: List<Operation>,
        index: AppliedOperations?,
    ): String? {
        if (payload.field?.kind !in IMPORT_CYCLE_FIELDS) return null
        val field = requireNotNull(payload.field)
        val child = field.itemId
        val knownImportCycle = if (index != null && !index.remapsIdentities) {
            ProgressReducer.knownCycleFromResets(
                normalizedOperation,
                index.resetsForEditionClass(requireNotNull(field.editionId)),
                requireNotNull(field.editionId),
                child,
                requireNotNull(field.cycle),
            )
        } else {
            ProgressReducer.knownCycle(
                normalizedOperation,
                normalizedVisible,
                requireNotNull(field.editionId),
                child,
                requireNotNull(field.cycle),
            )
        }
        if (!knownImportCycle) return "unknown-import-cycle"
        if (payload.choice is Value.PositionValue &&
            payload.choice.branchId != ProgressCycles.importBranch(payload.importSourceId, payload.decisionId)
        ) {
            return "invalid-import-branch"
        }
        return null
    }

    private fun validateConflictResolution(
        payload: ResolveConflict,
        operation: Operation,
        canonical: CanonicalOperations,
        window: List<Operation>?,
        visible: List<Operation>,
        normalizedVisible: List<Operation>,
        cancelledOperationIds: Set<String>,
    ): String? {
        fun edition(id: String) = canonical.editions[id] ?: id
        var canonicalChoice = payload.choice
        val register = if (payload.field.kind in ORGANIZATION_FIELDS) {
            val orgOps = normalizedVisible.filter { isOrganizationOp(it.payload) }
            val rawHashes = if (canonical.editions.isEmpty() && canonical.items.isEmpty()) {
                emptyMap()
            } else {
                visible.mapNotNull { op ->
                    (op.payload as? ImportDecision)?.takeIf { it.field?.kind in ORGANIZATION_FIELDS }
                        ?.let { op.operationId to SyncWire.payloadHash(it) }
                }.toMap()
            }
            val organization = OrganizationReducer.reduce(orgOps, canonical.editions, canonical.items, rawHashes)
            val canonicalField = payload.field.copy(
                categoryId = payload.field.categoryId?.let { organization.aliases[it] ?: it },
                editionId = payload.field.editionId?.let(::edition),
                itemId = payload.field.itemId?.let { canonical.items[it] ?: it },
            )
            canonicalChoice = when {
                canonicalField.kind == Field.CATEGORY_ORDER && canonicalChoice is Value.IdsValue ->
                    Value.IdsValue(canonicalChoice.ids.map { organization.aliases[it] ?: it }.distinct())
                canonicalField.kind == Field.SEASON_ORDER && canonicalChoice is Value.IdsValue ->
                    Value.IdsValue(canonicalChoice.ids.map(::edition).distinct())
                canonicalField.kind == Field.SEASON_PARENT && canonicalChoice is Value.SeasonParentValue ->
                    canonicalChoice.copy(parentId = canonicalChoice.parentId?.let(::edition))
                else -> canonicalChoice
            }
            organization.registers[canonicalField]
        } else {
            // R1-D7: Always scope to targetEdition's equivalence class; never project unrelated titles.
            val scoped = if (window != null) {
                visible
            } else {
                val targetEdition = payload.field.editionId
                if (targetEdition == null) {
                    visible
                } else {
                    visible.filter { op ->
                        val opEd = contentEditionId(op.payload)
                        val canonOpEd = opEd?.let { canonical.editions[it] ?: it }
                        when {
                            canonOpEd == targetEdition -> true
                            op.payload is AliasEdition -> {
                                val p = op.payload
                                (canonical.editions[p.from.id] ?: p.from.id) == targetEdition
                            }
                            op.payload is AliasItem -> {
                                (canonical.editions[op.payload.from.editionId] ?: op.payload.from.editionId) ==
                                    targetEdition
                            }
                            op.payload is RecordActivity -> {
                                (canonical.editions[op.payload.item.editionId] ?: op.payload.item.editionId) ==
                                    targetEdition
                            }
                            op.payload is RedactedActivity -> {
                                op.payload.editionId?.let { canonical.editions[it] ?: it } == targetEdition
                            }
                            op.payload is ImportDecision && op.payload.activity != null -> {
                                (
                                    canonical.editions[op.payload.activity.item.editionId]
                                        ?: op.payload.activity.item.editionId
                                    ) == targetEdition
                            }
                            else -> false
                        }
                    }
                }
            }
            SyncReducer.project(scoped, cancelledOperationIds).registers[payload.field]
        } ?: return "unknown-conflict-field"
        if (register.conflictId != payload.conflictId) return "stale-conflict-id"
        if (operation.basis != register.provenance) return "incomplete-resolution-basis"
        if (register.candidates.none { it.value == canonicalChoice }) return "invalid-conflict-choice"
        return null
    }

    private fun validateProgressOperation(
        payload: Payload,
        operation: Operation,
        normalizedOperation: Operation,
        normalizedVisible: List<Operation>,
        primary: FieldRef?,
        visibleById: () -> Map<String, Operation>,
        index: AppliedOperations?,
    ): String? {
        val edition: String
        val item: String?
        val cycle: CycleRef
        when (payload) {
            is Advance -> {
                edition = payload.editionId
                item = payload.itemId
                cycle = payload.cycle
            }
            is Reposition -> {
                edition = payload.editionId
                item = payload.itemId
                cycle = payload.cycle
            }
            is SetCompletion -> {
                edition = payload.editionId
                item = payload.itemId
                cycle = payload.cycle
            }
            is SelectContinue -> {
                edition = payload.editionId
                item = payload.itemId
                cycle = payload.cycle
            }
            is ResetProgress -> {
                edition = payload.editionId
                item = payload.itemId
                cycle = payload.base
            }
            else -> return null
        }
        val knownCycleOk = if (index != null && !index.remapsIdentities) {
            ProgressReducer.knownCycleFromResets(
                normalizedOperation,
                index.resetsForEditionClass(edition),
                edition,
                item,
                cycle,
            )
        } else {
            ProgressReducer.knownCycle(normalizedOperation, normalizedVisible, edition, item, cycle)
        }
        if (!knownCycleOk) return "unknown-cycle"
        if (payload is Reposition && payload.branchId != operation.operationId) return "invalid-reposition-branch"
        if (payload is Advance) {
            val branch = payload.branchId
            if (branch != ProgressCycles.forwardBranch(cycle)) {
                val hasMatchingPrior = {
                    normalizedVisible.any { previous ->
                        when (val prior = previous.payload) {
                            is Reposition ->
                                prior.editionId == edition &&
                                    prior.itemId == item &&
                                    prior.cycle == cycle &&
                                    prior.branchId == branch
                            is ImportDecision ->
                                prior.field == primary &&
                                    (prior.choice as? Value.PositionValue)?.branchId == branch
                            else -> false
                        }
                    }
                }
                val backward = if (index != null && !index.remapsIdentities) {
                    index.hasBackwardBranch(edition, requireNotNull(item), cycle, primary, branch) &&
                        hasMatchingPrior()
                } else {
                    hasMatchingPrior()
                }
                if (!backward) return "unknown-progress-branch"
            }
            if (operation.basis.isNotEmpty()) {
                val byId = visibleById()
                var hasBasedBranch = false
                var matchesBranch = false
                val newPositionScalar = ProgressReducer.positionScalar(payload.position)
                for (id in operation.basis) {
                    val value = byId[id]?.payload ?: continue
                    val priorBranch = when (value) {
                        is Advance -> value.branchId
                        is Reposition -> value.branchId
                        is ResolveConflict -> (value.choice as? Value.PositionValue)?.branchId
                        is ImportDecision -> (value.choice as? Value.PositionValue)?.branchId
                        else -> null
                    }
                    if (priorBranch != null) {
                        hasBasedBranch = true
                        if (priorBranch == branch) matchesBranch = true
                    }
                }
                if (hasBasedBranch && !matchesBranch) return "changed-progress-branch"
                for (id in operation.basis) {
                    val value = byId[id]?.payload ?: continue
                    val priorPosition = when (value) {
                        is Advance -> value.position
                        is Reposition -> value.position
                        is ResolveConflict -> (value.choice as? Value.PositionValue)?.position
                        is ImportDecision -> (value.choice as? Value.PositionValue)?.position
                        else -> null
                    }
                    if (priorPosition != null &&
                        ProgressReducer.positionScalar(priorPosition) > newPositionScalar
                    ) {
                        return "advance-regression"
                    }
                }
            }
        }
        return null
    }

    private fun requiredEditions(payload: Payload): Set<String> = when (payload) {
        is DeclareItem -> setOf(payload.key.editionId)
        is AliasItem -> setOf(payload.from.editionId, payload.to.editionId)
        is SetFavorite -> setOf(payload.editionId)
        is Advance -> setOf(payload.editionId)
        is Reposition -> setOf(payload.editionId)
        is SetCompletion -> setOf(payload.editionId)
        is SetBookmark -> setOf(payload.editionId)
        is SetFiller -> setOf(payload.editionId)
        is SelectContinue -> setOf(payload.editionId)
        is ResetProgress -> setOf(payload.editionId)
        is SetMembership -> setOf(payload.editionId)
        is SetMemberships -> setOf(payload.editionId)
        is SetSeasonParent -> setOf(payload.editionId)
        is SetSeasonOrder -> setOf(payload.parentId)
        is RecordActivity -> setOf(payload.item.editionId)
        is ClearHistory -> setOfNotNull(payload.scope.editionId)
        is ResolveConflict -> setOfNotNull(payload.field.editionId)
        is ImportDecision -> setOfNotNull(payload.field?.editionId, payload.activity?.item?.editionId)
        is RedactedActivity -> setOfNotNull(payload.editionId)
        else -> emptySet()
    }

    private fun fieldOrScopeTarget(payload: Payload): Pair<String, String>? {
        fun fieldTarget(field: FieldRef, value: Value?): Pair<String, String>? {
            val parent = field.editionId ?: return null
            val child = field.itemId ?: if (field.kind == Field.CONTINUE) {
                (value as? Value.NullableIdValue)?.id
            } else {
                null
            }
            return child?.let { parent to it }
        }
        return when (payload) {
            is Advance -> payload.editionId to payload.itemId
            is Reposition -> payload.editionId to payload.itemId
            is SetCompletion -> payload.editionId to payload.itemId
            is SetBookmark -> payload.editionId to payload.itemId
            is SetFiller -> payload.editionId to payload.itemId
            is SelectContinue -> payload.editionId to payload.itemId
            is ResetProgress -> payload.itemId?.let { payload.editionId to it }
            is ResolveConflict -> fieldTarget(payload.field, payload.choice)
            is ImportDecision -> payload.field?.let { fieldTarget(it, payload.choice) }
            is ClearHistory -> payload.scope.itemId?.let { requireNotNull(payload.scope.editionId) to it }
            else -> null
        }
    }

    private fun editionProofs(payload: Payload): List<String> = when (payload) {
        is DeclareEdition -> listOf(payload.key.id)
        is AliasEdition -> listOf(payload.from.id, payload.to.id)
        else -> emptyList()
    }

    private fun itemProofs(payload: Payload): List<Pair<String, String>> = when (payload) {
        is DeclareItem -> listOf(payload.key.editionId to payload.key.id)
        is AliasItem -> listOf(payload.from.editionId to payload.from.id, payload.to.editionId to payload.to.id)
        is RecordActivity -> listOf(payload.item.editionId to payload.item.id)
        is ImportDecision -> listOfNotNull(payload.activity?.item?.let { it.editionId to it.id })
        is RedactedActivity -> listOfNotNull(
            payload.editionId?.let { parent ->
                payload.itemId?.let { child -> parent to child }
            },
        )
        else -> emptyList()
    }

    private fun primaryField(payload: Payload): FieldRef? = when (payload) {
        is SetFavorite -> FieldRef(Field.FAVORITE, payload.editionId)
        is SetBookmark -> FieldRef(Field.BOOKMARK, payload.editionId, payload.itemId)
        is SetFiller -> FieldRef(Field.FILLER, payload.editionId, payload.itemId)
        is SetCompletion -> FieldRef(Field.COMPLETION, payload.editionId, payload.itemId, cycle = payload.cycle)
        is Advance -> FieldRef(Field.POSITION, payload.editionId, payload.itemId, cycle = payload.cycle)
        is Reposition -> FieldRef(Field.POSITION, payload.editionId, payload.itemId, cycle = payload.cycle)
        is SelectContinue -> FieldRef(
            Field.CONTINUE,
            payload.editionId,
            cycle = CycleRef(payload.cycle.editionCycleId, "continue"),
        )
        is ResolveConflict -> payload.field
        is ImportDecision -> payload.field
        else -> null
    }

    private fun writtenFields(payload: Payload): Set<FieldRef> {
        val primary = primaryField(payload) ?: return emptySet()
        return if (payload is Advance || payload is Reposition) {
            setOf(
                primary,
                primary.copy(
                    kind = Field.CONTINUE,
                    itemId = null,
                    cycle = CycleRef(requireNotNull(primary.cycle).editionCycleId, "continue"),
                ),
            )
        } else {
            setOf(primary)
        }
    }

    private fun resetProvidesField(payload: Payload, field: FieldRef, operation: Operation): Boolean {
        if (payload !is ResetProgress || (field.kind != Field.POSITION && field.kind != Field.COMPLETION)) return false
        val cycle = field.cycle ?: return false
        if (payload.editionId != field.editionId) return false
        return if (payload.itemId == null) {
            ProgressCycles.editionSuccessor(
                operation.collectionId,
                operation.stack,
                payload.editionId,
                payload.base.editionCycleId,
            ) == cycle.editionCycleId
        } else {
            payload.itemId == field.itemId &&
                payload.base.editionCycleId == cycle.editionCycleId &&
                ProgressCycles.itemSuccessor(
                    operation.collectionId,
                    operation.stack,
                    payload.editionId,
                    payload.itemId,
                    payload.base,
                ) == cycle.itemCycleId
        }
    }
}

private data class ActivityProof(
    val activityId: String,
    val editionId: String,
    val itemId: String,
    val cycle: CycleRef,
    val checkpoint: Long,
    val observedBarriers: Set<String>,
    val startOperationId: String?,
    val imported: Boolean,
)

private fun activityValidation(payload: Payload): ActivityProof? {
    val activity = when (payload) {
        is RecordActivity -> payload
        is ImportDecision -> payload.activity
        else -> null
    }
    if (activity != null) {
        return ActivityProof(
            activity.activityId,
            activity.item.editionId,
            activity.item.id,
            activity.cycle,
            activity.checkpoint,
            activity.observedBarriers,
            activity.startOperationId,
            payload is ImportDecision,
        )
    }
    if (payload !is RedactedActivity) return null
    val proof = payload.validation ?: return null
    return ActivityProof(
        payload.activityId,
        requireNotNull(payload.editionId),
        requireNotNull(payload.itemId),
        proof.cycle,
        proof.checkpoint,
        proof.observedBarriers,
        proof.startOperationId,
        payload.importSourceId != null,
    )
}

internal fun isCategoryLifecycleOp(payload: Payload): Boolean = when (payload) {
    is CreateCategory,
    is EditCategory,
    is DeleteCategory,
    is AssociateCategories,
    is SetMembership,
    is SetMemberships,
    -> true
    is ResolveConflict -> payload.field.kind == Field.CATEGORY_NAME || payload.field.kind == Field.CATEGORY_DELETED
    is ImportDecision -> payload.field?.kind == Field.CATEGORY_NAME || payload.field?.kind == Field.CATEGORY_DELETED
    else -> false
}

internal fun isSeasonParentOp(payload: Payload): Boolean = when (payload) {
    is SetSeasonParent -> true
    is ResolveConflict -> payload.field.kind == Field.SEASON_PARENT
    is ImportDecision -> payload.field?.kind == Field.SEASON_PARENT
    else -> false
}

internal fun isSeasonOp(payload: Payload): Boolean = when (payload) {
    is SetSeasonParent, is SetSeasonOrder -> true
    is ResolveConflict -> payload.field.kind == Field.SEASON_PARENT || payload.field.kind == Field.SEASON_ORDER
    is ImportDecision -> payload.field?.kind == Field.SEASON_PARENT || payload.field?.kind == Field.SEASON_ORDER
    else -> false
}

internal fun isOrganizationOp(payload: Payload): Boolean = when (payload) {
    is CreateCategory,
    is EditCategory,
    is DeleteCategory,
    is AssociateCategories,
    is SetMembership,
    is SetMemberships,
    is SetCategoryOrder,
    is SetSeasonParent,
    is SetSeasonOrder,
    -> true
    is ResolveConflict -> payload.field.kind in ORGANIZATION_FIELDS
    is ImportDecision -> payload.field?.kind in ORGANIZATION_FIELDS
    else -> false
}

internal fun contentEditionId(payload: Payload): String? = when (payload) {
    is DeclareEdition -> payload.key.id
    is DeclareItem -> payload.key.editionId
    is SetFavorite -> payload.editionId
    is SetBookmark -> payload.editionId
    is SetFiller -> payload.editionId
    is SetCompletion -> payload.editionId
    is Advance -> payload.editionId
    is Reposition -> payload.editionId
    is SelectContinue -> payload.editionId
    is ResetProgress -> payload.editionId
    is ResolveConflict -> payload.field.takeIf { it.kind !in ORGANIZATION_FIELDS }?.editionId
    is ImportDecision -> payload.field?.takeIf { it.kind !in ORGANIZATION_FIELDS }?.editionId
    else -> null
}

internal fun seen(operation: Operation, previous: Operation): Boolean =
    previous.sequence <= (operation.context[previous.deviceId] ?: 0)
