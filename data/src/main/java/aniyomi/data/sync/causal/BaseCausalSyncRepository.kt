package aniyomi.data.sync.causal

import aniyomi.domain.sync.causal.Advance
import aniyomi.domain.sync.causal.CatalogAdmissionPreview
import aniyomi.domain.sync.causal.CatalogContentTarget
import aniyomi.domain.sync.causal.CatalogProjectionChanges
import aniyomi.domain.sync.causal.CategoryAssociationPreview
import aniyomi.domain.sync.causal.CategoryDeletionPreview
import aniyomi.domain.sync.causal.ContentContinuationRevision
import aniyomi.domain.sync.causal.ContentContinuationSnapshot
import aniyomi.domain.sync.causal.ContentDecisionSnapshot
import aniyomi.domain.sync.causal.ContentSessionCapture
import aniyomi.domain.sync.causal.DurableReceipt
import aniyomi.domain.sync.causal.EditionKey
import aniyomi.domain.sync.causal.Field
import aniyomi.domain.sync.causal.FieldRef
import aniyomi.domain.sync.causal.HistoryClearPreview
import aniyomi.domain.sync.causal.IndexedReviewedStatePersistence
import aniyomi.domain.sync.causal.ItemKey
import aniyomi.domain.sync.causal.LocalContentMetadata
import aniyomi.domain.sync.causal.MigrationContinuityAffected
import aniyomi.domain.sync.causal.MigrationContinuityStatus
import aniyomi.domain.sync.causal.MigrationTransferPersistence
import aniyomi.domain.sync.causal.OrganizationContextPersistence
import aniyomi.domain.sync.causal.OrganizationEdition
import aniyomi.domain.sync.causal.Origin
import aniyomi.domain.sync.causal.Payload
import aniyomi.domain.sync.causal.PersistencePoint
import aniyomi.domain.sync.causal.PrivacyControlReceipt
import aniyomi.domain.sync.causal.PrivacyControlRequest
import aniyomi.domain.sync.causal.PrivacyReceiptVerifier
import aniyomi.domain.sync.causal.RecordActivity
import aniyomi.domain.sync.causal.RedactedActivity
import aniyomi.domain.sync.causal.RemoteLibraryMaterialization
import aniyomi.domain.sync.causal.Reposition
import aniyomi.domain.sync.causal.ReviewedBackupBatch
import aniyomi.domain.sync.causal.ReviewedBackupBatchStats
import aniyomi.domain.sync.causal.ReviewedEditionProjectionCodec
import aniyomi.domain.sync.causal.SeasonConflictPreview
import aniyomi.domain.sync.causal.SeasonCyclePreview
import aniyomi.domain.sync.causal.SecondaryContentMutation
import aniyomi.domain.sync.causal.SecondaryContentSnapshots
import aniyomi.domain.sync.causal.SecondaryContentWitness
import aniyomi.domain.sync.causal.SelectContinue
import aniyomi.domain.sync.causal.SetBookmark
import aniyomi.domain.sync.causal.SetCompletion
import aniyomi.domain.sync.causal.SetFiller
import aniyomi.domain.sync.causal.SnapshotAdmission
import aniyomi.domain.sync.causal.SnapshotAdmissionVerifier
import aniyomi.domain.sync.causal.SnapshotArtifact
import aniyomi.domain.sync.causal.SnapshotPreview
import aniyomi.domain.sync.causal.Stack
import aniyomi.domain.sync.causal.StackConflictSummary
import aniyomi.domain.sync.causal.StoredOperation
import aniyomi.domain.sync.causal.SyncCommand
import aniyomi.domain.sync.causal.SyncDeliveryCut
import aniyomi.domain.sync.causal.SyncDeliveryPrivacy
import aniyomi.domain.sync.causal.SyncDeliveryRecord
import aniyomi.domain.sync.causal.SyncEpochReentryPreview
import aniyomi.domain.sync.causal.SyncPriorDeliveryArchive
import aniyomi.domain.sync.causal.SyncPublicationProgress
import aniyomi.domain.sync.causal.SyncPublicationTitleProgress
import aniyomi.domain.sync.causal.SyncRetainedVolume
import aniyomi.domain.sync.causal.SyncScope
import aniyomi.domain.sync.causal.SyncState
import aniyomi.domain.sync.causal.SyncWire
import aniyomi.domain.sync.causal.TrackerIncomingCommit
import aniyomi.domain.sync.causal.TrackerIncomingResult
import aniyomi.domain.sync.causal.trailingSlashAlternate
import aniyomi.domain.sync.v3.ServerConfirmation
import aniyomi.domain.sync.v3.ServerDeliveryPersistence
import aniyomi.domain.sync.v3.ServerPrivacyConfirmation
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.yield

abstract class BaseCausalSyncRepository internal constructor(
    private val backend: CausalRepositoryBackend,
    final override val scope: SyncScope,
    failpoint: (PersistencePoint) -> Unit = {},
    private val controlAccountId: String? = null,
    receiptVerifier: PrivacyReceiptVerifier = PrivacyReceiptVerifier { _, _ -> false },
    snapshotAdmissionVerifier: SnapshotAdmissionVerifier = SnapshotAdmissionVerifier.Reject,
    snapshotClock: () -> Long = System::currentTimeMillis,
    private val omitProgressForSource: (Long) -> Boolean = { false },
) : ServerDeliveryPersistence,
    IndexedReviewedStatePersistence,
    OrganizationContextPersistence,
    MigrationTransferPersistence {

    private val stack = backend.stack
    private val historyBarriers = HistoryBarrierRegistry.state(backend.handlerIdentity, scope, stack)
    override val historyBarrierGeneration: Long get() = historyBarriers.generation
    override val organizationStack: Stack = stack

    internal val engine = DurableSyncEngine(scope, stack, failpoint, controlAccountId, receiptVerifier)
    private val deliveryEngine = DeliveryEngine(scope, stack, controlAccountId, engine, failpoint)
    private val snapshotEngine = DurableSnapshotEngine(
        scope,
        stack,
        engine,
        snapshotAdmissionVerifier,
        snapshotClock,
        failpoint,
    )
    private val incorporationEngine = LocalIncorporationEngine(scope, stack, engine, omitProgressForSource)
    private val backupImportEngine = BackupImportEngine(
        scope,
        Stack.MANGA.takeIf { stack == Stack.MANGA } ?: stack,
        engine,
    )
    private val catalogAdmission = CatalogAdmissionEngine(scope, stack, engine)

    private val eventDecodings = historyBarriers.eventDecodings
    private val stateCache = historyBarriers.stateCache
    private val conflictSummaryCache = historyBarriers.conflictSummaryCache

    @Volatile
    private var publicationTitles: PublicationTitleCache? = null

    private suspend fun <T> barrierMutation(applies: Boolean = true, block: suspend () -> T): T {
        if (!applies) return block()
        historyBarriers.begin()
        try {
            return block()
        } finally {
            historyBarriers.end()
        }
    }

    protected suspend fun <T> barrierTransaction(block: suspend (() -> Unit) -> T): T {
        var barrierApplied = false
        val applied: () -> Unit = {
            if (!barrierApplied) {
                barrierApplied = true
                historyBarriers.begin()
            }
        }
        try {
            return block(applied)
        } finally {
            if (barrierApplied) historyBarriers.end()
        }
    }

    internal fun CausalDatabaseSession.syncStore(
        historyBarrierChanged: () -> Unit = {},
        useStateCache: Boolean = true,
        backupImportStore: BackupImportStore? = null,
        readOnly: Boolean = false,
    ) = CausalSyncStore(
        this,
        scope,
        backupImportEngine,
        eventDecodings,
        if (useStateCache) stateCache else null,
        historyBarriers,
        backupImportStore,
        readOnly,
        historyBarrierChanged,
    )

    private suspend fun <T> deliveryRead(
        isCurrent: () -> Boolean,
        block: CausalDatabaseSession.(SyncStore, DeliveryJournal) -> T,
    ): T {
        val result = backend.await(inTransaction = false) {
            check(isCurrent()) { "Delivery context expired" }
            val store = syncStore(readOnly = true)
            val journal = delivery.journal(scope, CausalIncorporationStore(this, scope)::ownsScope)
            block(store, journal).also {
                check(isCurrent()) { "Delivery context expired" }
            }
        }
        check(isCurrent()) { "Delivery context expired" }
        return result
    }

    private suspend fun <T> deliveryTransaction(
        isCurrent: () -> Boolean,
        reconcileMigration: MigrationContinuityAffected? = null,
        block: CausalDatabaseSession.(SyncStore, DeliveryJournal) -> T,
    ): T {
        val result = barrierTransaction { applied ->
            backend.await(inTransaction = true) {
                check(isCurrent()) { "Delivery context expired" }
                val store = syncStore(applied)
                val journal = delivery.journal(scope, CausalIncorporationStore(this, scope)::ownsScope)
                val outcome = block(store, journal)
                if (reconcileMigration != null) reconcileLocalMigration(store, reconcileMigration)
                check(isCurrent()) { "Delivery context expired" }
                outcome
            }
        }
        check(isCurrent()) { "Delivery context expired" }
        return result
    }

    override suspend fun deliveryRevision(isCurrent: () -> Boolean) =
        deliveryRead(isCurrent) { _, journal -> deliveryEngine.revision(journal) }

    override suspend fun publicationProgress(isCurrent: () -> Boolean): SyncPublicationProgress? =
        backend.await(inTransaction = false) {
            check(isCurrent())
            val journal = delivery.journal(scope, CausalIncorporationStore(this, scope)::ownsScope)
            val cursor = deliveryEngine.revision(journal)
            val counts = if (cursor == null) {
                null
            } else {
                sync.publicationCounts(scope.collectionId, scope.dataEpoch, scope.deviceId)
                    .let { (pending, confirmed) ->
                        SyncPublicationProgress(pending, confirmed)
                    }
            }
            check(isCurrent())
            counts
        }.also { check(isCurrent()) }

    override suspend fun publicationTitleProgress(isCurrent: () -> Boolean): SyncPublicationTitleProgress? {
        val inTransaction = backend.isInTransaction()
        return backend.await(inTransaction = false) {
            check(isCurrent())
            val journal = delivery.journal(scope, CausalIncorporationStore(this, scope)::ownsScope)
            val indexed = reviewProjection.migration(
                scope.collectionId,
                scope.dataEpoch,
                ReviewedProjectionIndex.VERSION,
            )?.second == true
            val counts = if (deliveryEngine.revision(journal) == null || !indexed) {
                null
            } else {
                val revision = incorporation.invalidationRevision(scope.collectionId, scope.dataEpoch).let {
                    it.nativeRevision to it.syncRevision
                }
                val summary = publicationTitles?.takeIf { it.revision == revision }?.summary ?: run {
                    val titles = sync.publicationTitleSequences(scope.collectionId, scope.dataEpoch, scope.deviceId)
                    publicationTitleSummary(titles, { check(isCurrent()) }) { after, size ->
                        sync.publicationNonPrimaryEvents(
                            scope.collectionId,
                            scope.dataEpoch,
                            scope.deviceId,
                            after,
                            size,
                        )
                    }.also { summary ->
                        if (inTransaction) {
                            transaction {
                                afterCommit { publicationTitles = PublicationTitleCache(revision, summary) }
                            }
                        } else {
                            val afterRev = incorporation.invalidationRevision(scope.collectionId, scope.dataEpoch).let {
                                it.nativeRevision to it.syncRevision
                            }
                            if (afterRev == revision) {
                                publicationTitles = PublicationTitleCache(revision, summary)
                            }
                        }
                    }
                }
                val confirmedThrough = sync.publicationConfirmedThrough(
                    scope.collectionId,
                    scope.dataEpoch,
                    scope.deviceId,
                )
                summary.progress(confirmedThrough)
            }
            check(isCurrent())
            counts
        }.also { check(isCurrent()) }
    }

    override suspend fun priorDeliveryReview(isCurrent: () -> Boolean) =
        deliveryRead(isCurrent) { _, journal -> deliveryEngine.priorReview(journal) }

    override suspend fun previewPriorDeliveryArchive(isCurrent: () -> Boolean) =
        deliveryTransaction(isCurrent) { _, journal -> deliveryEngine.previewPriorArchive(journal) }

    override suspend fun archivePriorDelivery(preview: SyncPriorDeliveryArchive, isCurrent: () -> Boolean) =
        deliveryTransaction(isCurrent) { _, journal -> deliveryEngine.archivePriorReview(journal, preview) }

    override suspend fun stageEpochReentry(cut: SyncDeliveryCut, isCurrent: () -> Boolean) =
        deliveryTransaction(isCurrent) { _, journal -> deliveryEngine.stageReentry(journal, cut) }

    override suspend fun epochReentryPreview(isCurrent: () -> Boolean) =
        deliveryTransaction(isCurrent) { _, journal -> deliveryEngine.reentryPreview(journal) }

    override suspend fun approveEpochReentry(preview: SyncEpochReentryPreview, isCurrent: () -> Boolean) =
        deliveryTransaction(isCurrent) { _, journal -> deliveryEngine.approveReentry(journal, preview) }

    override suspend fun retainedVolume(isCurrent: () -> Boolean) =
        deliveryTransaction(isCurrent) { store, journal -> deliveryEngine.retainedVolume(store, journal) }

    override suspend fun attachRetainedVolume(anchor: SyncRetainedVolume, isCurrent: () -> Boolean) =
        deliveryTransaction(isCurrent) { store, journal -> deliveryEngine.attachRetainedVolume(store, journal, anchor) }

    override suspend fun activateDelivery(cut: SyncDeliveryCut, isCurrent: () -> Boolean) =
        deliveryTransaction(isCurrent) { store, journal -> deliveryEngine.activate(store, journal, cut) }

    override suspend fun applyDelivery(
        fromExclusive: Long,
        through: Long,
        records: List<SyncDeliveryRecord>,
        isCurrent: () -> Boolean,
    ): Long = deliveryTransaction(
        isCurrent,
        reconcileMigration = migrationAffected(records.map { it.stored.operation.payload }),
    ) { store, journal ->
        deliveryEngine.apply(store, journal, fromExclusive, through, records)
    }

    override suspend fun nextPublication(isCurrent: () -> Boolean) =
        deliveryRead(isCurrent) { store, journal -> deliveryEngine.nextPublication(store, journal) }

    override suspend fun nextPublications(
        maxOperations: Int,
        maxBytes: Int,
        isCurrent: () -> Boolean,
    ) = deliveryRead(isCurrent) { store, journal ->
        require(maxOperations > 0 && maxBytes >= SyncWire.MAX_OPERATION_BYTES) {
            "Publication window must fit one operation"
        }
        if (deliveryEngine.revision(journal) == null) {
            emptyList()
        } else {
            store.publicationQueue(maxOperations, maxBytes).onEach {
                check(it.operation.origin != Origin.INCOGNITO) { "Incognito operation cannot be published" }
            }
        }
    }

    override suspend fun localPublicationSequence(isCurrent: () -> Boolean) =
        deliveryRead(isCurrent) { store, journal ->
            deliveryEngine.revision(journal)
            store.lastPublicationSequence()
        }

    override suspend fun publicationsConfirmedThrough(sequence: Long, isCurrent: () -> Boolean) =
        deliveryRead(isCurrent) { store, journal ->
            require(sequence >= 0)
            deliveryEngine.revision(journal) != null &&
                sequence <= store.lastPublicationSequence() &&
                !store.hasUnconfirmedPublication(sequence)
        }

    override suspend fun confirmPublication(
        operation: StoredOperation,
        signedReceipt: ByteArray,
        isCurrent: () -> Boolean,
    ) = deliveryTransaction(isCurrent) { store, journal ->
        deliveryEngine.confirmPublication(store, journal, operation, signedReceipt)
    }

    override suspend fun confirmPublications(
        publications: List<Pair<StoredOperation, ByteArray>>,
        isCurrent: () -> Boolean,
    ) = deliveryTransaction(isCurrent) { store, journal ->
        deliveryEngine.confirmPublications(store, journal, publications) {
            check(isCurrent()) { "Delivery context expired" }
        }
    }

    override suspend fun confirmServerPublications(
        publications: List<Pair<StoredOperation, ServerConfirmation>>,
        isCurrent: () -> Boolean,
    ) = deliveryTransaction(isCurrent) { store, journal ->
        confirmServerPublicationsInTransaction(store, journal, publications, isCurrent)
    }

    override suspend fun applyServerDelivery(
        fromExclusive: Long,
        through: Long,
        records: List<SyncDeliveryRecord>,
        controls: List<SyncDeliveryPrivacy>,
        isCurrent: () -> Boolean,
    ) = deliveryTransaction(
        isCurrent,
        reconcileMigration = migrationAffected(records.map { it.stored.operation.payload }),
    ) { store, journal ->
        deliveryEngine.applyServer(store, journal, fromExclusive, through, records, controls)
    }

    override suspend fun confirmServerPublicationsAndApplyDelivery(
        publications: List<Pair<StoredOperation, ServerConfirmation>>,
        fromExclusive: Long,
        through: Long,
        records: List<SyncDeliveryRecord>,
        controls: List<SyncDeliveryPrivacy>,
        isCurrent: () -> Boolean,
    ): Long {
        val applyDelivery = through > fromExclusive || records.isNotEmpty() || controls.isNotEmpty()
        return deliveryTransaction(
            isCurrent,
            reconcileMigration = if (applyDelivery) {
                migrationAffected(records.map { it.stored.operation.payload })
            } else {
                null
            },
        ) { store, journal ->
            confirmServerPublicationsInTransaction(store, journal, publications, isCurrent)
            if (applyDelivery) {
                deliveryEngine.applyServer(store, journal, fromExclusive, through, records, controls)
            } else {
                fromExclusive
            }
        }
    }

    private fun confirmServerPublicationsInTransaction(
        store: SyncStore,
        journal: DeliveryJournal,
        publications: List<Pair<StoredOperation, ServerConfirmation>>,
        isCurrent: () -> Boolean,
    ) {
        val receipts = publications.map { (operation, confirmation) ->
            check(isCurrent()) { "Delivery context expired" }
            confirmation.scope.requireMatches(scope, stack)
            confirmation.validate(operation)
            operation to confirmation.storageWitness()
        }
        deliveryEngine.confirmPublications(
            store,
            journal,
            receipts,
            validate = { index ->
                val (operation, confirmation) = publications[index]
                confirmation.validate(operation)
            },
        ) {
            check(isCurrent()) { "Delivery context expired" }
        }
    }

    override suspend fun reconcileServerPrivacy(
        request: PrivacyControlRequest,
        confirmation: ServerPrivacyConfirmation,
        isCurrent: () -> Boolean,
    ) = deliveryTransaction(isCurrent) { store, journal ->
        requireNotNull(deliveryEngine.revision(journal)) { "Delivery baseline has not been committed" }
        engine.reconcileServerPrivacy(store, request, confirmation)
    }

    override suspend fun reconcileServerPrivacyBatch(
        controls: List<Pair<PrivacyControlRequest, ServerPrivacyConfirmation>>,
        isCurrent: () -> Boolean,
    ) {
        if (controls.isEmpty()) return
        deliveryTransaction(isCurrent) { store, journal ->
            requireNotNull(deliveryEngine.revision(journal)) { "Delivery baseline has not been committed" }
            engine.reconcileServerPrivacyBatch(store, controls)
        }
    }

    override suspend fun prepareDeliveryPrivacy(isCurrent: () -> Boolean) = preparePrivacy(true, isCurrent)

    private suspend fun preparePrivacy(deliveryOnly: Boolean, isCurrent: () -> Boolean): List<PrivacyControlRequest> {
        suspend fun <T> access(block: CausalDatabaseSession.(SyncStore, Boolean) -> T): T =
            barrierTransaction { applied ->
                backend.await(inTransaction = true) {
                    check(isCurrent()) { "Privacy context expired" }
                    val active = !deliveryOnly ||
                        deliveryEngine.revision(
                            delivery.journal(scope, CausalIncorporationStore(this, scope)::ownsScope),
                        ) != null
                    block(syncStore(applied), active).also {
                        check(isCurrent()) { "Privacy context expired" }
                    }
                }
            }
        return prepareLocalPrivacyControls(
            isCurrent,
            prepareIndex = {
                prepareReviewedBackupProjection(128) { check(isCurrent()) { "Privacy preparation expired" } }
            },
            read = { captureReplay ->
                access { store, active ->
                    if (!active) return@access PrivacyPreparation.Ready(emptyList())
                    engine.privacyPreparation(
                        store,
                        deliveryOnly,
                        hasLocalEvents = {
                            reviewProjection.hasLocalPrivacyCandidates(
                                scope.collectionId,
                                scope.dataEpoch,
                                scope.deviceId,
                            )
                        },
                        captureReplay = captureReplay,
                        revision = {
                            incorporation.invalidationRevision(scope.collectionId, scope.dataEpoch).syncRevision
                        },
                        historyGeneration = historyBarrierGeneration,
                        rows = { sync.openingEventPayloads(scope.collectionId, scope.dataEpoch) },
                    )
                }
            },
            commit = { cut, requests ->
                access { store, active ->
                    if (!active) return@access emptyList()
                    val revision = incorporation.invalidationRevision(scope.collectionId, scope.dataEpoch).syncRevision
                    if (revision != cut.revision || historyBarrierGeneration != cut.historyGeneration) {
                        null
                    } else {
                        engine.commitPreparedPrivacy(store, requests, deliveryOnly)
                    }
                }
            },
        ).also { check(isCurrent()) { "Privacy context expired" } }
    }

    override suspend fun reconcileDeliveryPrivacy(privacy: SyncDeliveryPrivacy, isCurrent: () -> Boolean) =
        deliveryTransaction(isCurrent) { store, journal -> deliveryEngine.reconcilePrivacy(store, journal, privacy) }

    private suspend fun <T> snapshotTransaction(block: CausalDatabaseSession.(SyncStore, SnapshotStore) -> T): T =
        try {
            barrierTransaction { applied ->
                backend.await(inTransaction = true) {
                    block(syncStore(applied), snapshotStore(scope))
                }
            }
        } catch (error: SnapshotArtifactInvalid) {
            backend.await(inTransaction = true) {
                invalidateSnapshotJob(scope.collectionId, scope.dataEpoch, error.snapshotId)
            }
            throw error
        }

    override suspend fun prepareSnapshot(isCurrent: () -> Boolean) =
        snapshotTransaction { store, snapshots -> snapshotEngine.prepare(store, snapshots, isCurrent) }

    override suspend fun snapshots() =
        snapshotTransaction { store, snapshots -> snapshotEngine.jobs(store, snapshots) }

    override suspend fun resumeSnapshot(snapshotId: String, isCurrent: () -> Boolean) =
        snapshotTransaction { store, snapshots -> snapshotEngine.resume(store, snapshots, snapshotId, isCurrent) }

    override suspend fun previewSnapshot(snapshotId: String, isCurrent: () -> Boolean) =
        snapshotTransaction { store, snapshots -> snapshotEngine.preview(store, snapshots, snapshotId, isCurrent) }

    override suspend fun activateSnapshot(preview: SnapshotPreview, isCurrent: () -> Boolean) =
        snapshotTransaction { store, snapshots -> snapshotEngine.activate(store, snapshots, preview, isCurrent) }

    override suspend fun exportSnapshot(snapshotId: String, isCurrent: () -> Boolean) =
        snapshotTransaction { store, snapshots -> snapshotEngine.export(store, snapshots, snapshotId, isCurrent) }

    override suspend fun importSnapshot(
        artifact: SnapshotArtifact,
        admission: SnapshotAdmission,
        isCurrent: () -> Boolean,
    ) = snapshotTransaction { store, snapshots ->
        snapshotEngine.import(store, snapshots, artifact, admission, isCurrent)
    }

    private suspend fun <T> backupTransaction(
        block: CausalDatabaseSession.(SyncStore, IncorporationStore, BackupImportStore) -> T,
    ): T =
        barrierTransaction { applied ->
            backend.await(inTransaction = true) {
                val backupStore = CausalBackupImportStore(
                    this,
                    scope,
                    historyBarriers.backupProjectionCache,
                    historyBarriers,
                )
                block(
                    syncStore(applied, backupImportStore = backupStore),
                    CausalIncorporationStore(this, scope, historyBarriers),
                    backupStore,
                )
            }
        }

    private suspend fun <T> migrationTransaction(block: (MigrationEngine) -> T): T =
        barrierTransaction { applied ->
            backend.await(inTransaction = true) {
                val backupStore = CausalBackupImportStore(
                    this,
                    scope,
                    historyBarriers.backupProjectionCache,
                    historyBarriers,
                )
                block(
                    MigrationEngine(
                        stack,
                        migrationRows,
                        scope,
                        engine,
                        backupImportEngine,
                        syncStore(applied, backupImportStore = backupStore),
                        CausalIncorporationStore(this, scope, historyBarriers),
                        backupStore,
                        omitProgressForSource,
                    ),
                )
            }
        }

    override suspend fun completeMigrationTransferContext(isCurrent: () -> Boolean) =
        migrationTransaction { it.completeTransferContext(isCurrent) }

    override suspend fun prepareMigrationTransferContext(context: String, isCurrent: () -> Boolean) =
        migrationTransaction { it.prepareTransferContext(context, isCurrent) }

    override suspend fun isMigrationTransferPublicationEnabled(migrationId: String, isCurrent: () -> Boolean) =
        migrationTransaction { it.transferPublicationEnabled(migrationId, isCurrent) }

    override suspend fun retryRejectedMigrationTransfer(migrationId: String, isCurrent: () -> Boolean) =
        migrationTransaction { it.retryTransfer(migrationId, isCurrent) }

    override suspend fun pendingMigrationRetirements(limit: Int, isCurrent: () -> Boolean) =
        migrationTransaction { it.pendingRetirements(limit, isCurrent) }

    override suspend fun confirmMigrationRetirement(
        confirmed: aniyomi.domain.sync.causal.ConfirmedMigrationTransfer,
        isCurrent: () -> Boolean,
    ) = migrationTransaction { it.retireTransfer(confirmed, isCurrent) }

    override suspend fun stopFollowingMigration(migrationId: String, isCurrent: () -> Boolean) =
        migrationTransaction { it.stopFollowing(migrationId, isCurrent) }

    override suspend fun pendingMigrationTransfers(limit: Int, isCurrent: () -> Boolean) =
        migrationTransaction { it.pendingTransfers(limit, isCurrent) }

    override suspend fun confirmMigrationTransfer(
        confirmed: aniyomi.domain.sync.causal.ConfirmedMigrationTransfer,
        isCurrent: () -> Boolean,
    ) = migrationTransaction { it.confirmTransfer(confirmed, isCurrent) }

    override suspend fun rejectMigrationTransfer(migrationId: String, code: String, isCurrent: () -> Boolean) =
        migrationTransaction { it.rejectTransfer(migrationId, code, isCurrent) }

    override suspend fun migrationTransferRevision(isCurrent: () -> Boolean) =
        migrationTransaction { it.transferRevision(isCurrent) }

    override suspend fun applyMigrationTransfers(
        expectedRevision: Long,
        throughRevision: Long,
        transfers: List<aniyomi.domain.sync.causal.ConfirmedMigrationTransfer>,
        isCurrent: () -> Boolean,
    ) = migrationTransaction { it.applyTransfers(expectedRevision, throughRevision, transfers, isCurrent) }

    override suspend fun pendingMigrationContinuity() = migrationTransaction { it.pendingContinuity() }

    override suspend fun resolveMigrationContinuity(locator: aniyomi.domain.sync.causal.MigrationLocator) =
        migrationTransaction { it.resolveContinuity(locator) }

    override suspend fun reconcileMigrationContinuity(isCurrent: () -> Boolean) =
        migrationTransaction { it.reconcileContinuity(isCurrent) }

    override suspend fun previewMigrationPositionReview(migrationId: String, sourceItemUrl: String) =
        migrationTransaction { it.previewPosition(migrationId, sourceItemUrl) }

    override suspend fun resolveMigrationPositionReview(
        review: aniyomi.domain.sync.causal.MigrationPositionReview,
        copyPosition: Boolean,
        isCurrent: () -> Boolean,
    ) = migrationTransaction { it.resolvePosition(review, copyPosition, isCurrent) }

    override suspend fun refreshMigrationCatalog(
        snapshot: aniyomi.domain.sync.causal.MigrationSnapshot,
        items: List<aniyomi.domain.sync.causal.MigrationCatalogItem>,
        isCurrent: () -> Boolean,
    ) = migrationTransaction { it.refreshCatalog(snapshot, items, isCurrent) }

    override suspend fun observeMigration(sourceId: Long, destinationId: Long, isCurrent: () -> Boolean) =
        migrationTransaction { it.observe(sourceId, destinationId, isCurrent) }

    override suspend fun planMigration(
        snapshot: aniyomi.domain.sync.causal.MigrationSnapshot,
        choices: aniyomi.domain.sync.causal.MigrationChoices,
        isCurrent: () -> Boolean,
    ) = migrationTransaction { it.plan(snapshot, choices, isCurrent) }

    override suspend fun commitMigration(
        plan: aniyomi.domain.sync.causal.MigrationPlan,
        recoverHistory: Set<String>,
        isCurrent: () -> Boolean,
    ) = migrationTransaction { it.commit(plan, recoverHistory, isCurrent) }

    override suspend fun previewBackupImport(
        source: aniyomi.domain.sync.causal.BackupImportSource,
        isCurrent: () -> Boolean,
    ) = backend.await(inTransaction = false) {
        val backupStore = CausalBackupImportStore(this, scope, historyBarriers.backupProjectionCache)
        backupImportEngine.preview(
            syncStore(backupImportStore = backupStore, readOnly = true),
            CausalIncorporationStore(this, scope),
            backupStore,
            source,
            isCurrent,
        )
    }

    override suspend fun startBackupImport(
        preview: aniyomi.domain.sync.causal.BackupImportPreview,
        recoverHistory: Set<String>,
        isCurrent: () -> Boolean,
    ) = backupTransaction { store, local, imports ->
        backupImportEngine.start(store, local, imports, preview, recoverHistory, isCurrent)
    }

    override suspend fun resumeBackupImport(jobId: String, batchSize: Int, isCurrent: () -> Boolean) =
        backupTransaction { store, local, imports ->
            backupImportEngine.resume(store, local, imports, jobId, batchSize, isCurrent)
        }

    override suspend fun backupImportJobs() = backupTransaction { _, _, imports -> backupImportEngine.jobs(imports) }

    private suspend fun <T> incorporationTransaction(block: (SyncStore, IncorporationStore) -> T): T =
        barrierTransaction { applied ->
            backend.await(inTransaction = true) {
                block(syncStore(applied), CausalIncorporationStore(this, scope, historyBarriers))
            }
        }

    override suspend fun previewLocalIncorporation(isCurrent: () -> Boolean) =
        backend.await(inTransaction = false) {
            incorporationEngine.preview(
                syncStore(readOnly = true),
                CausalIncorporationStore(this, scope, historyBarriers),
                isCurrent,
            )
        }

    override suspend fun startLocalIncorporation(
        preview: aniyomi.domain.sync.causal.LocalIncorporationPreview,
        isCurrent: () -> Boolean,
    ) = barrierTransaction { applied ->
        backend.await(inTransaction = true) {
            stateCache.clear()
            incorporationEngine.start(
                syncStore(applied),
                CausalIncorporationStore(this, scope, historyBarriers),
                preview,
                isCurrent,
            )
        }
    }

    override suspend fun resumeLocalIncorporation(jobId: String, batchSize: Int, isCurrent: () -> Boolean) =
        incorporationTransaction { store, local ->
            incorporationEngine.resume(store, local, jobId, batchSize, isCurrent)
        }

    override suspend fun localIncorporationJobs() = incorporationTransaction { _, local ->
        incorporationEngine.jobs(local)
    }

    override suspend fun materializeRemoteLibrary(batchSize: Int, isCurrent: () -> Boolean) =
        barrierTransaction { applied ->
            backend.await(inTransaction = true) {
                check(isCurrent()) { "Remote materialization context expired" }
                val local = CausalIncorporationStore(this, scope)
                local.assertScopeOwnership()
                if (controlAccountId != null) {
                    val journal = delivery.journal(scope, local::ownsScope)
                    if (deliveryEngine.priorReview(journal).blocksPublication) {
                        return@await RemoteLibraryMaterialization(
                            0,
                            complete = false,
                            requiresReview = true,
                        )
                    }
                }
                incorporationEngine.materializeRemote(
                    syncStore(applied),
                    local,
                    batchSize,
                    isCurrent,
                ).also { check(isCurrent()) { "Remote materialization context expired" } }
            }
        }

    override suspend fun previewCatalogAdmission(
        identity: aniyomi.domain.sync.causal.SecondaryContentIdentity,
        isCurrent: () -> Boolean,
    ) = incorporationTransaction { store, local -> catalogAdmission.preview(store, local, identity, isCurrent) }

    override suspend fun bindCatalog(preview: CatalogAdmissionPreview, isCurrent: () -> Boolean) =
        incorporationTransaction { store, local -> catalogAdmission.commit(store, local, preview, isCurrent) }

    internal suspend fun <T> transaction(
        reconcileMigration: MigrationContinuityAffected? = null,
        block: CausalDatabaseSession.(CausalSyncStore) -> T,
    ): T = barrierTransaction { applied ->
        backend.await(inTransaction = true) {
            val store = syncStore(applied)
            block(store).also {
                if (reconcileMigration != null) reconcileLocalMigration(store, reconcileMigration)
            }
        }
    }

    private fun CausalDatabaseSession.reconcileLocalMigration(
        store: SyncStore,
        affected: MigrationContinuityAffected,
    ) = MigrationContinuityEngine(stack, migrationRows, scope, engine, store, omitProgressForSource)
        .reconcile(affected) { true }

    override suspend fun toggleCategoryHidden(
        localId: Long,
        expectedCategories: Map<String, Long?>,
        isCurrent: () -> Boolean,
    ) = backend.await(inTransaction = true) {
        check(isCurrent()) { "Organization context expired" }
        val bindings = organization.getCategoryBindings(scope.collectionId, scope.dataEpoch)
        require(
            localId > 0 &&
                expectedCategories.isNotEmpty() &&
                expectedCategories.values.all { it == localId } &&
                expectedCategories.all { (id, local) -> bindings[id] == local } &&
                bindings.filterValues { it == localId } == expectedCategories,
        ) { "Category binding changed" }
        check(isCurrent()) { "Organization context expired" }
        organization.toggleCategoryHidden(localId)
        check(isCurrent()) { "Organization context expired" }
    }

    override suspend fun previewHistoryClear(
        editionLocalId: Long?,
        itemLocalId: Long?,
        isCurrent: () -> Boolean,
    ) = transaction { engine.previewHistoryClear(it, editionLocalId, itemLocalId, isCurrent) }

    override suspend fun committedHistoryClear(
        preview: HistoryClearPreview,
        operationId: String,
        isCurrent: () -> Boolean,
    ) = transaction { engine.committedHistoryClear(it, preview, operationId, isCurrent) }

    override suspend fun clearHistory(
        preview: HistoryClearPreview,
        operationId: String,
        isCurrent: () -> Boolean,
    ) = barrierMutation { transaction { engine.clearHistory(it, preview, operationId, isCurrent) } }

    override suspend fun bindEdition(key: EditionKey, localId: Long) =
        transaction { engine.bindEdition(it, key, localId) }

    override suspend fun bindCategory(stableId: String, localId: Long) =
        transaction { engine.bindCategory(it, stableId, localId) }

    override suspend fun categoryBindings() = transaction { it.categoryBindings() }

    override suspend fun bindItem(key: ItemKey, localId: Long) =
        transaction { engine.bindItem(it, key, localId) }

    override suspend fun prepareReviewedBackupProjection(maxEvents: Int, checkCurrent: () -> Unit): Boolean =
        historyBarriers.projectionMigration.withLock {
            prepareProjectionPage(
                maxEvents,
                checkCurrent,
                read = { limit -> transaction { it.reviewedProjection.migrationPage(limit) } },
                commit = { page, entries ->
                    transaction {
                        checkCurrent()
                        it.reviewedProjection.commitMigrationPage(page, entries, checkCurrent).also { checkCurrent() }
                    }
                },
            )
        }

    private suspend fun prepareLargeOpeningIndex(isCurrent: () -> Boolean) {
        val needsIndex = backend.await(inTransaction = true) {
            check(isCurrent()) { "Content context expired" }
            reviewProjection.migration(scope.collectionId, scope.dataEpoch, ReviewedProjectionIndex.VERSION)
                ?.second != true &&
                sync.largeOpeningJournal(scope.collectionId, scope.dataEpoch)
        }
        if (needsIndex) {
            val checkCurrent = { check(isCurrent()) { "Content context expired" } }
            while (!prepareReviewedBackupProjection(128, checkCurrent)) yield()
        }
    }

    override suspend fun reviewedBackupCategories() = transaction { engine.reviewedBackupCategories(it) }

    override suspend fun reviewedBackupStates(editions: Set<EditionKey>): Map<String, SyncState> =
        readReviewedStates(
            engine,
            persist = { witness, encoded ->
                backend.await(inTransaction = true) {
                    if (secondaryWitness() == witness) {
                        val index = syncStore().reviewedProjection
                        val ready = index.readyEditions(encoded.keys)
                        encoded.forEach { (id, text) ->
                            if (id in ready) index.saveEncodedProjection(id, text)
                        }
                    }
                }
            },
            decodings = eventDecodings,
            cache = stateCache,
        ) { full ->
            backend.await(inTransaction = true) {
                engine.detachedReviewedStates(
                    syncStore(),
                    editions,
                    full,
                    secondaryWitness(),
                ) { detachedStateCut() }
            }
        }

    private fun CausalDatabaseSession.secondaryWitness(): SecondaryContentWitness {
        val revision = incorporation.invalidationRevision(scope.collectionId, scope.dataEpoch)
        val bindings = organization.getCategoryBindings(scope.collectionId, scope.dataEpoch)
        return SecondaryContentWitness(scope, revision.nativeRevision, revision.syncRevision, bindings)
    }

    override suspend fun secondaryContentWitness(isCurrent: () -> Boolean) = backend.await(inTransaction = true) {
        check(isCurrent()) { "Library observation expired" }
        secondaryWitness().also { check(isCurrent()) { "Library observation expired" } }
    }

    override suspend fun captureWitnessedSecondaryContent(
        editions: Set<EditionKey>,
        witness: SecondaryContentWitness,
        isCurrent: () -> Boolean,
    ) = readSecondaryContent(editions, witness, isCurrent)

    override suspend fun captureSecondaryContent(
        editions: Set<EditionKey>,
        isCurrent: () -> Boolean,
    ) = readSecondaryContent(editions, null, isCurrent)

    private suspend fun readSecondaryContent(
        editions: Set<EditionKey>,
        expected: SecondaryContentWitness?,
        isCurrent: () -> Boolean,
    ): SecondaryContentSnapshots {
        check(isCurrent() && (expected == null || expected.scope == scope)) { "Library selection expired" }
        prepareLargeOpeningIndex(isCurrent)
        val barrier = historyBarrierGeneration
        fun current() = barrier >= 0 && historyBarrierGeneration == barrier && isCurrent()
        var witness: SecondaryContentWitness? = null
        var fromCache = false
        val captured =
            hydrateSecondarySelection(editions, { requireNotNull(witness) }, ::current) { useCache, forceFull ->
                barrierTransaction { applied ->
                    backend.await(inTransaction = true) {
                        check(current()) { "Library observation expired" }
                        val store = syncStore(applied)
                        val cut = secondaryWitness()
                        check(expected == null || cut == expected) { WITNESS_CHANGED_MESSAGE }
                        witness = cut
                        engine.detachedSecondaryRead(
                            store,
                            editions,
                            useCache,
                            forceFull,
                            store.currentStateCacheKey(),
                            stateCache,
                        ) {
                            sync.openingEventPayloads(scope.collectionId, scope.dataEpoch)
                        }.also { fromCache = it is DetachedSecondaryRead.Cached }
                    }
                }
            }
        if (expected == null && !fromCache && captured.fullState == null && captured.states.isNotEmpty()) {
            val texts = withContext(Dispatchers.Default) {
                captured.states.mapValues { (edition, state) ->
                    check(current()) { "Library observation expired" }
                    ReviewedEditionProjectionCodec.encode(edition, state)
                }
            }
            barrierTransaction { applied ->
                backend.await(inTransaction = true) {
                    check(current()) { "Library observation expired" }
                    if (secondaryWitness() == witness) {
                        val index = syncStore(applied).reviewedProjection
                        val ready = index.readyEditions(texts.keys)
                        texts.forEach { (id, text) -> if (id in ready) index.saveEncodedProjection(id, text) }
                    }
                    check(current()) { "Library observation expired" }
                }
            }
        }
        check(current()) { "Library observation expired" }
        return captured
    }

    override suspend fun captureContentSessions(
        editionLocalId: Long,
        itemLocalIds: List<Long>,
        isCurrent: () -> Boolean,
    ): ContentSessionCapture {
        for (attempt in 0 until CONTENT_SESSION_CAPTURE_ATTEMPTS) {
            check(isCurrent()) { "Content context expired" }
            val barrier = historyBarrierGeneration
            fun current() = barrier >= 0 && barrier == historyBarrierGeneration && isCurrent()
            fun canRetryBarrier() = attempt + 1 < CONTENT_SESSION_CAPTURE_ATTEMPTS &&
                isCurrent() &&
                barrier >= 0 &&
                historyBarrierGeneration >= 0 &&
                historyBarrierGeneration != barrier
            var openingWitness: SecondaryContentWitness? = null
            var encoded: String? = null
            val captured = barrierTransaction { applied ->
                backend.await(inTransaction = true) {
                    check(isCurrent()) { "Content context expired" }
                    val ids = itemLocalIds.distinct()
                    val empty = ContentSessionCapture(scope, null, ids.associateWith { null }, null)
                    val result = run {
                        val row = secondary.parent(editionLocalId) ?: return@run empty
                        val edition = EditionKey(scope.collectionId, stack, row.sourceId, row.remoteUrl)
                        val bound = sync.getBindingsForLocal("edition", editionLocalId).singleOrNull()
                            ?: return@run empty
                        if (bound.collectionId != scope.collectionId ||
                            bound.dataEpoch != scope.dataEpoch ||
                            bound.stableId != edition.id ||
                            bound.sourceId != edition.sourceId ||
                            bound.urlFingerprint != ItemKey(edition.id, edition.url).urlHash
                        ) {
                            return@run empty
                        }
                        val childIds = ids.filter { it != -1L }
                        val children = childIds.chunked(900).flatMap { secondary.bindingItems(it) }
                            .associateBy { it.id }
                        val bindings = childIds.chunked(900).flatMap { secondary.rowBindings("item", it) }
                            .groupBy { it.localId }
                        val unboundIds = childIds.filter { it in children && bindings[it].orEmpty().isEmpty() }
                        val catalog = sparseCatalogTargets(scope, editionLocalId, unboundIds)
                        val items = ids.associateWith { id ->
                            if (id == -1L) return@associateWith null
                            val child = children[id] ?: return@associateWith null
                            if (child.parentId != editionLocalId) return@associateWith null
                            val item = ItemKey(edition.id, child.remoteUrl)
                            val candidates = bindings[id].orEmpty()
                            check(candidates.size <= 1) { "Ambiguous item binding" }
                            val binding = candidates.singleOrNull() ?: return@associateWith catalog[id]?.item
                            if (binding.collectionId != scope.collectionId ||
                                binding.dataEpoch != scope.dataEpoch ||
                                binding.stableId != item.id ||
                                binding.parentStableId != edition.id ||
                                binding.urlFingerprint != item.urlHash
                            ) {
                                return@associateWith null
                            }
                            item
                        }
                        check(isCurrent()) { "Content context expired" }
                        val store = syncStore(applied)
                        openingWitness = secondaryWitness()
                        if (store.reviewedProjection.ready(edition.id)) {
                            encoded = store.reviewedProjection.projectionText(edition.id)
                        }
                        ContentSessionCapture(
                            scope,
                            edition,
                            items,
                            null,
                            categoryBindings = openingWitness?.categoryBindings?.takeIf { -1L in ids },
                            catalogObservations = catalog.mapValues { it.value.observation },
                        )
                    }
                    check(isCurrent()) { "Content context expired" }
                    result
                }
            }
            check(isCurrent()) { "Content context expired" }
            val witness = openingWitness ?: return captured
            val edition = requireNotNull(captured.edition)
            val cached = encoded?.let {
                withContext(Dispatchers.Default) { ReviewedEditionProjectionCodec.decode(edition.id, it) }
            }
            if (!current()) {
                if (canRetryBarrier()) {
                    yield()
                    continue
                }
                error("Content context expired")
            }
            if (cached != null) return captured.copy(state = cached, historyBarrierGeneration = barrier)
            val projected = try {
                captureWitnessedSecondaryContent(setOf(edition), witness, ::current)
            } catch (error: IllegalStateException) {
                val transientWitnessMismatch = attempt + 1 < CONTENT_SESSION_CAPTURE_ATTEMPTS &&
                    isCurrent() &&
                    (error.message == WITNESS_CHANGED_MESSAGE || canRetryBarrier())
                if (transientWitnessMismatch) {
                    yield()
                    continue
                }
                throw error
            }
            val state = projected.states.getValue(edition.id)
            if (projected.fullState == null) {
                val text = withContext(Dispatchers.Default) {
                    ReviewedEditionProjectionCodec.encode(edition.id, state)
                }
                barrierTransaction { applied ->
                    backend.await(inTransaction = true) {
                        check(current()) { "Content context expired" }
                        if (secondaryWitness() == witness) {
                            val index = syncStore(applied).reviewedProjection
                            if (index.ready(edition.id)) index.saveEncodedProjection(edition.id, text)
                        }
                        check(current()) { "Content context expired" }
                    }
                }
            }
            if (!current()) {
                if (canRetryBarrier()) {
                    yield()
                    continue
                }
                error("Content context expired")
            }
            return captured.copy(
                state = state,
                fullCollection = projected.fullState != null,
                historyBarrierGeneration = barrier,
            )
        }
        error(WITNESS_CHANGED_MESSAGE)
    }

    internal suspend fun localIncorporationEventFingerprint(): String = transaction { it.eventFingerprint() }

    internal suspend fun <T : Any> writeStableIncorporationBatch(
        edition: EditionKey,
        checkCurrent: () -> Unit = {},
        observer: ((ReviewedBackupBatchStats) -> Unit)? = null,
        block: (StableReviewedBatch) -> T?,
    ): T? = transaction { store ->
        engine.writeLocalIncorporationBatch(store, checkCurrent, edition, observer, block)
    }

    override suspend fun <T : Any> writeReviewedBackupBatch(
        checkCurrent: () -> Unit,
        edition: EditionKey?,
        observer: ((ReviewedBackupBatchStats) -> Unit)?,
        block: (ReviewedBackupBatch) -> T?,
    ): T? = transaction { store ->
        engine.writeReviewedBackupBatch(store, checkCurrent, edition, observer, block)
    }

    override suspend fun author(payload: Payload, basis: Set<String>, origin: Origin, operationId: String?) =
        barrierMutation(payload is aniyomi.domain.sync.causal.ClearHistory) {
            transaction(reconcileMigration = migrationAffected(listOf(payload))) {
                engine.author(it, payload, basis, origin, operationId)
            }
        }

    override suspend fun sessionOperations(activityId: String) = backend.await(inTransaction = true) {
        sync.getSessionEvents(
            scope.collectionId,
            scope.dataEpoch,
            scope.deviceId,
            "$activityId:",
            "$activityId;",
        ).map(StoredOperation::decode)
    }

    override suspend fun reconcileCatalogProjection(isCurrent: () -> Boolean) = withContext(Dispatchers.Default) {
        reconcileCatalogProjectionForParents(null, isCurrent)
    }

    override suspend fun reconcileCatalogProjection(parentIds: Set<Long>, isCurrent: () -> Boolean) =
        withContext(Dispatchers.Default) { reconcileCatalogProjectionForParents(parentIds, isCurrent) }

    private suspend fun reconcileCatalogProjectionForParents(parentIds: Set<Long>?, isCurrent: () -> Boolean) {
        val barrier = historyBarrierGeneration
        fun current() = isCurrent() && barrier >= 0 && historyBarrierGeneration == barrier
        if (!current()) {
            if (isCurrent() && barrier < 0) {
                delay(250)
                CatalogProjectionChanges.changed(stack, parentIds)
            }
            return
        }
        val parents = backend.await {
            fun candidates(ids: List<Long>, all: Long) = secondary.catalogProjectionParents(
                collectionId = scope.collectionId,
                dataEpoch = scope.dataEpoch,
                projectionVersion = ReviewedProjectionIndex.VERSION,
                allParents = all,
                parentIds = ids,
            ).filterNotNull()
            val ids = if (parentIds == null) {
                candidates(listOf(-1), 1)
            } else {
                parentIds.toList().chunked(900).flatMap { candidates(it, 0) }
            }
            ids.chunked(900).flatMap { secondary.bindingParents(it) }
        }
        if (parents.isEmpty()) return
        val editions = parents.associate { row ->
            row.id to EditionKey(scope.collectionId, stack, row.sourceId, row.remoteUrl)
        }
        var witness = secondaryContentWitness(::current) ?: return
        val captured = try {
            captureWitnessedSecondaryContent(editions.values.toSet(), witness, ::current)
        } catch (error: CancellationException) {
            throw error
        } catch (error: IllegalStateException) {
            if (isCurrent() &&
                (historyBarrierGeneration != barrier || secondaryContentWitness(isCurrent) != witness)
            ) {
                delay(250)
                CatalogProjectionChanges.changed(stack, parents.map { it.id }.toSet())
                return
            }
            throw error
        }
        for (parent in parents) {
            if (!current()) return
            val edition = editions.getValue(parent.id)
            val snapshot = captured.states.getValue(edition.id)
            val candidates = backend.await {
                val ids = secondary.unboundCatalogChildren(parent.id)
                ids.chunked(900).flatMap { secondary.bindingItems(it) }
            }.filter { row ->
                val key = ItemKey(edition.id, row.remoteUrl)
                val altKey = trailingSlashAlternate(row.remoteUrl)?.let { ItemKey(edition.id, it) }
                row.parentId == parent.id &&
                    (snapshot.hasCatalogIdentity(key) || (altKey != null && snapshot.hasCatalogIdentity(altKey)))
            }.map { it.id }
            for (ids in candidates.chunked(128)) {
                val applied = barrierTransaction { historyApplied ->
                    backend.await(inTransaction = true) {
                        if (!current() || secondaryWitness() != witness) return@await false
                        val owners = sync.getBindingsForLocal("edition", parent.id)
                        require(
                            owners.size == 1 &&
                                owners.single().let {
                                    it.collectionId == scope.collectionId &&
                                        it.dataEpoch == scope.dataEpoch &&
                                        it.stableId == edition.id &&
                                        it.sourceId == edition.sourceId &&
                                        it.urlFingerprint == ItemKey(edition.id, edition.url).urlHash
                                },
                        ) { "Catalogue parent belongs to another profile" }
                        val store = syncStore(historyApplied)
                        val rows = secondary.bindingItems(ids)
                        val targets = linkedMapOf<ItemKey, Long>()
                        val fallbackRows = rows.filter { row ->
                            if (row.parentId != parent.id) return@filter false
                            val key = ItemKey(edition.id, row.remoteUrl)
                            if (snapshot.hasCatalogIdentity(key)) {
                                targets[key] = row.id
                                false
                            } else {
                                true
                            }
                        }
                        val alignedUrls = mutableSetOf<String>()
                        fallbackRows.forEach { row ->
                            if (sync.getBindingsForLocal("item", row.id).isNotEmpty()) {
                                return@forEach
                            }
                            val altUrl = trailingSlashAlternate(row.remoteUrl) ?: return@forEach
                            val altKey = ItemKey(edition.id, altUrl)
                            if (altKey in targets || !snapshot.hasCatalogIdentity(altKey)) return@forEach
                            val retained = store.binding("item", altKey.id)
                            if (retained?.localId != null) return@forEach
                            if (altUrl in alignedUrls ||
                                incorporation.findItem(parent.id, altUrl) != null
                            ) {
                                return@forEach
                            }
                            incorporation.alignItemUrl(altUrl, row.id)
                            alignedUrls += altUrl
                            targets[altKey] = row.id
                        }
                        if (targets.isNotEmpty()) {
                            engine.projectCapturedCatalog(
                                store,
                                edition,
                                snapshot,
                                targets,
                            )
                        }
                        witness = secondaryWitness()
                        check(current()) { "Catalog projection expired" }
                        true
                    }
                }
                if (!applied) {
                    CatalogProjectionChanges.changed(stack, parents.map { it.id }.toSet())
                    return
                }
                yield()
            }
        }
    }

    override suspend fun catalogContentTarget(
        editionLocalId: Long,
        itemLocalId: Long,
        isCurrent: () -> Boolean,
    ) = backend.await(inTransaction = true) {
        check(isCurrent()) { "Catalog context expired" }
        sparseCatalogTargets(scope, editionLocalId, listOf(itemLocalId))[itemLocalId].also {
            check(isCurrent()) { "Catalog context expired" }
        }
    }

    override suspend fun catalogContentTargets(
        editionLocalId: Long,
        itemLocalIds: List<Long>,
        isCurrent: () -> Boolean,
    ): Map<Long, CatalogContentTarget> {
        if (itemLocalIds.isEmpty()) {
            check(isCurrent()) { "Catalog context expired" }
            return emptyMap()
        }
        return backend.await(inTransaction = true) {
            check(isCurrent()) { "Catalog context expired" }
            sparseCatalogTargets(scope, editionLocalId, itemLocalIds.distinct()).also {
                check(isCurrent()) { "Catalog context expired" }
            }
        }
    }

    override suspend fun authorCatalogContentBatch(
        observations: List<aniyomi.domain.sync.causal.SecondaryContentIdentity>,
        commands: List<SyncCommand>,
        metadata: LocalContentMetadata?,
    ) = barrierTransaction { applied ->
        backend.await(inTransaction = true) {
            require(commands.isNotEmpty() && observations.isNotEmpty())
            val store = syncStore(applied)
            val prepared = prepareSparseCatalogTargets(
                scope,
                observations,
                store,
                engine,
                commands.first().operationId,
            )
            val effectiveCommands = remapCommandItemKeys(commands, prepared.remappedKeys)
            val effectiveMetadata = metadata?.let { meta ->
                prepared.remappedKeys[meta.item.id]?.let { meta.copy(item = it) } ?: meta
            }
            authorContentBatch(
                store,
                effectiveCommands,
                effectiveMetadata,
                declareCommands = prepared.declareCommands,
            ).also {
                reconcileLocalMigration(store, migrationAffected(effectiveCommands.map { it.payload }))
            }
        }
    }

    private fun remapCommandItemKeys(
        commands: List<SyncCommand>,
        remappedKeys: Map<String, ItemKey>,
    ): List<SyncCommand> {
        if (remappedKeys.isEmpty()) return commands
        return commands.map { command ->
            val updated: Payload = when (val payload = command.payload) {
                is SetCompletion -> remappedKeys[payload.itemId]?.let { payload.copy(itemId = it.id) } ?: payload
                is SetBookmark -> remappedKeys[payload.itemId]?.let { payload.copy(itemId = it.id) } ?: payload
                is SetFiller -> remappedKeys[payload.itemId]?.let { payload.copy(itemId = it.id) } ?: payload
                is Advance -> remappedKeys[payload.itemId]?.let { payload.copy(itemId = it.id) } ?: payload
                is Reposition -> remappedKeys[payload.itemId]?.let { payload.copy(itemId = it.id) } ?: payload
                is SelectContinue -> remappedKeys[payload.itemId]?.let { payload.copy(itemId = it.id) } ?: payload
                is RecordActivity -> remappedKeys[payload.item.id]?.let { payload.copy(item = it) } ?: payload
                else -> payload
            }
            if (updated === command.payload) command else command.copy(payload = updated)
        }
    }

    override suspend fun authorBatch(
        commands: List<SyncCommand>,
        metadata: LocalContentMetadata?,
    ) = transaction(reconcileMigration = migrationAffected(commands.map { it.payload })) { store ->
        authorContentBatch(store, commands, metadata)
    }

    private fun authorContentBatch(
        store: CausalSyncStore,
        commands: List<SyncCommand>,
        metadata: LocalContentMetadata?,
        declareCommands: List<SyncCommand> = emptyList(),
    ): List<StoredOperation> {
        require(commands.isNotEmpty() && commands.map { it.operationId }.distinct().size == commands.size)
        commands.forEach { engine.validateContentCommand(store, it.payload) }
        val localId = metadata?.let { engine.localItem(store, it.item) }
        val existing = store.eventsByIds(commands.map { it.operationId })
        val retries = commands.mapNotNull { command -> existing[command.operationId]?.operation }
        return if (retries.isNotEmpty()) {
            require(retries.size == commands.size) { "Partial content batch" }
            commands.forEach { command ->
                val event = existing.getValue(command.operationId)
                val decoded = event.decoded
                require(
                    (
                        decoded.payload == command.payload ||
                            (
                                decoded.payload is RedactedActivity &&
                                    StoredOperation.create(decoded.copy(payload = command.payload)).hash ==
                                    event.originalHash
                                )
                        ) &&
                        decoded.basis == command.basis &&
                        decoded.origin == Origin.LOCAL_PUBLIC &&
                        decoded.deviceId == scope.deviceId,
                ) {
                    "Content command changed"
                }
            }
            retries
        } else {
            val allCommands = if (declareCommands.isEmpty()) commands else declareCommands + commands
            val allOperations = engine.tryAuthorContentBatch(store, allCommands) ?: run {
                store.deferProjection = true
                val authored = try {
                    allCommands.map { command ->
                        engine.author(store, command.payload, command.basis, Origin.LOCAL_PUBLIC, command.operationId)
                    }
                } finally {
                    store.deferProjection = false
                }
                engine.refresh(store)
                authored
            }
            val operations = if (declareCommands.isEmpty()) {
                allOperations
            } else {
                allOperations.takeLast(commands.size)
            }
            if (metadata != null && localId != null) {
                store.contentMetadata(localId, metadata)
                store.refreshPendingPostWriteKeys()
            }
            operations
        }
    }

    override suspend fun commitTrackerIncoming(
        request: TrackerIncomingCommit,
        isCurrent: () -> Boolean,
    ): TrackerIncomingResult = barrierTransaction { applied ->
        backend.await(inTransaction = true) {
            check(isCurrent()) { "Tracker context expired" }
            val observed = requireNotNull(request.snapshot)
            require(observed.scope == scope && request.local.stack == stack)
            trackerReceipt(request.planId)?.let { (scopeKey, fingerprint) ->
                require(
                    scopeKey.first == scope.collectionId &&
                        scopeKey.second == scope.dataEpoch &&
                        scopeKey.third == scope.deviceId &&
                        fingerprint == request.fingerprint,
                )
                return@await TrackerIncomingResult.ALREADY_APPLIED
            }
            validateTrackerIncoming(request)
            val store = syncStore(applied)
            val current = engine.captureContentDecision(
                store,
                observed.edition,
                observed.editionLocalId,
                null,
                null,
                isCurrent,
            )
            require(sameTrackerEditionState(current.state, observed.state, observed.edition.id)) {
                "Tracker causal observation changed; review again"
            }
            require(observed.edition.id !in current.state.blockedEditions) { "Tracker target has a conflict" }
            require(request.commands.size == request.choices.size)
            val childrenById = request.local.children.associateBy { it.identity.itemId }
            val itemBindingsByLocal = store.bindings()
                .filter { it.kind == "item" && it.localId != null }
                .associateBy { it.localId!! }
            request.commands.zip(request.choices.entries).forEach { (command, choice) ->
                val payload = command.payload as? SetCompletion
                    ?: error("Only tracker completion observations are allowed")
                val child = childrenById.getValue(choice.key)
                val binding = itemBindingsByLocal.getValue(child.identity.itemId)
                require(payload.editionId == observed.edition.id && payload.itemId == binding.stableId)
                require(payload.value == choice.value && !payload.manual)
                val cycle = requireNotNull(observed.state.itemCycles[payload.itemId])
                require(payload.cycle == cycle)
                val field = FieldRef(Field.COMPLETION, payload.editionId, payload.itemId, cycle = cycle)
                require(command.basis == observed.state.registers[field]?.provenance.orEmpty())
            }
            check(isCurrent()) { "Tracker context expired" }
            if (request.commands.size <= 1) {
                request.commands.forEach { command ->
                    engine.author(store, command.payload, command.basis, Origin.IMPORT, command.operationId)
                }
            } else {
                val authorSession = engine.DeferredAuthorSession(store)
                request.commands.forEach { command ->
                    authorSession.author(command.payload, command.basis, Origin.IMPORT, command.operationId)
                }
                val finished = authorSession.finish()
                if (finished != null) {
                    engine.refresh(store, snapshot = finished.first, events = finished.second)
                } else {
                    engine.refresh(store)
                }
            }
            applyTrackerIncomingAssociation(request)
            recordTrackerReceipt(
                request.planId,
                scope.collectionId,
                scope.dataEpoch,
                scope.deviceId,
                request.fingerprint,
            )
            check(isCurrent()) { "Tracker context expired" }
            TrackerIncomingResult.APPLIED
        }
    }

    override suspend fun authorObservedSecondaryBatch(
        commands: List<SyncCommand>,
        mutations: List<SecondaryContentMutation>,
        expectedCategories: Map<String, Long?>,
        editions: List<OrganizationEdition>,
        isCurrent: () -> Boolean,
    ) = barrierTransaction { applied ->
        backend.await(inTransaction = true) {
            check(isCurrent()) { "Secondary view has expired" }
            mutations.forEach { validateHistoryLibraryObservation(it) }
            val store = syncStore(applied)
            val candidateItemIds = mutations.mapNotNull { it.identity.itemId.takeIf { id -> id > 0 } }.distinct()
            val boundItemIds = if (candidateItemIds.isEmpty()) {
                emptySet()
            } else {
                candidateItemIds.chunked(900).flatMap { chunk ->
                    sync.getBindingsForLocals("item", chunk)
                }.mapNotNullTo(HashSet()) { it.localId }
            }
            val unboundObservations = mutations.mapNotNull { mutation ->
                mutation.identity.takeIf { it.itemId > 0 && it.itemId !in boundItemIds }
            }
            val prepared = if (unboundObservations.isEmpty()) {
                PreparedSparseCatalogAdmission(emptyList(), emptyMap())
            } else {
                prepareSparseCatalogTargets(
                    scope,
                    unboundObservations,
                    store,
                    engine,
                    commands.first().operationId,
                )
            }
            val effectiveCommands = remapCommandItemKeys(commands, prepared.remappedKeys)
            if (mutations.any { it.observedNotificationSelection != null }) {
                require(mutations.all { it.observedNotificationSelection != null })
                require(effectiveCommands.all { it.payload is SetCompletion })
                require(store.categoryBindings() == expectedCategories) { "Observed category bindings changed" }
                val operations = authorContentBatch(
                    store,
                    effectiveCommands,
                    metadata = null,
                    declareCommands = prepared.declareCommands,
                )
                reconcileLocalMigration(store, migrationAffected(effectiveCommands.map { it.payload }))
                check(isCurrent()) { "Notification origin expired during commit" }
                operations
            } else {
                if (prepared.declareCommands.isNotEmpty()) {
                    store.deferProjection = true
                    val finished = try {
                        if (prepared.declareCommands.size == 1) {
                            val command = prepared.declareCommands.single()
                            engine.author(
                                store,
                                command.payload,
                                command.basis,
                                Origin.LOCAL_PUBLIC,
                                command.operationId,
                            )
                            null
                        } else {
                            val authorSession = engine.DeferredAuthorSession(store)
                            prepared.declareCommands.forEach { command ->
                                authorSession.author(
                                    command.payload,
                                    command.basis,
                                    Origin.LOCAL_PUBLIC,
                                    command.operationId,
                                )
                            }
                            authorSession.finish()
                        }
                    } finally {
                        store.deferProjection = false
                    }
                    if (finished != null) {
                        engine.refresh(store, snapshot = finished.first, events = finished.second)
                    } else {
                        engine.refresh(store)
                    }
                }
                mutations.forEach { mutation ->
                    mutation.observedMemberships?.let { observed ->
                        val current = organization.categoriesByTitleId(mutation.identity.editionId)
                            .filter { it != 0L }
                            .toSet()
                        engine.validateSecondaryMemberships(store, expectedCategories, observed + current)
                    }
                }
                engine.authorOrganizationBatch(store, effectiveCommands, expectedCategories, editions, isCurrent)
            }
        }
    }

    override suspend fun authorOrganizationBatch(
        commands: List<SyncCommand>,
        expectedCategories: Map<String, Long?>,
        editions: List<OrganizationEdition>,
        isCurrent: () -> Boolean,
    ) = transaction { store ->
        engine.authorOrganizationBatch(store, commands, expectedCategories, editions, isCurrent)
    }

    override fun continuationChanges(): Flow<ContentContinuationRevision> = backend.continuationChanges(scope)

    override suspend fun captureContinuation(
        editionLocalId: Long,
        isCurrent: () -> Boolean,
    ): ContentContinuationSnapshot? = backend.await(inTransaction = true) {
        check(isCurrent()) { "Continuation observation expired" }
        val parent = secondary.parent(editionLocalId) ?: return@await null
        if (parent.sourceId == 0L) return@await null
        val edition = EditionKey(scope.collectionId, stack, parent.sourceId, parent.remoteUrl)
        val parentBindings = sync.getBindingsForLocal("edition", editionLocalId)
        if (parentBindings.isNotEmpty()) {
            val binding = parentBindings.singleOrNull() ?: return@await null
            if (binding.collectionId != scope.collectionId ||
                binding.dataEpoch != scope.dataEpoch ||
                binding.stableId != edition.id ||
                binding.sourceId != edition.sourceId ||
                binding.urlFingerprint != ItemKey(edition.id, edition.url).urlHash
            ) {
                return@await null
            }
        }
        val generation = incorporation.generation("edition", editionLocalId) ?: return@await null
        val rows = secondary.childrenForParent(editionLocalId)
        val ids = rows.map { it.id }
        val generations = ids.chunked(900).flatMap { secondary.rowGenerations("item", it) }
            .associate { it.localId to it.generation }
        val bindings = ids.chunked(900).flatMap { secondary.rowBindings("item", it) }
            .groupBy { it.localId }
        val items = rows.mapNotNull { row ->
            val key = ItemKey(edition.id, row.remoteUrl)
            val itemGeneration = generations[row.id] ?: return@mapNotNull null
            val existing = bindings[row.id].orEmpty()
            if (existing.isNotEmpty()) {
                val bound = existing.singleOrNull() ?: return@mapNotNull null
                if (bound.collectionId != scope.collectionId ||
                    bound.dataEpoch != scope.dataEpoch ||
                    bound.stableId != key.id ||
                    bound.parentStableId != edition.id ||
                    bound.urlFingerprint != key.urlHash
                ) {
                    return@mapNotNull null
                }
            }
            aniyomi.domain.sync.causal.ContentContinuationItem(key, row.id, row.remoteName, itemGeneration)
        }
        engine.captureContinuation(
            syncStore(),
            edition,
            editionLocalId,
            generation,
            items,
            isCurrent,
        ).also { check(isCurrent()) { "Continuation observation expired" } }
    }

    override suspend fun captureContentDecision(
        edition: EditionKey,
        editionLocalId: Long,
        item: ItemKey?,
        itemLocalId: Long?,
        isCurrent: () -> Boolean,
    ) = transaction { engine.captureContentDecision(it, edition, editionLocalId, item, itemLocalId, isCurrent) }

    override suspend fun authorContentDecision(
        snapshot: ContentDecisionSnapshot,
        command: SyncCommand,
        isCurrent: () -> Boolean,
    ) = transaction { engine.authorContentDecision(it, snapshot, command, isCurrent) }

    override suspend fun authorContentDecisionBatch(
        snapshot: ContentDecisionSnapshot,
        commands: List<SyncCommand>,
        isCurrent: () -> Boolean,
    ) = transaction { engine.authorContentDecisionBatch(it, snapshot, commands, isCurrent) }

    override suspend fun previewOrganizationConflict(field: FieldRef, isCurrent: () -> Boolean) =
        transaction { engine.previewOrganizationConflict(it, field, isCurrent) }

    override suspend fun resolveOrganizationConflict(
        preview: aniyomi.domain.sync.causal.OrganizationConflictPreview,
        command: SyncCommand,
        isCurrent: () -> Boolean,
    ) = transaction { engine.resolveOrganizationConflict(it, preview, command, isCurrent) }

    override suspend fun resolveOrganizationConflictBatch(
        preview: aniyomi.domain.sync.causal.OrganizationConflictPreview,
        commands: List<SyncCommand>,
        isCurrent: () -> Boolean,
    ) = transaction { engine.resolveOrganizationConflictBatch(it, preview, commands, isCurrent) }

    override suspend fun previewCategoryDeletion(localId: Long, isCurrent: () -> Boolean) =
        transaction { engine.previewCategoryDeletion(it, localId, isCurrent) }

    override suspend fun deleteCategoryPreview(
        preview: CategoryDeletionPreview,
        command: SyncCommand,
        isCurrent: () -> Boolean,
    ) = transaction { engine.deleteCategoryPreview(it, preview, command, isCurrent) }

    override suspend fun previewCategoryAssociation(localIds: Set<Long>, isCurrent: () -> Boolean) =
        transaction { engine.previewCategoryAssociation(it, localIds, isCurrent) }

    override suspend fun associateCategoryPreview(
        preview: CategoryAssociationPreview,
        command: SyncCommand,
        isCurrent: () -> Boolean,
    ) = transaction { engine.associateCategoryPreview(it, preview, command, isCurrent) }

    override suspend fun receive(bytes: ByteArray) {
        val stored = StoredOperation.decode(bytes)
        barrierMutation(stored.operation.payload is aniyomi.domain.sync.causal.ClearHistory) {
            transaction(reconcileMigration = migrationAffected(listOf(stored.operation.payload))) {
                engine.receive(it, stored)
            }
        }
    }

    override suspend fun acknowledge(receipt: DurableReceipt) = transaction { engine.acknowledge(it, receipt) }

    override suspend fun state() = if (backend.isInTransaction()) {
        transaction { store -> store.cachedFullState() ?: engine.state(store).also(store::rememberFullState) }
    } else {
        captureOrganizationContext { true }.state
    }

    override suspend fun conflictSummary(isCurrent: () -> Boolean): StackConflictSummary {
        fun CausalDatabaseSession.migrationReviewCount(store: CausalSyncStore): Int =
            MigrationContinuityEngine(stack, migrationRows, scope, engine, store)
                .pending()
                .sumOf { manifest ->
                    val pairCount = manifest.pairs.count {
                        it.status == MigrationContinuityStatus.NEEDS_REVIEW ||
                            it.status == MigrationContinuityStatus.NEEDS_POSITION_REVIEW
                    }
                    when {
                        pairCount > 0 -> pairCount
                        manifest.status == MigrationContinuityStatus.NEEDS_REVIEW ||
                            manifest.status == MigrationContinuityStatus.NEEDS_POSITION_REVIEW -> 1
                        else -> 0
                    }
                }

        fun mergeReviewCount(base: StackConflictSummary, reviewCount: Int): StackConflictSummary =
            if (base.migrationReviewCount == reviewCount) base else base.copy(migrationReviewCount = reviewCount)

        suspend fun computeInTransaction(): StackConflictSummary {
            val (base, reviewCount) = barrierTransaction { applied ->
                backend.await(inTransaction = true) {
                    check(isCurrent()) { "Conflict summary context expired" }
                    val store = syncStore(applied)
                    val key = store.currentStateCacheKey()
                    val nativeRev = incorporation.invalidationRevision(scope.collectionId, scope.dataEpoch)
                        .nativeRevision
                    val baseSummary = conflictSummaryCache.get(key, nativeRev)
                        ?: engine.conflictSummary(store, 0).also { summary ->
                            transaction {
                                afterCommit { conflictSummaryCache.put(key, nativeRev, summary) }
                            }
                        }
                    val reviewCount = migrationReviewCount(store)
                    check(isCurrent()) { "Conflict summary context expired" }
                    baseSummary to reviewCount
                }
            }
            return mergeReviewCount(base, reviewCount)
        }

        if (backend.isInTransaction()) {
            return computeInTransaction()
        }

        var precomputed: Pair<SyncStateCacheKey, SyncState>? = null
        for (attempt in 0 until 2) {
            val (summary, cut) = backend.await(inTransaction = false) {
                check(isCurrent()) { "Conflict summary context expired" }
                val store = syncStore(readOnly = true)
                val key = store.currentStateCacheKey()
                val nativeRev = incorporation.invalidationRevision(scope.collectionId, scope.dataEpoch)
                    .nativeRevision
                val cached = conflictSummaryCache.get(key, nativeRev)
                if (cached != null) {
                    val reviewCount = migrationReviewCount(store)
                    check(isCurrent()) { "Conflict summary context expired" }
                    return@await mergeReviewCount(cached, reviewCount) to null
                }
                val resolvedState = precomputed?.takeIf { it.first == key }?.second ?: store.cachedFullState()
                if (resolvedState != null) {
                    val baseSummary = engine.conflictSummary(store, resolvedState, 0)
                    val afterRev = incorporation.invalidationRevision(scope.collectionId, scope.dataEpoch)
                    if (afterRev.nativeRevision == nativeRev && store.currentStateCacheKey() == key) {
                        conflictSummaryCache.put(key, nativeRev, baseSummary)
                    }
                    val reviewCount = migrationReviewCount(store)
                    check(isCurrent()) { "Conflict summary context expired" }
                    return@await mergeReviewCount(baseSummary, reviewCount) to null
                }
                val detached = detachedStateCut()
                check(isCurrent()) { "Conflict summary context expired" }
                null to detached
            }
            if (summary != null) return summary
            val detached = requireNotNull(cut)
            val cacheKey = detached.cacheKey ?: break
            val cached = detached.cachedState
            val reduced = if (cached != null) {
                check(isCurrent()) { "Conflict summary context expired" }
                cached
            } else {
                withContext(Dispatchers.Default) {
                    withFullReplayWork {
                        fun checkCurrent() {
                            ensureActive()
                            check(isCurrent()) { "Conflict summary context expired" }
                        }
                        checkCurrent()
                        detached.reduce(engine, eventDecodings, ::checkCurrent).also { state ->
                            stateCache.put(cacheKey, state)
                        }
                    }
                }
            }
            precomputed = cacheKey to reduced
        }
        return computeInTransaction()
    }

    override suspend fun captureOrganizationContext(isCurrent: () -> Boolean) = readOrganizationContext(
        engine,
        isCurrent,
        eventDecodings,
        stateCache,
    ) {
        readDetachedStateCut { check(isCurrent()) { "Organization context expired" } }
    }

    private suspend fun readDetachedStateCut(checkCurrent: () -> Unit): DetachedStateCut {
        repeat(2) {
            val attempt = backend.await(inTransaction = false) {
                checkCurrent()
                detachedStateCutIfConsistent().also { checkCurrent() }
            }
            if (attempt != null) return attempt
        }
        return backend.await(inTransaction = true) {
            checkCurrent()
            detachedStateCut().also { checkCurrent() }
        }
    }

    private fun CausalDatabaseSession.detachedStateCutIfConsistent(): DetachedStateCut? {
        val store = syncStore(readOnly = true)
        val key = store.currentStateCacheKey()
        val bindings = organization.getCategoryBindings(scope.collectionId, scope.dataEpoch)
        stateCache.get(key)?.let { cached ->
            return DetachedStateCut(emptyList(), emptyList(), bindings, key, cached)
        }
        val events = sync.getEvents(scope.collectionId, scope.dataEpoch)
        val controls = sync.getControls(scope.collectionId, scope.dataEpoch).map {
            DetachedStateControl(it.requestBytes, it.receiptBytes)
        }
        if (store.currentStateCacheKey() != key) return null
        return DetachedStateCut(events, controls, bindings, key)
    }

    private fun CausalDatabaseSession.detachedStateCut(): DetachedStateCut {
        val store = syncStore(readOnly = true)
        val key = store.currentStateCacheKey()
        val bindings = organization.getCategoryBindings(scope.collectionId, scope.dataEpoch)
        stateCache.get(key)?.let { cached ->
            return DetachedStateCut(emptyList(), emptyList(), bindings, key, cached)
        }
        val events = sync.getEvents(scope.collectionId, scope.dataEpoch)
        val controls = sync.getControls(scope.collectionId, scope.dataEpoch).map {
            DetachedStateControl(it.requestBytes, it.receiptBytes)
        }
        val stableKey = key.takeIf { store.currentStateCacheKey() == it }
        return DetachedStateCut(events, controls, bindings, stableKey)
    }

    private fun sameTrackerEditionState(current: SyncState, observed: SyncState, editionId: String): Boolean {
        val observedCanonical = observed.editionAliases[editionId] ?: editionId
        val currentCanonical = current.editionAliases[editionId] ?: editionId
        if (observedCanonical != currentCanonical) return false
        if ((editionId in current.blockedEditions) != (editionId in observed.blockedEditions)) return false
        if ((currentCanonical in current.blockedEditions) != (observedCanonical in observed.blockedEditions)) {
            return false
        }
        if (current.editionCycles[currentCanonical] != observed.editionCycles[observedCanonical]) return false
        fun editionMatches(field: FieldRef): Boolean {
            val rawEd = field.editionId ?: return false
            return rawEd == editionId ||
                rawEd == observedCanonical ||
                (observed.editionAliases[rawEd] ?: rawEd) == observedCanonical ||
                (current.editionAliases[rawEd] ?: rawEd) == currentCanonical
        }
        val observedRegisters = observed.registers.filterKeys(::editionMatches)
        val currentRegisters = current.registers.filterKeys(::editionMatches)
        if (currentRegisters != observedRegisters) return false
        val editionItems = HashSet<String>()
        for (field in observedRegisters.keys) field.itemId?.let(editionItems::add)
        for (field in currentRegisters.keys) field.itemId?.let(editionItems::add)
        for ((itemId, decls) in observed.items) {
            if (decls.any { it.value.key.editionId == editionId || it.value.key.editionId == observedCanonical }) {
                editionItems.add(itemId)
            }
        }
        for ((itemId, decls) in current.items) {
            if (decls.any { it.value.key.editionId == editionId || it.value.key.editionId == currentCanonical }) {
                editionItems.add(itemId)
            }
        }
        for (itemId in editionItems) {
            if (current.itemAliases[itemId] != observed.itemAliases[itemId]) return false
            if (current.itemCycles[itemId] != observed.itemCycles[itemId]) return false
        }
        return true
    }

    override suspend fun outbox() = transaction { it.outbox() }
    override suspend fun privacyHeld() = transaction { it.held() }
    override suspend fun checkpoints() = transaction { it.checkpoints() }
    override suspend fun preparePrivacyControls() = preparePrivacy(false) { true }
    override suspend fun privacyControls() = transaction { it.controlRequests() }
    override suspend fun privacyReceipts() = transaction { it.controlReceipts() }

    override suspend fun reconcilePrivacy(request: PrivacyControlRequest, receipt: PrivacyControlReceipt) =
        barrierMutation { transaction { engine.reconcilePrivacy(it, request, receipt) } }

    protected suspend fun seasonDestinationsShared(editionIds: Set<String>, isCurrent: () -> Boolean) =
        transaction { engine.seasonDestinations(it, editionIds, isCurrent) }

    protected suspend fun previewSeasonCycleShared(
        childId: String,
        editions: List<OrganizationEdition>,
        isCurrent: () -> Boolean,
    ) = transaction { engine.previewSeasonCycle(it, childId, editions, isCurrent) }

    protected suspend fun breakSeasonCycleShared(
        preview: SeasonCyclePreview,
        command: SyncCommand,
        isCurrent: () -> Boolean,
    ) = transaction { engine.breakSeasonCycle(it, preview, command, isCurrent) }

    protected suspend fun previewSeasonConflictShared(
        field: FieldRef,
        editions: List<OrganizationEdition>,
        isCurrent: () -> Boolean,
    ) = transaction { engine.previewSeasonConflict(it, field, editions, isCurrent) }

    protected suspend fun resolveSeasonConflictShared(
        preview: SeasonConflictPreview,
        command: SyncCommand,
        isCurrent: () -> Boolean,
    ) = transaction { engine.resolveSeasonConflict(it, preview, command, isCurrent) }

    private companion object {
        const val CONTENT_SESSION_CAPTURE_ATTEMPTS = 4
        const val WITNESS_CHANGED_MESSAGE = "Library selection changed since observation"
    }
}
