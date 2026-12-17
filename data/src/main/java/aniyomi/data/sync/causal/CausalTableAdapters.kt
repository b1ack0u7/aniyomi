package aniyomi.data.sync.causal

import aniyomi.domain.sync.causal.AliasEdition
import aniyomi.domain.sync.causal.AliasItem
import aniyomi.domain.sync.causal.AssociationCategory
import aniyomi.domain.sync.causal.CatalogContentTarget
import aniyomi.domain.sync.causal.DeclareEdition
import aniyomi.domain.sync.causal.DeclareItem
import aniyomi.domain.sync.causal.DurableReceipt
import aniyomi.domain.sync.causal.EditionKey
import aniyomi.domain.sync.causal.Field
import aniyomi.domain.sync.causal.FieldRef
import aniyomi.domain.sync.causal.HeldOperation
import aniyomi.domain.sync.causal.ItemKey
import aniyomi.domain.sync.causal.LocalContentMetadata
import aniyomi.domain.sync.causal.LocalIncorporationStatus
import aniyomi.domain.sync.causal.Origin
import aniyomi.domain.sync.causal.Position
import aniyomi.domain.sync.causal.PrivacyControlOutcome
import aniyomi.domain.sync.causal.PrivacyControlReceipt
import aniyomi.domain.sync.causal.PrivacyControlRequest
import aniyomi.domain.sync.causal.RedactedActivity
import aniyomi.domain.sync.causal.SeasonProjectionSnapshot
import aniyomi.domain.sync.causal.SecondaryContentIdentity
import aniyomi.domain.sync.causal.SecondaryContentMutation
import aniyomi.domain.sync.causal.Stack
import aniyomi.domain.sync.causal.StackConflictSummary
import aniyomi.domain.sync.causal.StoredOperation
import aniyomi.domain.sync.causal.SyncScope
import aniyomi.domain.sync.causal.SyncState
import aniyomi.domain.sync.causal.SyncWire
import aniyomi.domain.sync.causal.TrackerIncomingCommit
import aniyomi.domain.sync.causal.Value
import aniyomi.domain.sync.causal.trailingSlashAlternate
import kotlinx.coroutines.flow.Flow
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json
import java.util.IdentityHashMap

internal data class CausalSyncBindingRow(
    val collectionId: String,
    val dataEpoch: String,
    val entityKind: String,
    val stableId: String,
    val localId: Long?,
    val sourceId: Long?,
    val parentStableId: String?,
    val urlFingerprint: String,
) {
    fun toBinding() = Binding(entityKind, stableId, localId, sourceId, parentStableId, urlFingerprint)
}

internal data class CausalControlRow(val requestBytes: ByteArray, val receiptBytes: ByteArray?)
internal data class CausalControlStats(
    val totalCount: Long,
    val confirmedCount: Long,
    val maxRowId: Long,
    val requestBytesSum: Long,
    val receiptBytesSum: Long,
)
internal data class ControlSnapshot(
    val fingerprint: String,
    val cancelledIds: Set<String>,
)
internal class ControlSnapshotCache {
    private var entry: Pair<CausalControlStats, ControlSnapshot>? = null

    @Synchronized
    fun get(stats: CausalControlStats): ControlSnapshot? = entry?.takeIf { it.first == stats }?.second

    @Synchronized
    fun put(stats: CausalControlStats, snapshot: ControlSnapshot) {
        entry = stats to snapshot
    }

    @Synchronized
    fun clear() {
        entry = null
    }
}
internal data class CausalOutboxRow(val sequence: Long, val originalBytes: ByteArray, val suppressed: Long)
internal data class CausalOutboxReceiptRow(
    val operationId: String,
    val deviceId: String,
    val sequence: Long,
    val originalHash: String,
    val suppressed: Long,
)
internal data class CausalCategoryArchiveRow(val stableId: String, val localId: Long)
internal data class CausalIncorporationTitleRow(
    val id: Long,
    val sourceId: Long,
    val remoteUrl: String,
    val remoteTitle: String,
    val favorite: Boolean,
    val parentId: Long? = null,
    val seasonNumber: Double = -1.0,
    val seasonOrder: Long = 0L,
)
internal data class CausalIncorporationItemRow(
    val id: Long,
    val parentId: Long,
    val remoteUrl: String,
    val remoteName: String,
    val completed: Boolean,
    val bookmark: Boolean,
    val position: Long,
    val filler: Boolean?,
    val lastActivityMs: Long?,
)
internal data class CausalJobMetaRow(
    val deviceId: String,
    val jobId: String,
    val expectedFingerprint: String,
    val completed: Long,
    val total: Long,
    val status: String,
    val planSize: Long,
)
internal data class CausalParentRow(val id: Long, val sourceId: Long, val remoteUrl: String)
internal data class CausalItemRow(val id: Long, val parentId: Long, val remoteUrl: String, val remoteName: String)
internal data class CausalRowGeneration(val localId: Long, val generation: Long)
internal data class CausalInvalidationRevision(val nativeRevision: Long, val syncRevision: Long)

internal interface CausalSyncTables {
    fun getScope(collectionId: String, dataEpoch: String, deviceId: String): Long?
    fun insertScope(collectionId: String, dataEpoch: String, deviceId: String)
    fun updateSequence(value: Long, collectionId: String, dataEpoch: String, deviceId: String)
    fun getEvent(collectionId: String, dataEpoch: String, id: String): EventProjection?
    fun getEventsByIds(collectionId: String, dataEpoch: String, ids: Collection<String>): List<EventProjection>
    fun getSessionEvents(
        collectionId: String,
        dataEpoch: String,
        deviceId: String,
        prefix: String,
        upperBound: String,
    ): List<ByteArray>
    fun getEventByDot(collectionId: String, dataEpoch: String, device: String, sequence: Long): EventProjection?
    fun eventFingerprints(collectionId: String, dataEpoch: String, version: Long): List<EventFingerprintRow>
    fun largeOpeningJournal(collectionId: String, dataEpoch: String): Boolean
    fun openingEventPayloads(collectionId: String, dataEpoch: String): List<OpeningPayload>
    fun getEvents(collectionId: String, dataEpoch: String): List<EventProjection>
    fun insertEvent(
        collectionId: String,
        dataEpoch: String,
        operationId: String,
        deviceId: String,
        sequence: Long,
        originalHash: String,
        bytes: ByteArray,
        status: String,
    )
    fun updateEventProjection(bytes: ByteArray, collectionId: String, dataEpoch: String, operationId: String)
    fun getEventStatus(collectionId: String, dataEpoch: String, operationId: String): String
    fun appliedDeliveryMetadata(
        collectionId: String,
        dataEpoch: String,
        ids: Collection<String>,
    ): List<AppliedDeliveryMetadata>
    fun matchesAppliedDelivery(
        collectionId: String,
        dataEpoch: String,
        operationId: String,
        deviceId: String,
        sequence: Long,
        hash: String,
    ): Boolean
    fun updateEventStatus(status: String, collectionId: String, dataEpoch: String, id: String)
    fun getOutbox(collectionId: String, dataEpoch: String): List<Pair<String, ByteArray>>
    fun matchesAppliedPublication(
        collectionId: String,
        dataEpoch: String,
        operationId: String,
        deviceId: String,
        sequence: Long,
        hash: String,
    ): Boolean
    fun firstPublishable(collectionId: String, dataEpoch: String, deviceId: String): ByteArray?
    fun publicationQueue(
        collectionId: String,
        dataEpoch: String,
        deviceId: String,
        maxOperations: Long,
    ): List<CausalOutboxRow>
    fun publicationConfirmationPrefix(
        collectionId: String,
        dataEpoch: String,
        deviceId: String,
        maxOperations: Long,
    ): List<PendingPublication>
    fun getOutboxReceipt(collectionId: String, dataEpoch: String, id: String): CausalOutboxReceiptRow?
    fun getHeldOutbox(collectionId: String, dataEpoch: String, deviceId: String): List<HeldOperation>
    fun unsuppressedOutboxIds(collectionId: String, dataEpoch: String): List<String>
    fun suppressOutboxBatch(collectionId: String, dataEpoch: String, operationIds: Collection<String>)
    fun eraseSuppressedOutboxBatch(collectionId: String, dataEpoch: String, operationIds: Collection<String>)
    fun insertOutbox(
        collectionId: String,
        dataEpoch: String,
        operationId: String,
        deviceId: String,
        sequence: Long,
        originalHash: String,
        originalBytes: ByteArray,
    )
    fun suppressOutbox(collectionId: String, dataEpoch: String, id: String)
    fun eraseSuppressedOutbox(collectionId: String, dataEpoch: String, id: String)
    fun deleteOutboxExact(
        collectionId: String,
        dataEpoch: String,
        operationId: String,
        deviceId: String,
        sequence: Long,
        originalHash: String,
    )
    fun getCheckpoints(collectionId: String, dataEpoch: String): Map<String, Long>
    fun upsertCheckpoint(collectionId: String, dataEpoch: String, device: String, sequence: Long)
    fun getBindings(collectionId: String, dataEpoch: String): List<CausalSyncBindingRow>
    fun getBinding(collectionId: String, dataEpoch: String, kind: String, stableId: String): CausalSyncBindingRow?
    fun getBindingsByIds(
        collectionId: String,
        dataEpoch: String,
        kind: String,
        stableIds: Collection<String>,
    ): List<CausalSyncBindingRow>
    fun getBindingsForLocal(kind: String, localId: Long): List<CausalSyncBindingRow>
    fun getBindingsForLocals(kind: String, localIds: Collection<Long>): List<CausalSyncBindingRow> =
        localIds.distinct().flatMap { getBindingsForLocal(kind, it) }
    fun upsertBinding(
        collectionId: String,
        dataEpoch: String,
        kind: String,
        stableId: String,
        localId: Long?,
        sourceId: Long?,
        parentId: String?,
        fingerprint: String,
    )
    fun validEditionBindingCandidates(collectionId: String, dataEpoch: String): List<ValidEditionBinding>
    fun validEditionBindingCandidatesByIds(
        collectionId: String,
        dataEpoch: String,
        stableIds: Collection<String>,
    ): List<ValidEditionBinding>
    fun validItemBindingCandidates(collectionId: String, dataEpoch: String): List<ValidItemBinding>
    fun validItemBindingCandidatesByIds(
        collectionId: String,
        dataEpoch: String,
        stableIds: Collection<String>,
    ): List<ValidItemBinding>
    fun itemParentsByLocalIds(localIds: Collection<Long>): Map<Long, Long>
    fun boundEditionTitles(
        collectionId: String,
        dataEpoch: String,
        stableIds: Collection<String>,
    ): List<BoundEditionTitle>
    fun getControls(collectionId: String, dataEpoch: String): List<CausalControlRow>
    fun hasUnconfirmedControls(collectionId: String, dataEpoch: String): Boolean
    fun controlStats(collectionId: String, dataEpoch: String): CausalControlStats
    fun insertControl(
        collectionId: String,
        dataEpoch: String,
        requestDigest: String,
        operationId: String,
        deviceId: String,
        sequence: Long,
        originalHash: String,
        requestBytes: ByteArray,
    )
    fun completeControl(receiptBytes: ByteArray, collectionId: String, dataEpoch: String, requestDigest: String)
    fun deleteUnconfirmedControl(collectionId: String, dataEpoch: String, requestDigest: String)
    fun edition(id: Long): LocalEdition?
    fun item(id: Long): LocalItem?
    fun project(field: Field, id: Long, value: Value)
    fun contentMetadata(itemId: Long, metadata: LocalContentMetadata)
    fun historyOwnershipConflicts(edition: Long?, item: Long?, collectionId: String, dataEpoch: String): List<Long>
    fun clearProjectedHistory(
        edition: Long?,
        item: Long?,
        preservedItems: List<Long>,
        collectionId: String,
        dataEpoch: String,
    )
    fun clearProjectedHistoryBatch(itemIds: Collection<Long>, collectionId: String, dataEpoch: String)
    fun historyCandidateItems(
        collectionId: String,
        dataEpoch: String,
        editionId: Long?,
        itemId: Long?,
    ): List<Long>
    fun upsertProjectedHistory(itemId: Long, timestampMs: Long)
    fun hasUnconfirmedPublication(collectionId: String, dataEpoch: String, deviceId: String, sequence: Long): Boolean
    fun publicationCounts(collectionId: String, dataEpoch: String, deviceId: String): Pair<Long, Long>
    fun publicationTitleSequences(
        collectionId: String,
        dataEpoch: String,
        deviceId: String,
    ): List<Pair<String, Long>>
    fun publicationNonPrimaryEvents(
        collectionId: String,
        dataEpoch: String,
        deviceId: String,
        after: Long,
        size: Long,
    ): List<PublicationTitleEvent>
    fun publicationConfirmedThrough(collectionId: String, dataEpoch: String, deviceId: String): Long
    fun continuityTopologyPayloads(collectionId: String, dataEpoch: String): List<ByteArray>
    fun continuityUnindexedTopologyPayloads(collectionId: String, dataEpoch: String): List<ByteArray>
}

internal interface CausalIncorporationTables {
    fun foreignContentOwners(collectionId: String, dataEpoch: String): List<Long?>
    fun foreignCategoryOwners(collectionId: String, dataEpoch: String): List<Long?>
    fun latestJobStatus(collectionId: String, dataEpoch: String, deviceId: String): String?
    fun hasRunningBackupImportJob(collectionId: String, dataEpoch: String, deviceId: String): Boolean
    fun findTitle(sourceId: Long, url: String): Long?
    fun receipts(collectionId: String, dataEpoch: String): Set<String>
    fun suppressNativeHistory(itemIds: Collection<Long>, collectionId: String, dataEpoch: String)
    fun revision(): Long
    fun invalidationRevision(collectionId: String, dataEpoch: String): CausalInvalidationRevision
    fun planRevision(collectionId: String, dataEpoch: String, deviceId: String, jobId: String): Long?
    fun jobRow(collectionId: String, dataEpoch: String, deviceId: String, jobId: String): CausalJobMetaRow?
    fun jobRows(collectionId: String, dataEpoch: String, deviceId: String): List<CausalJobMetaRow>
    fun allJobRows(collectionId: String, dataEpoch: String): List<CausalJobMetaRow>
    fun planChunk(
        start: String,
        size: String,
        collectionId: String,
        dataEpoch: String,
        deviceId: String,
        jobId: String,
    ): ByteArray
    fun saveJob(
        collectionId: String,
        dataEpoch: String,
        deviceId: String,
        jobId: String,
        plan: String,
        expected: String,
        completed: Long,
        total: Long,
        status: String,
    )
    fun updateJobProgress(
        expected: String,
        completed: Long,
        total: Long,
        status: String,
        collectionId: String,
        dataEpoch: String,
        deviceId: String,
        jobId: String,
    )
    fun rewritePlan(plan: String, collectionId: String, dataEpoch: String, deviceId: String, jobId: String)
    fun generation(kind: String, localId: Long): Long?
    fun generations(kind: String, localIds: Collection<Long>): Map<Long, Long> = if (localIds.isEmpty()) {
        emptyMap()
    } else {
        localIds.distinct().mapNotNull { id -> generation(kind, id)?.let { id to it } }.toMap()
    }
    fun titles(): List<CausalIncorporationTitleRow>
    fun titlesByIds(localIds: Collection<Long>): List<CausalIncorporationTitleRow> =
        if (localIds.isEmpty()) emptyList() else titles().filter { it.id in localIds }
    fun projectionTitle(id: Long): CausalIncorporationTitleRow?
    fun items(localId: Long): List<CausalIncorporationItemRow>
    fun allItems(localIds: Collection<Long>): List<CausalIncorporationItemRow>
    fun memberships(localId: Long): List<Long>
    fun allMemberships(localIds: Collection<Long>): List<Pair<Long, Long>>
    fun sourceName(sourceId: Long): String?
    fun sourcesByIds(sourceIds: Collection<Long>): Map<Long, String>
    fun upsertSourceIfMissing(sourceId: Long, sourceName: String)
    fun categories(): List<IncorporationLocalCategory>
    fun receipt(collectionId: String, dataEpoch: String, stableId: String, localId: Long): Long?
    fun saveReceipt(collectionId: String, dataEpoch: String, stableId: String, localId: Long, generation: Long)
    fun createTitle(sourceId: Long, url: String, name: String)
    fun backfillBlankTitle(name: String, localId: Long)
    fun isUntouchedBrowseStub(localId: Long): Boolean
    fun isTitleInitialized(localId: Long): Boolean
    fun alignTitleUrl(url: String, localId: Long)
    fun findItem(parentId: Long, url: String): Long?
    fun createItem(parentId: Long, url: String, name: String, parentTitle: String = "")
    fun alignItemUrl(url: String, localId: Long)
}

internal interface CausalBackupImportTables {
    fun jobs(collectionId: String, dataEpoch: String, deviceId: String): List<CausalJobMetaRow>
    fun allJobs(collectionId: String, dataEpoch: String): List<CausalJobMetaRow>
    fun planChunk(
        start: String,
        size: String,
        collectionId: String,
        dataEpoch: String,
        deviceId: String,
        jobId: String,
    ): ByteArray
    fun saveJob(
        collectionId: String,
        dataEpoch: String,
        deviceId: String,
        jobId: String,
        plan: String,
        expected: String,
        completed: Long,
        total: Long,
        status: String,
    )
    fun rewritePlan(plan: String, collectionId: String, dataEpoch: String, deviceId: String, jobId: String)
    fun manifest(collectionId: String, dataEpoch: String, sourceId: String): List<String>
    fun accept(collectionId: String, dataEpoch: String, sourceId: String, entityId: String)
    fun observations(collectionId: String, dataEpoch: String): List<String>
    fun observe(collectionId: String, dataEpoch: String, observationId: String)
    fun projections(collectionId: String, dataEpoch: String): Map<String, String>
    fun projected(collectionId: String, dataEpoch: String, fieldId: String, fingerprint: String)
}

internal interface CausalOrganizationTables {
    fun getCategoryBindings(collectionId: String, dataEpoch: String): Map<String, Long?>
    fun getCategoryRow(localId: Long): IncorporationLocalCategory?
    fun getCategoryOwners(localId: Long): List<Pair<String, String>>
    fun bindCategory(collectionId: String, dataEpoch: String, stableId: String, localId: Long)
    fun toggleCategoryHidden(localId: Long)
    fun associationCategory(localId: Long): AssociationCategory?
    fun getCategoryArchive(collectionId: String, dataEpoch: String, stableId: String): Boolean
    fun createCategory(name: String)
    fun restoreCategory(collectionId: String, dataEpoch: String, stableId: String)
    fun lastCategoryId(): Long
    fun restoreMembers(localId: Long, collectionId: String, dataEpoch: String, stableId: String)
    fun renameCategory(name: String, localId: Long)
    fun orderCategory(order: Long, localId: Long)
    fun archiveCategory(collectionId: String, dataEpoch: String, stableId: String, localId: Long)
    fun clearArchivedMembers(collectionId: String, dataEpoch: String, stableId: String)
    fun archiveMembers(collectionId: String, dataEpoch: String, stableId: String, localId: Long)
    fun removeCategory(localId: Long)
    fun categoryMembers(localId: Long): List<Long>
    fun addCategoryMember(editionId: Long, categoryId: Long)
    fun removeCategoryMember(editionId: Long, categoryId: Long)
    fun categoriesByTitleId(editionLocalId: Long): List<Long>
}

internal interface CausalReviewProjectionTables {
    fun migration(collectionId: String, dataEpoch: String, version: Long): Pair<Long, Boolean>?
    fun unindexedEvents(
        collectionId: String,
        dataEpoch: String,
        after: Long,
        batch: Long,
    ): List<ReviewProjectionMigrationEvent>
    fun saveMigration(collectionId: String, dataEpoch: String, through: Long, version: Long, complete: Long)
    fun putEvent(
        collectionId: String,
        dataEpoch: String,
        id: String,
        editionId: String?,
        itemId: String?,
        relatedEditionId: String?,
        kind: String,
        status: String,
        importSourceId: String?,
        decisionId: String?,
        activityId: String?,
        categoryId: String?,
    )
    fun hasPeerMembershipForCategory(
        collectionId: String,
        dataEpoch: String,
        editionId: String,
        operationId: String,
        categoryId: String,
    ): Boolean
    fun setEventStatus(status: String, collectionId: String, dataEpoch: String, id: String)
    fun invalidateProjection(collectionId: String, dataEpoch: String, editionId: String)
    fun invalidateAllProjections(collectionId: String, dataEpoch: String)
    fun requiresGlobalReplay(collectionId: String, dataEpoch: String): Boolean
    fun requiresEditionReplay(collectionId: String, dataEpoch: String, editionId: String): Boolean
    fun hasPending(collectionId: String, dataEpoch: String): Boolean
    fun hasUnpreparedLocalRedactions(collectionId: String, dataEpoch: String, deviceId: String): Boolean
    fun hasLocalPrivacyCandidates(collectionId: String, dataEpoch: String, deviceId: String): Boolean
    fun hasForeignImportIdentities(
        collectionId: String,
        dataEpoch: String,
        source: String,
        decisions: List<String>,
        edition: String,
    ): Boolean
    fun hasActivityIdentities(collectionId: String, dataEpoch: String, activities: List<String>): Boolean
    fun hasForeignActivityIdentities(
        collectionId: String,
        dataEpoch: String,
        activities: List<String>,
        edition: String,
    ): Boolean
    fun editionEvents(collectionId: String, dataEpoch: String, editionId: String): List<ByteArray>
    fun projection(collectionId: String, dataEpoch: String, editionId: String, maxBytes: Long): String?
    fun putProjection(collectionId: String, dataEpoch: String, editionId: String, projection: String)
    fun replayEditions(collectionId: String, dataEpoch: String, editions: List<String>): List<String?>
}

internal interface CausalSecondaryTables {
    fun parent(editionLocalId: Long): CausalParentRow?
    fun bindingParents(ids: List<Long>): List<CausalParentRow>
    fun bindingItems(ids: List<Long>): List<CausalItemRow>
    fun childrenForParent(parentId: Long): List<CausalItemRow>
    fun rowGenerations(kind: String, ids: List<Long>): List<CausalRowGeneration>
    fun rowBindings(kind: String, ids: List<Long>): List<CausalSyncBindingRow>
    fun catalogScopeWriter(collectionId: String, dataEpoch: String): String?
    fun sparseKnownItems(collectionId: String, dataEpoch: String, itemIds: List<String>): List<String?>
    fun catalogProjectionParents(
        collectionId: String,
        dataEpoch: String,
        projectionVersion: Long,
        allParents: Long,
        parentIds: List<Long>,
    ): List<Long?>
    fun unboundCatalogChildren(parentId: Long): List<Long>
}

internal interface CausalSeasonDelegate {
    fun projectSeasons(scope: SyncScope, state: SyncState, bindings: List<Binding>) = Unit
    fun projectDetachedSeasons(scope: SyncScope, state: SyncState, bindings: List<Binding>) = Unit
    fun seasonProjections(scope: SyncScope): Map<String, SeasonProjectionSnapshot> = emptyMap()
    fun seasonStatuses(scope: SyncScope): Map<String, String> = emptyMap()
    fun seasonStatus(scope: SyncScope, edition: String): String? = null
    fun enrichIncorporationTitles(
        scope: SyncScope,
        rows: List<CausalIncorporationTitleRow>,
        itemsByParent: Map<Long, List<CausalIncorporationItemRow>>,
        membershipsByParent: Map<Long, List<Long>>,
        sourceNames: Map<Long, String>,
    ): List<IncorporationLocalTitle>
    fun enrichIncorporationTitle(
        scope: SyncScope,
        row: CausalIncorporationTitleRow,
        items: List<IncorporationLocalItem>,
        memberships: List<Long>,
        sourceName: String,
    ): IncorporationLocalTitle
}

internal interface CausalDatabaseSession {
    val stack: Stack
    val sync: CausalSyncTables
    val incorporation: CausalIncorporationTables
    val backupImport: CausalBackupImportTables
    val delivery: DeliveryTables
    val organization: CausalOrganizationTables
    val reviewProjection: CausalReviewProjectionTables
    val secondary: CausalSecondaryTables
    val seasons: CausalSeasonDelegate
    val migrationRows: MigrationRows
    fun snapshotStore(scope: SyncScope): SnapshotStore
    fun invalidateSnapshots(collectionId: String, dataEpoch: String, keepSnapshotId: String?)
    fun invalidateSnapshotJob(collectionId: String, dataEpoch: String, snapshotId: String)
    fun catalogAdmissionRows(scope: SyncScope, identity: SecondaryContentIdentity): CatalogAdmissionRows
    fun sparseCatalogTargets(
        scope: SyncScope,
        editionLocalId: Long,
        itemLocalIds: List<Long>,
    ): Map<Long, CatalogContentTarget>
    fun prepareSparseCatalogTargets(
        scope: SyncScope,
        observations: List<SecondaryContentIdentity>,
        store: SyncStore,
        engine: DurableSyncEngine,
        batchOperationId: String,
    ): PreparedSparseCatalogAdmission
    fun admitSparseCatalogTarget(
        scope: SyncScope,
        observation: SecondaryContentIdentity,
        store: SyncStore,
        engine: DurableSyncEngine,
        operationId: String,
    ): ItemKey
    fun validateTrackerIncoming(request: TrackerIncomingCommit)
    fun applyTrackerIncomingAssociation(request: TrackerIncomingCommit)
    fun trackerReceipt(planId: String): Pair<Triple<String, String, String>, String>?
    fun recordTrackerReceipt(
        planId: String,
        collectionId: String,
        dataEpoch: String,
        deviceId: String,
        fingerprint: String,
    )
    fun validateHistoryLibraryObservation(mutation: SecondaryContentMutation)
    fun transaction(block: TransactionScope.() -> Unit)

    interface TransactionScope {
        fun afterCommit(block: () -> Unit)
        fun afterRollback(block: () -> Unit)
    }
}

internal interface CausalRepositoryBackend {
    val stack: Stack
    val handlerIdentity: Any
    suspend fun isInTransaction(): Boolean
    suspend fun <T> await(inTransaction: Boolean = false, block: CausalDatabaseSession.() -> T): T
    fun continuationChanges(scope: SyncScope): Flow<aniyomi.domain.sync.causal.ContentContinuationRevision>
}

internal class ConflictSummaryCache {
    private var entry: Triple<SyncStateCacheKey, Long, StackConflictSummary>? = null

    @Synchronized
    fun get(stateKey: SyncStateCacheKey, nativeRevision: Long): StackConflictSummary? =
        entry?.takeIf { it.first == stateKey && it.second == nativeRevision }?.third

    @Synchronized
    fun put(stateKey: SyncStateCacheKey, nativeRevision: Long, summary: StackConflictSummary) {
        val current = entry
        if (current == null ||
            stateKey.syncRevision > current.first.syncRevision ||
            (stateKey.syncRevision == current.first.syncRevision && nativeRevision >= current.second)
        ) {
            entry = Triple(stateKey, nativeRevision, summary)
        }
    }

    @Synchronized
    fun clear() {
        entry = null
    }
}

internal class BackupImportProjectionCache {
    data class Snapshot(
        val entries: Map<String, String>,
        val hasFieldKeys: Boolean,
        val hasCategoryOrderKey: Boolean,
        val hasMembershipKeys: Boolean,
        val hasSeasonKeys: Boolean,
    )

    @Volatile
    private var snapshot: Snapshot? = null

    fun get(): Snapshot? = snapshot

    @Synchronized
    fun set(entries: Map<String, String>): Snapshot =
        buildSnapshot(HashMap(entries)).also { snapshot = it }

    @Synchronized
    fun applyUpdates(updates: Map<String, String>) {
        val current = snapshot ?: return
        if (updates.isEmpty()) return
        val next = HashMap<String, String>(current.entries.size + updates.size)
        next.putAll(current.entries)
        next.putAll(updates)
        snapshot = buildSnapshot(next)
    }

    @Synchronized
    fun clear() {
        snapshot = null
    }

    private fun buildSnapshot(entries: Map<String, String>): Snapshot {
        var hasField = false
        var hasOrder = false
        var hasMembership = false
        var hasSeason = false
        for (key in entries.keys) {
            when {
                key == "category-order" -> hasOrder = true
                key.startsWith("field:") -> hasField = true
                key.startsWith("memberships:") -> hasMembership = true
                key.startsWith("season:") -> hasSeason = true
            }
            if (hasField && hasOrder && hasMembership && hasSeason) break
        }
        return Snapshot(entries, hasField, hasOrder, hasMembership, hasSeason)
    }
}

internal class CausalSyncStore(
    private val session: CausalDatabaseSession,
    private val scope: SyncScope,
    private val backupImport: BackupImportEngine,
    private val eventDecodings: EventDecodings = EventDecodings(),
    private val stateCache: SyncStateCache? = null,
    private val historyBarriers: HistoryBarrierState? = null,
    private val sharedBackupImportStore: BackupImportStore? = null,
    private val readOnly: Boolean = false,
    private val historyBarrierChanged: () -> Unit = {},
) : BulkSyncStore {
    private val backupImportStore: BackupImportStore by lazy {
        sharedBackupImportStore
            ?: CausalBackupImportStore(session, scope, historyBarriers?.backupProjectionCache, historyBarriers)
    }
    private val stack = session.stack
    private val q get() = session.sync
    private val c get() = scope.collectionId
    private val e get() = scope.dataEpoch

    override fun snapshotLocalTitles() = CausalIncorporationStore(session, scope).titles()
    override fun snapshotLocalCategories() = CausalIncorporationStore(session, scope).categories()
    override fun snapshotLocalFingerprint(): String {
        val local = CausalIncorporationStore(session, scope)
        local.assertScopeOwnership()
        return local.revision().toString() + Json.encodeToString(
            ListSerializer(IncorporationLocalTitle.serializer()),
            local.titles(),
        ) +
            Json.encodeToString(
                ListSerializer(IncorporationLocalCategory.serializer()),
                local.categories(),
            ) +
            local.jobs().sortedBy { it.id }.toString()
    }

    override var activatingSnapshot: String? = null
    override fun historyBarrierApplied() {
        session.invalidateSnapshots(c, e, activatingSnapshot)
        historyBarrierChanged()
    }

    private data class IndexedDeliveryPreState(
        val invalidationToken: String,
        val previousConflictSummary: StackConflictSummary?,
        val previousFullState: SyncState?,
    )

    private var pendingFullState: Pair<SyncStateCacheKey, SyncState>? = null
    private var controlsMutatedInTx = false
    private var pendingControlSnapshot: Pair<CausalControlStats, ControlSnapshot>? = null
    private var pendingMaterializedRevision: Pair<String?, String>? = null
    private var pendingConflictSummary: Triple<SyncStateCacheKey, Long, StackConflictSummary>? = null
    private var pendingHistoryScrubEpoch: Long = 0L
    private var pendingHistoryScrub: MutableMap<String, MutableSet<String>>? = null
    private var commitHookInstalled = false

    private fun installCommitHook() {
        if (commitHookInstalled) return
        commitHookInstalled = true
        session.transaction {
            afterCommit {
                pendingFullState?.let { (cachedKey, cachedState) -> stateCache?.put(cachedKey, cachedState) }
                if (controlsMutatedInTx) {
                    val snapshot = pendingControlSnapshot
                    if (snapshot != null) {
                        historyBarriers?.controlCache?.put(snapshot.first, snapshot.second)
                    } else {
                        historyBarriers?.controlCache?.clear()
                    }
                }
                pendingMaterializedRevision?.let { (expectedPre, post) ->
                    val shared = historyBarriers
                    if (shared != null && (expectedPre == null || shared.materializedRemoteRevision == expectedPre)) {
                        shared.materializedRemoteRevision = post
                    }
                }
                pendingConflictSummary?.let { (key, nativeRev, summary) ->
                    historyBarriers?.conflictSummaryCache?.put(key, nativeRev, summary)
                }
                pendingHistoryScrub?.let { scrubbed ->
                    val shared = historyBarriers
                    val expectedEpoch = pendingHistoryScrubEpoch
                    if (shared != null) {
                        scrubbed.forEach { (aliasKey, barrierIds) ->
                            shared.recordIncorporationHistoryScrubbed(aliasKey, barrierIds, expectedEpoch)
                        }
                    }
                }
                pendingFullState = null
                controlsMutatedInTx = false
                pendingControlSnapshot = null
                pendingMaterializedRevision = null
                pendingConflictSummary = null
                pendingHistoryScrub = null
                commitHookInstalled = false
            }
            afterRollback {
                pendingFullState = null
                controlsMutatedInTx = false
                pendingControlSnapshot = null
                pendingMaterializedRevision = null
                pendingConflictSummary = null
                pendingHistoryScrub = null
                commitHookInstalled = false
            }
        }
    }

    private fun ensureControlSnapshot(): ControlSnapshot {
        val stats = q.controlStats(c, e)
        if (!controlsMutatedInTx) {
            historyBarriers?.controlCache?.get(stats)?.let { return it }
        } else {
            pendingControlSnapshot?.takeIf { it.first == stats }?.let { return it.second }
        }
        val rows = q.getControls(c, e)
        val fingerprint = rows.joinToString(";") { row ->
            "${row.requestBytes.size}:${row.requestBytes.contentHashCode()}:" +
                "${row.receiptBytes?.size ?: -1}:${row.receiptBytes?.contentHashCode() ?: 0}"
        }
        val cancelledDigests = HashSet<String>()
        for (row in rows) {
            val receiptBytes = row.receiptBytes ?: continue
            val receipt = PrivacyControlReceipt.decode(receiptBytes)
            if (receipt.outcome == PrivacyControlOutcome.CANCELLED) {
                cancelledDigests.add(receipt.requestDigest)
            }
        }
        val cancelledIds = if (cancelledDigests.isEmpty()) {
            emptySet()
        } else {
            rows.mapNotNullTo(HashSet()) { row ->
                val request = PrivacyControlRequest.decode(row.requestBytes)
                request.marker.operation.operationId.takeIf { request.digest in cancelledDigests }
            }
        }
        val snapshot = ControlSnapshot(fingerprint, cancelledIds)
        if (controlsMutatedInTx) {
            pendingControlSnapshot = stats to snapshot
            installCommitHook()
        } else {
            historyBarriers?.controlCache?.put(stats, snapshot)
        }
        return snapshot
    }

    private fun currentInvalidationToken(): String =
        session.incorporation.invalidationRevision(c, e).let { "${it.nativeRevision}:${it.syncRevision}" }

    internal fun currentStateCacheKey(): SyncStateCacheKey {
        val revision = session.incorporation.invalidationRevision(c, e).syncRevision
        return SyncStateCacheKey(revision, ensureControlSnapshot().fingerprint)
    }

    override fun cachedFullState(): SyncState? {
        val key = currentStateCacheKey()
        pendingFullState?.takeIf { it.first == key }?.let { return it.second }
        return stateCache?.get(key)
    }

    override fun rememberFullState(state: SyncState) {
        if (stateCache == null || readOnly) return
        val key = currentStateCacheKey()
        pendingFullState = key to state
        installCommitHook()
    }

    override fun materializedRemoteRevision(): String? =
        pendingMaterializedRevision?.second ?: historyBarriers?.materializedRemoteRevision

    override fun rememberMaterializedRemoteRevision(token: String) {
        if (historyBarriers == null) return
        pendingMaterializedRevision = null to token
        installCommitHook()
    }

    override fun captureIndexedDeliveryPreState(): Any? {
        val shared = historyBarriers ?: return null
        val rev = session.incorporation.invalidationRevision(c, e)
        val token = "${rev.nativeRevision}:${rev.syncRevision}"
        val stateKey = SyncStateCacheKey(rev.syncRevision, ensureControlSnapshot().fingerprint)
        val previousSummary = pendingConflictSummary
            ?.takeIf { it.first == stateKey && it.second == rev.nativeRevision }
            ?.third
            ?: shared.conflictSummaryCache.get(stateKey, rev.nativeRevision)
        val previousFullState = pendingFullState
            ?.takeIf { it.first == stateKey }
            ?.second
            ?: stateCache?.get(stateKey)
        return IndexedDeliveryPreState(token, previousSummary, previousFullState)
    }

    override fun onIndexedDeliveryApplied(
        preState: Any?,
        materializationNeutral: Boolean,
        projections: Map<String, SyncState>,
        patchSummary: (StackConflictSummary) -> StackConflictSummary,
        patchState: ((SyncState) -> SyncState?)?,
    ) {
        val pre = preState as? IndexedDeliveryPreState ?: return
        val shared = historyBarriers ?: return
        val rev = session.incorporation.invalidationRevision(c, e)
        val postToken = "${rev.nativeRevision}:${rev.syncRevision}"
        if (materializationNeutral) {
            val currentMat = pendingMaterializedRevision?.second ?: shared.materializedRemoteRevision
            if (currentMat == pre.invalidationToken) {
                val expectedPre = if (pendingMaterializedRevision != null) {
                    pendingMaterializedRevision?.first
                } else {
                    pre.invalidationToken
                }
                pendingMaterializedRevision = expectedPre to postToken
                installCommitHook()
            }
        }
        val postKey by lazy { SyncStateCacheKey(rev.syncRevision, ensureControlSnapshot().fingerprint) }
        val prevSummary = pre.previousConflictSummary
        if (prevSummary != null &&
            projections.values.none {
                it.editionAliases.isNotEmpty() ||
                    it.organization.aliases.isNotEmpty() ||
                    it.organization.seasonCycles.isNotEmpty()
            }
        ) {
            val updated = patchSummary(prevSummary)
            pendingConflictSummary = Triple(postKey, rev.nativeRevision, updated)
            installCommitHook()
        }
        if (stateCache != null && pre.previousFullState != null && patchState != null) {
            val patched = patchState(pre.previousFullState)
            if (patched != null) {
                pendingFullState = postKey to patched
                installCommitHook()
            }
        }
    }

    internal fun refreshPendingPostWriteKeys() {
        if (pendingMaterializedRevision == null && pendingConflictSummary == null && pendingFullState == null) return
        val rev = session.incorporation.invalidationRevision(c, e)
        val postToken = "${rev.nativeRevision}:${rev.syncRevision}"
        val postKey by lazy { SyncStateCacheKey(rev.syncRevision, ensureControlSnapshot().fingerprint) }
        pendingMaterializedRevision = pendingMaterializedRevision?.let { (expectedPre, _) -> expectedPre to postToken }
        pendingConflictSummary = pendingConflictSummary?.let { (_, _, summary) ->
            Triple(postKey, rev.nativeRevision, summary)
        }
        pendingFullState = pendingFullState?.let { (_, state) -> postKey to state }
    }

    override fun rememberBackupProjections(fields: List<ProjectedField>) =
        backupImport.rememberProjectedFields(
            this,
            CausalIncorporationStore(session, scope),
            backupImportStore,
            fields,
        )

    override fun rememberBackupOrganizationProjection(
        state: SyncState,
        includeSeasons: Boolean,
        titles: List<Long>?,
    ) =
        backupImport.rememberProjectedOrganization(
            this,
            CausalIncorporationStore(session, scope),
            backupImportStore,
            state,
            includeSeasons,
            titles,
        )

    override var deferProjection: Boolean = false
    override var deferSeasons: Boolean = false
    override var projectionEditions: Set<Long>? = null
    override fun seasonProjections() = session.seasons.seasonProjections(scope)
    override fun seasonStatuses() = session.seasons.seasonStatuses(scope)
    override fun seasonStatus(edition: String): String? = session.seasons.seasonStatus(scope, edition)

    override val reviewedProjection: ReviewedProjectionIndex by lazy {
        val queries = session.reviewProjection
        ReviewedProjectionIndex(
            migration = { queries.migration(c, e, ReviewedProjectionIndex.VERSION) },
            unindexedEvents = { after, batch -> queries.unindexedEvents(c, e, after, batch) },
            saveMigration = { through, complete ->
                queries.saveMigration(c, e, through, ReviewedProjectionIndex.VERSION, if (complete) 1L else 0L)
            },
            putEvent = { id, target, status, source, decision, activity ->
                queries.putEvent(
                    c, e, id, target.editionId, target.itemId, target.relatedEditionId,
                    target.kind, status, source, decision, activity, target.categoryId,
                )
            },
            invalidateProjection = { queries.invalidateProjection(c, e, it) },
            invalidateAllProjections = { queries.invalidateAllProjections(c, e) },
            requiresGlobalReplay = { queries.requiresGlobalReplay(c, e) },
            requiresEditionReplay = { queries.requiresEditionReplay(c, e, it) },
            hasPending = { queries.hasPending(c, e) },
            hasLocalRedactions = { queries.hasUnpreparedLocalRedactions(c, e, scope.deviceId) },
            hasForeignImportIdentities = { source, decisions, edition ->
                queries.hasForeignImportIdentities(c, e, source, decisions, edition)
            },
            hasActivityIdentities = { activities ->
                queries.hasActivityIdentities(c, e, activities)
            },
            storedEditionEvents = { edition -> queries.editionEvents(c, e, edition) },
            readProjection = { queries.projection(c, e, it, ReviewedProjectionIndex.MAX_PROJECTION_BYTES) },
            putProjection = { edition, projection -> queries.putProjection(c, e, edition, projection) },
            replayEditions = { editions ->
                editions.chunked(200).flatMap { ids ->
                    queries.replayEditions(c, e, ids).mapNotNull { it }
                }.toSet()
            },
            hasForeignActivityIdentities = { activities, edition ->
                queries.hasForeignActivityIdentities(c, e, activities, edition)
            },
            hasPeerMembershipForCategory = { edition, category, operationId ->
                queries.hasPeerMembershipForCategory(c, e, edition, operationId, category)
            },
        )
    }

    override fun sequence(): Long {
        q.insertScope(c, e, scope.deviceId)
        return requireNotNull(q.getScope(c, e, scope.deviceId))
    }

    override fun sequence(value: Long) = q.updateSequence(value, c, e, scope.deviceId)

    override fun eventById(id: String) = q.getEvent(c, e, id)?.let(eventDecodings::decode)

    override fun eventsByIds(ids: Collection<String>): Map<String, Event> {
        if (ids.isEmpty()) return emptyMap()
        val result = HashMap<String, Event>(ids.size * 2)
        for (chunk in ids.distinct().chunked(900)) {
            for (row in q.getEventsByIds(c, e, chunk)) {
                result[row.operationId] = eventDecodings.decode(row)
            }
        }
        return result
    }

    override fun eventByDot(device: String, sequence: Long) =
        q.getEventByDot(c, e, device, sequence)?.let(eventDecodings::decode)

    override fun eventFingerprint(): String = eventFingerprint(
        q.eventFingerprints(c, e, ReviewedProjectionIndex.VERSION),
    )

    override fun identityAliases() = (
        q.continuityTopologyPayloads(c, e) +
            if (reviewedProjection.migrationComplete()) {
                emptyList()
            } else {
                q.continuityUnindexedTopologyPayloads(c, e)
            }
        )
        .map { SyncWire.decode(it).payload }
        .filter { it is AliasEdition || it is AliasItem }

    override fun events() = eventDecodings.decode(q.getEvents(c, e))

    override fun insert(stored: StoredOperation, originalHash: String) {
        pendingFullState = null
        val op = stored.operation
        q.insertEvent(c, e, op.operationId, op.deviceId, op.sequence, originalHash, stored.bytes(), "pending")
        reviewedProjection.record(op, "pending")
    }

    override fun insertReviewed(event: Event) {
        check(event.status == "applied")
        pendingFullState = null
        val op = event.decoded
        q.insertEvent(c, e, op.operationId, op.deviceId, op.sequence, event.originalHash, event.bytes, event.status)
        reviewedProjection.record(op, event.status)
    }

    override fun redact(stored: StoredOperation) {
        pendingFullState = null
        val operation = stored.operation
        q.updateEventProjection(stored.bytes(), c, e, operation.operationId)
        val status = q.getEventStatus(c, e, operation.operationId)
        reviewedProjection.record(operation, status)
    }

    override fun redactWithStatus(stored: StoredOperation, status: String) {
        pendingFullState = null
        val operation = stored.operation
        q.updateEventProjection(stored.bytes(), c, e, operation.operationId)
        reviewedProjection.record(operation, status)
    }

    override fun status(id: String, value: String) {
        pendingFullState = null
        q.updateEventStatus(value, c, e, id)
        session.reviewProjection.setEventStatus(value, c, e, id)
    }

    override fun lastPublicationSequence(): Long =
        (q.getScope(c, e, scope.deviceId) ?: 1L) - 1L

    override fun hasUnconfirmedPublication(sequence: Long): Boolean =
        q.hasUnconfirmedPublication(c, e, scope.deviceId, sequence)

    override fun publicationQueue(maxOperations: Int, maxBytes: Int): List<StoredOperation> {
        require(maxOperations > 0 && maxBytes >= SyncWire.MAX_OPERATION_BYTES) {
            "Publication window must fit one operation"
        }
        return buildList {
            var previous: Long? = null
            var remaining = maxBytes
            for (row in q.publicationQueue(c, e, scope.deviceId, maxOperations.toLong())) {
                if (row.suppressed != 0L || previous?.let { row.sequence - 1L != it } == true) break
                if (row.originalBytes.size > remaining) break
                val decoded = StoredOperation.decode(row.originalBytes)
                check(decoded.operation.origin != Origin.INCOGNITO) { "Incognito operation cannot be published" }
                add(decoded)
                remaining -= row.originalBytes.size
                previous = row.sequence
            }
        }
    }

    override fun matchesAppliedPublication(operation: StoredOperation): Boolean {
        val decoded = operation.operation
        return q.matchesAppliedPublication(c, e, decoded.operationId, scope.deviceId, decoded.sequence, operation.hash)
    }

    override fun matchesFirstPublishable(operation: StoredOperation): Boolean =
        q.firstPublishable(c, e, scope.deviceId)?.contentEquals(operation.bytes()) == true

    override fun firstPublishable(): StoredOperation? =
        q.firstPublishable(c, e, scope.deviceId)?.let(StoredOperation::decode)?.also {
            check(it.operation.origin != Origin.INCOGNITO) { "Incognito operation cannot be published" }
        }

    override fun publicationConfirmationPrefix(maxOperations: Int) =
        q.publicationConfirmationPrefix(c, e, scope.deviceId, maxOperations.toLong())

    override fun removeConfirmedPublication(operation: StoredOperation) {
        val op = operation.operation
        q.deleteOutboxExact(c, e, op.operationId, scope.deviceId, op.sequence, operation.hash)
    }

    override fun matchesAppliedDelivery(operation: StoredOperation): Boolean {
        val op = operation.operation
        return q.matchesAppliedDelivery(c, e, op.operationId, op.deviceId, op.sequence, operation.hash)
    }

    override fun matchesAppliedDeliveries(operations: List<StoredOperation>): Boolean =
        matchesAppliedDeliveryMetadata(operations) { ids ->
            q.appliedDeliveryMetadata(c, e, ids)
        }

    override fun appliedDeliveryIds(operations: List<StoredOperation>): Set<String> =
        matchedAppliedDeliveryIds(operations) { ids ->
            q.appliedDeliveryMetadata(c, e, ids)
        }

    override fun outbox() = q.getOutbox(c, e).filter { (deviceId, _) ->
        deviceId == scope.deviceId
    }.map { (_, bytes) -> StoredOperation.decode(bytes) }

    override fun enqueue(stored: StoredOperation) {
        val op = stored.operation
        require(op.origin != Origin.INCOGNITO) { "Incognito operations cannot be enqueued" }
        q.insertOutbox(c, e, op.operationId, op.deviceId, op.sequence, stored.hash, stored.bytes())
    }

    override fun enqueueReviewed(event: Event) {
        val op = event.decoded
        require(op.origin != Origin.INCOGNITO) { "Incognito operations cannot be enqueued" }
        q.insertOutbox(c, e, op.operationId, op.deviceId, op.sequence, event.operation.hash, event.bytes)
    }

    override fun held(): List<HeldOperation> = q.getHeldOutbox(c, e, scope.deviceId)

    override fun hold(id: String) {
        q.suppressOutbox(c, e, id)
        q.eraseSuppressedOutbox(c, e, id)
    }

    override fun unsuppressedOutboxIds(): Set<String> = q.unsuppressedOutboxIds(c, e).toHashSet()

    override fun holdBatch(ids: Collection<String>) {
        if (ids.isEmpty()) return
        for (chunk in ids.distinct().chunked(900)) {
            q.suppressOutboxBatch(c, e, chunk)
            q.eraseSuppressedOutboxBatch(c, e, chunk)
        }
    }

    override fun acknowledge(receipt: DurableReceipt) {
        val row = q.getOutboxReceipt(c, e, receipt.operationId) ?: return
        require(row.originalHash == receipt.operationHash)
        q.deleteOutboxExact(c, e, row.operationId, row.deviceId, row.sequence, row.originalHash)
    }

    override fun controlRequests() = q.getControls(c, e).map {
        PrivacyControlRequest.decode(it.requestBytes)
    }

    override fun controlReceipts() = q.getControls(c, e).mapNotNull {
        it.receiptBytes?.let(PrivacyControlReceipt::decode)
    }

    override fun hasUnconfirmedControls() = q.hasUnconfirmedControls(c, e)

    override fun cancelledControlOperationIds(): Set<String> = ensureControlSnapshot().cancelledIds

    override fun saveControl(request: PrivacyControlRequest) {
        pendingFullState = null
        controlsMutatedInTx = true
        pendingControlSnapshot = null
        installCommitHook()
        val operation = request.marker.operation
        val redaction = operation.payload as RedactedActivity
        q.insertControl(
            c,
            e,
            request.digest,
            operation.operationId,
            operation.deviceId,
            operation.sequence,
            redaction.originalHash,
            request.bytes(),
        )
    }

    override fun saveControlReceipt(request: PrivacyControlRequest, receipt: PrivacyControlReceipt) {
        pendingFullState = null
        controlsMutatedInTx = true
        pendingControlSnapshot = null
        installCommitHook()
        q.completeControl(receipt.bytes(), c, e, request.digest)
    }

    override fun deleteUnconfirmedControl(requestDigest: String) {
        pendingFullState = null
        controlsMutatedInTx = true
        pendingControlSnapshot = null
        installCommitHook()
        q.deleteUnconfirmedControl(c, e, requestDigest)
    }

    private fun historyScrubAliasKey(state: SyncState): String {
        if (state.editionAliases.isEmpty() && state.itemAliases.isEmpty()) return ""
        val editions = state.editionAliases.entries.sortedBy { it.key }.joinToString(",") { "${it.key}->${it.value}" }
        val items = state.itemAliases.entries.sortedBy { it.key }.joinToString(",") { "${it.key}->${it.value}" }
        return "$editions|$items"
    }

    override fun scrubIncorporationHistory(state: SyncState) {
        val barrierIds = state.history.barriers.keys
        if (barrierIds.isEmpty()) return
        val aliasKey = historyScrubAliasKey(state)
        val shared = historyBarriers
        val currentEpoch = shared?.scrubEpoch ?: 0L
        if (shared != null && pendingHistoryScrub != null && pendingHistoryScrubEpoch != currentEpoch) {
            pendingHistoryScrub = null
        }
        if (pendingHistoryScrub?.get(aliasKey)?.containsAll(barrierIds) == true) return
        if (shared != null && !shared.needsIncorporationHistoryScrub(aliasKey, barrierIds)) return
        val backup = session.backupImport
        backup.allJobs(c, e).forEach { job ->
            val plan = readIncorporationPlan(job.planSize) { start, size ->
                backup.planChunk(start.toString(), size.toString(), c, e, job.deviceId, job.jobId)
            }
            val scrubbed = scrubBackupImportPlan(plan, state, scope, stack)
            if (scrubbed !== plan && scrubbed != plan) {
                backup.rewritePlan(scrubbed, c, e, job.deviceId, job.jobId)
            }
        }
        val incorporation = session.incorporation
        incorporation.allJobRows(c, e).forEach { job ->
            val plan = readIncorporationPlan(job.planSize) { start, size ->
                incorporation.planChunk(start.toString(), size.toString(), c, e, job.deviceId, job.jobId)
            }
            val scrubbed = scrubIncorporationPlan(plan, state, scope, stack)
            if (scrubbed !== plan && scrubbed != plan) {
                incorporation.rewritePlan(scrubbed, c, e, job.deviceId, job.jobId)
            }
        }
        if (shared != null) {
            if (pendingHistoryScrub == null) {
                pendingHistoryScrubEpoch = currentEpoch
                pendingHistoryScrub = LinkedHashMap()
            }
            pendingHistoryScrub!!.getOrPut(aliasKey) { HashSet() }.addAll(barrierIds)
            installCommitHook()
        }
    }

    override fun checkpoints() = q.getCheckpoints(c, e)
    override fun checkpoint(device: String, sequence: Long) = q.upsertCheckpoint(c, e, device, sequence)
    override fun bindings() = q.getBindings(c, e).map { it.toBinding() }
    override fun binding(kind: String, stableId: String) = q.getBinding(c, e, kind, stableId)?.toBinding()

    override fun bindings(kind: String, stableIds: Collection<String>): List<Binding> {
        if (stableIds.isEmpty()) return emptyList()
        val result = ArrayList<Binding>(stableIds.size)
        for (chunk in stableIds.distinct().chunked(900)) {
            q.getBindingsByIds(c, e, kind, chunk).forEach { result.add(it.toBinding()) }
        }
        return result
    }

    override fun bindingsForLocal(kind: String, localId: Long): List<Binding> =
        q.getBindingsForLocal(kind, localId).mapNotNull { row ->
            row.toBinding().takeIf { row.collectionId == c && row.dataEpoch == e }
        }

    override fun validEditionBindings() = q.validEditionBindingCandidates(c, e)
    override fun validEditionBindingsByIds(stableIds: Collection<String>): List<ValidEditionBinding> {
        if (stableIds.isEmpty()) return emptyList()
        val result = ArrayList<ValidEditionBinding>(stableIds.size)
        for (chunk in stableIds.distinct().chunked(900)) {
            result.addAll(q.validEditionBindingCandidatesByIds(c, e, chunk))
        }
        return result
    }
    override fun validItemBindings() = q.validItemBindingCandidates(c, e)
    override fun validItemBindingsByIds(stableIds: Collection<String>): List<ValidItemBinding> {
        if (stableIds.isEmpty()) return emptyList()
        val result = ArrayList<ValidItemBinding>(stableIds.size)
        for (chunk in stableIds.distinct().chunked(900)) {
            result.addAll(q.validItemBindingCandidatesByIds(c, e, chunk))
        }
        return result
    }
    override fun itemParentsByLocalIds(localIds: Collection<Long>): Map<Long, Long> {
        if (localIds.isEmpty()) return emptyMap()
        val result = HashMap<Long, Long>(localIds.size * 2)
        for (chunk in localIds.distinct().chunked(900)) {
            result.putAll(q.itemParentsByLocalIds(chunk))
        }
        return result
    }
    override fun boundEditionTitles(stableIds: Collection<String>): List<BoundEditionTitle> {
        if (stableIds.isEmpty()) return emptyList()
        val result = ArrayList<BoundEditionTitle>(stableIds.size)
        for (chunk in stableIds.distinct().chunked(900)) {
            result.addAll(q.boundEditionTitles(c, e, chunk))
        }
        return result
    }

    override fun bind(binding: Binding) {
        if (binding.localId != null) {
            require(
                q.getBindingsForLocal(binding.kind, binding.localId).all {
                    it.collectionId == c && it.dataEpoch == e
                },
            ) { "Local row already bound to another scope" }
        }
        val old = binding(binding.kind, binding.stableId)
        require(
            old == null ||
                (
                    old.fingerprint == binding.fingerprint &&
                        old.sourceId == binding.sourceId &&
                        old.parentId == binding.parentId
                    ),
        ) { "Identity binding collision" }
        pendingFullState = null
        q.upsertBinding(
            c,
            e,
            binding.kind,
            binding.stableId,
            binding.localId,
            binding.sourceId,
            binding.parentId,
            binding.fingerprint,
        )
    }

    override fun bindBatch(bindings: List<Binding>) {
        if (bindings.isEmpty()) return
        for ((kind, group) in bindings.groupBy { it.kind }) {
            val localIds = group.mapNotNull { it.localId }.distinct()
            if (localIds.isNotEmpty()) {
                for (chunk in localIds.chunked(900)) {
                    require(q.getBindingsForLocals(kind, chunk).all { it.collectionId == c && it.dataEpoch == e }) {
                        "Local row already bound to another scope"
                    }
                }
            }
            val existingByStableId = bindings(
                kind,
                group.map {
                    it.stableId
                },
            ).associateBy { it.stableId }.toMutableMap()
            for (binding in group) {
                val old = existingByStableId[binding.stableId]
                require(
                    old == null ||
                        (
                            old.fingerprint == binding.fingerprint &&
                                old.sourceId == binding.sourceId &&
                                old.parentId == binding.parentId
                            ),
                ) { "Identity binding collision" }
                existingByStableId[binding.stableId] = binding
            }
        }
        pendingFullState = null
        for (binding in bindings) {
            q.upsertBinding(
                c,
                e,
                binding.kind,
                binding.stableId,
                binding.localId,
                binding.sourceId,
                binding.parentId,
                binding.fingerprint,
            )
        }
    }

    override fun categoryBindings() = session.organization.getCategoryBindings(c, e)
    override fun associationCategory(localId: Long): AssociationCategory? =
        session.organization.associationCategory(localId)

    override fun bindCategory(stableId: String, localId: Long) {
        val organization = session.organization
        require(localId > 0 && organization.getCategoryRow(localId) != null) {
            "Missing personal category"
        }
        require(
            organization.getCategoryOwners(localId).all { (col, ep) -> col == c && ep == e },
        ) { "Local category belongs to another scope" }
        val old = categoryBindings()[stableId]
        require(old == null || old == localId) { "Category already bound" }
        require(old == localId || categoryBindings().none { it.key != stableId && it.value == localId }) {
            "Category identity requires explicit association"
        }
        pendingFullState = null
        organization.bindCategory(c, e, stableId, localId)
    }

    override fun projectCategories(
        state: SyncState,
        bindings: List<Binding>,
        events: List<Event>,
        membershipsOnly: Boolean,
    ) {
        val organization = session.organization
        val local = CausalIncorporationStore(session, scope)
        projectCategories(
            object : CategoryProjection {
                override fun bindings() = categoryBindings()
                override fun bind(stableId: String, localId: Long) = organization.bindCategory(c, e, stableId, localId)
                override fun create(stableId: String, aliases: List<String>, name: String): Long {
                    val archiveId = (listOf(stableId) + aliases).distinct().firstOrNull {
                        organization.getCategoryArchive(c, e, it)
                    }
                    if (archiveId == null) {
                        organization.createCategory(name)
                    } else {
                        organization.restoreCategory(c, e, archiveId)
                    }
                    val localId = organization.lastCategoryId()
                    if (archiveId != null) {
                        aliases.forEach { organization.restoreMembers(localId, c, e, it) }
                    }
                    val sort = requireNotNull(organization.getCategoryRow(localId)).order
                    local.rememberCategorySort(localId, sort, backupImportStore)
                    return localId
                }
                override fun rename(localId: Long, name: String) = organization.renameCategory(name, localId)
                override fun order(localId: Long, order: Long) {
                    organization.orderCategory(order, localId)
                    local.rememberCategorySort(localId, order, backupImportStore)
                }
                override fun delete(localId: Long) {
                    categoryBindings().filterValues { it == localId }.keys.forEach { stableId ->
                        organization.archiveCategory(c, e, stableId, localId)
                        organization.clearArchivedMembers(c, e, stableId)
                        organization.archiveMembers(c, e, stableId, localId)
                    }
                    organization.removeCategory(localId)
                }
                override fun members(localId: Long) = organization.categoryMembers(localId)
                override fun member(editionId: Long, categoryId: Long, present: Boolean) {
                    if (present) {
                        organization.addCategoryMember(editionId, categoryId)
                    } else {
                        organization.removeCategoryMember(editionId, categoryId)
                    }
                }
            },
            state,
            bindings,
            events.filter { it.decoded.operationId in state.appliedOperationIds }.map { it.decoded },
            membershipsOnly,
        )
    }

    override fun projectSeasons(state: SyncState, bindings: List<Binding>) =
        session.seasons.projectSeasons(scope, state, bindings)

    override fun projectDetachedSeasons(state: SyncState, bindings: List<Binding>) =
        session.seasons.projectDetachedSeasons(scope, state, bindings)

    override fun edition(id: Long) = q.edition(id)
    override fun item(id: Long) = q.item(id)
    override fun project(field: Field, id: Long, value: Value) = q.project(field, id, value)
    override fun contentMetadata(itemId: Long, metadata: LocalContentMetadata) = q.contentMetadata(itemId, metadata)
    override fun historyOwnershipConflict(edition: Long?, item: Long?) =
        q.historyOwnershipConflicts(edition, item, c, e).isNotEmpty()

    override fun clearHistory(edition: Long?, item: Long?, preservedItems: List<Long>) =
        q.clearProjectedHistory(edition, item, preservedItems, c, e)

    override fun clearHistoryBatch(itemIds: Collection<Long>) {
        if (itemIds.isEmpty()) return
        for (chunk in itemIds.distinct().chunked(900)) {
            q.clearProjectedHistoryBatch(chunk, c, e)
        }
    }

    override fun historyCandidateItems(editionId: Long?, itemId: Long?) =
        q.historyCandidateItems(c, e, editionId, itemId)

    override fun history(item: Long, timestamp: Long) = q.upsertProjectedHistory(item, timestamp)
}

internal class CausalIncorporationStore(
    private val session: CausalDatabaseSession,
    private val scope: SyncScope,
    private val historyBarriers: HistoryBarrierState? = null,
) : IncorporationStore {
    private val q get() = session.incorporation

    fun ownsScope() =
        q.foreignContentOwners(scope.collectionId, scope.dataEpoch).isEmpty() &&
            q.foreignCategoryOwners(scope.collectionId, scope.dataEpoch).isEmpty()

    override fun approved() =
        q.latestJobStatus(scope.collectionId, scope.dataEpoch, scope.deviceId) ==
            LocalIncorporationStatus.COMPLETE.name

    override fun hasPendingBackupImport() =
        q.hasRunningBackupImportJob(scope.collectionId, scope.dataEpoch, scope.deviceId)

    override fun findEdition(key: EditionKey) = q.findTitle(key.sourceId, key.url)
    override fun receiptIds() = q.receipts(scope.collectionId, scope.dataEpoch)
    override fun assertScopeOwnership() {
        require(ownsScope()) { "Library rows belong to another collection or epoch" }
    }
    override fun catalogAdmission(identity: SecondaryContentIdentity) =
        session.catalogAdmissionRows(scope, identity)

    override fun suppressHistory(localItemIds: List<Long>) {
        localItemIds.chunked(500).forEach { items ->
            q.suppressNativeHistory(items, scope.collectionId, scope.dataEpoch)
        }
    }

    override fun revision() = q.revision()
    override fun invalidationToken(): String = q.invalidationRevision(scope.collectionId, scope.dataEpoch)
        .let { "${it.nativeRevision}:${it.syncRevision}" }

    override fun planRevision(id: String): Long? =
        q.planRevision(scope.collectionId, scope.dataEpoch, scope.deviceId, id)

    override fun job(id: String): IncorporationStoredJob? =
        q.jobRow(scope.collectionId, scope.dataEpoch, scope.deviceId, id)?.let { row ->
            val plan = readIncorporationPlan(row.planSize) { start, size ->
                q.planChunk(start.toString(), size.toString(), scope.collectionId, scope.dataEpoch, scope.deviceId, id)
            }
            IncorporationStoredJob(
                row.jobId,
                plan,
                row.expectedFingerprint,
                row.completed.toInt(),
                row.total.toInt(),
                row.status,
            )
        }

    override fun generation(kind: String, id: Long) = if (kind == "work") {
        0L
    } else {
        q.generation(kind, id)
    }

    override fun generations(kind: String, ids: Collection<Long>): Map<Long, Long> {
        if (ids.isEmpty()) return emptyMap()
        if (kind == "work") return ids.distinct().associateWith { 0L }
        val result = HashMap<Long, Long>(ids.size * 2)
        for (chunk in ids.distinct().chunked(900)) {
            result.putAll(q.generations(kind, chunk))
        }
        return result
    }

    override fun titles(): List<IncorporationLocalTitle> = loadTitles(q.titles())

    override fun titlesByIds(ids: Collection<Long>): List<IncorporationLocalTitle> {
        if (ids.isEmpty()) return emptyList()
        val rows = ids.distinct().chunked(900).flatMap { q.titlesByIds(it) }
        return loadTitles(rows)
    }

    private fun loadTitles(rows: List<CausalIncorporationTitleRow>): List<IncorporationLocalTitle> {
        if (rows.isEmpty()) return emptyList()
        val localIds = rows.map { it.id }
        val itemsByParent = HashMap<Long, MutableList<CausalIncorporationItemRow>>(localIds.size * 2)
        for (chunk in localIds.chunked(900)) {
            for (item in q.allItems(chunk)) {
                itemsByParent.getOrPut(item.parentId) { mutableListOf() }.add(item)
            }
        }
        val membershipsByParent = HashMap<Long, MutableList<Long>>(localIds.size * 2)
        for (chunk in localIds.chunked(900)) {
            for ((parentId, categoryId) in q.allMemberships(chunk)) {
                membershipsByParent.getOrPut(parentId) { mutableListOf() }.add(categoryId)
            }
        }
        val sourceIds = rows.map { it.sourceId }.distinct()
        val sourceNames = HashMap<Long, String>(sourceIds.size * 2)
        for (chunk in sourceIds.chunked(900)) {
            sourceNames.putAll(q.sourcesByIds(chunk))
        }
        return session.seasons.enrichIncorporationTitles(
            scope,
            rows,
            itemsByParent,
            membershipsByParent,
            sourceNames,
        )
    }

    override fun title(id: Long): IncorporationLocalTitle? {
        val row = q.projectionTitle(id) ?: return null
        val items = q.items(id).map { item ->
            IncorporationLocalItem(
                item.id,
                item.remoteUrl,
                item.remoteName,
                item.completed,
                item.bookmark,
                item.position,
                item.filler,
                item.lastActivityMs,
            )
        }
        val memberships = q.memberships(id)
        val sourceName = q.sourceName(row.sourceId) ?: "Source ${row.sourceId}"
        return session.seasons.enrichIncorporationTitle(scope, row, items, memberships, sourceName)
    }

    override fun categories() = q.categories()
    override fun categorySortProjections() = session.backupImport.projections(scope.collectionId, scope.dataEpoch)

    fun rememberCategorySort(localId: Long, sort: Long, backupImportStore: BackupImportStore? = null) {
        val generation = requireNotNull(generation("category", localId))
        val key = categorySortProjectionKey(localId)
        val value = categorySortProjectionValue(generation, sort)
        if (backupImportStore != null) {
            backupImportStore.projected(key, value)
        } else {
            session.backupImport.projected(scope.collectionId, scope.dataEpoch, key, value)
        }
    }

    override fun jobs() = q.jobRows(scope.collectionId, scope.dataEpoch, scope.deviceId).map {
        val plan = readIncorporationPlan(it.planSize) { start, size ->
            q.planChunk(
                start.toString(),
                size.toString(),
                scope.collectionId,
                scope.dataEpoch,
                scope.deviceId,
                it.jobId,
            )
        }
        IncorporationStoredJob(
            it.jobId,
            plan,
            it.expectedFingerprint,
            it.completed.toInt(),
            it.total.toInt(),
            it.status,
        )
    }

    override fun saveJob(job: IncorporationStoredJob) {
        if (job.status == LocalIncorporationStatus.RUNNING.name) {
            historyBarriers?.invalidateIncorporationHistoryScrub()
        }
        q.saveJob(
            scope.collectionId,
            scope.dataEpoch,
            scope.deviceId,
            job.id,
            job.plan,
            job.expected,
            job.completed.toLong(),
            job.total.toLong(),
            job.status,
        )
    }

    override fun saveJobProgress(job: IncorporationStoredJob) {
        require(q.jobRow(scope.collectionId, scope.dataEpoch, scope.deviceId, job.id) != null) {
            "Unknown incorporation job"
        }
        q.updateJobProgress(
            job.expected,
            job.completed.toLong(),
            job.total.toLong(),
            job.status,
            scope.collectionId,
            scope.dataEpoch,
            scope.deviceId,
            job.id,
        )
    }

    override fun incorporated(stableId: String, localId: Long, kind: String): Boolean {
        val recorded = q.receipt(scope.collectionId, scope.dataEpoch, stableId, localId) ?: return false
        return recorded == generation(kind, localId)
    }

    override fun complete(stableId: String, localId: Long, kind: String) = q.saveReceipt(
        scope.collectionId,
        scope.dataEpoch,
        stableId,
        localId,
        requireNotNull(generation(kind, localId)),
    )

    override fun completeBatch(kind: String, entries: List<Pair<String, Long>>) {
        if (entries.isEmpty()) return
        val gens = generations(kind, entries.map { it.second })
        for ((stableId, localId) in entries) {
            q.saveReceipt(scope.collectionId, scope.dataEpoch, stableId, localId, requireNotNull(gens[localId]))
        }
    }

    override fun materialize(edition: DeclareEdition): Long {
        val key = edition.key
        val existing = q.findTitle(key.sourceId, key.url)
        if (existing != null) {
            if (edition.name.isNotBlank()) q.backfillBlankTitle(edition.name, existing)
            return existing
        }
        q.upsertSourceIfMissing(key.sourceId, edition.sourceName)
        q.createTitle(key.sourceId, key.url, edition.name)
        return requireNotNull(q.findTitle(key.sourceId, key.url))
    }

    override fun materialize(item: DeclareItem, parent: Long): Long {
        val existing = q.findItem(parent, item.key.url)
        if (existing != null) return existing
        val parentTitle = q.projectionTitle(parent)?.remoteTitle.orEmpty()
        q.createItem(parent, item.key.url, item.name, parentTitle)
        return requireNotNull(q.findItem(parent, item.key.url))
    }

    override fun materializeItems(parent: Long, items: List<DeclareItem>): Map<String, Long> {
        if (items.isEmpty()) return emptyMap()
        val existing = q.items(parent).associate { it.remoteUrl to it.id }.toMutableMap()
        val parentTitle by lazy { q.projectionTitle(parent)?.remoteTitle.orEmpty() }
        var created = false
        for (item in items) {
            if (item.key.url !in existing) {
                q.createItem(parent, item.key.url, item.name, parentTitle)
                created = true
            }
        }
        if (created) {
            for (row in q.items(parent)) {
                existing[row.remoteUrl] = row.id
            }
        }
        return existing
    }

    override fun isUntouchedBrowseStub(localId: Long): Boolean = q.isUntouchedBrowseStub(localId)
    override fun isTitleInitialized(localId: Long): Boolean = q.isTitleInitialized(localId)
    override fun alignEditionUrl(localId: Long, url: String) = q.alignTitleUrl(url, localId)
    override fun findItem(parent: Long, url: String): Long? = q.findItem(parent, url)
    override fun findItems(parent: Long): Map<String, Long> = q.items(parent).associate { it.remoteUrl to it.id }
    override fun alignItemUrl(localId: Long, url: String) = q.alignItemUrl(url, localId)
    override fun mergeAndDeleteCategory(retiredLocalId: Long, retainedLocalId: Long) {
        if (retiredLocalId == retainedLocalId || retiredLocalId <= 0L) return
        val org = session.organization
        if (org.getCategoryRow(retiredLocalId) == null) return
        require(retainedLocalId > 0L && org.getCategoryRow(retainedLocalId) != null) {
            "Missing personal category"
        }
        require(
            org.getCategoryOwners(retainedLocalId).all { (col, ep) ->
                col == scope.collectionId && ep == scope.dataEpoch
            },
        ) { "Local category belongs to another scope" }
        for ((boundStable, boundLocal) in org.getCategoryBindings(scope.collectionId, scope.dataEpoch)) {
            if (boundLocal == retiredLocalId) {
                org.bindCategory(scope.collectionId, scope.dataEpoch, boundStable, retainedLocalId)
            }
        }
        for (editionId in org.categoryMembers(retiredLocalId)) {
            org.addCategoryMember(editionId, retainedLocalId)
            org.removeCategoryMember(editionId, retiredLocalId)
        }
        org.removeCategory(retiredLocalId)
    }
}

internal class CausalBackupImportStore(
    private val session: CausalDatabaseSession,
    private val scope: SyncScope,
    private val projectionCache: BackupImportProjectionCache? = null,
    private val historyBarriers: HistoryBarrierState? = null,
) : BackupImportStore {
    private val q get() = session.backupImport
    private val c get() = scope.collectionId
    private val e get() = scope.dataEpoch
    private var localProjections: HashMap<String, String>? = null
    private var pendingUpdates: HashMap<String, String>? = null
    private var commitHookInstalled = false

    private fun ensureSnapshot(): BackupImportProjectionCache.Snapshot? {
        if (pendingUpdates != null) return null
        val cache = projectionCache ?: return null
        return cache.get() ?: cache.set(q.projections(c, e))
    }

    private fun installCommitHook() {
        if (commitHookInstalled || projectionCache == null) return
        commitHookInstalled = true
        session.transaction {
            afterCommit {
                pendingUpdates?.let { projectionCache.applyUpdates(it) }
                pendingUpdates = null
                localProjections = null
                commitHookInstalled = false
            }
            afterRollback {
                pendingUpdates = null
                localProjections = null
                commitHookInstalled = false
            }
        }
    }

    override fun jobs() = q.jobs(c, e, scope.deviceId).map {
        val plan = readIncorporationPlan(it.planSize) { start, size ->
            q.planChunk(start.toString(), size.toString(), c, e, scope.deviceId, it.jobId)
        }
        IncorporationStoredJob(
            it.jobId,
            plan,
            it.expectedFingerprint,
            it.completed.toInt(),
            it.total.toInt(),
            it.status,
        )
    }

    override fun save(job: IncorporationStoredJob) {
        if (job.status == LocalIncorporationStatus.RUNNING.name) {
            historyBarriers?.invalidateIncorporationHistoryScrub()
        }
        q.saveJob(
            c,
            e,
            scope.deviceId,
            job.id,
            job.plan,
            job.expected,
            job.completed.toLong(),
            job.total.toLong(),
            job.status,
        )
    }

    override fun manifest(source: String) = q.manifest(c, e, source).toSet()
    override fun accept(source: String, entity: String) = q.accept(c, e, source, entity)
    override fun observations() = q.observations(c, e).toSet()
    override fun observe(observation: String) = q.observe(c, e, observation)

    override fun projections(): Map<String, String> {
        ensureSnapshot()?.let { return it.entries }
        localProjections?.let { return it }
        val base = projectionCache?.get()?.entries ?: q.projections(c, e)
        val merged = HashMap<String, String>(base.size + (pendingUpdates?.size ?: 0))
        merged.putAll(base)
        pendingUpdates?.let { merged.putAll(it) }
        localProjections = merged
        return merged
    }

    override fun hasFieldProjections(): Boolean =
        ensureSnapshot()?.hasFieldKeys ?: super.hasFieldProjections()

    override fun hasCategoryOrderProjection(): Boolean =
        ensureSnapshot()?.hasCategoryOrderKey ?: super.hasCategoryOrderProjection()

    override fun hasMembershipProjections(): Boolean =
        ensureSnapshot()?.hasMembershipKeys ?: super.hasMembershipProjections()

    override fun hasSeasonProjections(): Boolean =
        ensureSnapshot()?.hasSeasonKeys ?: super.hasSeasonProjections()

    override fun projected(field: String, fingerprint: String) {
        q.projected(c, e, field, fingerprint)
        if (projectionCache != null) {
            val updates = pendingUpdates ?: HashMap<String, String>().also { pendingUpdates = it }
            updates[field] = fingerprint
            localProjections?.put(field, fingerprint)
            installCommitHook()
        } else {
            localProjections?.put(field, fingerprint)
        }
    }
}

internal fun reattachSparseCatalogItemsShared(session: CausalDatabaseSession, itemLocalIds: List<Long>) {
    val stack = session.stack
    val children = itemLocalIds.chunked(900).flatMap(session.secondary::bindingItems).groupBy { it.parentId }
    for ((parentId, rows) in children) {
        val parent = session.secondary.parent(parentId) ?: continue
        val owners = session.sync.getBindingsForLocal("edition", parentId)
        val owner = owners.singleOrNull() ?: continue
        val writer = session.secondary.catalogScopeWriter(owner.collectionId, owner.dataEpoch) ?: continue
        val scope = SyncScope(owner.collectionId, owner.dataEpoch, writer)
        val edition = EditionKey(scope.collectionId, stack, parent.sourceId, parent.remoteUrl)
        if (owner.stableId != edition.id ||
            owner.sourceId != edition.sourceId ||
            owner.urlFingerprint != ItemKey(edition.id, edition.url).urlHash
        ) {
            continue
        }
        val exactKeys = rows.associate { it.id to ItemKey(edition.id, it.remoteUrl) }
        val altKeys = rows.mapNotNull { row ->
            trailingSlashAlternate(row.remoteUrl)?.let { row.id to ItemKey(edition.id, it) }
        }.toMap()
        val engine = DurableSyncEngine(scope, stack, {})
        val store = CausalSyncStore(session, scope, BackupImportEngine(scope, stack, engine)) {}
        if (!store.reviewedProjection.readyForSparseReattach(edition.id)) continue
        val candidateIds = (exactKeys.values.map { it.id } + altKeys.values.map { it.id }).distinct()
        val known = candidateIds.chunked(900).flatMap {
            session.secondary.sparseKnownItems(scope.collectionId, scope.dataEpoch, it)
        }.mapNotNull { it }.toSet()
        if (known.isEmpty()) continue
        engine.bindReviewedRemoteBatch(store, {}, edition) { batch ->
            val exactTargets = exactKeys.filterValues { key ->
                key.id in known && batch.state.hasCatalogIdentity(key)
            }
            val claimedKeyIds = exactTargets.values.mapTo(mutableSetOf()) { it.id }
            val fallbackTargets = linkedMapOf<Long, ItemKey>()
            val alignedUrls = mutableSetOf<String>()
            rows.forEach { row ->
                if (row.id in exactTargets) return@forEach
                val altKey = altKeys[row.id] ?: return@forEach
                if (altKey.id !in known || altKey.id in claimedKeyIds || !batch.state.hasCatalogIdentity(altKey)) {
                    return@forEach
                }
                if (session.sync.getBindingsForLocal("item", row.id).isNotEmpty()) return@forEach
                val retained = store.binding("item", altKey.id)
                if (retained?.localId != null) return@forEach
                if (altKey.url in alignedUrls ||
                    session.incorporation.findItem(parentId, altKey.url) != null
                ) {
                    return@forEach
                }
                claimedKeyIds += altKey.id
                alignedUrls += altKey.url
                fallbackTargets[row.id] = altKey
            }
            if (exactTargets.isEmpty() && fallbackTargets.isEmpty()) return@bindReviewedRemoteBatch false
            exactTargets.forEach { (localId, key) ->
                val current = session.sync.getBindingsForLocal("item", localId)
                require(
                    current.all {
                        it.collectionId == scope.collectionId &&
                            it.dataEpoch == scope.dataEpoch &&
                            it.stableId == key.id &&
                            it.parentStableId == edition.id &&
                            it.urlFingerprint == key.urlHash
                    },
                ) { "Catalog item belongs to another identity" }
                val retained = store.binding("item", key.id)
                require(retained?.localId == null || retained.localId == localId) {
                    "Catalog identity already belongs to another row"
                }
                batch.bindItem(key, localId)
            }
            fallbackTargets.forEach { (localId, key) ->
                session.incorporation.alignItemUrl(key.url, localId)
                batch.bindItem(key, localId)
            }
            true
        }
    }
}

internal fun detachedCausalCatalogContentShared(
    session: CausalDatabaseSession,
    parentIds: List<Long>,
): List<DetachedCatalogContent> {
    if (parentIds.isEmpty()) return emptyList()
    val stack = session.stack
    val owners = parentIds.chunked(900).flatMap {
        session.secondary.rowBindings("edition", it)
    }.groupBy { it.localId }
    val writers = mutableMapOf<Pair<String, String>, String?>()
    val verified = owners.mapNotNull { (localId, bindings) ->
        val binding = bindings.singleOrNull() ?: return@mapNotNull null
        val parent = session.secondary.parent(localId ?: return@mapNotNull null) ?: return@mapNotNull null
        val writer = writers.getOrPut(binding.collectionId to binding.dataEpoch) {
            session.secondary.catalogScopeWriter(binding.collectionId, binding.dataEpoch)
        } ?: return@mapNotNull null
        val scope = SyncScope(binding.collectionId, binding.dataEpoch, writer)
        val edition = EditionKey(scope.collectionId, stack, parent.sourceId, parent.remoteUrl)
        if (binding.stableId != edition.id ||
            binding.sourceId != edition.sourceId ||
            binding.urlFingerprint != ItemKey(edition.id, edition.url).urlHash
        ) {
            return@mapNotNull null
        }
        Triple(scope, edition, parent)
    }
    val result = mutableListOf<DetachedCatalogContent>()
    val groups = verified.groupBy { (scope) -> scope.collectionId to scope.dataEpoch }
    for (parents in groups.values) {
        val scope = parents.first().first
        val engine = DurableSyncEngine(scope, stack, {})
        val store = CausalSyncStore(session, scope, BackupImportEngine(scope, stack, engine)) {}
        val snapshots = engine.reviewedBackupStates(store, parents.mapTo(mutableSetOf()) { it.second })
        val itemsByState = IdentityHashMap<SyncState, Map<String, List<DeclareItem>>>()
        val historyByState = IdentityHashMap<SyncState, Map<String, List<aniyomi.domain.sync.causal.HistoryActivity>>>()
        val statefulByState = IdentityHashMap<SyncState, Set<String>>()
        for ((_, edition, parent) in parents) {
            val snapshot = snapshots.getValue(edition.id)
            val canonicalEdition = snapshot.editionAliases[edition.id] ?: edition.id
            val nativeUrls = session.secondary.childrenForParent(parent.id).mapTo(mutableSetOf()) { it.remoteUrl }
            val nativeIdentities = nativeUrls.mapTo(mutableSetOf()) {
                val id = ItemKey(edition.id, it).id
                snapshot.itemAliases[id] ?: id
            }
            val history = historyByState.getOrPut(snapshot) {
                snapshot.history.eligibleActivities.values.groupBy {
                    snapshot.itemAliases[it.item.id] ?: it.item.id
                }
            }
            val stateful = statefulByState.getOrPut(snapshot) {
                snapshot.registers.keys.mapNotNullTo(mutableSetOf()) { it.itemId } + history.keys
            }
            val itemsByEdition = itemsByState.getOrPut(snapshot) {
                val byEdition = HashMap<String, MutableList<DeclareItem>>()
                val seen = HashSet<String>()
                for (candidates in snapshot.items.values) {
                    for (candidate in candidates) {
                        val decl = candidate.value
                        if (seen.add(decl.key.id)) {
                            byEdition.getOrPut(decl.key.editionId) { mutableListOf() }.add(decl)
                        }
                    }
                }
                byEdition
            }
            itemsByEdition[edition.id].orEmpty().forEach { declaration ->
                val item = declaration.key
                val canonicalItem = snapshot.itemAliases[item.id] ?: item.id
                if (item.url in nativeUrls ||
                    canonicalItem in nativeIdentities ||
                    canonicalItem !in stateful
                ) {
                    return@forEach
                }
                val cycle = snapshot.itemCycles[canonicalItem]
                fun field(kind: Field): Value? {
                    val register = snapshot.registers[
                        FieldRef(
                            kind,
                            canonicalEdition,
                            canonicalItem,
                            cycle = if (kind == Field.COMPLETION || kind == Field.POSITION) cycle else null,
                        ),
                    ]
                    require(register == null || register.value != null) {
                        "Resolve conflicting detached progress before creating a backup"
                    }
                    return register?.value
                }
                val position = (field(Field.POSITION) as? Value.PositionValue)?.position
                result += DetachedCatalogContent(
                    parent.id,
                    item.url,
                    declaration.name,
                    (field(Field.COMPLETION) as? Value.BooleanValue)?.value ?: false,
                    (field(Field.BOOKMARK) as? Value.BooleanValue)?.value ?: false,
                    when (position) {
                        is Position.Pages -> position.pageIndex
                        is Position.Milliseconds -> position.positionMs
                        else -> 0
                    },
                    (field(Field.FILLER) as? Value.BooleanValue)?.value ?: false,
                    history[canonicalItem]?.maxOfOrNull { it.occurredAtUtcMs },
                )
            }
        }
    }
    return result
}
