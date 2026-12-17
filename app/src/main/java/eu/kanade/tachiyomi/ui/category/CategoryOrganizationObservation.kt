package eu.kanade.tachiyomi.ui.category

import aniyomi.domain.sync.causal.Field
import aniyomi.domain.sync.causal.FieldRef
import aniyomi.domain.sync.causal.OrganizationSession
import aniyomi.domain.sync.causal.Value
import tachiyomi.domain.category.model.Category

fun OrganizationSession.matchesCategoryObservation(categories: List<Category>): Boolean {
    val organization = snapshotState?.organization ?: return true
    val rows = categories.associateBy { it.id }
    val bindings = snapshotBindings
    fun canonical(id: String) = organization.aliases[id] ?: id
    for ((stableId, localId) in bindings) {
        if (localId == null) continue
        val id = canonical(stableId)
        val row = rows[localId]
        if (organization.categoryDeleted(id)) {
            if (row != null) return false
            continue
        }
        if (row == null) return false
        val name = organization.registers[FieldRef(Field.CATEGORY_NAME, categoryId = id)]?.value as? Value.TextValue
        if (name != null && row.name != name.value) return false
    }
    val order = organization.registers[FieldRef(Field.CATEGORY_ORDER)]?.value as? Value.IdsValue
    return order?.ids?.map(::canonical)?.distinct()?.withIndex()?.all { (index, stableId) ->
        val local = bindings.entries.firstOrNull { canonical(it.key) == stableId }?.value
        local == null || rows[local]?.order == index.toLong()
    } != false
}
