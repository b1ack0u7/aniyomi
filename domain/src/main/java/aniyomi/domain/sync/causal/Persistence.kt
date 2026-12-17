package aniyomi.domain.sync.causal

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.serialization.Serializable

@Serializable
data class SyncScope(val collectionId: String, val dataEpoch: String, val deviceId: String)

data class RemoteLibraryMaterialization(
    val applied: Int,
    val complete: Boolean,
    val requiresReview: Boolean = false,
    val editionsCreated: Int = applied,
)

data class DurableReceipt(
    val collectionId: String,
    val stack: Stack,
    val dataEpoch: String,
    val operationId: String,
    val operationHash: String,
)

data class HeldOperation(val operationId: String, val hash: String, val dot: Dot)

enum class PersistencePoint {
    EVENT,
    SEQUENCE,
    PROJECTION,
    OUTBOX,
    CHECKPOINT,
    ACK,
    CONTROL_REQUEST,
    CONTROL_RECEIPT,
    CONTROL_RELEASE,
    SNAPSHOT_CAPTURE,
    SNAPSHOT_CHUNK,
    SNAPSHOT_VERIFY,
    SNAPSHOT_REPLAY,
    SNAPSHOT_ACTIVATE,
    DELIVERY_CHECKPOINT,
    DELIVERY_ARCHIVE,
}

data class SyncCommand(val payload: Payload, val basis: Set<String>, val operationId: String)

data class LocalContentMetadata(val item: ItemKey, val elapsedMs: Long = 0, val durationMs: Long? = null)

interface ReviewedBackupBatch {
    val state: SyncState
    fun author(payloads: List<Payload>)
    fun bindEdition(key: EditionKey, localId: Long)
    fun bindItem(key: ItemKey, localId: Long)
}

enum class ReviewedBackupBatchMode {
    INDEXED,
    FULL_REPLAY,
    SKIPPED_PENDING,
    SKIPPED_HISTORY_BARRIER,
    SKIPPED_BY_CALLER,
}

data class ReviewedBackupBatchStats(
    val mode: ReviewedBackupBatchMode,
    val replayCount: Int,
    val lastReplayEvents: Int,
    val operations: Int,
)

data class OrganizationContextCapture(val state: SyncState, val categoryBindings: Map<String, Long?>)

interface OrganizationContextPersistence {
    suspend fun captureOrganizationContext(isCurrent: () -> Boolean): OrganizationContextCapture
}

/** Marker for repositories that support indexed per-edition reviewed state lookups without full-log replay. */
interface IndexedReviewedStatePersistence : SyncPersistence

/** Explicit opt-in boundary; no enrollment or transport is enabled by this interface. */
interface SyncPersistence : MigrationPersistence {
    suspend fun captureContentSessions(
        editionLocalId: Long,
        itemLocalIds: List<Long>,
        isCurrent: () -> Boolean,
    ): ContentSessionCapture? = null

    suspend fun prepareSnapshot(isCurrent: () -> Boolean): SnapshotJob = error("Snapshots are unavailable")
    suspend fun snapshots(): List<SnapshotJob> = emptyList()
    suspend fun resumeSnapshot(snapshotId: String, isCurrent: () -> Boolean): SnapshotJob =
        error("Snapshots are unavailable")
    suspend fun previewSnapshot(snapshotId: String, isCurrent: () -> Boolean): SnapshotPreview =
        error("Snapshots are unavailable")
    suspend fun activateSnapshot(preview: SnapshotPreview, isCurrent: () -> Boolean): SnapshotJob =
        error("Snapshots are unavailable")
    suspend fun exportSnapshot(snapshotId: String, isCurrent: () -> Boolean): SnapshotArtifact =
        error("Snapshots are unavailable")
    suspend fun importSnapshot(
        artifact: SnapshotArtifact,
        admission: SnapshotAdmission,
        isCurrent: () -> Boolean,
    ): SnapshotJob = error("Snapshots are unavailable")

    val historyBarrierGeneration: Long get() = 0

    suspend fun previewHistoryClear(
        editionLocalId: Long?,
        itemLocalId: Long?,
        isCurrent: () -> Boolean,
    ): HistoryClearPreview = error("History clear is unavailable")
    suspend fun committedHistoryClear(
        preview: HistoryClearPreview,
        operationId: String,
        isCurrent: () -> Boolean,
    ): StoredOperation? = error("History clear receipt is unavailable")
    suspend fun clearHistory(
        preview: HistoryClearPreview,
        operationId: String,
        isCurrent: () -> Boolean,
    ): StoredOperation = error("History clear is unavailable")

    suspend fun previewBackupImport(source: BackupImportSource, isCurrent: () -> Boolean): BackupImportPreview =
        error("Backup import is unavailable")
    suspend fun startBackupImport(
        preview: BackupImportPreview,
        recoverHistory: Set<String> = emptySet(),
        isCurrent: () -> Boolean,
    ): LocalIncorporationJob = error("Backup import is unavailable")
    suspend fun resumeBackupImport(
        jobId: String,
        batchSize: Int = 8,
        isCurrent: () -> Boolean,
    ): LocalIncorporationJob = error("Backup import is unavailable")
    suspend fun backupImportJobs(): List<LocalIncorporationJob> = emptyList()

    suspend fun previewCatalogAdmission(
        identity: SecondaryContentIdentity,
        isCurrent: () -> Boolean,
    ): CatalogAdmissionPreview = error("Catalog admission is unavailable")

    suspend fun bindCatalog(preview: CatalogAdmissionPreview, isCurrent: () -> Boolean): Unit =
        error("Catalog admission is unavailable")

    suspend fun previewLocalIncorporation(isCurrent: () -> Boolean): LocalIncorporationPreview =
        error("Local incorporation is unavailable")
    suspend fun startLocalIncorporation(
        preview: LocalIncorporationPreview,
        isCurrent: () -> Boolean,
    ): LocalIncorporationJob = error("Local incorporation is unavailable")
    suspend fun resumeLocalIncorporation(
        jobId: String,
        batchSize: Int = 8,
        isCurrent: () -> Boolean,
    ): LocalIncorporationJob = error("Local incorporation is unavailable")
    suspend fun localIncorporationJobs(): List<LocalIncorporationJob> = emptyList()
    suspend fun materializeRemoteLibrary(
        batchSize: Int = 32,
        isCurrent: () -> Boolean,
    ): RemoteLibraryMaterialization = error("Remote library materialization is unavailable")
    suspend fun seasonDestinations(
        editionIds: Set<String>,
        isCurrent: () -> Boolean,
    ): List<OrganizationEdition> = error("Season destinations are unavailable")
    suspend fun previewSeasonCycle(
        childId: String,
        editions: List<OrganizationEdition>,
        isCurrent: () -> Boolean,
    ): SeasonCyclePreview = error("Season cycle preview is unavailable")
    suspend fun breakSeasonCycle(
        preview: SeasonCyclePreview,
        command: SyncCommand,
        isCurrent: () -> Boolean,
    ): SeasonConflictResult = error("Season cycle decision is unavailable")
    suspend fun previewSeasonConflict(
        field: FieldRef,
        editions: List<OrganizationEdition>,
        isCurrent: () -> Boolean,
    ): SeasonConflictPreview = error("Season conflict preview is unavailable")
    suspend fun resolveSeasonConflict(
        preview: SeasonConflictPreview,
        command: SyncCommand,
        isCurrent: () -> Boolean,
    ): SeasonConflictResult = error("Season conflict resolution is unavailable")
    suspend fun previewOrganizationConflict(
        field: FieldRef,
        isCurrent: () -> Boolean,
    ): OrganizationConflictPreview = error("Organization conflict preview is unavailable")
    suspend fun resolveOrganizationConflict(
        preview: OrganizationConflictPreview,
        command: SyncCommand,
        isCurrent: () -> Boolean,
    ): StoredOperation = error("Organization conflict resolution is unavailable")
    suspend fun resolveOrganizationConflictBatch(
        preview: OrganizationConflictPreview,
        commands: List<SyncCommand>,
        isCurrent: () -> Boolean,
    ): List<StoredOperation> = error("Organization conflict resolution is unavailable")
    suspend fun previewCategoryDeletion(
        localId: Long,
        isCurrent: () -> Boolean,
    ): CategoryDeletionPreview = error("Category deletion preview is unavailable")
    suspend fun deleteCategoryPreview(
        preview: CategoryDeletionPreview,
        command: SyncCommand,
        isCurrent: () -> Boolean,
    ): StoredOperation = error("Category deletion preview is unavailable")
    suspend fun previewCategoryAssociation(
        localIds: Set<Long>,
        isCurrent: () -> Boolean,
    ): CategoryAssociationPreview = error("Category association preview is unavailable")
    suspend fun associateCategoryPreview(
        preview: CategoryAssociationPreview,
        command: SyncCommand,
        isCurrent: () -> Boolean,
    ): StoredOperation = error("Category association is unavailable")
    val scope: SyncScope
    suspend fun organizationSeasonStatuses(): Map<String, String> = emptyMap()
    val organizationStack: Stack? get() = null
    suspend fun toggleCategoryHidden(
        localId: Long,
        expectedCategories: Map<String, Long?>,
        isCurrent: () -> Boolean,
    ): Unit = error("Local presentation writer is unavailable")
    suspend fun bindEdition(key: EditionKey, localId: Long)
    suspend fun bindItem(key: ItemKey, localId: Long)
    suspend fun bindCategory(stableId: String, localId: Long)
    suspend fun prepareReviewedBackupProjection(maxEvents: Int, checkCurrent: () -> Unit): Boolean = true
    suspend fun reviewedBackupCategories(): OrganizationState = state().organization
    suspend fun secondaryContentWitness(isCurrent: () -> Boolean): SecondaryContentWitness? = null
    suspend fun captureWitnessedSecondaryContent(
        editions: Set<EditionKey>,
        witness: SecondaryContentWitness,
        isCurrent: () -> Boolean,
    ): SecondaryContentSnapshots = error("Witnessed secondary observations are unavailable")

    suspend fun captureSecondaryContent(
        editions: Set<EditionKey>,
        isCurrent: () -> Boolean,
    ): SecondaryContentSnapshots {
        check(isCurrent())
        val snapshot = state()
        val bindings = categoryBindings()
        check(isCurrent())
        return SecondaryContentSnapshots(scope, editions.associate { it.id to snapshot }, bindings, snapshot)
    }
    suspend fun reviewedBackupStates(editions: Set<EditionKey>): Map<String, SyncState> {
        if (editions.isEmpty()) return emptyMap()
        val snapshot = state()
        return editions.associate { it.id to snapshot }
    }
    suspend fun <T : Any> writeReviewedBackupBatch(
        checkCurrent: () -> Unit,
        edition: EditionKey? = null,
        observer: ((ReviewedBackupBatchStats) -> Unit)? = null,
        block: (ReviewedBackupBatch) -> T?,
    ): T? = null
    suspend fun categoryBindings(): Map<String, Long?>
    suspend fun author(
        payload: Payload,
        basis: Set<String> = emptySet(),
        origin: Origin = Origin.LOCAL_PUBLIC,
        operationId: String? = null,
    ): StoredOperation
    suspend fun sessionOperations(activityId: String): List<StoredOperation>
    suspend fun authorBatch(
        commands: List<SyncCommand>,
        metadata: LocalContentMetadata? = null,
    ): List<StoredOperation>
    suspend fun reconcileCatalogProjection(isCurrent: () -> Boolean): Unit = Unit

    suspend fun reconcileCatalogProjection(parentIds: Set<Long>, isCurrent: () -> Boolean): Unit =
        reconcileCatalogProjection(isCurrent)

    suspend fun catalogContentTarget(
        editionLocalId: Long,
        itemLocalId: Long,
        isCurrent: () -> Boolean,
    ): CatalogContentTarget? = null

    suspend fun catalogContentTargets(
        editionLocalId: Long,
        itemLocalIds: List<Long>,
        isCurrent: () -> Boolean,
    ): Map<Long, CatalogContentTarget> = buildMap {
        for (itemLocalId in itemLocalIds.distinct()) {
            catalogContentTarget(editionLocalId, itemLocalId, isCurrent)?.let { put(itemLocalId, it) }
        }
    }

    suspend fun authorCatalogContentBatch(
        observations: List<SecondaryContentIdentity>,
        commands: List<SyncCommand>,
        metadata: LocalContentMetadata? = null,
    ): List<StoredOperation> = error("Catalog content writer is unavailable")

    suspend fun commitTrackerIncoming(
        request: TrackerIncomingCommit,
        isCurrent: () -> Boolean,
    ): TrackerIncomingResult = error("Tracker incoming writer is unavailable")
    suspend fun authorObservedSecondaryBatch(
        commands: List<SyncCommand>,
        mutations: List<SecondaryContentMutation>,
        expectedCategories: Map<String, Long?>,
        editions: List<OrganizationEdition>,
        isCurrent: () -> Boolean,
    ): List<StoredOperation> = error("Observed secondary writer is unavailable")
    suspend fun authorOrganizationBatch(
        commands: List<SyncCommand>,
        expectedCategories: Map<String, Long?>,
        editions: List<OrganizationEdition>,
        isCurrent: () -> Boolean,
    ): List<StoredOperation> = error("Organization writer is unavailable")
    suspend fun createCategory(categoryId: String, name: String) = author(CreateCategory(categoryId, name))
    suspend fun renameCategory(categoryId: String, name: String, basis: Set<String>) =
        author(EditCategory(categoryId, name), basis)
    suspend fun deleteCategory(categoryId: String, basis: Set<String>) = author(DeleteCategory(categoryId), basis)
    suspend fun setCategoryOrder(categoryIds: List<String>, basis: Set<String>) =
        author(SetCategoryOrder(categoryIds), basis)
    suspend fun setMemberships(editionId: String, categoryIds: Set<String>, basis: Set<String>) =
        author(SetMemberships(editionId, categoryIds), basis)
    suspend fun setFavorite(editionId: String, value: Boolean, basis: Set<String>) =
        author(SetFavorite(editionId, value), basis)
    suspend fun advance(payload: Advance, basis: Set<String>) = author(payload, basis)
    fun continuationChanges(): Flow<ContentContinuationRevision> = emptyFlow()

    suspend fun captureContinuation(
        editionLocalId: Long,
        isCurrent: () -> Boolean,
    ): ContentContinuationSnapshot? = null

    suspend fun captureContentDecision(
        edition: EditionKey,
        editionLocalId: Long,
        item: ItemKey?,
        itemLocalId: Long?,
        isCurrent: () -> Boolean,
    ): ContentDecisionSnapshot = error("Content decision writer is unavailable")
    suspend fun authorContentDecision(
        snapshot: ContentDecisionSnapshot,
        command: SyncCommand,
        isCurrent: () -> Boolean,
    ): StoredOperation = error("Content decision writer is unavailable")
    suspend fun authorContentDecisionBatch(
        snapshot: ContentDecisionSnapshot,
        commands: List<SyncCommand>,
        isCurrent: () -> Boolean,
    ): List<StoredOperation> = error("Content decision writer is unavailable")
    suspend fun receive(bytes: ByteArray)
    suspend fun acknowledge(receipt: DurableReceipt)
    suspend fun state(): SyncState
    suspend fun outbox(): List<StoredOperation>
    suspend fun privacyHeld(): List<HeldOperation>
    suspend fun checkpoints(): Map<String, Long>
    suspend fun preparePrivacyControls(): List<PrivacyControlRequest>
    suspend fun privacyControls(): List<PrivacyControlRequest>
    suspend fun privacyReceipts(): List<PrivacyControlReceipt>
    suspend fun reconcilePrivacy(request: PrivacyControlRequest, receipt: PrivacyControlReceipt)
    suspend fun conflictSummary(isCurrent: () -> Boolean = { true }): StackConflictSummary =
        StackConflictSummary.empty(organizationStack ?: Stack.MANGA)
}
