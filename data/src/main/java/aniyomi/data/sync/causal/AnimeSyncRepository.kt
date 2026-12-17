package aniyomi.data.sync.causal

import aniyomi.domain.sync.causal.AssociationCategory
import aniyomi.domain.sync.causal.Dot
import aniyomi.domain.sync.causal.EditionKey
import aniyomi.domain.sync.causal.Field
import aniyomi.domain.sync.causal.FieldRef
import aniyomi.domain.sync.causal.HeldOperation
import aniyomi.domain.sync.causal.LocalContentMetadata
import aniyomi.domain.sync.causal.OrganizationEdition
import aniyomi.domain.sync.causal.PersistencePoint
import aniyomi.domain.sync.causal.Position
import aniyomi.domain.sync.causal.PrivacyReceiptVerifier
import aniyomi.domain.sync.causal.SeasonConflictPreview
import aniyomi.domain.sync.causal.SeasonCyclePreview
import aniyomi.domain.sync.causal.SeasonProjectionSnapshot
import aniyomi.domain.sync.causal.SecondaryContentIdentity
import aniyomi.domain.sync.causal.SecondaryContentMutation
import aniyomi.domain.sync.causal.SnapshotAdmissionVerifier
import aniyomi.domain.sync.causal.Stack
import aniyomi.domain.sync.causal.SyncCommand
import aniyomi.domain.sync.causal.SyncScope
import aniyomi.domain.sync.causal.SyncState
import aniyomi.domain.sync.causal.TrackerIncomingCommit
import aniyomi.domain.sync.causal.Value
import dataanime.Sync_season_projection
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import tachiyomi.data.handlers.anime.AnimeDatabaseHandler
import tachiyomi.domain.items.episode.service.EpisodeRecognition
import tachiyomi.mi.data.AnimeDatabase
import java.util.Date

class AnimeSyncRepository(
    private val handler: AnimeDatabaseHandler,
    scope: SyncScope,
    failpoint: (PersistencePoint) -> Unit = {},
    controlAccountId: String? = null,
    receiptVerifier: PrivacyReceiptVerifier = PrivacyReceiptVerifier { _, _ -> false },
    snapshotAdmissionVerifier: SnapshotAdmissionVerifier = SnapshotAdmissionVerifier.Reject,
    snapshotClock: () -> Long = System::currentTimeMillis,
    omitProgressForSource: (Long) -> Boolean = { false },
) : BaseCausalSyncRepository(
    AnimeRepositoryBackend(handler, scope),
    scope,
    failpoint,
    controlAccountId,
    receiptVerifier,
    snapshotAdmissionVerifier,
    snapshotClock,
    omitProgressForSource,
) {
    override suspend fun organizationSeasonStatuses(): Map<String, String> = handler.await {
        sync_seasonQueries.getSeasonProjections(scope.collectionId, scope.dataEpoch).executeAsList()
            .associate { it.edition_id to it.projection_status }
    }

    override suspend fun seasonDestinations(editionIds: Set<String>, isCurrent: () -> Boolean) =
        seasonDestinationsShared(editionIds, isCurrent)

    override suspend fun previewSeasonCycle(
        childId: String,
        editions: List<OrganizationEdition>,
        isCurrent: () -> Boolean,
    ) = previewSeasonCycleShared(childId, editions, isCurrent)

    override suspend fun breakSeasonCycle(
        preview: SeasonCyclePreview,
        command: SyncCommand,
        isCurrent: () -> Boolean,
    ) = breakSeasonCycleShared(preview, command, isCurrent)

    override suspend fun previewSeasonConflict(
        field: FieldRef,
        editions: List<OrganizationEdition>,
        isCurrent: () -> Boolean,
    ) = previewSeasonConflictShared(field, editions, isCurrent)

    override suspend fun resolveSeasonConflict(
        preview: SeasonConflictPreview,
        command: SyncCommand,
        isCurrent: () -> Boolean,
    ) = resolveSeasonConflictShared(preview, command, isCurrent)
}

private class AnimeRepositoryBackend(
    private val handler: AnimeDatabaseHandler,
    private val scope: SyncScope,
) : CausalRepositoryBackend {
    override val stack: Stack = Stack.ANIME
    override val handlerIdentity: Any = handler
    override suspend fun isInTransaction(): Boolean = handler.isInTransaction()
    override suspend fun <T> await(inTransaction: Boolean, block: CausalDatabaseSession.() -> T): T =
        handler.await(inTransaction = inTransaction) {
            AnimeDatabaseSession(this).block()
        }

    override fun continuationChanges(scope: SyncScope): Flow<aniyomi.domain.sync.causal.ContentContinuationRevision> =
        combine(
            handler.subscribeToOne {
                syncIncorporationQueries.invalidationRevision(scope.collectionId, scope.dataEpoch)
            },
            handler.subscribeToOneOrNull {
                syncReviewProjectionQueries.migration(
                    scope.collectionId,
                    scope.dataEpoch,
                    ReviewedProjectionIndex.VERSION,
                )
            },
            handler.subscribeToOne { syncReviewProjectionQueries.hasPending(scope.collectionId, scope.dataEpoch) },
            handler.subscribeToOneOrNull { syncQueries.getScope(scope.collectionId, scope.dataEpoch, scope.deviceId) },
            handler.subscribeToOneOrNull { syncDeliveryQueries.getCursor(scope.dataEpoch, scope.deviceId) },
        ) { revision, migration, pending, local, delivery ->
            aniyomi.domain.sync.causal.ContentContinuationRevision(
                scope,
                revision.native_revision,
                revision.sync_revision,
                migration?.through_row_id,
                migration?.complete == 1L,
                pending,
                local?.next_sequence,
                delivery?.baseline_revision,
                delivery?.applied_revision,
                delivery?.snapshot_id,
                delivery?.manifest_hash,
            )
        }.distinctUntilChanged()
}

internal class AnimeSyncStore(
    db: AnimeDatabase,
    scope: SyncScope,
    backupImport: BackupImportEngine,
    eventDecodings: EventDecodings = EventDecodings(),
    stateCache: SyncStateCache? = null,
    historyBarrierChanged: () -> Unit = {},
) : BulkSyncStore by CausalSyncStore(
    AnimeDatabaseSession(db),
    scope,
    backupImport,
    eventDecodings,
    stateCache,
    historyBarrierChanged = historyBarrierChanged,
)

internal class AnimeIncorporationStore(
    db: AnimeDatabase,
    scope: SyncScope,
) : IncorporationStore by CausalIncorporationStore(AnimeDatabaseSession(db), scope)

internal class AnimeDatabaseSession(private val db: AnimeDatabase) : CausalDatabaseSession {
    override val stack: Stack = Stack.ANIME
    override val sync: CausalSyncTables by lazy(LazyThreadSafetyMode.NONE) { AnimeSyncTables(db) }
    override val incorporation: CausalIncorporationTables by lazy(LazyThreadSafetyMode.NONE) {
        AnimeIncorporationTables(db)
    }
    override val backupImport: CausalBackupImportTables by lazy(LazyThreadSafetyMode.NONE) {
        AnimeBackupImportTables(db)
    }
    override val delivery: DeliveryTables by lazy(LazyThreadSafetyMode.NONE) {
        AnimeDeliveryTables(db.syncDeliveryQueries)
    }
    override val organization: CausalOrganizationTables by lazy(LazyThreadSafetyMode.NONE) {
        AnimeOrganizationTables(db)
    }
    override val reviewProjection: CausalReviewProjectionTables by lazy(LazyThreadSafetyMode.NONE) {
        AnimeReviewProjectionTables(db)
    }
    override val secondary: CausalSecondaryTables by lazy(LazyThreadSafetyMode.NONE) { AnimeSecondaryTables(db) }
    override val seasons: CausalSeasonDelegate by lazy(LazyThreadSafetyMode.NONE) { AnimeSeasonDelegate(db) }
    override val migrationRows: MigrationRows by lazy(LazyThreadSafetyMode.NONE) { AnimeMigrationRows(db) }

    override fun snapshotStore(scope: SyncScope): SnapshotStore = AnimeSnapshotStore(db, scope)

    override fun invalidateSnapshots(collectionId: String, dataEpoch: String, keepSnapshotId: String?) {
        db.syncSnapshotsQueries.invalidateExcept(collectionId, dataEpoch, keepSnapshotId)
        db.syncSnapshotsQueries.eraseChunksExcept(collectionId, dataEpoch, keepSnapshotId)
    }

    override fun invalidateSnapshotJob(collectionId: String, dataEpoch: String, snapshotId: String) {
        db.syncSnapshotsQueries.invalidateJob(collectionId, dataEpoch, snapshotId)
        db.syncSnapshotsQueries.eraseJobChunks(collectionId, dataEpoch, snapshotId)
    }

    override fun catalogAdmissionRows(scope: SyncScope, identity: SecondaryContentIdentity) =
        db.catalogAdmissionRows(scope, identity)

    override fun sparseCatalogTargets(scope: SyncScope, editionLocalId: Long, itemLocalIds: List<Long>) =
        db.sparseCatalogTargets(scope, editionLocalId, itemLocalIds)

    override fun prepareSparseCatalogTargets(
        scope: SyncScope,
        observations: List<SecondaryContentIdentity>,
        store: SyncStore,
        engine: DurableSyncEngine,
        batchOperationId: String,
    ) = db.prepareSparseCatalogTargets(scope, observations, store, engine, batchOperationId)

    override fun admitSparseCatalogTarget(
        scope: SyncScope,
        observation: SecondaryContentIdentity,
        store: SyncStore,
        engine: DurableSyncEngine,
        operationId: String,
    ) = db.admitSparseCatalogTarget(scope, observation, store, engine, operationId)

    override fun validateTrackerIncoming(request: TrackerIncomingCommit) = db.validateAnimeTrackerIncoming(request)
    override fun applyTrackerIncomingAssociation(request: TrackerIncomingCommit) =
        db.applyAnimeTrackerIncomingAssociation(request)

    override fun trackerReceipt(planId: String): Pair<Triple<String, String, String>, String>? =
        db.syncTrackerIncomingQueries.receipt(planId).executeAsOneOrNull()?.let {
            Triple(
                requireNotNull(it.collection_id),
                requireNotNull(it.data_epoch),
                requireNotNull(it.device_id),
            ) to it.fingerprint
        }

    override fun recordTrackerReceipt(
        planId: String,
        collectionId: String,
        dataEpoch: String,
        deviceId: String,
        fingerprint: String,
    ) = db.syncTrackerIncomingQueries.record(planId, collectionId, dataEpoch, deviceId, fingerprint)

    override fun validateHistoryLibraryObservation(mutation: SecondaryContentMutation) =
        db.validateHistoryLibraryObservation(mutation)

    override fun transaction(block: CausalDatabaseSession.TransactionScope.() -> Unit) {
        db.transaction {
            object : CausalDatabaseSession.TransactionScope {
                override fun afterCommit(block: () -> Unit) = this@transaction.afterCommit(block)
                override fun afterRollback(block: () -> Unit) = this@transaction.afterRollback(block)
            }.block()
        }
    }
}

private class AnimeSeasonDelegate(private val db: AnimeDatabase) : CausalSeasonDelegate {
    override fun projectSeasons(scope: SyncScope, state: SyncState, bindings: List<Binding>) =
        projectSeasons(db, scope, state, bindings)

    override fun projectDetachedSeasons(scope: SyncScope, state: SyncState, bindings: List<Binding>) =
        projectDetachedSeasons(db, scope, state, bindings)

    override fun seasonProjections(scope: SyncScope): Map<String, SeasonProjectionSnapshot> =
        db.sync_seasonQueries.getSeasonProjections(scope.collectionId, scope.dataEpoch).executeAsList().associate {
            it.edition_id to SeasonProjectionSnapshot(
                it.local_id,
                it.parent_edition_id,
                it.descriptive_number,
                it.projection_status,
            )
        }

    override fun seasonStatuses(scope: SyncScope): Map<String, String> =
        db.sync_seasonQueries.getSeasonProjections(scope.collectionId, scope.dataEpoch).executeAsList()
            .associate { it.edition_id to it.projection_status }

    override fun seasonStatus(scope: SyncScope, edition: String): String? =
        db.sync_seasonQueries.getSeasonProjection(scope.collectionId, scope.dataEpoch, edition)
            .executeAsOneOrNull()?.projection_status

    override fun enrichIncorporationTitles(
        scope: SyncScope,
        rows: List<CausalIncorporationTitleRow>,
        itemsByParent: Map<Long, List<CausalIncorporationItemRow>>,
        membershipsByParent: Map<Long, List<Long>>,
        sourceNames: Map<Long, String>,
    ): List<IncorporationLocalTitle> {
        val projections = db.sync_seasonQueries.getSeasonProjections(scope.collectionId, scope.dataEpoch)
            .executeAsList().filter { it.projection_status != "stale" }.associateBy { it.local_id }
        val bindings = db.syncQueries.getBindings(scope.collectionId, scope.dataEpoch).executeAsList()
            .filter { it.entity_kind == "edition" }.associate { it.stable_id to it.local_id }
        return rows.map { row ->
            val items = itemsByParent[row.id].orEmpty().map { item ->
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
            buildLocalTitle(
                row,
                items,
                membershipsByParent[row.id].orEmpty(),
                sourceNames[row.sourceId] ?: "Source ${row.sourceId}",
                projections[row.id],
                bindings,
            )
        }
    }

    override fun enrichIncorporationTitle(
        scope: SyncScope,
        row: CausalIncorporationTitleRow,
        items: List<IncorporationLocalItem>,
        memberships: List<Long>,
        sourceName: String,
    ): IncorporationLocalTitle {
        val edition = EditionKey(scope.collectionId, Stack.ANIME, row.sourceId, row.remoteUrl).id
        val projection = db.sync_seasonQueries.getSeasonProjection(scope.collectionId, scope.dataEpoch, edition)
            .executeAsOneOrNull()?.takeUnless { it.projection_status == "stale" }
        val parentBindings = projection?.parent_edition_id?.let { parentEditionId ->
            val localId = db.syncQueries.getBinding(scope.collectionId, scope.dataEpoch, "edition", parentEditionId)
                .executeAsOneOrNull()?.local_id
            mapOf(parentEditionId to localId)
        }.orEmpty()
        return buildLocalTitle(row, items, memberships, sourceName, projection, parentBindings)
    }

    private fun buildLocalTitle(
        title: CausalIncorporationTitleRow,
        items: List<IncorporationLocalItem>,
        memberships: List<Long>,
        sourceName: String,
        projection: Sync_season_projection?,
        bindings: Map<String, Long?>,
    ): IncorporationLocalTitle {
        val parent = if (projection?.projection_status == "applied") {
            projection.parent_edition_id?.let { bindings[it] }
        } else {
            null
        }
        val parentKnown = projection?.projection_status != "applied" ||
            projection.parent_edition_id == null ||
            parent != null
        val number = projection?.descriptive_number?.toDoubleOrNull()?.takeIf { it.isFinite() } ?: -1.0
        val reflectsProjection = projection != null &&
            parentKnown &&
            title.parentId == parent &&
            title.seasonNumber == number
        return IncorporationLocalTitle(
            title.id,
            title.sourceId,
            title.remoteUrl,
            title.remoteTitle,
            title.favorite,
            items,
            memberships,
            title.parentId,
            if (reflectsProjection && projection?.projection_status == "applied") {
                projection.descriptive_number
            } else {
                title.seasonNumber.takeIf { it >= 0 }?.toString()
            },
            title.seasonOrder,
            sourceName = sourceName,
            seasonProjectionSuppressed = reflectsProjection && projection?.projection_status != "applied",
        )
    }
}

private class AnimeSyncTables(private val db: AnimeDatabase) : CausalSyncTables {
    private val q get() = db.syncQueries

    override fun getScope(collectionId: String, dataEpoch: String, deviceId: String) =
        q.getScope(collectionId, dataEpoch, deviceId).executeAsOneOrNull()?.next_sequence

    override fun insertScope(collectionId: String, dataEpoch: String, deviceId: String) =
        q.insertScope(collectionId, dataEpoch, deviceId)

    override fun updateSequence(value: Long, collectionId: String, dataEpoch: String, deviceId: String) =
        q.updateSequence(value, collectionId, dataEpoch, deviceId)

    override fun getEvent(collectionId: String, dataEpoch: String, id: String) =
        q.getEvent(collectionId, dataEpoch, id).executeAsOneOrNull()?.let {
            EventProjection(it.operation_id, it.projection_bytes, it.original_hash, it.status)
        }

    override fun getEventsByIds(collectionId: String, dataEpoch: String, ids: Collection<String>) =
        q.getEventsByIds(collectionId, dataEpoch, ids).executeAsList().map {
            EventProjection(it.operation_id, it.projection_bytes, it.original_hash, it.status)
        }

    override fun getSessionEvents(
        collectionId: String,
        dataEpoch: String,
        deviceId: String,
        prefix: String,
        upperBound: String,
    ) = q.getSessionEvents(collectionId, dataEpoch, deviceId, prefix, upperBound).executeAsList()

    override fun getEventByDot(collectionId: String, dataEpoch: String, device: String, sequence: Long) =
        q.getEventByDot(collectionId, dataEpoch, device, sequence).executeAsOneOrNull()?.let {
            EventProjection(it.operation_id, it.projection_bytes, it.original_hash, it.status)
        }

    override fun eventFingerprints(collectionId: String, dataEpoch: String, version: Long) =
        q.eventFingerprints(collectionId, dataEpoch, version, ::EventFingerprintRow).executeAsList()

    override fun largeOpeningJournal(collectionId: String, dataEpoch: String) =
        q.largeOpeningJournal(collectionId, dataEpoch).executeAsOne()

    override fun openingEventPayloads(collectionId: String, dataEpoch: String) =
        q.openingEventPayloads(collectionId, dataEpoch, ::OpeningPayload).executeAsList()

    override fun getEvents(collectionId: String, dataEpoch: String) =
        q.getEvents(collectionId, dataEpoch).executeAsList().map {
            EventProjection(it.operation_id, it.projection_bytes, it.original_hash, it.status)
        }

    override fun insertEvent(
        collectionId: String,
        dataEpoch: String,
        operationId: String,
        deviceId: String,
        sequence: Long,
        originalHash: String,
        bytes: ByteArray,
        status: String,
    ) = q.insertEvent(
        collectionId = collectionId,
        dataEpoch = dataEpoch,
        operationId = operationId,
        deviceId = deviceId,
        sequence = sequence,
        originalHash = originalHash,
        projectionBytes = bytes,
        status = status,
    )

    override fun updateEventProjection(bytes: ByteArray, collectionId: String, dataEpoch: String, operationId: String) =
        q.updateEventProjection(bytes, collectionId, dataEpoch, operationId)

    override fun getEventStatus(collectionId: String, dataEpoch: String, operationId: String) =
        q.getEventStatus(collectionId, dataEpoch, operationId).executeAsOne()

    override fun appliedDeliveryMetadata(collectionId: String, dataEpoch: String, ids: Collection<String>) =
        q.appliedDeliveryMetadata(collectionId, dataEpoch, ids, ::AppliedDeliveryMetadata).executeAsList()

    override fun matchesAppliedDelivery(
        collectionId: String,
        dataEpoch: String,
        operationId: String,
        deviceId: String,
        sequence: Long,
        hash: String,
    ) = q.matchesAppliedDelivery(collectionId, dataEpoch, operationId, deviceId, sequence, hash).executeAsOne()

    override fun updateEventStatus(status: String, collectionId: String, dataEpoch: String, id: String) =
        q.updateEventStatus(status, collectionId, dataEpoch, id)

    override fun getOutbox(collectionId: String, dataEpoch: String) =
        q.getOutbox(collectionId, dataEpoch).executeAsList().map { it.device_id to it.original_bytes }

    override fun matchesAppliedPublication(
        collectionId: String,
        dataEpoch: String,
        operationId: String,
        deviceId: String,
        sequence: Long,
        hash: String,
    ) = q.matchesAppliedPublication(collectionId, dataEpoch, operationId, deviceId, sequence, hash).executeAsOne()

    override fun firstPublishable(collectionId: String, dataEpoch: String, deviceId: String) =
        q.firstPublishable(collectionId, dataEpoch, deviceId).executeAsOneOrNull()

    override fun publicationQueue(collectionId: String, dataEpoch: String, deviceId: String, maxOperations: Long) =
        q.publicationQueue(collectionId, dataEpoch, deviceId, maxOperations) { sequence, originalBytes, suppressed ->
            CausalOutboxRow(sequence, originalBytes, suppressed)
        }.executeAsList()

    override fun publicationConfirmationPrefix(
        collectionId: String,
        dataEpoch: String,
        deviceId: String,
        maxOperations: Long,
    ) = q.publicationConfirmationPrefix(collectionId, dataEpoch, deviceId, maxOperations, ::PendingPublication)
        .executeAsList()

    override fun getOutboxReceipt(collectionId: String, dataEpoch: String, id: String) =
        q.getOutboxReceipt(collectionId, dataEpoch, id, ::CausalOutboxReceiptRow).executeAsOneOrNull()

    override fun getHeldOutbox(collectionId: String, dataEpoch: String, deviceId: String) =
        q.getHeldOutbox(collectionId, dataEpoch, deviceId) { operationId, originalHash, outboxDeviceId, sequence ->
            HeldOperation(operationId, originalHash, Dot(outboxDeviceId, Stack.ANIME, sequence))
        }.executeAsList()

    override fun unsuppressedOutboxIds(collectionId: String, dataEpoch: String) =
        q.unsuppressedOutboxIds(collectionId, dataEpoch).executeAsList()

    override fun suppressOutboxBatch(collectionId: String, dataEpoch: String, operationIds: Collection<String>) =
        q.suppressOutboxBatch(collectionId, dataEpoch, operationIds)

    override fun eraseSuppressedOutboxBatch(collectionId: String, dataEpoch: String, operationIds: Collection<String>) =
        q.eraseSuppressedOutboxBatch(collectionId, dataEpoch, operationIds)

    override fun insertOutbox(
        collectionId: String,
        dataEpoch: String,
        operationId: String,
        deviceId: String,
        sequence: Long,
        originalHash: String,
        originalBytes: ByteArray,
    ) = q.insertOutbox(
        collectionId = collectionId,
        dataEpoch = dataEpoch,
        operationId = operationId,
        deviceId = deviceId,
        sequence = sequence,
        originalHash = originalHash,
        originalBytes = originalBytes,
    )

    override fun suppressOutbox(collectionId: String, dataEpoch: String, id: String) =
        q.suppressOutbox(collectionId, dataEpoch, id)

    override fun eraseSuppressedOutbox(collectionId: String, dataEpoch: String, id: String) =
        q.eraseSuppressedOutbox(collectionId, dataEpoch, id)

    override fun deleteOutboxExact(
        collectionId: String,
        dataEpoch: String,
        operationId: String,
        deviceId: String,
        sequence: Long,
        originalHash: String,
    ) = q.deleteOutboxExact(collectionId, dataEpoch, operationId, deviceId, sequence, originalHash)

    override fun getCheckpoints(collectionId: String, dataEpoch: String) =
        q.getCheckpoints(collectionId, dataEpoch).executeAsList().associate { it.device_id to it.contiguous_sequence }

    override fun upsertCheckpoint(collectionId: String, dataEpoch: String, device: String, sequence: Long) =
        q.upsertCheckpoint(collectionId, dataEpoch, device, sequence)

    override fun getBindings(collectionId: String, dataEpoch: String) =
        q.getBindings(collectionId, dataEpoch, ::CausalSyncBindingRow).executeAsList()

    override fun getBinding(collectionId: String, dataEpoch: String, kind: String, stableId: String) =
        q.getBinding(collectionId, dataEpoch, kind, stableId, ::CausalSyncBindingRow).executeAsOneOrNull()

    override fun getBindingsByIds(
        collectionId: String,
        dataEpoch: String,
        kind: String,
        stableIds: Collection<String>,
    ) = q.getBindingsByIds(collectionId, dataEpoch, kind, stableIds, ::CausalSyncBindingRow).executeAsList()

    override fun getBindingsForLocal(kind: String, localId: Long) =
        q.getBindingsForLocal(kind, localId, ::CausalSyncBindingRow).executeAsList()

    override fun getBindingsForLocals(kind: String, localIds: Collection<Long>) = if (localIds.isEmpty()) {
        emptyList()
    } else {
        q.getBindingsForLocals(kind, localIds, ::CausalSyncBindingRow).executeAsList()
    }

    override fun upsertBinding(
        collectionId: String,
        dataEpoch: String,
        kind: String,
        stableId: String,
        localId: Long?,
        sourceId: Long?,
        parentId: String?,
        fingerprint: String,
    ) = q.upsertBinding(collectionId, dataEpoch, kind, stableId, localId, sourceId, parentId, fingerprint)

    override fun validEditionBindingCandidates(collectionId: String, dataEpoch: String) =
        q.validEditionBindingCandidates(collectionId, dataEpoch) {
                kind,
                stableId,
                localId,
                sourceId,
                parentStableId,
                urlFingerprint,
                localUrl,
            ->
            ValidEditionBinding(
                Binding(kind, stableId, localId, sourceId, parentStableId, urlFingerprint),
                localUrl,
            )
        }.executeAsList()

    override fun validEditionBindingCandidatesByIds(
        collectionId: String,
        dataEpoch: String,
        stableIds: Collection<String>,
    ) = if (stableIds.isEmpty()) {
        emptyList()
    } else {
        q.validEditionBindingCandidatesByIds(collectionId, dataEpoch, stableIds) {
                kind,
                stableId,
                localId,
                sourceId,
                parentStableId,
                urlFingerprint,
                localUrl,
            ->
            ValidEditionBinding(
                Binding(kind, stableId, localId, sourceId, parentStableId, urlFingerprint),
                localUrl,
            )
        }.executeAsList()
    }

    override fun validItemBindingCandidates(collectionId: String, dataEpoch: String) =
        q.validItemBindingCandidates(collectionId, dataEpoch) {
                kind,
                stableId,
                localId,
                sourceId,
                parentStableId,
                urlFingerprint,
                localParentId,
                localUrl,
            ->
            ValidItemBinding(
                Binding(kind, stableId, localId, sourceId, parentStableId, urlFingerprint),
                localParentId,
                localUrl,
            )
        }.executeAsList()

    override fun validItemBindingCandidatesByIds(
        collectionId: String,
        dataEpoch: String,
        stableIds: Collection<String>,
    ) = if (stableIds.isEmpty()) {
        emptyList()
    } else {
        q.validItemBindingCandidatesByIds(collectionId, dataEpoch, stableIds) {
                kind,
                stableId,
                localId,
                sourceId,
                parentStableId,
                urlFingerprint,
                localParentId,
                localUrl,
            ->
            ValidItemBinding(
                Binding(kind, stableId, localId, sourceId, parentStableId, urlFingerprint),
                localParentId,
                localUrl,
            )
        }.executeAsList()
    }

    override fun itemParentsByLocalIds(localIds: Collection<Long>): Map<Long, Long> = if (localIds.isEmpty()) {
        emptyMap()
    } else {
        q.itemParentsByLocalIds(localIds).executeAsList().associate { it.id to it.parent_id }
    }

    override fun boundEditionTitles(collectionId: String, dataEpoch: String, stableIds: Collection<String>) =
        q.boundEditionTitles(collectionId, dataEpoch, stableIds, ::BoundEditionTitle).executeAsList()

    override fun getControls(collectionId: String, dataEpoch: String) =
        q.getControls(collectionId, dataEpoch, ::CausalControlRow).executeAsList()

    override fun hasUnconfirmedControls(collectionId: String, dataEpoch: String) =
        q.hasUnconfirmedControls(collectionId, dataEpoch).executeAsOne()

    override fun controlStats(collectionId: String, dataEpoch: String) =
        q.controlStats(collectionId, dataEpoch, ::CausalControlStats).executeAsOne()

    override fun insertControl(
        collectionId: String,
        dataEpoch: String,
        requestDigest: String,
        operationId: String,
        deviceId: String,
        sequence: Long,
        originalHash: String,
        requestBytes: ByteArray,
    ) = q.insertControl(
        collectionId,
        dataEpoch,
        requestDigest,
        operationId,
        deviceId,
        sequence,
        originalHash,
        requestBytes,
    )

    override fun completeControl(
        receiptBytes: ByteArray,
        collectionId: String,
        dataEpoch: String,
        requestDigest: String,
    ) = q.completeControl(receiptBytes, collectionId, dataEpoch, requestDigest)

    override fun deleteUnconfirmedControl(collectionId: String, dataEpoch: String, requestDigest: String) =
        q.deleteUnconfirmedControl(collectionId, dataEpoch, requestDigest)

    override fun edition(id: Long) = db.animeQueries.getAnimeById(id).executeAsOneOrNull()?.let {
        LocalEdition(it.source_id, it.remote_url)
    }

    override fun item(id: Long) = db.episodeQueries.getEpisodeById(id).executeAsOneOrNull()?.let {
        LocalItem(it.anime_id, it.remote_url)
    }

    override fun project(field: Field, id: Long, value: Value) {
        when (field) {
            Field.FAVORITE -> q.projectLocalFavorite(
                (value as Value.BooleanValue).value,
                System.currentTimeMillis(),
                id,
            )
            Field.COMPLETION -> q.projectCompletion((value as Value.BooleanValue).value, id)
            Field.BOOKMARK -> q.projectBookmark((value as Value.BooleanValue).value, id)
            Field.FILLER -> q.projectFiller((value as Value.BooleanValue).value, id)
            Field.POSITION -> {
                val position = (value as Value.PositionValue).position as Position.Milliseconds
                q.projectPosition(position.positionMs, id)
                position.durationMs?.takeIf { it > 0L }?.let { q.setContentDuration(it, id) }
            }
            else -> Unit
        }
    }

    override fun contentMetadata(itemId: Long, metadata: LocalContentMetadata) {
        require(metadata.elapsedMs >= 0 && (metadata.durationMs?.let { it >= 0 } != false))
        metadata.durationMs?.let { q.setContentDuration(it, itemId) }
    }

    override fun historyOwnershipConflicts(edition: Long?, item: Long?, collectionId: String, dataEpoch: String) =
        q.historyOwnershipConflicts(edition, item, collectionId, dataEpoch).executeAsList()

    override fun clearProjectedHistory(
        edition: Long?,
        item: Long?,
        preservedItems: List<Long>,
        collectionId: String,
        dataEpoch: String,
    ) = q.clearProjectedHistory(edition, item, preservedItems, collectionId, dataEpoch)

    override fun clearProjectedHistoryBatch(itemIds: Collection<Long>, collectionId: String, dataEpoch: String) =
        q.clearProjectedHistoryBatch(itemIds, collectionId, dataEpoch)

    override fun historyCandidateItems(collectionId: String, dataEpoch: String, editionId: Long?, itemId: Long?) =
        q.historyCandidateItems(
            editionId = editionId,
            itemId = itemId,
            collectionId = collectionId,
            dataEpoch = dataEpoch,
        ).executeAsList()

    override fun upsertProjectedHistory(itemId: Long, timestampMs: Long) =
        q.upsertProjectedHistory(itemId, Date(timestampMs))

    override fun hasUnconfirmedPublication(collectionId: String, dataEpoch: String, deviceId: String, sequence: Long) =
        db.syncDeliveryQueries.hasUnconfirmedPublication(collectionId, dataEpoch, deviceId, sequence).executeAsOne()

    override fun publicationCounts(collectionId: String, dataEpoch: String, deviceId: String) =
        db.syncProgressQueries.publicationCounts(collectionId, dataEpoch, deviceId) { pending, confirmed ->
            pending to confirmed
        }.executeAsOne()

    override fun publicationTitleSequences(collectionId: String, dataEpoch: String, deviceId: String) =
        db.syncProgressQueries.publicationTitleSequences(collectionId, dataEpoch, deviceId) { edition, sequence ->
            requireNotNull(edition) to requireNotNull(sequence)
        }.executeAsList()

    override fun publicationNonPrimaryEvents(
        collectionId: String,
        dataEpoch: String,
        deviceId: String,
        after: Long,
        size: Long,
    ) = db.syncProgressQueries.publicationNonPrimaryEvents(
        collectionId,
        dataEpoch,
        deviceId,
        after,
        size,
    ) { sequence, bytes -> PublicationTitleEvent(sequence, bytes) }.executeAsList()

    override fun publicationConfirmedThrough(
        collectionId: String,
        dataEpoch: String,
        deviceId: String,
    ) = requireNotNull(
        db.syncProgressQueries.publicationConfirmedThrough(collectionId, dataEpoch, deviceId).executeAsOne(),
    )

    override fun continuityTopologyPayloads(collectionId: String, dataEpoch: String) =
        db.syncMigrationQueries.continuityTopologyPayloads(collectionId, dataEpoch).executeAsList()

    override fun continuityUnindexedTopologyPayloads(collectionId: String, dataEpoch: String) =
        db.syncMigrationQueries.continuityUnindexedTopologyPayloads(collectionId, dataEpoch).executeAsList()
}

private class AnimeIncorporationTables(private val db: AnimeDatabase) : CausalIncorporationTables {
    private val q get() = db.syncIncorporationQueries

    override fun foreignContentOwners(collectionId: String, dataEpoch: String) =
        q.foreignContentOwners(collectionId, dataEpoch).executeAsList()

    override fun foreignCategoryOwners(collectionId: String, dataEpoch: String) =
        q.foreignCategoryOwners(collectionId, dataEpoch).executeAsList().map { it.local_id }

    override fun latestJobStatus(collectionId: String, dataEpoch: String, deviceId: String) =
        q.latestJobStatus(collectionId, dataEpoch, deviceId).executeAsOneOrNull()

    override fun hasRunningBackupImportJob(collectionId: String, dataEpoch: String, deviceId: String) =
        db.syncBackupImportQueries.hasRunningJob(collectionId, dataEpoch, deviceId).executeAsOne()

    override fun findTitle(sourceId: Long, url: String) = q.findTitle(sourceId, url).executeAsOneOrNull()

    override fun receipts(collectionId: String, dataEpoch: String) =
        q.receipts(collectionId, dataEpoch).executeAsList().map { it.stable_id }.toSet()

    override fun suppressNativeHistory(itemIds: Collection<Long>, collectionId: String, dataEpoch: String) =
        q.suppressNativeHistory(itemIds, collectionId, dataEpoch)

    override fun revision() = q.revision().executeAsOne()

    override fun invalidationRevision(collectionId: String, dataEpoch: String) =
        q.invalidationRevision(collectionId, dataEpoch, ::CausalInvalidationRevision).executeAsOne()

    override fun planRevision(collectionId: String, dataEpoch: String, deviceId: String, jobId: String) =
        q.planRevision(collectionId, dataEpoch, deviceId, jobId).executeAsOneOrNull()

    override fun jobRow(collectionId: String, dataEpoch: String, deviceId: String, jobId: String) =
        q.jobRow(collectionId, dataEpoch, deviceId, jobId) { rowId, expected, completed, total, status, planSize ->
            CausalJobMetaRow(deviceId, rowId, expected, completed, total, status, planSize)
        }.executeAsOneOrNull()

    override fun jobRows(collectionId: String, dataEpoch: String, deviceId: String) =
        q.jobRows(collectionId, dataEpoch, deviceId) { id, expected, completed, total, status, planSize ->
            CausalJobMetaRow(deviceId, id, expected, completed, total, status, planSize)
        }.executeAsList()

    override fun allJobRows(collectionId: String, dataEpoch: String) =
        q.allJobRows(collectionId, dataEpoch) { deviceId, jobId, planSize ->
            CausalJobMetaRow(deviceId, jobId, "", 0L, 0L, "", planSize)
        }.executeAsList()

    override fun planChunk(
        start: String,
        size: String,
        collectionId: String,
        dataEpoch: String,
        deviceId: String,
        jobId: String,
    ) = q.planChunk(start, size, collectionId, dataEpoch, deviceId, jobId).executeAsOne()

    override fun saveJob(
        collectionId: String,
        dataEpoch: String,
        deviceId: String,
        jobId: String,
        plan: String,
        expected: String,
        completed: Long,
        total: Long,
        status: String,
    ) = q.saveJob(collectionId, dataEpoch, deviceId, jobId, plan, expected, completed, total, status)

    override fun updateJobProgress(
        expected: String,
        completed: Long,
        total: Long,
        status: String,
        collectionId: String,
        dataEpoch: String,
        deviceId: String,
        jobId: String,
    ) = q.updateJobProgress(expected, completed, total, status, collectionId, dataEpoch, deviceId, jobId)

    override fun rewritePlan(plan: String, collectionId: String, dataEpoch: String, deviceId: String, jobId: String) =
        q.rewritePlan(plan, collectionId, dataEpoch, deviceId, jobId)

    override fun generation(kind: String, localId: Long) = q.generation(kind, localId).executeAsOneOrNull()

    override fun generations(kind: String, localIds: Collection<Long>): Map<Long, Long> = if (localIds.isEmpty()) {
        emptyMap()
    } else {
        q.generations(kind, localIds).executeAsList().associate { it.local_id to it.generation }
    }

    override fun titles() =
        q.titles { id, sourceId, remoteUrl, remoteTitle, favorite, parentId, seasonNumber, seasonOrder ->
            CausalIncorporationTitleRow(
                id,
                sourceId,
                remoteUrl,
                remoteTitle,
                favorite,
                parentId,
                seasonNumber,
                seasonOrder,
            )
        }.executeAsList()

    override fun titlesByIds(localIds: Collection<Long>) = if (localIds.isEmpty()) {
        emptyList()
    } else {
        q.titlesByIds(localIds) { id, sourceId, remoteUrl, remoteTitle, favorite, parentId, seasonNumber, seasonOrder ->
            CausalIncorporationTitleRow(
                id,
                sourceId,
                remoteUrl,
                remoteTitle,
                favorite,
                parentId,
                seasonNumber,
                seasonOrder,
            )
        }.executeAsList()
    }

    override fun projectionTitle(id: Long) = q.projectionTitle(id) {
            rowId,
            sourceId,
            remoteUrl,
            remoteTitle,
            favorite,
            parentId,
            seasonNumber,
            seasonOrder,
        ->
        CausalIncorporationTitleRow(
            rowId,
            sourceId,
            remoteUrl,
            remoteTitle,
            favorite,
            parentId,
            seasonNumber,
            seasonOrder,
        )
    }.executeAsOneOrNull()

    override fun items(localId: Long) =
        q.items(localId) { id, _, remoteUrl, remoteName, seen, bookmark, lastSecondSeen, fillermark, lastSeen ->
            CausalIncorporationItemRow(
                id,
                localId,
                remoteUrl,
                remoteName,
                seen,
                bookmark,
                lastSecondSeen,
                fillermark,
                lastSeen?.time,
            )
        }.executeAsList()

    override fun allItems(localIds: Collection<Long>) =
        q.allIncorporationItems(localIds) {
                id,
                animeId,
                remoteUrl,
                remoteName,
                seen,
                bookmark,
                lastSecondSeen,
                fillermark,
                lastSeen,
            ->
            CausalIncorporationItemRow(
                id,
                animeId,
                remoteUrl,
                remoteName,
                seen,
                bookmark,
                lastSecondSeen,
                fillermark,
                lastSeen?.time,
            )
        }.executeAsList()

    override fun memberships(localId: Long) = q.memberships(localId).executeAsList()

    override fun allMemberships(localIds: Collection<Long>) =
        q.allIncorporationMemberships(localIds) { animeId, categoryId -> animeId to categoryId }.executeAsList()

    override fun sourceName(sourceId: Long) = db.sourceQueries.findOne(sourceId).executeAsOneOrNull()?.name

    override fun sourcesByIds(sourceIds: Collection<Long>) =
        q.sourcesByIds(sourceIds).executeAsList().associate { it.id to it.name }

    override fun upsertSourceIfMissing(sourceId: Long, sourceName: String) {
        if (db.sourceQueries.findOne(sourceId).executeAsOneOrNull() == null) {
            db.sourceQueries.upsert(sourceId, "", sourceName)
        }
    }

    override fun categories() = q.categories(::IncorporationLocalCategory).executeAsList()

    override fun receipt(collectionId: String, dataEpoch: String, stableId: String, localId: Long) =
        q.receipt(collectionId, dataEpoch, stableId, localId).executeAsOneOrNull()

    override fun saveReceipt(
        collectionId: String,
        dataEpoch: String,
        stableId: String,
        localId: Long,
        generation: Long,
    ) = q.saveReceipt(collectionId, dataEpoch, stableId, localId, generation)

    override fun createTitle(sourceId: Long, url: String, name: String) = q.createTitle(sourceId, url, name)

    override fun backfillBlankTitle(name: String, localId: Long) = q.backfillBlankTitle(name, localId)

    override fun isUntouchedBrowseStub(localId: Long) = q.isUntouchedBrowseStub(localId).executeAsOne()

    override fun isTitleInitialized(localId: Long) = q.isTitleInitialized(localId).executeAsOne()

    override fun alignTitleUrl(url: String, localId: Long) = q.alignTitleUrl(url, localId)

    override fun findItem(parentId: Long, url: String) = q.findItem(parentId, url).executeAsOneOrNull()

    override fun createItem(parentId: Long, url: String, name: String, parentTitle: String) =
        q.createItem(parentId, url, name, EpisodeRecognition.parseEpisodeNumber(parentTitle, name))

    override fun alignItemUrl(url: String, localId: Long) = q.alignItemUrl(url, localId)
}

private class AnimeBackupImportTables(private val db: AnimeDatabase) : CausalBackupImportTables {
    private val q get() = db.syncBackupImportQueries

    override fun jobs(collectionId: String, dataEpoch: String, deviceId: String) =
        q.jobs(collectionId, dataEpoch, deviceId) { id, expected, completed, total, status, planSize ->
            CausalJobMetaRow(deviceId, id, expected, completed, total, status, planSize)
        }.executeAsList()

    override fun allJobs(collectionId: String, dataEpoch: String) =
        q.allJobs(collectionId, dataEpoch) { deviceId, jobId, planSize ->
            CausalJobMetaRow(deviceId, jobId, "", 0L, 0L, "", planSize)
        }.executeAsList()

    override fun planChunk(
        start: String,
        size: String,
        collectionId: String,
        dataEpoch: String,
        deviceId: String,
        jobId: String,
    ) = q.planChunk(start, size, collectionId, dataEpoch, deviceId, jobId).executeAsOne()

    override fun saveJob(
        collectionId: String,
        dataEpoch: String,
        deviceId: String,
        jobId: String,
        plan: String,
        expected: String,
        completed: Long,
        total: Long,
        status: String,
    ) = q.saveJob(collectionId, dataEpoch, deviceId, jobId, plan, expected, completed, total, status)

    override fun rewritePlan(plan: String, collectionId: String, dataEpoch: String, deviceId: String, jobId: String) =
        q.rewritePlan(plan, collectionId, dataEpoch, deviceId, jobId)

    override fun manifest(collectionId: String, dataEpoch: String, sourceId: String) =
        q.manifest(collectionId, dataEpoch, sourceId).executeAsList()

    override fun accept(collectionId: String, dataEpoch: String, sourceId: String, entityId: String) =
        q.accept(collectionId, dataEpoch, sourceId, entityId)

    override fun observations(collectionId: String, dataEpoch: String) =
        q.observations(collectionId, dataEpoch).executeAsList()

    override fun observe(collectionId: String, dataEpoch: String, observationId: String) =
        q.observe(collectionId, dataEpoch, observationId)

    override fun projections(collectionId: String, dataEpoch: String) =
        q.projections(collectionId, dataEpoch).executeAsList().associate { it.field_id to it.fingerprint }

    override fun projected(collectionId: String, dataEpoch: String, fieldId: String, fingerprint: String) =
        q.projected(collectionId, dataEpoch, fieldId, fingerprint)
}

private class AnimeOrganizationTables(private val db: AnimeDatabase) : CausalOrganizationTables {
    private val q get() = db.syncOrganizationQueries

    override fun getCategoryBindings(collectionId: String, dataEpoch: String) =
        q.getCategoryBindings(collectionId, dataEpoch).executeAsList().associate { it.stable_id to it.local_id }

    override fun getCategoryRow(localId: Long) = q.getCategoryRow(localId) { id, name, sort, _, _ ->
        IncorporationLocalCategory(id, name, sort)
    }.executeAsOneOrNull()

    override fun getCategoryOwners(localId: Long) =
        q.getCategoryOwners(localId) { col, ep, _, _ -> col to ep }.executeAsList()

    override fun bindCategory(collectionId: String, dataEpoch: String, stableId: String, localId: Long) =
        q.bindCategory(collectionId, dataEpoch, stableId, localId)

    override fun toggleCategoryHidden(localId: Long) = q.toggleCategoryHidden(localId)

    override fun associationCategory(localId: Long): AssociationCategory? = db.categoryDeletionSnapshot(localId)

    override fun getCategoryArchive(collectionId: String, dataEpoch: String, stableId: String) =
        q.getCategoryArchive(collectionId, dataEpoch, stableId).executeAsOneOrNull() != null

    override fun createCategory(name: String) = q.createCategory(name)

    override fun restoreCategory(collectionId: String, dataEpoch: String, stableId: String) =
        q.restoreCategory(collectionId, dataEpoch, stableId)

    override fun lastCategoryId() = q.lastCategoryId().executeAsOne()

    override fun restoreMembers(localId: Long, collectionId: String, dataEpoch: String, stableId: String) =
        q.restoreMembers(localId, collectionId, dataEpoch, stableId)

    override fun renameCategory(name: String, localId: Long) = q.renameCategory(name, localId)

    override fun orderCategory(order: Long, localId: Long) = q.orderCategory(order, localId)

    override fun archiveCategory(collectionId: String, dataEpoch: String, stableId: String, localId: Long) =
        q.archiveCategory(collectionId, dataEpoch, stableId, localId)

    override fun clearArchivedMembers(collectionId: String, dataEpoch: String, stableId: String) =
        q.clearArchivedMembers(collectionId, dataEpoch, stableId)

    override fun archiveMembers(collectionId: String, dataEpoch: String, stableId: String, localId: Long) =
        q.archiveMembers(collectionId, dataEpoch, stableId, localId)

    override fun removeCategory(localId: Long) = q.removeCategory(localId)

    override fun categoryMembers(localId: Long) = q.categoryMembers(localId).executeAsList()

    override fun addCategoryMember(editionId: Long, categoryId: Long) = q.addCategoryMember(editionId, categoryId)

    override fun removeCategoryMember(editionId: Long, categoryId: Long) = q.removeCategoryMember(editionId, categoryId)

    override fun categoriesByTitleId(editionLocalId: Long) =
        db.categoryQueries.getCategoriesByAnimeId(editionLocalId).executeAsList().map { it.id }
}

private class AnimeReviewProjectionTables(private val db: AnimeDatabase) : CausalReviewProjectionTables {
    private val q get() = db.syncReviewProjectionQueries

    override fun migration(collectionId: String, dataEpoch: String, version: Long) =
        q.migration(collectionId, dataEpoch, version).executeAsOneOrNull()?.let {
            it.through_row_id to (it.complete != 0L)
        }

    override fun unindexedEvents(collectionId: String, dataEpoch: String, after: Long, batch: Long) =
        q.unindexedEvents(collectionId, dataEpoch, after, batch, ::ReviewProjectionMigrationEvent).executeAsList()

    override fun saveMigration(collectionId: String, dataEpoch: String, through: Long, version: Long, complete: Long) =
        q.saveMigration(collectionId, dataEpoch, through, version, complete)

    override fun putEvent(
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
    ) = q.putEvent(
        collectionId,
        dataEpoch,
        id,
        editionId,
        itemId,
        relatedEditionId,
        kind,
        status,
        importSourceId,
        decisionId,
        activityId,
        categoryId,
    )

    override fun hasPeerMembershipForCategory(
        collectionId: String,
        dataEpoch: String,
        editionId: String,
        operationId: String,
        categoryId: String,
    ) = q.hasPeerMembershipForCategory(collectionId, dataEpoch, editionId, operationId, categoryId).executeAsOne()

    override fun setEventStatus(status: String, collectionId: String, dataEpoch: String, id: String) =
        q.setEventStatus(status, collectionId, dataEpoch, id)

    override fun invalidateProjection(collectionId: String, dataEpoch: String, editionId: String) =
        q.invalidateProjection(collectionId, dataEpoch, editionId)

    override fun invalidateAllProjections(collectionId: String, dataEpoch: String) =
        q.invalidateAllProjections(collectionId, dataEpoch)

    override fun requiresGlobalReplay(collectionId: String, dataEpoch: String) =
        q.requiresGlobalReplay(collectionId, dataEpoch).executeAsOne()

    override fun requiresEditionReplay(collectionId: String, dataEpoch: String, editionId: String) =
        q.requiresEditionReplay(collectionId, dataEpoch, editionId).executeAsOne()

    override fun hasPending(collectionId: String, dataEpoch: String) =
        q.hasPending(collectionId, dataEpoch).executeAsOne()

    override fun hasUnpreparedLocalRedactions(collectionId: String, dataEpoch: String, deviceId: String) =
        q.hasUnpreparedLocalRedactions(collectionId, dataEpoch, deviceId).executeAsOne()

    override fun hasLocalPrivacyCandidates(collectionId: String, dataEpoch: String, deviceId: String) =
        q.hasLocalPrivacyCandidates(collectionId, dataEpoch, deviceId).executeAsOne()

    override fun hasForeignImportIdentities(
        collectionId: String,
        dataEpoch: String,
        source: String,
        decisions: List<String>,
        edition: String,
    ) = q.hasForeignImportIdentities(collectionId, dataEpoch, source, decisions, edition).executeAsOne()

    override fun hasActivityIdentities(collectionId: String, dataEpoch: String, activities: List<String>) =
        q.hasActivityIdentities(collectionId, dataEpoch, activities).executeAsOne()

    override fun hasForeignActivityIdentities(
        collectionId: String,
        dataEpoch: String,
        activities: List<String>,
        edition: String,
    ) = q.hasForeignActivityIdentities(collectionId, dataEpoch, activities, edition).executeAsOne()

    override fun editionEvents(collectionId: String, dataEpoch: String, editionId: String) =
        q.editionEvents(collectionId, dataEpoch, editionId).executeAsList()

    override fun projection(collectionId: String, dataEpoch: String, editionId: String, maxBytes: Long) =
        q.projection(collectionId, dataEpoch, editionId, maxBytes).executeAsOneOrNull()

    override fun putProjection(collectionId: String, dataEpoch: String, editionId: String, projection: String) =
        q.putProjection(collectionId, dataEpoch, editionId, projection)

    override fun replayEditions(collectionId: String, dataEpoch: String, editions: List<String>) =
        q.replayEditions(collectionId, dataEpoch, editions).executeAsList().map { it.edition_id }
}

private class AnimeSecondaryTables(private val db: AnimeDatabase) : CausalSecondaryTables {
    private val q get() = db.syncSecondaryQueries

    override fun parent(editionLocalId: Long) =
        db.animeQueries.getAnimeById(editionLocalId).executeAsOneOrNull()?.let {
            CausalParentRow(it.id, it.source_id, it.remote_url)
        }

    override fun bindingParents(ids: List<Long>) = q.bindingParents(ids, ::CausalParentRow).executeAsList()

    override fun bindingItems(ids: List<Long>) =
        q.bindingItems(ids) { id, parentId, remoteUrl -> CausalItemRow(id, parentId, remoteUrl, "") }.executeAsList()

    override fun childrenForParent(parentId: Long) =
        db.episodeQueries.getEpisodesByAnimeId(parentId).executeAsList().map {
            CausalItemRow(it.id, it.anime_id, it.remote_url, it.remote_name)
        }

    override fun rowGenerations(kind: String, ids: List<Long>) =
        q.rowGenerations(kind, ids).executeAsList().map { CausalRowGeneration(it.local_id, it.generation) }

    override fun rowBindings(kind: String, ids: List<Long>) =
        q.rowBindings(kind, ids, ::CausalSyncBindingRow).executeAsList()

    override fun catalogScopeWriter(collectionId: String, dataEpoch: String) =
        q.catalogScopeWriter(collectionId, dataEpoch).executeAsOneOrNull()

    override fun sparseKnownItems(collectionId: String, dataEpoch: String, itemIds: List<String>) =
        q.sparseKnownItems(collectionId, dataEpoch, itemIds).executeAsList().map { it.item_id }

    override fun catalogProjectionParents(
        collectionId: String,
        dataEpoch: String,
        projectionVersion: Long,
        allParents: Long,
        parentIds: List<Long>,
    ) = q.catalogProjectionParents(
        collectionId = collectionId,
        dataEpoch = dataEpoch,
        allParents = allParents,
        parentIds = parentIds,
        projectionVersion = projectionVersion,
    ).executeAsList().map { it as Long? }

    override fun unboundCatalogChildren(parentId: Long) = q.unboundCatalogChildren(parentId).executeAsList()
}

fun AnimeDatabase.reattachSparseCatalogItem(itemLocalId: Long) = reattachSparseCatalogItems(listOf(itemLocalId))

fun AnimeDatabase.reattachSparseCatalogItems(itemLocalIds: List<Long>) =
    reattachSparseCatalogItemsShared(AnimeDatabaseSession(this), itemLocalIds)

fun AnimeDatabase.detachedCausalCatalogContent(parentIds: List<Long>): List<DetachedCatalogContent> =
    detachedCausalCatalogContentShared(AnimeDatabaseSession(this), parentIds)
