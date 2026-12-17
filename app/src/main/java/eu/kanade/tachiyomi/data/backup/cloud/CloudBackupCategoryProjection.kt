package eu.kanade.tachiyomi.data.backup.cloud

import aniyomi.domain.sync.causal.Field
import aniyomi.domain.sync.causal.FieldRef
import aniyomi.domain.sync.causal.OrganizationState
import aniyomi.domain.sync.causal.Value
import eu.kanade.tachiyomi.data.backup.models.BackupCategory
import eu.kanade.tachiyomi.data.backup.models.BackupCategoryLayout

internal class CloudBackupCategoryProjection(
    organization: OrganizationState,
    supplemental: List<BackupCategory>,
) {
    private val names = organization.registers.mapNotNull { (field, register) ->
        if (field.kind != Field.CATEGORY_NAME || field.categoryId in organization.pendingCategoryIds) {
            return@mapNotNull null
        }
        (register.value as? Value.TextValue)?.value?.let { requireNotNull(field.categoryId) to it }
    }.toMap()
    private val deleted = names.keys.filterTo(hashSetOf(), organization::categoryDeleted)
    private val supplementalByOrder = supplemental.groupBy { it.order }.mapValues { (_, categories) ->
        categories.singleOrNull()
    }
    private val sharedBySupplementalId: Map<Long, String>
    private val idsByShared: Map<String, Long>
    private val layout: BackupCategoryLayout
    private val memberships = organization.registers.entries.filter { it.key.kind == Field.MEMBERSHIP }
        .groupBy({ it.key.editionId }, { requireNotNull(it.key.categoryId) to it.value.value })

    val categories get() = layout.categories

    init {
        val namesToShared = names.entries.groupBy({ it.value }, { it.key })
        // Older supplemental components publish categories by name. Match their extra fields when unambiguous.
        val matched = supplemental.groupBy { it.name }.mapNotNull { (name, extras) ->
            val shared = namesToShared[name]?.singleOrNull() ?: return@mapNotNull null
            extras.singleOrNull()?.let { shared to it }
        }.toMap()
        sharedBySupplementalId = matched.entries.associate { (shared, category) -> category.id to shared }
        val ordered = (organization.registers[FieldRef(Field.CATEGORY_ORDER)]?.value as? Value.IdsValue)?.ids.orEmpty()
            .map { organization.aliases[it] ?: it }.distinct()
            .withIndex().associate { (order, id) -> id to order.toLong() }
        val occupied = supplemental.mapTo(hashSetOf()) { it.id }
        val projected = (names.keys - deleted).sorted().associateWith { shared ->
            val name = names.getValue(shared)
            val extras = matched[shared]
            val id = extras?.id ?: unusedId(name, shared, occupied)
            BackupCategory(name, ordered[shared] ?: extras?.order ?: 0, id, extras?.flags ?: 0, extras?.hidden)
        }
        idsByShared = projected.mapValues { (_, category) -> category.id }
        layout = BackupCategoryLayout(supplemental.filterNot { it.id in sharedBySupplementalId } + projected.values)
    }

    fun references(edition: String?, supplementalOrders: List<Long>): List<Long> {
        val decisions = memberships[edition].orEmpty().toMap()
        val ids = supplementalOrders.mapNotNull { order ->
            val id = supplementalByOrder[order]?.id ?: return@mapNotNull null
            val shared = sharedBySupplementalId[id]
            id.takeUnless { shared in deleted || decisions[shared] is Value.BooleanValue }
        } + decisions.mapNotNull { (shared, value) ->
            idsByShared[shared]?.takeIf { value == Value.BooleanValue(true) }
        }
        return layout.orders(ids)
    }

    private fun unusedId(name: String, shared: String, occupied: MutableSet<Long>): Long {
        val preferred = stableCategoryId(name).toLong()
        if (occupied.add(preferred)) return preferred
        var id = stableCategoryId("sync/$shared").toLong()
        while (!occupied.add(id)) id = if (id == Int.MAX_VALUE.toLong()) 1 else id + 1
        return id
    }
}
