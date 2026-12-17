package aniyomi.domain.sync.causal

import kotlin.random.Random

/** Controlled memory transport. Receipts here do not imply durable storage or authentication. */
class SimulatedReplica(
    val collectionId: String,
    val stack: Stack,
    val dataEpoch: String,
    val deviceId: String,
) {
    private var records = emptyMap<String, StoredOperation>()
    private var outgoing = emptySet<String>()
    var state: SyncState = SyncReducer.reduce(emptyList())
        private set

    val operations: List<StoredOperation> get() = records.values.sortedBy { it.operation.operationId }
    val outbox: List<StoredOperation> get() = operations.filter { it.operation.operationId in outgoing }

    fun context(): Map<String, Long> = operations.filter { it.operation.operationId in state.appliedOperationIds }
        .map { it.operation }.groupBy { it.deviceId }.mapValues { (_, ops) -> ops.maxOf { it.sequence } }

    fun author(
        payload: Payload,
        basis: Set<String> = emptySet(),
        origin: Origin = Origin.LOCAL_PUBLIC,
    ): StoredOperation {
        require(origin == Origin.LOCAL_PUBLIC || origin == Origin.IMPORT)
        require(payload !is RedactedActivity) { "Redaction is a server projection" }
        val context = context()
        val sequence = Math.addExact(context[deviceId] ?: 0L, 1L)
        val operation = Operation(
            collectionId, stack, dataEpoch, deviceId, sequence,
            "$deviceId-${stack.name.lowercase()}-$sequence", payload, context, basis, origin = origin,
        )
        val stored = StoredOperation.create(operation)
        accept(stored, requireApplied = true)
        outgoing = outgoing + operation.operationId
        return stored
    }

    fun receive(stored: StoredOperation) = accept(stored, requireApplied = false)

    private fun accept(stored: StoredOperation, requireApplied: Boolean) {
        val operation = stored.operation
        require(operation.collectionId == collectionId && operation.stack == stack && operation.dataEpoch == dataEpoch)
        val previous = records[operation.operationId]
        require(previous == null || receiptHash(previous) == receiptHash(stored)) {
            "Operation ID reused with different bytes"
        }
        require(records.values.none { it.operation.dot == operation.dot && receiptHash(it) != receiptHash(stored) }) {
            "Dot reused with different bytes"
        }
        if (previous?.operation?.payload is RedactedActivity && operation.payload !is RedactedActivity) return
        val next = records + (operation.operationId to stored)
        val reduced = SyncReducer.reduce(next.values.map { it.operation })
        require(operation.operationId !in reduced.rejected) {
            "Rejected operation: ${operation.operationId}"
        }
        require(!requireApplied || operation.operationId in reduced.appliedOperationIds) {
            "Local operation is not applicable"
        }
        records = next
        state = reduced
    }

    fun acknowledge(receipt: SimulatedReceipt) {
        require(receipt.collectionId == collectionId && receipt.stack == stack && receipt.dataEpoch == dataEpoch)
        val stored = requireNotNull(records[receipt.operationId])
        require(receipt.operationHash == receiptHash(stored))
        outgoing = outgoing - receipt.operationId
    }

    fun activate(snapshot: SimulatedSnapshot, tail: List<StoredOperation>) {
        require(snapshot.collectionId == collectionId && snapshot.stack == stack && snapshot.dataEpoch == dataEpoch)
        require(snapshot.digest == snapshotDigest(snapshot.operations))
        val pending = outbox
        val next = SimulatedReplica(collectionId, stack, dataEpoch, deviceId)
        (snapshot.operations + tail + operations).forEach(next::receive)
        require(next.state.pendingOperationIds.isEmpty()) { "Incomplete snapshot or tail" }
        records = next.records
        state = next.state
        outgoing = pending.map { it.operation.operationId }.toSet()
    }
}

data class SimulatedReceipt(
    val collectionId: String,
    val stack: Stack,
    val dataEpoch: String,
    val operationId: String,
    val operationHash: String,
    val revision: Long,
    val duplicate: Boolean,
)

data class SimulatedSnapshot(
    val collectionId: String,
    val stack: Stack,
    val dataEpoch: String,
    val cut: Long,
    val operations: List<StoredOperation>,
    val digest: String,
)

class ControlledTransport(val collectionId: String, val stack: Stack, val dataEpoch: String) {
    private val server = SimulatedReplica(collectionId, stack, dataEpoch, "memory-server")
    private val log = mutableListOf<StoredOperation>()
    private val receipts = mutableMapOf<String, SimulatedReceipt>()
    private val revoked = mutableSetOf<String>()
    private var open = true

    val head: Long get() = log.size.toLong()

    fun revoke(deviceId: String) {
        revoked += deviceId
    }
    fun quarantine() {
        open = false
    }

    fun publish(stored: StoredOperation, loseResponse: Boolean = false): SimulatedReceipt? {
        check(open) { "Service quarantined" }
        require(stored.operation.payload !is RedactedActivity) { "Redaction is a server projection" }
        require(stored.operation.origin != Origin.INCOGNITO)
        require(stored.operation.deviceId !in revoked) { "Device revoked (simulated admission)" }
        require(stored.operation.collectionId == collectionId && stored.operation.stack == stack)
        require(stored.operation.dataEpoch == dataEpoch) { "Resync required" }
        val existing = receipts[stored.operation.operationId]
        if (existing != null) {
            require(existing.operationHash == stored.hash) { "Integrity error" }
            return if (loseResponse) null else existing.copy(duplicate = true)
        }
        val trial = SimulatedReplica(collectionId, stack, dataEpoch, "memory-server")
        log.forEach(trial::receive)
        trial.receive(stored)
        require(stored.operation.operationId in trial.state.appliedOperationIds) { "Pending dependency" }
        server.receive(stored)
        log += stored
        val receipt = SimulatedReceipt(
            collectionId,
            stack,
            dataEpoch,
            stored.operation.operationId,
            stored.hash,
            head,
            false,
        )
        receipts[receipt.operationId] = receipt
        return if (loseResponse) null else receipt
    }

    fun pull(after: Long = 0L, limit: Int = 32): List<StoredOperation> {
        check(open)
        require(after in 0..head && limit in 1..32)
        var bytes = 0
        return log.drop(after.toInt()).take(limit).map(::publishable).takeWhile { operation ->
            bytes += operation.bytes().size
            bytes <= SyncWire.MAX_BATCH_BYTES
        }
    }

    private fun publishable(stored: StoredOperation): StoredOperation {
        if (stored.operation.operationId !in server.state.history.suppressedOperationIds) return stored
        val activity = when (val payload = stored.operation.payload) {
            is RecordActivity -> payload
            is ImportDecision -> payload.activity
            else -> null
        } ?: return stored
        return StoredOperation.create(
            stored.operation.copy(
                payload = RedactedActivity(
                    stored.operation.operationId, stored.hash, stored.operation.dot, activity.activityId,
                    importSourceId = (stored.operation.payload as? ImportDecision)?.importSourceId,
                    decisionId = (stored.operation.payload as? ImportDecision)?.decisionId,
                    decisionHash = (stored.operation.payload as? ImportDecision)?.let(SyncWire::payloadHash),
                    editionId = activity.item.editionId,
                    itemId = activity.item.id,
                    invalidActivity = activity.activityId in server.state.history.invalidActivities,
                    itemUrlHash = activity.item.urlHash,
                ),
            ),
        )
    }

    fun snapshot(): SimulatedSnapshot {
        check(open)
        val prefix = log.map(::publishable)
        return SimulatedSnapshot(collectionId, stack, dataEpoch, head, prefix, snapshotDigest(prefix))
    }
}

private fun snapshotDigest(operations: List<StoredOperation>): String =
    identityHash("aniyomi-sync/v1/memory-snapshot", *operations.map { it.hash }.toTypedArray())

object DeliverySchedules {
    val seeds: List<Int> = listOf(7, 42, 20261028, 8675309)

    fun permutations(operations: List<StoredOperation>): List<List<StoredOperation>> = buildList {
        add(operations)
        add(operations.reversed())
        seeds.forEach { seed ->
            val random = Random(seed)
            add((operations + operations.filterIndexed { index, _ -> index % 2 == 0 }).shuffled(random))
        }
    }
}

data class MutationEffects(val publish: Boolean, val trackers: Boolean, val files: Boolean)

fun mutationEffects(origin: Origin, payload: Payload): MutationEffects = when {
    origin == Origin.INCOGNITO -> MutationEffects(false, false, false)
    origin == Origin.REMOTE -> MutationEffects(false, false, false)
    origin == Origin.IMPORT || payload is ResolveConflict -> MutationEffects(true, false, false)
    else -> MutationEffects(true, false, false)
}

private fun receiptHash(stored: StoredOperation): String =
    (stored.operation.payload as? RedactedActivity)?.originalHash ?: stored.hash

fun SyncState.normalized(): SyncState = copy(
    history = history.copy(redactedOperationIds = emptySet(), redactedActivityIds = emptySet()),
)

/** An ephemeral overlay with no export, receipt, snapshot or outbox interface. */
class TemporarySession(private val publicReplica: SimulatedReplica, private val sessionId: String) {
    private var privateOperations: List<Operation>? = publicReplica.operations.map { it.operation }
    private var nextSequence = 1L

    val state: SyncState get() = privateOperations?.let(::projectTemporary) ?: publicReplica.state

    fun act(payload: Payload, basis: Set<String> = emptySet()) = act(basis) { payload }

    fun act(basis: Set<String> = emptySet(), payload: (operationId: String) -> Payload) {
        val current = requireNotNull(privateOperations) { "Private session is closed" }
        val before = projectTemporary(current)
        val context = current.filter { it.operationId in before.appliedOperationIds }.groupBy { it.deviceId }
            .mapValues { (_, operations) -> operations.maxOf { it.sequence } }
        val operationId = "$sessionId-$nextSequence"
        val operation = Operation(
            publicReplica.collectionId, publicReplica.stack, publicReplica.dataEpoch, sessionId, nextSequence,
            operationId, payload(operationId), context, basis, origin = Origin.INCOGNITO,
        )
        operation.validate()
        val proposed = current + operation
        val next = projectTemporary(proposed)
        require(operationId in next.appliedOperationIds) { "Invalid private action" }
        privateOperations = proposed
        nextSequence = Math.addExact(nextSequence, 1L)
    }

    fun close(): SyncState {
        privateOperations = null
        return publicReplica.state
    }

    private fun projectTemporary(operations: List<Operation>): SyncState = SyncReducer.reduce(
        operations.map { if (it.origin == Origin.INCOGNITO) it.copy(origin = Origin.LOCAL_PUBLIC) else it },
    )
}
