package aniyomi.data.sync.causal

import aniyomi.domain.sync.causal.Payload
import aniyomi.domain.sync.causal.ReviewedBackupBatch

internal data class StableReviewedOperation(
    val operationId: String,
    val payload: Payload,
    val basis: Set<String> = emptySet(),
)

internal interface StableReviewedBatch : ReviewedBackupBatch {
    fun authorStable(operations: List<StableReviewedOperation>)
}
