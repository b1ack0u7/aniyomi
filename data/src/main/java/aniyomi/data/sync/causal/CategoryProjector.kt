package aniyomi.data.sync.causal

import aniyomi.domain.sync.causal.CreateCategory
import aniyomi.domain.sync.causal.Field
import aniyomi.domain.sync.causal.FieldRef
import aniyomi.domain.sync.causal.Operation
import aniyomi.domain.sync.causal.SetMemberships
import aniyomi.domain.sync.causal.SyncState
import aniyomi.domain.sync.causal.Value

internal interface CategoryProjection {
    fun bindings(): Map<String, Long?>
    fun bind(stableId: String, localId: Long)
    fun create(stableId: String, aliases: List<String>, name: String): Long
    fun rename(localId: Long, name: String)
    fun order(localId: Long, order: Long)
    fun delete(localId: Long)
    fun members(localId: Long): List<Long>
    fun member(editionId: Long, categoryId: Long, present: Boolean)
}

internal fun projectCategories(
    store: CategoryProjection,
    state: SyncState,
    editions: List<Binding>,
    operations: List<Operation>,
    membershipsOnly: Boolean = false,
) {
    val organization = state.organization
    fun canonical(id: String) = organization.aliases[id] ?: id
    val before = store.bindings()
    val categoryIds = organization.registers.keys.mapNotNull { it.categoryId }.map(::canonical).toSet() -
        organization.pendingCategoryIds
    val groupsByCanonical = HashMap<String, MutableSet<String>>(categoryIds.size * 2)
    for (id in before.keys) {
        groupsByCanonical.getOrPut(canonical(id)) { sortedSetOf() }.add(id)
    }
    for (id in organization.aliases.keys) {
        groupsByCanonical.getOrPut(canonical(id)) { sortedSetOf() }.add(id)
    }
    for (id in categoryIds) {
        groupsByCanonical.getOrPut(id) { sortedSetOf() }.add(id)
    }
    val localCategories = mutableMapOf<String, Long>()
    categoryIds.sorted().forEach { stableId ->
        val group = groupsByCanonical[stableId]?.toList() ?: listOf(stableId)
        val rows = group.mapNotNull { before[it] }.distinct()
        val deleted = organization.categoryDeleted(stableId)
        if (deleted) {
            if (!membershipsOnly) rows.forEach(store::delete)
            return@forEach
        }
        if (membershipsOnly) {
            (before[stableId] ?: rows.firstOrNull())?.let { localCategories[stableId] = it }
            return@forEach
        }
        val name = organization.registers[FieldRef(Field.CATEGORY_NAME, categoryId = stableId)]
            ?.value as? Value.TextValue
        val retained = before[stableId] ?: rows.firstOrNull() ?: store.create(stableId, group, name?.value.orEmpty())
        rows.filter { it != retained }.forEach { retired ->
            // Keep the detached category's local presentation, and move every membership without losing titles.
            store.members(retired).forEach { edition ->
                store.member(edition, retained, true)
                store.member(edition, retired, false)
            }
        }
        group.forEach { store.bind(it, retained) }
        name?.let { store.rename(retained, it.value) }
        localCategories[stableId] = retained
    }
    if (!membershipsOnly) {
        (organization.registers[FieldRef(Field.CATEGORY_ORDER)]?.value as? Value.IdsValue)?.ids
            ?.map(::canonical)?.distinct()?.forEachIndexed { index, stableId ->
                localCategories[stableId]?.let { store.order(it, index.toLong()) }
            }
    }
    val editionRows = HashMap<String, MutableList<Binding>>()
    for (binding in editions) {
        if (binding.kind == "edition") {
            val canonicalEdition = state.editionAliases[binding.stableId] ?: binding.stableId
            editionRows.getOrPut(canonicalEdition) { mutableListOf() }.add(binding)
        }
    }
    if (editionRows.isEmpty() || localCategories.isEmpty()) return

    val matchingMemberships = mutableListOf<Pair<Operation, String>>()
    for (operation in operations) {
        val selection = operation.payload as? SetMemberships ?: continue
        val editionId = state.editionAliases[selection.editionId] ?: selection.editionId
        if (editionId in editionRows) {
            matchingMemberships.add(operation to editionId)
        }
    }
    if (matchingMemberships.isNotEmpty()) {
        val creations = HashMap<String, MutableList<Operation>>()
        for (operation in operations) {
            val payload = operation.payload as? CreateCategory ?: continue
            creations.getOrPut(canonical(payload.categoryId)) { mutableListOf() }.add(operation)
        }
        for ((operation, editionId) in matchingMemberships) {
            val selection = operation.payload as SetMemberships
            val rows = editionRows[editionId] ?: continue
            val selectedCanonical = selection.categoryIds.mapTo(HashSet(selection.categoryIds.size * 2), ::canonical)
            localCategories.forEach { (categoryId, localId) ->
                if (categoryId in selectedCanonical) return@forEach
                val field = FieldRef(Field.MEMBERSHIP, editionId = editionId, categoryId = categoryId)
                if (field in organization.registers) return@forEach
                val observedCreation = creations[categoryId].orEmpty().any { creation ->
                    (operation.context[creation.deviceId] ?: 0L) >= creation.sequence
                }
                if (observedCreation) {
                    rows.forEach {
                        store.member(requireNotNull(it.localId), localId, false)
                    }
                }
            }
        }
    }

    val aliasToLocalCategory = HashMap<String, Long>(localCategories.size * 2)
    localCategories.forEach { (canonicalId, localId) -> aliasToLocalCategory[canonicalId] = localId }
    organization.aliases.forEach { (alias, canonicalId) ->
        localCategories[canonicalId]?.let { aliasToLocalCategory[alias] = it }
    }
    if (editionRows.size.toLong() * localCategories.size < organization.registers.size.toLong()) {
        val categoryKeys = HashMap<String, MutableList<String>>()
        aliasToLocalCategory.keys.forEach { key ->
            categoryKeys.getOrPut(canonical(key)) { mutableListOf() }.add(key)
        }
        editionRows.forEach { (stableEdition, rows) ->
            localCategories.forEach { (canonicalCat, localCategory) ->
                val keys = categoryKeys[canonicalCat] ?: listOf(canonicalCat)
                for (catKey in keys) {
                    val register = organization.registers[
                        FieldRef(Field.MEMBERSHIP, editionId = stableEdition, categoryId = catKey),
                    ] ?: continue
                    val present = (register.value as? Value.BooleanValue)?.value ?: continue
                    rows.forEach {
                        store.member(requireNotNull(it.localId), localCategory, present)
                    }
                }
            }
        }
    } else {
        organization.registers.forEach { (field, register) ->
            if (field.kind != Field.MEMBERSHIP) return@forEach
            val present = (register.value as? Value.BooleanValue)?.value ?: return@forEach
            val localCategory = aliasToLocalCategory[requireNotNull(field.categoryId)] ?: return@forEach
            val stableEdition = requireNotNull(field.editionId)
            editionRows[stableEdition]?.forEach {
                store.member(requireNotNull(it.localId), localCategory, present)
            }
        }
    }
}
