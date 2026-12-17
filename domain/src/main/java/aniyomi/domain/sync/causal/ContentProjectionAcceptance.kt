package aniyomi.domain.sync.causal

internal fun SyncState.contentProjectionValue(field: FieldRef): Value? = registers[canonicalContentField(field)]?.value

internal fun SyncState.canonicalContentField(field: FieldRef) = field.copy(
    editionId = field.editionId?.let { editionAliases[it] ?: it },
    itemId = field.itemId?.let { itemAliases[it] ?: it },
    categoryId = field.categoryId?.let { organization.aliases[it] ?: it },
)

internal fun SyncState.acceptsContentProjection(field: FieldRef, operationIds: Set<String>): Boolean {
    if (operationIds.isEmpty() || operationIds.any { it !in appliedOperationIds }) return false
    val register = registers[canonicalContentField(field)] ?: return false
    return register.value != null && register.provenance.any { it in operationIds }
}

internal fun SyncState.canonicalContentItem(key: ItemKey): String {
    val derived = ItemKey(editionAliases[key.editionId] ?: key.editionId, key.url).id
    return itemAliases[key.id] ?: itemAliases[derived] ?: derived
}

internal fun SyncState.admittedContentItem(key: ItemKey): String =
    itemAliases[key.id] ?: minOf(key.id, canonicalContentItem(key))
