package aniyomi.domain.sync.v3

import aniyomi.domain.sync.causal.PrivacyControlRequest
import aniyomi.domain.sync.causal.StoredOperation
import aniyomi.domain.sync.causal.SyncDeliveryPersistence
import aniyomi.domain.sync.causal.SyncDeliveryPrivacy
import aniyomi.domain.sync.causal.SyncDeliveryRecord

interface ServerDeliveryPersistence : SyncDeliveryPersistence {
    suspend fun confirmServerPublications(
        publications: List<Pair<StoredOperation, ServerConfirmation>>,
        isCurrent: () -> Boolean,
    )

    suspend fun applyServerDelivery(
        fromExclusive: Long,
        through: Long,
        records: List<SyncDeliveryRecord>,
        controls: List<SyncDeliveryPrivacy>,
        isCurrent: () -> Boolean,
    ): Long

    suspend fun confirmServerPublicationsAndApplyDelivery(
        publications: List<Pair<StoredOperation, ServerConfirmation>>,
        fromExclusive: Long,
        through: Long,
        records: List<SyncDeliveryRecord>,
        controls: List<SyncDeliveryPrivacy> = emptyList(),
        isCurrent: () -> Boolean,
    ): Long {
        confirmServerPublications(publications, isCurrent)
        return if (records.isEmpty() && controls.isEmpty() && through <= fromExclusive) {
            fromExclusive
        } else {
            applyServerDelivery(fromExclusive, through, records, controls, isCurrent)
        }
    }

    suspend fun reconcileServerPrivacy(
        request: PrivacyControlRequest,
        confirmation: ServerPrivacyConfirmation,
        isCurrent: () -> Boolean,
    )

    suspend fun reconcileServerPrivacyBatch(
        controls: List<Pair<PrivacyControlRequest, ServerPrivacyConfirmation>>,
        isCurrent: () -> Boolean,
    ) {
        for ((request, confirmation) in controls) {
            reconcileServerPrivacy(request, confirmation, isCurrent)
        }
    }
}
