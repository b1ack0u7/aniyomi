package aniyomi.data.sync.causal

import aniyomi.domain.sync.causal.SyncRetainedVolume
import aniyomi.domain.sync.causal.SyncScope
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

internal interface DeliveryTables {
    fun getOwner(): DeliveryOwner?
    fun claimOwner(accountId: String, collectionId: String)
    fun getEpochs(): List<String>
    fun getCursor(epoch: String, deviceId: String): DeliveryCursor?
    fun insertCursor(epoch: String, deviceId: String, id: String, hash: String, baseline: Long)
    fun replaceCursor(id: String, hash: String, baseline: Long, epoch: String, deviceId: String)
    fun advanceCursor(revision: Long, epoch: String, deviceId: String)
    fun getInbox(epoch: String, deviceId: String, revision: Long): DeliveryInboxEntry?
    fun insertInbox(epoch: String, deviceId: String, revision: Long, record: DeliveryInboxEntry)
    fun discardInbox(epoch: String, deviceId: String)
    fun insertSnapshotWitness(epoch: String, deviceId: String, snapshot: String, record: DeliveryInboxEntry)
    fun discardSnapshotWitnesses(epoch: String, deviceId: String)
    fun getReceipt(epoch: String, deviceId: String, id: String): Pair<String, ByteArray>?
    fun insertReceipt(epoch: String, deviceId: String, id: String, hash: String, receipt: ByteArray)
    fun insertProvenance(
        epoch: String,
        deviceId: String,
        snapshot: String,
        sourceEpoch: String,
        revision: Long,
        operationId: String,
        originalHash: String,
        writer: String,
        sequence: Long,
        control: Long,
        outcome: String?,
    )
    fun getPriorOutbox(epoch: String, deviceId: String, collectionId: String): List<PriorOutboxEntry>
    fun getArchiveSize(epoch: String, deviceId: String, proof: String): Long
    fun archiveDraft(
        epoch: String,
        deviceId: String,
        row: PriorOutboxEntry,
        cursor: DeliveryCursor,
        proof: String,
    )
    fun getEpochReentry(epoch: String, deviceId: String): EpochReentryWitness?
    fun stageEpochReentry(epoch: String, deviceId: String, witness: EpochReentryWitness)
    fun approveEpochReentry(epoch: String, deviceId: String, token: String)
    fun getAttachedVolume(): AttachedDeliveryVolume?
    fun attachRetainedVolume(epoch: String, deviceId: String, encodedAnchor: ByteArray)
    fun getReceipts(epoch: String, deviceId: String, ids: Collection<String>): Map<String, Pair<String, ByteArray>>
    fun isInOutbox(collectionId: String, epoch: String, operationId: String): Boolean
    fun nextUnconfirmedLocalSequence(collectionId: String, epoch: String, deviceId: String, afterSequence: Long): Long?
    fun maxLocalEventSequence(collectionId: String, epoch: String, deviceId: String): Long
    fun countPrunableReceipts(epoch: String, deviceId: String, collectionId: String, throughSequence: Long): Long
    fun pruneReceipts(epoch: String, deviceId: String, collectionId: String, throughSequence: Long)
    fun updateReceiptWatermark(confirmedContiguousSequence: Long, prunedDelta: Long, epoch: String, deviceId: String)
    fun firstProtectedInboxRevision(
        epoch: String,
        deviceId: String,
        afterRevision: Long,
        throughRevision: Long,
    ): Long?
    fun pruneInboxThrough(epoch: String, deviceId: String, throughRevision: Long)
    fun advanceInboxPrunedThrough(inboxPrunedThrough: Long, epoch: String, deviceId: String)
}

internal fun DeliveryTables.journal(
    scope: SyncScope,
    ownsProjection: () -> Boolean,
): DeliveryJournal = DeliveryJournal(
    owner = ::getOwner,
    claimOwner = ::claimOwner,
    epochs = { getEpochs().toSet() },
    cursor = { getCursor(scope.dataEpoch, scope.deviceId) },
    insertCursor = { id, hash, baseline -> insertCursor(scope.dataEpoch, scope.deviceId, id, hash, baseline) },
    replaceCursor = { id, hash, baseline -> replaceCursor(id, hash, baseline, scope.dataEpoch, scope.deviceId) },
    advance = { revision -> advanceCursor(revision, scope.dataEpoch, scope.deviceId) },
    inbox = { revision -> getInbox(scope.dataEpoch, scope.deviceId, revision) },
    insertInbox = { revision, record -> insertInbox(scope.dataEpoch, scope.deviceId, revision, record) },
    discardInbox = { discardInbox(scope.dataEpoch, scope.deviceId) },
    insertSnapshotWitness = { snapshot, record ->
        insertSnapshotWitness(scope.dataEpoch, scope.deviceId, snapshot, record)
    },
    discardSnapshotWitnesses = { discardSnapshotWitnesses(scope.dataEpoch, scope.deviceId) },
    receipt = { id -> getReceipt(scope.dataEpoch, scope.deviceId, id) },
    insertReceipt = { id, hash, receipt -> insertReceipt(scope.dataEpoch, scope.deviceId, id, hash, receipt) },
    insertProvenance = { snapshot, record ->
        val operation = record.stored.operation
        insertProvenance(
            scope.dataEpoch,
            scope.deviceId,
            snapshot,
            operation.dataEpoch,
            record.revision,
            operation.operationId,
            record.originalHash,
            operation.deviceId,
            operation.sequence,
            if (record.control) 1L else 0L,
            record.outcome?.name,
        )
    },
    priorOutbox = { getPriorOutbox(scope.dataEpoch, scope.deviceId, scope.collectionId) },
    ownsProjection = ownsProjection,
    archiveSize = { proof -> getArchiveSize(scope.dataEpoch, scope.deviceId, proof) },
    archiveDraft = { row, cursor, proof -> archiveDraft(scope.dataEpoch, scope.deviceId, row, cursor, proof) },
    epochReentry = { getEpochReentry(scope.dataEpoch, scope.deviceId) },
    stageEpochReentry = { witness -> stageEpochReentry(scope.dataEpoch, scope.deviceId, witness) },
    approveEpochReentry = { token -> approveEpochReentry(scope.dataEpoch, scope.deviceId, token) },
    attachedVolume = ::getAttachedVolume,
    attachVolume = { anchor ->
        attachRetainedVolume(scope.dataEpoch, scope.deviceId, Json.encodeToString(anchor).encodeToByteArray())
    },
    receipts = { ids -> getReceipts(scope.dataEpoch, scope.deviceId, ids) },
    isInOutbox = { id -> isInOutbox(scope.collectionId, scope.dataEpoch, id) },
    nextUnconfirmedLocalSequence = { after ->
        nextUnconfirmedLocalSequence(scope.collectionId, scope.dataEpoch, scope.deviceId, after)
    },
    maxLocalEventSequence = { maxLocalEventSequence(scope.collectionId, scope.dataEpoch, scope.deviceId) },
    countPrunableReceipts = { through ->
        countPrunableReceipts(scope.dataEpoch, scope.deviceId, scope.collectionId, through)
    },
    pruneReceipts = { through -> pruneReceipts(scope.dataEpoch, scope.deviceId, scope.collectionId, through) },
    updateReceiptWatermark = { confirmed, delta ->
        updateReceiptWatermark(confirmed, delta, scope.dataEpoch, scope.deviceId)
    },
    firstProtectedInboxRevision = { after, through ->
        firstProtectedInboxRevision(scope.dataEpoch, scope.deviceId, after, through)
    },
    pruneInboxThrough = { through -> pruneInboxThrough(scope.dataEpoch, scope.deviceId, through) },
    advanceInboxPrunedThrough = { through -> advanceInboxPrunedThrough(through, scope.dataEpoch, scope.deviceId) },
)

internal fun data.SyncDeliveryQueries.journal(
    scope: SyncScope,
    ownsProjection: () -> Boolean,
): DeliveryJournal = MangaDeliveryTables(this).journal(scope, ownsProjection)

internal fun dataanime.SyncDeliveryQueries.journal(
    scope: SyncScope,
    ownsProjection: () -> Boolean,
): DeliveryJournal = AnimeDeliveryTables(this).journal(scope, ownsProjection)

internal class MangaDeliveryTables(private val q: data.SyncDeliveryQueries) : DeliveryTables {
    override fun getOwner() = q.getOwner(::DeliveryOwner).executeAsOneOrNull()
    override fun claimOwner(accountId: String, collectionId: String) = q.claimOwner(accountId, collectionId)
    override fun getEpochs() = q.getEpochs().executeAsList()
    override fun getCursor(epoch: String, deviceId: String) =
        q.getCursor(epoch, deviceId, ::DeliveryCursor).executeAsOneOrNull()
    override fun insertCursor(epoch: String, deviceId: String, id: String, hash: String, baseline: Long) =
        q.insertCursor(epoch, deviceId, id, hash, baseline)
    override fun replaceCursor(id: String, hash: String, baseline: Long, epoch: String, deviceId: String) =
        q.replaceCursor(id, hash, baseline, epoch, deviceId)
    override fun advanceCursor(revision: Long, epoch: String, deviceId: String) =
        q.advanceCursor(revision, epoch, deviceId)
    override fun getInbox(epoch: String, deviceId: String, revision: Long) =
        q.getInbox(epoch, deviceId, revision, ::DeliveryInboxEntry).executeAsOneOrNull()
    override fun insertInbox(epoch: String, deviceId: String, revision: Long, record: DeliveryInboxEntry) =
        q.insertInbox(epoch, deviceId, revision, record.id, record.hash, record.writer, record.sequence)
    override fun discardInbox(epoch: String, deviceId: String) = q.discardInbox(epoch, deviceId)
    override fun insertSnapshotWitness(epoch: String, deviceId: String, snapshot: String, record: DeliveryInboxEntry) =
        q.insertSnapshotWitness(epoch, deviceId, snapshot, record.id, record.hash, record.writer, record.sequence)
    override fun discardSnapshotWitnesses(epoch: String, deviceId: String) =
        q.discardSnapshotWitnesses(epoch, deviceId)
    override fun getReceipt(epoch: String, deviceId: String, id: String) =
        q.getReceipt(epoch, deviceId, id, ::Pair).executeAsOneOrNull()
    override fun insertReceipt(epoch: String, deviceId: String, id: String, hash: String, receipt: ByteArray) =
        q.insertReceipt(epoch, deviceId, id, hash, receipt)
    override fun insertProvenance(
        epoch: String,
        deviceId: String,
        snapshot: String,
        sourceEpoch: String,
        revision: Long,
        operationId: String,
        originalHash: String,
        writer: String,
        sequence: Long,
        control: Long,
        outcome: String?,
    ) = q.insertProvenance(
        epoch, deviceId, snapshot, sourceEpoch, revision, operationId, originalHash, writer, sequence, control, outcome,
    )
    override fun getPriorOutbox(epoch: String, deviceId: String, collectionId: String) =
        q.getPriorOutbox(epoch, deviceId, collectionId) { e, w, id, seq, hash, bytes, sup, conf, arch ->
            PriorOutboxEntry(e, w, id, seq, hash, bytes, sup == 1L, conf == 1L, arch == 1L)
        }.executeAsList()
    override fun getArchiveSize(epoch: String, deviceId: String, proof: String) =
        q.getArchiveSize(epoch, deviceId, proof).executeAsOne()
    override fun archiveDraft(
        epoch: String,
        deviceId: String,
        row: PriorOutboxEntry,
        cursor: DeliveryCursor,
        proof: String,
    ) = q.archiveDraft(
        epoch,
        deviceId,
        row.epoch,
        row.writer,
        row.id,
        row.hash,
        row.sequence,
        cursor.snapshotId,
        cursor.manifestHash,
        cursor.applied,
        proof,
    )
    override fun getEpochReentry(epoch: String, deviceId: String) =
        q.getEpochReentry(epoch, deviceId, ::EpochReentryWitness).executeAsOneOrNull()
    override fun stageEpochReentry(epoch: String, deviceId: String, witness: EpochReentryWitness) =
        q.stageEpochReentry(
            epoch,
            deviceId,
            witness.snapshotId,
            witness.manifestHash,
            witness.token,
            witness.sourceEpochCount,
            witness.baseline,
            witness.through,
        )
    override fun approveEpochReentry(epoch: String, deviceId: String, token: String) =
        q.approveEpochReentry(epoch, deviceId, token)
    override fun getAttachedVolume() = q.getAttachedVolume { epoch, writer, anchor ->
        AttachedDeliveryVolume(epoch, writer, Json.decodeFromString<SyncRetainedVolume>(anchor.decodeToString()))
    }.executeAsOneOrNull()
    override fun attachRetainedVolume(epoch: String, deviceId: String, encodedAnchor: ByteArray) =
        q.attachRetainedVolume(epoch, deviceId, encodedAnchor)
    override fun getReceipts(epoch: String, deviceId: String, ids: Collection<String>) =
        q.getReceipts(epoch, deviceId, ids).executeAsList().associate {
            it.operation_id to (it.operation_hash to it.authority_receipt)
        }
    override fun isInOutbox(collectionId: String, epoch: String, operationId: String) =
        q.isInOutbox(collectionId, epoch, operationId).executeAsOne()
    override fun nextUnconfirmedLocalSequence(
        collectionId: String,
        epoch: String,
        deviceId: String,
        afterSequence: Long,
    ) = q.nextUnconfirmedLocalSequence(collectionId, epoch, deviceId, afterSequence).executeAsOneOrNull()
    override fun maxLocalEventSequence(collectionId: String, epoch: String, deviceId: String) =
        q.maxLocalEventSequence(collectionId, epoch, deviceId).executeAsOneOrNull() ?: 0L
    override fun countPrunableReceipts(epoch: String, deviceId: String, collectionId: String, throughSequence: Long) =
        q.countPrunableReceipts(epoch, deviceId, collectionId, throughSequence).executeAsOne()
    override fun pruneReceipts(epoch: String, deviceId: String, collectionId: String, throughSequence: Long) =
        q.pruneReceipts(epoch, deviceId, collectionId, throughSequence)
    override fun updateReceiptWatermark(
        confirmedContiguousSequence: Long,
        prunedDelta: Long,
        epoch: String,
        deviceId: String,
    ) = q.updateReceiptWatermark(confirmedContiguousSequence, prunedDelta, epoch, deviceId)
    override fun firstProtectedInboxRevision(
        epoch: String,
        deviceId: String,
        afterRevision: Long,
        throughRevision: Long,
    ) = q.firstProtectedInboxRevision(epoch, deviceId, afterRevision, throughRevision).executeAsOneOrNull()
    override fun pruneInboxThrough(epoch: String, deviceId: String, throughRevision: Long) =
        q.pruneInboxThrough(epoch, deviceId, throughRevision)
    override fun advanceInboxPrunedThrough(inboxPrunedThrough: Long, epoch: String, deviceId: String) =
        q.advanceInboxPrunedThrough(inboxPrunedThrough, epoch, deviceId)
}

internal class AnimeDeliveryTables(private val q: dataanime.SyncDeliveryQueries) : DeliveryTables {
    override fun getOwner() = q.getOwner(::DeliveryOwner).executeAsOneOrNull()
    override fun claimOwner(accountId: String, collectionId: String) = q.claimOwner(accountId, collectionId)
    override fun getEpochs() = q.getEpochs().executeAsList()
    override fun getCursor(epoch: String, deviceId: String) =
        q.getCursor(epoch, deviceId, ::DeliveryCursor).executeAsOneOrNull()
    override fun insertCursor(epoch: String, deviceId: String, id: String, hash: String, baseline: Long) =
        q.insertCursor(epoch, deviceId, id, hash, baseline)
    override fun replaceCursor(id: String, hash: String, baseline: Long, epoch: String, deviceId: String) =
        q.replaceCursor(id, hash, baseline, epoch, deviceId)
    override fun advanceCursor(revision: Long, epoch: String, deviceId: String) =
        q.advanceCursor(revision, epoch, deviceId)
    override fun getInbox(epoch: String, deviceId: String, revision: Long) =
        q.getInbox(epoch, deviceId, revision, ::DeliveryInboxEntry).executeAsOneOrNull()
    override fun insertInbox(epoch: String, deviceId: String, revision: Long, record: DeliveryInboxEntry) =
        q.insertInbox(epoch, deviceId, revision, record.id, record.hash, record.writer, record.sequence)
    override fun discardInbox(epoch: String, deviceId: String) = q.discardInbox(epoch, deviceId)
    override fun insertSnapshotWitness(epoch: String, deviceId: String, snapshot: String, record: DeliveryInboxEntry) =
        q.insertSnapshotWitness(epoch, deviceId, snapshot, record.id, record.hash, record.writer, record.sequence)
    override fun discardSnapshotWitnesses(epoch: String, deviceId: String) =
        q.discardSnapshotWitnesses(epoch, deviceId)
    override fun getReceipt(epoch: String, deviceId: String, id: String) =
        q.getReceipt(epoch, deviceId, id, ::Pair).executeAsOneOrNull()
    override fun insertReceipt(epoch: String, deviceId: String, id: String, hash: String, receipt: ByteArray) =
        q.insertReceipt(epoch, deviceId, id, hash, receipt)
    override fun insertProvenance(
        epoch: String,
        deviceId: String,
        snapshot: String,
        sourceEpoch: String,
        revision: Long,
        operationId: String,
        originalHash: String,
        writer: String,
        sequence: Long,
        control: Long,
        outcome: String?,
    ) = q.insertProvenance(
        epoch, deviceId, snapshot, sourceEpoch, revision, operationId, originalHash, writer, sequence, control, outcome,
    )
    override fun getPriorOutbox(epoch: String, deviceId: String, collectionId: String) =
        q.getPriorOutbox(epoch, deviceId, collectionId) { e, w, id, seq, hash, bytes, sup, conf, arch ->
            PriorOutboxEntry(e, w, id, seq, hash, bytes, sup == 1L, conf == 1L, arch == 1L)
        }.executeAsList()
    override fun getArchiveSize(epoch: String, deviceId: String, proof: String) =
        q.getArchiveSize(epoch, deviceId, proof).executeAsOne()
    override fun archiveDraft(
        epoch: String,
        deviceId: String,
        row: PriorOutboxEntry,
        cursor: DeliveryCursor,
        proof: String,
    ) = q.archiveDraft(
        epoch,
        deviceId,
        row.epoch,
        row.writer,
        row.id,
        row.hash,
        row.sequence,
        cursor.snapshotId,
        cursor.manifestHash,
        cursor.applied,
        proof,
    )
    override fun getEpochReentry(epoch: String, deviceId: String) =
        q.getEpochReentry(epoch, deviceId, ::EpochReentryWitness).executeAsOneOrNull()
    override fun stageEpochReentry(epoch: String, deviceId: String, witness: EpochReentryWitness) =
        q.stageEpochReentry(
            epoch,
            deviceId,
            witness.snapshotId,
            witness.manifestHash,
            witness.token,
            witness.sourceEpochCount,
            witness.baseline,
            witness.through,
        )
    override fun approveEpochReentry(epoch: String, deviceId: String, token: String) =
        q.approveEpochReentry(epoch, deviceId, token)
    override fun getAttachedVolume() = q.getAttachedVolume { epoch, writer, anchor ->
        AttachedDeliveryVolume(epoch, writer, Json.decodeFromString<SyncRetainedVolume>(anchor.decodeToString()))
    }.executeAsOneOrNull()
    override fun attachRetainedVolume(epoch: String, deviceId: String, encodedAnchor: ByteArray) =
        q.attachRetainedVolume(epoch, deviceId, encodedAnchor)
    override fun getReceipts(epoch: String, deviceId: String, ids: Collection<String>) =
        q.getReceipts(epoch, deviceId, ids).executeAsList().associate {
            it.operation_id to (it.operation_hash to it.authority_receipt)
        }
    override fun isInOutbox(collectionId: String, epoch: String, operationId: String) =
        q.isInOutbox(collectionId, epoch, operationId).executeAsOne()
    override fun nextUnconfirmedLocalSequence(
        collectionId: String,
        epoch: String,
        deviceId: String,
        afterSequence: Long,
    ) = q.nextUnconfirmedLocalSequence(collectionId, epoch, deviceId, afterSequence).executeAsOneOrNull()
    override fun maxLocalEventSequence(collectionId: String, epoch: String, deviceId: String) =
        q.maxLocalEventSequence(collectionId, epoch, deviceId).executeAsOneOrNull() ?: 0L
    override fun countPrunableReceipts(epoch: String, deviceId: String, collectionId: String, throughSequence: Long) =
        q.countPrunableReceipts(epoch, deviceId, collectionId, throughSequence).executeAsOne()
    override fun pruneReceipts(epoch: String, deviceId: String, collectionId: String, throughSequence: Long) =
        q.pruneReceipts(epoch, deviceId, collectionId, throughSequence)
    override fun updateReceiptWatermark(
        confirmedContiguousSequence: Long,
        prunedDelta: Long,
        epoch: String,
        deviceId: String,
    ) = q.updateReceiptWatermark(confirmedContiguousSequence, prunedDelta, epoch, deviceId)
    override fun firstProtectedInboxRevision(
        epoch: String,
        deviceId: String,
        afterRevision: Long,
        throughRevision: Long,
    ) = q.firstProtectedInboxRevision(epoch, deviceId, afterRevision, throughRevision).executeAsOneOrNull()
    override fun pruneInboxThrough(epoch: String, deviceId: String, throughRevision: Long) =
        q.pruneInboxThrough(epoch, deviceId, throughRevision)
    override fun advanceInboxPrunedThrough(inboxPrunedThrough: Long, epoch: String, deviceId: String) =
        q.advanceInboxPrunedThrough(inboxPrunedThrough, epoch, deviceId)
}
