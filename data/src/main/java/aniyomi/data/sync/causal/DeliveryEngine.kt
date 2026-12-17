package aniyomi.data.sync.causal

import aniyomi.domain.sync.causal.AliasEdition
import aniyomi.domain.sync.causal.AliasItem
import aniyomi.domain.sync.causal.ClearHistory
import aniyomi.domain.sync.causal.ImportDecision
import aniyomi.domain.sync.causal.Operation
import aniyomi.domain.sync.causal.Origin
import aniyomi.domain.sync.causal.PersistencePoint
import aniyomi.domain.sync.causal.RecordActivity
import aniyomi.domain.sync.causal.RedactedActivity
import aniyomi.domain.sync.causal.Stack
import aniyomi.domain.sync.causal.StoredOperation
import aniyomi.domain.sync.causal.SyncDeliveryCut
import aniyomi.domain.sync.causal.SyncDeliveryPrivacy
import aniyomi.domain.sync.causal.SyncDeliveryProvenance
import aniyomi.domain.sync.causal.SyncDeliveryRecord
import aniyomi.domain.sync.causal.SyncEpochReentryPreview
import aniyomi.domain.sync.causal.SyncPriorDeliveryArchive
import aniyomi.domain.sync.causal.SyncPriorDeliveryReview
import aniyomi.domain.sync.causal.SyncRetainedVolume
import aniyomi.domain.sync.causal.SyncScope
import aniyomi.domain.sync.causal.SyncWire
import aniyomi.domain.sync.causal.validateSuppression
import java.nio.ByteBuffer
import java.security.MessageDigest

internal data class DeliveryOwner(val accountId: String, val collectionId: String)

internal data class DeliveryCursor(
    val snapshotId: String,
    val manifestHash: String,
    val baseline: Long,
    val applied: Long,
    val confirmedContiguousSequence: Long = 0,
    val prunedReceiptCount: Long = 0,
    val inboxPrunedThrough: Long = 0,
)

internal data class DeliveryInboxEntry(val id: String, val hash: String, val writer: String, val sequence: Long)

internal data class PendingPublication(
    val id: String,
    val sequence: Long,
    val hash: String,
    val bytes: ByteArray,
    val status: String?,
)

internal data class AttachedDeliveryVolume(val epoch: String, val writer: String, val anchor: SyncRetainedVolume)

internal data class EpochReentryWitness(
    val snapshotId: String,
    val manifestHash: String,
    val token: String,
    val sourceEpochCount: Long,
    val baseline: Long,
    val through: Long,
    val approved: Long,
) {
    fun preview(compatible: Boolean, retainedDrafts: Int, protected: Boolean): SyncEpochReentryPreview {
        return SyncEpochReentryPreview(
            token,
            Math.toIntExact(sourceEpochCount),
            baseline,
            through,
            compatible,
            approved == 1L && compatible && !protected,
            retainedDrafts,
            protected,
        )
    }
}

internal data class PriorOutboxEntry(
    val epoch: String,
    val writer: String,
    val id: String,
    val sequence: Long,
    val hash: String,
    val bytes: ByteArray,
    val held: Boolean,
    val confirmed: Boolean,
    val archived: Boolean,
)

internal class DeliveryJournal(
    val owner: () -> DeliveryOwner?,
    val claimOwner: (String, String) -> Unit,
    val epochs: () -> Set<String>,
    val cursor: () -> DeliveryCursor?,
    val insertCursor: (String, String, Long) -> Unit,
    val replaceCursor: (String, String, Long) -> Unit,
    val advance: (Long) -> Unit,
    val inbox: (Long) -> DeliveryInboxEntry?,
    val insertInbox: (Long, DeliveryInboxEntry) -> Unit,
    val discardInbox: () -> Unit,
    val insertSnapshotWitness: (String, DeliveryInboxEntry) -> Unit,
    val discardSnapshotWitnesses: () -> Unit,
    val receipt: (String) -> Pair<String, ByteArray>?,
    val insertReceipt: (String, String, ByteArray) -> Unit,
    val insertProvenance: (String, SyncDeliveryProvenance) -> Unit,
    val priorOutbox: () -> List<PriorOutboxEntry>,
    val ownsProjection: () -> Boolean,
    val archiveSize: (String) -> Long,
    val archiveDraft: (PriorOutboxEntry, DeliveryCursor, String) -> Unit,
    val epochReentry: () -> EpochReentryWitness?,
    val stageEpochReentry: (EpochReentryWitness) -> Unit,
    val approveEpochReentry: (String) -> Unit,
    val attachedVolume: () -> AttachedDeliveryVolume?,
    val attachVolume: (SyncRetainedVolume) -> Unit,
    val receipts: (List<String>) -> Map<String, Pair<String, ByteArray>> = { ids ->
        ids.mapNotNull { id -> receipt(id)?.let { id to it } }.toMap()
    },
    val isInOutbox: (String) -> Boolean = { false },
    val nextUnconfirmedLocalSequence: (Long) -> Long? = { null },
    val maxLocalEventSequence: () -> Long = { 0L },
    val countPrunableReceipts: (Long) -> Long = { 0L },
    val pruneReceipts: (Long) -> Unit = {},
    val updateReceiptWatermark: (Long, Long) -> Unit = { _, _ -> },
    val firstProtectedInboxRevision: (Long, Long) -> Long? = { _, _ -> null },
    val pruneInboxThrough: (Long) -> Unit = {},
    val advanceInboxPrunedThrough: (Long) -> Unit = {},
)

internal class DeliveryEngine(
    private val scope: SyncScope,
    private val stack: Stack,
    private val accountId: String?,
    private val engine: DurableSyncEngine,
    private val failpoint: (PersistencePoint) -> Unit,
) {
    private fun checkOwner(journal: DeliveryJournal, claim: Boolean = false) {
        val expected = DeliveryOwner(requireNotNull(accountId), scope.collectionId)
        val owner = journal.owner()
        require(owner == null || owner == expected) { "The library database belongs to another Sync owner" }
        journal.attachedVolume()?.let { attached ->
            if (attached.epoch !in journal.epochs()) {
                require(scope.dataEpoch == attached.epoch && scope.deviceId == attached.writer) {
                    "The retained volume is reserved for another Sync admission"
                }
            }
            require(scope.dataEpoch !in attached.anchor.sourceEpochs) { "The preceding epoch is archived" }
        }
        if (owner == null && claim) journal.claimOwner(expected.accountId, expected.collectionId)
    }

    fun retainedVolume(store: SyncStore, journal: DeliveryJournal): SyncRetainedVolume {
        checkOwner(journal)
        val cursor = requireNotNull(journal.cursor()) { "Delivery baseline has not been committed" }
        val previous = mutableListOf<PriorOutboxEntry>()
        val archived = journal.attachedVolume()?.anchor
        val review = scanPriorReview(journal) { previous += it }
        val outbox = store.outbox().filter { it.operation.origin != Origin.INCOGNITO }
        val held = store.held()
        val receivedControls = store.controlReceipts().mapTo(mutableSetOf()) { it.requestDigest }
        val unresolvedControls = store.controlRequests().map { it.digest }.filterNot { it in receivedControls }
        val hasProtected = review.hasProtectedPending ||
            held.isNotEmpty() ||
            unresolvedControls.isNotEmpty() ||
            outbox.any(::protectsPrivacy)
        val pending = reviewToken(
            "retained-pending",
            sequence {
                yield(archived?.witness.orEmpty())
                yield(previous.size.toString())
                previous.forEach { row ->
                    yieldAll(listOf(row.epoch, row.writer, row.id, row.sequence.toString(), row.hash))
                }
                yield(outbox.size.toString())
                outbox.forEach { yield(it.hash) }
                yield(held.size.toString())
                held.sortedBy { it.operationId }.forEach { yield(it.hash) }
                yield(unresolvedControls.size.toString())
                yieldAll(unresolvedControls.sorted())
            },
        )
        val anchor = SyncRetainedVolume(
            requireNotNull(accountId), stack, scope, knownEpochs(journal), cursor.snapshotId, cursor.manifestHash,
            cursor.applied,
            Math.addExact(
                archived?.ordinaryDrafts ?: 0,
                Math.addExact(
                    review.awaitingReview,
                    outbox.count {
                        !protectsPrivacy(it)
                    },
                ),
            ),
            hasProtected,
            pending, "",
        )
        return anchor.copy(witness = retainedVolumeWitness(anchor))
    }

    fun attachRetainedVolume(store: SyncStore, journal: DeliveryJournal, anchor: SyncRetainedVolume) {
        checkOwner(journal, claim = true)
        require(
            anchor.accountId == accountId &&
                anchor.stack == stack &&
                anchor.sourceScope.collectionId == scope.collectionId,
        )
        require(anchor.sourceScope.dataEpoch in anchor.sourceEpochs && scope.dataEpoch !in anchor.sourceEpochs)
        require(scope.deviceId != anchor.sourceScope.deviceId) { "A new epoch requires a new writer" }
        require(anchor.sourceEpochs.all(IDENTIFIER::matches) && anchor.sourceScope.deviceId.matches(IDENTIFIER))
        require(anchor.snapshotId.matches(IDENTIFIER) && anchor.manifestHash.matches(DIGEST))
        require(anchor.appliedRevision >= 0 && anchor.ordinaryDrafts >= 0 && anchor.pendingDigest.matches(DIGEST))
        require(anchor.witness == retainedVolumeWitness(anchor)) { "Retained library witness changed" }
        val current = journal.attachedVolume()
        if (current != null) {
            require(current.anchor == anchor && current.epoch == scope.dataEpoch && current.writer == scope.deviceId) {
                "A different retained library or admission is already attached"
            }
            return
        }
        require(journal.epochs().isEmpty() && journal.ownsProjection()) { "A fresh normal database is required" }
        require(store.events().isEmpty() && store.bindings().isEmpty() && store.categoryBindings().isEmpty()) {
            "The new database already has a Sync projection"
        }
        journal.attachVolume(anchor)
    }

    private fun retainedVolumeWitness(anchor: SyncRetainedVolume): String = hashFields(
        sequenceOf(
            "aniyomi-sync/v1/retained-volume", anchor.accountId, anchor.stack.name, anchor.sourceScope.collectionId,
            anchor.sourceScope.dataEpoch, anchor.sourceScope.deviceId, anchor.snapshotId, anchor.manifestHash,
            anchor.appliedRevision.toString(), anchor.ordinaryDrafts.toString(), anchor.protectedPending.toString(),
            anchor.pendingDigest,
        ) + anchor.sourceEpochs.sorted().asSequence(),
    )

    private fun knownEpochs(journal: DeliveryJournal): Set<String> =
        journal.epochs() + journal.attachedVolume()?.anchor?.sourceEpochs.orEmpty()

    fun revision(journal: DeliveryJournal): Long? {
        checkOwner(journal)
        return journal.cursor()?.applied
    }

    fun priorReview(journal: DeliveryJournal): SyncPriorDeliveryReview = scanPriorReview(journal) {}

    fun previewPriorArchive(journal: DeliveryJournal): SyncPriorDeliveryArchive? = archiveReview(journal)?.first

    fun archivePriorReview(journal: DeliveryJournal, expected: SyncPriorDeliveryArchive) {
        checkOwner(journal)
        require(expected.drafts > 0 && expected.token.matches(DIGEST)) { "Invalid retained draft review" }
        if (journal.archiveSize(expected.token) == expected.drafts.toLong()) return
        val (preview, cursor, drafts) = requireNotNull(archiveReview(journal)) {
            "Retained draft review is unavailable"
        }
        require(preview == expected) { "Retained draft review expired" }
        drafts.forEach { journal.archiveDraft(it, cursor, preview.token) }
        failpoint(PersistencePoint.DELIVERY_ARCHIVE)
    }

    private fun archiveReview(
        journal: DeliveryJournal,
    ): Triple<SyncPriorDeliveryArchive, DeliveryCursor, List<PriorOutboxEntry>>? {
        checkOwner(journal)
        val cursor = journal.cursor() ?: return null
        if (!journal.ownsProjection()) return null
        val drafts = mutableListOf<PriorOutboxEntry>()
        val review = scanPriorReview(journal) { drafts += it }
        if (drafts.isEmpty() || review.hasProtectedPending || drafts.any { it.epoch == scope.dataEpoch }) return null
        val token = reviewToken(
            "prior-archive",
            sequence {
                yieldAll(listOf(cursor.snapshotId, cursor.manifestHash, cursor.applied.toString()))
                drafts.forEach { row ->
                    yieldAll(listOf(row.epoch, row.writer, row.id, row.sequence.toString(), row.hash))
                }
            },
        )
        return Triple(SyncPriorDeliveryArchive(drafts.size, token), cursor, drafts)
    }

    private fun reviewToken(kind: String, values: Sequence<String>): String {
        val header = sequenceOf(
            "aniyomi-sync/v1/$kind",
            requireNotNull(accountId),
            scope.collectionId,
            stack.name,
            scope.dataEpoch,
            scope.deviceId,
        )
        return hashFields(header + values)
    }

    private fun hashFields(fields: Sequence<String>): String {
        val digest = MessageDigest.getInstance("SHA-256")
        val length = ByteBuffer.allocate(Int.SIZE_BYTES)
        fields.forEach { value ->
            val bytes = value.encodeToByteArray()
            length.clear()
            length.putInt(bytes.size)
            digest.update(length.array())
            digest.update(bytes)
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }

    private fun scanPriorReview(
        journal: DeliveryJournal,
        observeDraft: (PriorOutboxEntry) -> Unit,
    ): SyncPriorDeliveryReview {
        checkOwner(journal)
        var awaitingReview = 0
        var confirmedByAuthority = 0
        var archivedByDecision = 0
        var hasProtectedPending = false
        journal.priorOutbox().forEach { row ->
            if (row.held) {
                check(row.bytes.isEmpty()) { "A held delivery contains erased payload data" }
                hasProtectedPending = true
                return@forEach
            }
            val stored = StoredOperation.decode(row.bytes)
            val operation = stored.operation
            require(operation.collectionId == scope.collectionId && operation.stack == stack)
            require(operation.dataEpoch == row.epoch && operation.deviceId == row.writer)
            require(row.epoch != scope.dataEpoch || row.writer != scope.deviceId)
            require(operation.operationId == row.id && operation.sequence == row.sequence && stored.hash == row.hash)
            if (operation.origin == Origin.INCOGNITO) return@forEach
            when {
                protectsPrivacy(stored) -> hasProtectedPending = hasProtectedPending || !row.confirmed
                row.confirmed -> confirmedByAuthority++
                row.archived -> archivedByDecision++
                else -> {
                    awaitingReview++
                    observeDraft(row)
                }
            }
        }
        return SyncPriorDeliveryReview(awaitingReview, confirmedByAuthority, hasProtectedPending, archivedByDecision)
    }

    private fun protectsPrivacy(stored: StoredOperation) = when (val payload = stored.operation.payload) {
        is RecordActivity, is RedactedActivity, is ClearHistory, is AliasEdition, is AliasItem -> true
        is ImportDecision -> payload.activity != null
        else -> false
    }

    fun stageReentry(journal: DeliveryJournal, cut: SyncDeliveryCut): SyncEpochReentryPreview? {
        checkOwner(journal)
        val prior = knownEpochs(journal)
        val retained = journal.attachedVolume()?.anchor
        if (prior.isEmpty() || scope.dataEpoch in prior) return null
        validateCut(cut, prior)
        cut.snapshot.forEach(::requireScope)
        val witness = reentryWitness(cut, prior, retained)
        val previous = journal.epochReentry()
        if (previous?.token == witness.token) return previewReentry(journal, previous, retained)
        require(previous == null || witness.through >= previous.through) { "Epoch review would roll back the cut" }
        require(
            previous == null ||
                previous.snapshotId != witness.snapshotId ||
                previous.manifestHash == witness.manifestHash,
        ) {
            "Snapshot identity changed"
        }
        journal.stageEpochReentry(witness)
        return previewReentry(journal, witness, retained)
    }

    fun reentryPreview(journal: DeliveryJournal): SyncEpochReentryPreview? {
        checkOwner(journal)
        if (scope.dataEpoch in journal.epochs()) return null
        val witness = journal.epochReentry() ?: return null
        return previewReentry(journal, witness, journal.attachedVolume()?.anchor)
    }

    fun approveReentry(journal: DeliveryJournal, expected: SyncEpochReentryPreview) {
        checkOwner(journal)
        val witness = requireNotNull(journal.epochReentry()) { "Epoch review is unavailable" }
        val current = previewReentry(journal, witness, journal.attachedVolume()?.anchor)
        require(current.projectionCompatible) { "Library rows belong to the preceding epoch" }
        require(!current.protectedPending) { "The retained library has unresolved protected operations" }
        require(current.copy(approved = expected.approved) == expected) { "Epoch review expired" }
        if (!current.approved) journal.approveEpochReentry(current.token)
    }

    private fun previewReentry(
        journal: DeliveryJournal,
        witness: EpochReentryWitness,
        retained: SyncRetainedVolume?,
    ): SyncEpochReentryPreview {
        val previous = priorReview(journal)
        return witness.preview(
            journal.ownsProjection(),
            Math.addExact(previous.awaitingReview, retained?.ordinaryDrafts ?: 0),
            previous.hasProtectedPending || retained?.protectedPending == true,
        )
    }

    private fun reentryWitness(
        cut: SyncDeliveryCut,
        prior: Set<String>,
        retained: SyncRetainedVolume?,
    ): EpochReentryWitness {
        val token = reviewToken(
            "epoch-reentry",
            sequence {
                yieldAll(listOf(cut.snapshotId, cut.manifestHash, cut.baseline.toString(), cut.through.toString()))
                yield(retained?.witness.orEmpty())
                yield(prior.size.toString())
                yieldAll(prior.sorted())
                yield(cut.lineage.size.toString())
                yieldAll(cut.lineage.sorted())
                yield(cut.snapshot.size.toString())
                cut.snapshot.forEach { yield(it.hash) }
                yield(cut.snapshotControls.size.toString())
                cut.snapshotControls.forEach { proof ->
                    yieldAll(listOf(proof.request.digest, proof.receipt.outcome.name, proof.receipt.proof))
                }
                yield(cut.replay.size.toString())
                cut.replay.forEach { row ->
                    yieldAll(listOf(row.revision.toString(), row.originalHash, row.stored.hash))
                    row.privacy?.let { proof ->
                        yieldAll(listOf(proof.request.digest, proof.receipt.outcome.name, proof.receipt.proof))
                    }
                    yield("")
                }
                yield(cut.provenance.size.toString())
                cut.provenance.forEach { row ->
                    yieldAll(
                        listOf(
                            row.revision.toString(),
                            row.stored.hash,
                            row.originalHash,
                            row.control.toString(),
                            row.outcome?.name.orEmpty(),
                        ),
                    )
                }
            },
        )
        return EpochReentryWitness(
            cut.snapshotId,
            cut.manifestHash,
            token,
            prior.size.toLong(),
            cut.baseline,
            cut.through,
            0,
        )
    }

    private fun validateCut(cut: SyncDeliveryCut, previousEpochs: Set<String>) {
        require(cut.snapshotId.matches(IDENTIFIER) && cut.manifestHash.matches(DIGEST))
        require(cut.baseline >= 0)
        val server = cut.serverSnapshot
        if (server == null) {
            require(cut.baseline == cut.snapshot.size.toLong()) { "Invalid delivery baseline" }
        } else {
            server.validate(scope, stack, cut)
        }
        require(cut.lineage.containsAll(previousEpochs - scope.dataEpoch)) { "Snapshot provenance is incomplete" }
        validateProvenance(cut)
        validatePage(cut.baseline, cut.through, cut.replay)
    }

    fun activate(store: SyncStore, journal: DeliveryJournal, cut: SyncDeliveryCut): Long {
        checkOwner(journal, claim = true)
        val prior = knownEpochs(journal)
        validateCut(cut, prior)
        if (prior.isNotEmpty() && scope.dataEpoch !in prior) {
            require(journal.ownsProjection()) { "Library rows belong to the preceding epoch" }
            val retained = journal.attachedVolume()?.anchor
            require(retained?.protectedPending != true && !priorReview(journal).hasProtectedPending) {
                "The retained library has unresolved protected operations"
            }
            val witness = reentryWitness(cut, prior, retained)
            require(journal.epochReentry() == witness.copy(approved = 1L)) { "Approve the verified epoch cut first" }
        }
        val current = journal.cursor()
        if (current?.snapshotId == cut.snapshotId) {
            require(current.manifestHash == cut.manifestHash && current.baseline == cut.baseline) {
                "Snapshot identity changed"
            }
            recordSnapshotWitnesses(journal, cut)
            return apply(store, journal, cut.baseline, cut.through, cut.replay)
        }
        require(current == null || cut.through >= current.applied) { "Snapshot would roll back applied delivery" }
        val records = cut.snapshot + cut.replay.map { it.stored }
        val controls = cut.snapshotControls + cut.replay.mapNotNull { it.privacy }
        val markers = controls.associateBy { it.request.marker.operation.operationId }
        require(markers.size == controls.size)
        val events = records.map { stored ->
            val operation = stored.operation
            requireScope(stored)
            val originalHash = if (operation.payload is RedactedActivity) {
                require(markers[operation.operationId]?.request?.marker == stored)
                (operation.payload as RedactedActivity).originalHash
            } else {
                require(operation.operationId !in markers)
                stored.hash
            }
            Event(stored, originalHash, "applied")
        }
        require(events.map { it.decoded.operationId }.toSet().size == events.size)
        require(events.map { it.decoded.dot }.toSet().size == events.size)
        val proofs = controls.map { it.request to it.receipt }
        val serverControls = controls.mapNotNull { privacy ->
            privacy.serverConfirmation?.let { privacy.request.digest to it }
        }.toMap()
        engine.mergeDeliveredSnapshot(store, events, proofs, serverControls)
        if (current == null) {
            journal.insertCursor(cut.snapshotId, cut.manifestHash, cut.baseline)
        } else {
            journal.discardInbox()
            journal.discardSnapshotWitnesses()
            journal.replaceCursor(cut.snapshotId, cut.manifestHash, cut.baseline)
        }
        recordSnapshotWitnesses(journal, cut)
        cut.replay.forEach { journal.insertInbox(it.revision, it.entry()) }
        // Inherited operations contribute only identity and hash evidence to the journal.
        cut.provenance.forEach { journal.insertProvenance(cut.snapshotId, it) }
        journal.advance(cut.through)
        failpoint(PersistencePoint.DELIVERY_CHECKPOINT)
        return cut.through
    }

    private fun recordSnapshotWitnesses(journal: DeliveryJournal, cut: SyncDeliveryCut) {
        if (cut.snapshot.isEmpty()) return
        val pending = journal.priorOutbox()
            .filter { it.epoch == scope.dataEpoch && !it.held && !it.confirmed }
            .associateBy { it.id }
        if (pending.isEmpty()) return
        cut.snapshot.forEach { stored ->
            val operation = stored.operation
            val row = pending[operation.operationId] ?: return@forEach
            val hash = (operation.payload as? RedactedActivity)?.originalHash ?: stored.hash
            require(operation.collectionId == scope.collectionId && operation.stack == stack)
            require(operation.dataEpoch == row.epoch)
            require(operation.deviceId == row.writer && operation.sequence == row.sequence && hash == row.hash) {
                "Snapshot differs from the retained operation"
            }
            journal.insertSnapshotWitness(
                cut.snapshotId,
                DeliveryInboxEntry(row.id, row.hash, row.writer, row.sequence),
            )
        }
    }

    fun applyServer(
        store: SyncStore,
        journal: DeliveryJournal,
        fromExclusive: Long,
        through: Long,
        records: List<SyncDeliveryRecord>,
        controls: List<SyncDeliveryPrivacy>,
    ): Long {
        checkOwner(journal)
        val cursor = requireNotNull(journal.cursor()) { "Delivery baseline has not been committed" }
        require(fromExclusive in cursor.baseline..cursor.applied)
        val reconciledControls = if (controls.isNotEmpty()) {
            val batch = controls.map { privacy ->
                val server = requireNotNull(privacy.serverConfirmation) { "Missing authenticated server provenance" }
                require(server.storageReceipt(privacy.request) == privacy.receipt)
                privacy.request to server
            }
            engine.reconcileServerPrivacyBatch(store, batch, allowDeliveredOwnSuppression = true)
            controls.mapTo(mutableSetOf()) { it.request.digest }
        } else {
            emptySet()
        }
        return apply(store, journal, fromExclusive, through, records, reconciledControls, cursor)
    }

    fun apply(
        store: SyncStore,
        journal: DeliveryJournal,
        fromExclusive: Long,
        through: Long,
        records: List<SyncDeliveryRecord>,
    ): Long = apply(store, journal, fromExclusive, through, records, emptySet(), null)

    private fun apply(
        store: SyncStore,
        journal: DeliveryJournal,
        fromExclusive: Long,
        through: Long,
        records: List<SyncDeliveryRecord>,
        reconciledControls: Set<String>,
        loadedCursor: DeliveryCursor?,
    ): Long {
        if (loadedCursor == null) {
            checkOwner(journal)
        }
        validatePage(fromExclusive, through, records)
        val cursor = loadedCursor ?: requireNotNull(journal.cursor()) { "Delivery baseline has not been committed" }
        require(fromExclusive in cursor.baseline..cursor.applied) { "Delivery is not contiguous" }
        val applicable = records.filter { record ->
            if (record.revision > cursor.applied) {
                journal.insertInbox(record.revision, record.entry())
                true
            } else {
                val existing = journal.inbox(record.revision)
                if (existing != null) {
                    require(existing == record.entry()) { "Delivery history changed" }
                } else {
                    require(record.revision <= cursor.inboxPrunedThrough) { "Delivery history changed" }
                    val stored = store.eventById(record.stored.operation.operationId)
                    val entry = record.entry()
                    require(
                        stored != null &&
                            stored.decoded.deviceId == entry.writer &&
                            stored.decoded.sequence == entry.sequence &&
                            stored.originalHash == entry.hash,
                    ) { "Delivery history changed" }
                }
                record.privacy != null
            }
        }
        if (applicable.isEmpty()) {
            pruneInboxIfNeeded(journal, cursor, cursor.applied)
            pruneConfirmedReceipts(journal, cursor)
            return through
        }
        if (applicable.all { it.privacy == null }) {
            val stored = applicable.map { it.stored }
            val appliedIds = store.appliedDeliveryIds(stored)
            if (stored.all { it.operation.operationId in appliedIds }) {
                advanceCursorAndPrune(journal, cursor, through)
                failpoint(PersistencePoint.DELIVERY_CHECKPOINT)
                return through
            }
            val unapplied = stored.filterNot { it.operation.operationId in appliedIds }
            if (unapplied.isNotEmpty() && engine.tryReceiveIndexedDelivery(store, unapplied)) {
                advanceCursorAndPrune(journal, cursor, through)
                failpoint(PersistencePoint.DELIVERY_CHECKPOINT)
                return through
            }
        }
        var receivedInBatch = false
        store.deferProjection = true
        try {
            if (applicable.all { it.privacy == null }) {
                receivedInBatch = engine.tryReceiveDeliveryBatch(store, applicable.map { it.stored })
                if (!receivedInBatch) {
                    applicable.forEach { record -> engine.receive(store, record.stored) }
                }
            } else {
                var index = 0
                while (index < applicable.size) {
                    val record = applicable[index]
                    val privacy = record.privacy
                    if (privacy == null) {
                        var end = index + 1
                        while (end < applicable.size && applicable[end].privacy == null) end++
                        val segment = applicable.subList(index, end).map { it.stored }
                        val segmentBatched = engine.tryReceiveDeliveryBatch(store, segment)
                        if (!segmentBatched) {
                            segment.forEach { engine.receive(store, it) }
                        }
                        receivedInBatch = segmentBatched
                        index = end
                    } else {
                        receivedInBatch = false
                        val server = privacy.serverConfirmation
                        if (server == null) {
                            engine.reconcilePrivacy(
                                store,
                                privacy.request,
                                privacy.receipt,
                                allowDeliveredOwnSuppression = true,
                            )
                        } else if (privacy.request.digest !in reconciledControls) {
                            require(server.storageReceipt(privacy.request) == privacy.receipt)
                            engine.reconcileServerPrivacy(
                                store,
                                privacy.request,
                                server,
                                allowDeliveredOwnSuppression = true,
                            )
                        }
                        index++
                    }
                }
            }
        } finally {
            store.deferProjection = false
        }
        val projected = engine.refresh(store, useCachedState = receivedInBatch)
        require(applicable.all { it.stored.operation.operationId in projected.appliedOperationIds }) {
            "Delivery is missing an applicable operation"
        }
        applicable.mapNotNull { it.privacy }.forEach { it.request.validateSuppression(projected) }
        advanceCursorAndPrune(journal, cursor, through)
        failpoint(PersistencePoint.DELIVERY_CHECKPOINT)
        return through
    }

    private fun advanceCursorAndPrune(journal: DeliveryJournal, cursor: DeliveryCursor, through: Long) {
        if (through > cursor.applied) {
            journal.advance(through)
        }
        pruneInboxIfNeeded(journal, cursor, maxOf(through, cursor.applied))
        pruneConfirmedReceipts(journal, cursor)
    }

    private fun pruneInboxIfNeeded(journal: DeliveryJournal, cursor: DeliveryCursor, effectiveApplied: Long) {
        val targetThrough = effectiveApplied - OVERLAP_TAIL
        if (targetThrough <= cursor.inboxPrunedThrough) return
        val firstProtected = journal.firstProtectedInboxRevision(cursor.inboxPrunedThrough, targetThrough)
        val safePruneThrough = (firstProtected?.minus(1L) ?: targetThrough)
        if (safePruneThrough > cursor.inboxPrunedThrough) {
            journal.pruneInboxThrough(safePruneThrough)
            journal.advanceInboxPrunedThrough(safePruneThrough)
        }
    }

    private fun pruneConfirmedReceipts(journal: DeliveryJournal, loadedCursor: DeliveryCursor? = null) {
        val cursor = loadedCursor ?: journal.cursor() ?: return
        val maxLocalSeq = journal.maxLocalEventSequence()
        if (maxLocalSeq <= cursor.confirmedContiguousSequence) return
        val firstUnconfirmed = journal.nextUnconfirmedLocalSequence(cursor.confirmedContiguousSequence)
        val targetConfirmed = (firstUnconfirmed?.minus(1L) ?: maxLocalSeq)
            .coerceAtMost(maxLocalSeq)
            .coerceAtLeast(cursor.confirmedContiguousSequence)
        val pruneThrough = targetConfirmed - RECEIPT_TAIL
        val prunedDelta = if (pruneThrough > 0L) {
            val count = journal.countPrunableReceipts(pruneThrough)
            if (count > 0L) journal.pruneReceipts(pruneThrough)
            count
        } else {
            0L
        }
        if (targetConfirmed > cursor.confirmedContiguousSequence || prunedDelta > 0L) {
            journal.updateReceiptWatermark(targetConfirmed, prunedDelta)
        }
    }

    private fun isWatermarkedConfirmed(
        store: SyncStore,
        journal: DeliveryJournal,
        cursor: DeliveryCursor,
        operation: StoredOperation,
    ): Boolean {
        val decoded = operation.operation
        if (decoded.sequence > cursor.confirmedContiguousSequence) return false
        val existing = store.eventById(decoded.operationId) ?: return false
        if (existing.originalHash != operation.hash) return false
        if (existing.decoded.deviceId != scope.deviceId || existing.decoded.sequence != decoded.sequence) return false
        return !journal.isInOutbox(decoded.operationId)
    }

    fun nextPublication(store: SyncStore, journal: DeliveryJournal): StoredOperation? {
        checkOwner(journal)
        if (journal.cursor() == null) return null
        return store.firstPublishable()?.also {
            check(it.operation.origin != Origin.INCOGNITO) { "Incognito operation cannot be published" }
        }
    }

    fun reconcilePrivacy(store: SyncStore, journal: DeliveryJournal, privacy: SyncDeliveryPrivacy) {
        requireNotNull(revision(journal)) { "Delivery baseline has not been committed" }
        val server = privacy.serverConfirmation
        if (server == null) {
            engine.reconcilePrivacy(store, privacy.request, privacy.receipt)
        } else {
            require(server.storageReceipt(privacy.request) == privacy.receipt)
            engine.reconcileServerPrivacy(store, privacy.request, server)
        }
        pruneConfirmedReceipts(journal)
    }

    fun confirmPublication(store: SyncStore, journal: DeliveryJournal, operation: StoredOperation, receipt: ByteArray) {
        checkOwner(journal)
        val cursor = requireNotNull(journal.cursor()) { "Delivery baseline has not been committed" }
        val decoded = operation.operation
        requireScope(decoded)
        require(decoded.deviceId == scope.deviceId && receipt.size in 1..MAX_RECEIPT_BYTES)
        val id = decoded.operationId
        val previous = journal.receipt(id)
        if (previous == null) {
            if (isWatermarkedConfirmed(store, journal, cursor, operation)) return
            require(store.matchesFirstPublishable(operation)) { "Publication no longer matches the pending outbox" }
            journal.insertReceipt(id, operation.hash, receipt)
            engine.confirmOrdinaryPublication(store, operation)
            pruneConfirmedReceipts(journal, cursor)
        } else {
            require(previous.first == operation.hash && previous.second.contentEquals(receipt)) {
                "Publication authority receipt changed"
            }
        }
    }

    fun confirmPublications(
        store: SyncStore,
        journal: DeliveryJournal,
        publications: List<Pair<StoredOperation, ByteArray>>,
        validate: (Int) -> Unit = {},
        checkCurrent: () -> Unit,
    ) {
        for ((batchIndex, batch) in publications.chunked(128).withIndex()) {
            checkCurrent()
            val prefix = store.publicationConfirmationPrefix(batch.size)
            if (prefix == null) {
                batch.forEachIndexed { index, (operation, receipt) ->
                    checkCurrent()
                    validate(batchIndex * 128 + index)
                    confirmPublication(store, journal, operation, receipt)
                    checkCurrent()
                }
                continue
            }
            checkOwner(journal)
            val cursor = requireNotNull(journal.cursor()) { "Delivery baseline has not been committed" }
            val receipts = journal.receipts(batch.map { it.first.operation.operationId }.distinct()).toMutableMap()
            var next = 0
            for ((index, publication) in batch.withIndex()) {
                checkCurrent()
                validate(batchIndex * 128 + index)
                val (stored, receipt) = publication
                val operation = stored.operation
                requireScope(operation)
                require(operation.deviceId == scope.deviceId && receipt.size in 1..MAX_RECEIPT_BYTES)
                val previous = receipts[operation.operationId]
                if (previous != null) {
                    require(previous.first == stored.hash && previous.second.contentEquals(receipt)) {
                        "Publication authority receipt changed"
                    }
                } else if (!isWatermarkedConfirmed(store, journal, cursor, stored)) {
                    val queued = prefix.getOrNull(next)
                    require(
                        queued != null &&
                            queued.id == operation.operationId &&
                            queued.sequence == operation.sequence &&
                            queued.hash == stored.hash &&
                            queued.status == "applied" &&
                            queued.bytes.contentEquals(stored.bytes()),
                    ) { "Publication no longer matches the applied pending outbox" }
                    journal.insertReceipt(operation.operationId, stored.hash, receipt)
                    store.removeConfirmedPublication(stored)
                    failpoint(PersistencePoint.ACK)
                    receipts[operation.operationId] = stored.hash to receipt
                    next++
                }
                checkCurrent()
            }
            if (next > 0) pruneConfirmedReceipts(journal, cursor)
        }
    }

    private fun validatePage(fromExclusive: Long, through: Long, records: List<SyncDeliveryRecord>) {
        require(fromExclusive >= 0 && through >= fromExclusive && through - fromExclusive == records.size.toLong())
        records.forEachIndexed { index, record ->
            require(record.revision == fromExclusive + index + 1) { "Delivery is not contiguous" }
            requireScope(record.stored)
            val marker = record.stored.operation.payload as? RedactedActivity
            require(record.originalHash == (marker?.originalHash ?: record.stored.hash)) { "Delivery hash differs" }
            require(if (marker == null) record.privacy == null else record.privacy?.request?.marker == record.stored)
        }
    }

    private fun validateProvenance(cut: SyncDeliveryCut) {
        require(scope.dataEpoch !in cut.lineage && cut.lineage.all(IDENTIFIER::matches))
        val ids = mutableSetOf<String>()
        cut.provenance.forEach { record ->
            val operation = record.stored.operation
            require(operation.collectionId == scope.collectionId && operation.stack == stack)
            require(operation.dataEpoch in cut.lineage && operation.deviceId != scope.deviceId)
            require(operation.origin != Origin.INCOGNITO && record.revision > 0 && ids.add(operation.operationId))
            val payload = operation.payload
            require(record.originalHash == ((payload as? RedactedActivity)?.originalHash ?: record.stored.hash))
            require((payload is RedactedActivity) == (record.outcome != null))
        }
    }

    private fun requireScope(stored: StoredOperation) = requireScope(stored.operation)

    private fun requireScope(operation: Operation) {
        require(
            operation.collectionId == scope.collectionId &&
                operation.dataEpoch == scope.dataEpoch &&
                operation.stack == stack &&
                operation.origin != Origin.INCOGNITO,
        ) { "Wrong delivery scope" }
    }

    private fun SyncDeliveryRecord.entry(): DeliveryInboxEntry = with(stored.operation) {
        DeliveryInboxEntry(operationId, originalHash, deviceId, sequence)
    }

    private companion object {
        val IDENTIFIER = Regex("[A-Za-z0-9][A-Za-z0-9._:-]{0,127}")
        val DIGEST = Regex("[0-9a-f]{64}")
        const val MAX_RECEIPT_BYTES = SyncWire.MAX_OPERATION_BYTES
        const val RECEIPT_TAIL = 256L
        const val OVERLAP_TAIL = 256L
    }
}
