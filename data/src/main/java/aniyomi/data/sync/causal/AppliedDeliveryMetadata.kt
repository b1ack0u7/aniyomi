package aniyomi.data.sync.causal

import aniyomi.domain.sync.causal.StoredOperation

private const val DELIVERY_METADATA_BATCH_SIZE = 512

internal data class AppliedDeliveryMetadata(
    val operationId: String,
    val deviceId: String,
    val sequence: Long,
    val originalHash: String,
    val status: String,
)

internal fun matchesAppliedDeliveryMetadata(
    operations: List<StoredOperation>,
    load: (List<String>) -> List<AppliedDeliveryMetadata>,
): Boolean {
    if (operations.isEmpty()) return true
    val matched = matchedAppliedDeliveryIds(operations, load)
    return operations.all { it.operation.operationId in matched }
}

internal fun matchedAppliedDeliveryIds(
    operations: List<StoredOperation>,
    load: (List<String>) -> List<AppliedDeliveryMetadata>,
): Set<String> {
    if (operations.isEmpty()) return emptySet()
    val matched = HashSet<String>(operations.size * 2)
    for (chunk in operations.chunked(DELIVERY_METADATA_BATCH_SIZE)) {
        val decoded = chunk.map { it to it.operation }
        val events = load(decoded.map { it.second.operationId }.distinct()).associateBy { it.operationId }
        for ((stored, operation) in decoded) {
            val event = events[operation.operationId]
            if (event != null &&
                event.deviceId == operation.deviceId &&
                event.sequence == operation.sequence &&
                event.originalHash == stored.hash &&
                event.status == "applied"
            ) {
                matched.add(operation.operationId)
            }
        }
    }
    return matched
}
