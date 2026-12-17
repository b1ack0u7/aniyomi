package aniyomi.domain.sync.causal

import kotlinx.serialization.Serializable

data class SyncDeliveryPrivacy(
    val request: PrivacyControlRequest,
    val receipt: PrivacyControlReceipt,
    val serverConfirmation: aniyomi.domain.sync.v3.ServerPrivacyConfirmation? = null,
) {
    companion object {
        fun fromServer(
            request: PrivacyControlRequest,
            confirmation: aniyomi.domain.sync.v3.ServerPrivacyConfirmation,
        ) = SyncDeliveryPrivacy(request, confirmation.storageReceipt(request), confirmation)
    }
}

data class SyncPublicationProgress(val pending: Long, val confirmed: Long)

data class SyncPublicationTitleProgress(val total: Long, val confirmed: Long)

data class SyncDeliveryRecord(
    val revision: Long,
    val stored: StoredOperation,
    val originalHash: String = stored.hash,
    val privacy: SyncDeliveryPrivacy? = null,
)

data class SyncDeliveryProvenance(
    val revision: Long,
    val stored: StoredOperation,
    val originalHash: String,
    val control: Boolean,
    val outcome: PrivacyControlOutcome?,
)

data class SyncDeliveryCut(
    val snapshotId: String,
    val manifestHash: String,
    val baseline: Long,
    val through: Long,
    val snapshot: List<StoredOperation>,
    val snapshotControls: List<SyncDeliveryPrivacy>,
    val replay: List<SyncDeliveryRecord>,
    val lineage: Set<String> = emptySet(),
    val provenance: List<SyncDeliveryProvenance> = emptyList(),
    val serverSnapshot: aniyomi.domain.sync.v3.ServerSnapshotConfirmation? = null,
)

/** Earlier admissions' drafts. Missing delivery evidence always requires review. */
data class SyncPriorDeliveryReview(
    val awaitingReview: Int,
    val confirmedByAuthority: Int,
    val hasProtectedPending: Boolean,
    val archivedByDecision: Int = 0,
) {
    val blocksPublication: Boolean get() = awaitingReview > 0 || hasProtectedPending
}

data class SyncPriorDeliveryArchive(val drafts: Int, val token: String)

/** Authority cut metadata for an explicit epoch transition. No library values are staged here. */
data class SyncEpochReentryPreview(
    val token: String,
    val sourceEpochCount: Int,
    val baseline: Long,
    val through: Long,
    val projectionCompatible: Boolean,
    val approved: Boolean,
    val retainedDrafts: Int = 0,
    val protectedPending: Boolean = false,
)

/** Technical witness from a fenced local volume. Original outbox data stays in that volume. */
@Serializable
data class SyncRetainedVolume(
    val accountId: String,
    val stack: Stack,
    val sourceScope: SyncScope,
    val sourceEpochs: Set<String>,
    val snapshotId: String,
    val manifestHash: String,
    val appliedRevision: Long,
    val ordinaryDrafts: Int,
    val protectedPending: Boolean,
    val pendingDigest: String,
    val witness: String,
)

/** Transport calls with authority-verified artifacts and a guard for its current admission. */
interface SyncDeliveryPersistence : SyncPersistence {
    suspend fun publicationProgress(isCurrent: () -> Boolean): SyncPublicationProgress? = null

    suspend fun publicationTitleProgress(isCurrent: () -> Boolean): SyncPublicationTitleProgress? = null

    suspend fun deliveryRevision(isCurrent: () -> Boolean): Long?

    suspend fun priorDeliveryReview(isCurrent: () -> Boolean): SyncPriorDeliveryReview

    suspend fun previewPriorDeliveryArchive(isCurrent: () -> Boolean): SyncPriorDeliveryArchive?

    suspend fun archivePriorDelivery(preview: SyncPriorDeliveryArchive, isCurrent: () -> Boolean)

    suspend fun stageEpochReentry(cut: SyncDeliveryCut, isCurrent: () -> Boolean): SyncEpochReentryPreview?

    suspend fun epochReentryPreview(isCurrent: () -> Boolean): SyncEpochReentryPreview?

    suspend fun approveEpochReentry(preview: SyncEpochReentryPreview, isCurrent: () -> Boolean)

    suspend fun retainedVolume(isCurrent: () -> Boolean): SyncRetainedVolume

    /** The app supplies the retained witness from its private, authenticated volume selection. */
    suspend fun attachRetainedVolume(anchor: SyncRetainedVolume, isCurrent: () -> Boolean)

    /** The returned revision is available only after SQLite commits. */
    suspend fun activateDelivery(cut: SyncDeliveryCut, isCurrent: () -> Boolean): Long

    suspend fun applyDelivery(
        fromExclusive: Long,
        through: Long,
        records: List<SyncDeliveryRecord>,
        isCurrent: () -> Boolean,
    ): Long

    suspend fun nextPublication(isCurrent: () -> Boolean): StoredOperation?

    suspend fun nextPublications(maxOperations: Int, maxBytes: Int, isCurrent: () -> Boolean): List<StoredOperation>

    suspend fun localPublicationSequence(isCurrent: () -> Boolean): Long

    suspend fun publicationsConfirmedThrough(sequence: Long, isCurrent: () -> Boolean): Boolean

    suspend fun confirmPublication(operation: StoredOperation, signedReceipt: ByteArray, isCurrent: () -> Boolean)

    suspend fun confirmPublications(
        publications: List<Pair<StoredOperation, ByteArray>>,
        isCurrent: () -> Boolean,
    ) {
        publications.forEach { (operation, receipt) -> confirmPublication(operation, receipt, isCurrent) }
    }

    suspend fun prepareDeliveryPrivacy(isCurrent: () -> Boolean): List<PrivacyControlRequest>

    suspend fun reconcileDeliveryPrivacy(privacy: SyncDeliveryPrivacy, isCurrent: () -> Boolean)
}
