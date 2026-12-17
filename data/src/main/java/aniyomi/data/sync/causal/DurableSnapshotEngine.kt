package aniyomi.data.sync.causal

import aniyomi.domain.sync.causal.ClearHistory
import aniyomi.domain.sync.causal.Origin
import aniyomi.domain.sync.causal.PrivacyControlReceipt
import aniyomi.domain.sync.causal.PrivacyControlRequest
import aniyomi.domain.sync.causal.RedactedActivity
import aniyomi.domain.sync.causal.SnapshotAdmission
import aniyomi.domain.sync.causal.SnapshotAdmissionVerifier
import aniyomi.domain.sync.causal.SnapshotArtifact
import aniyomi.domain.sync.causal.SnapshotJob
import aniyomi.domain.sync.causal.SnapshotManifest
import aniyomi.domain.sync.causal.SnapshotPhase
import aniyomi.domain.sync.causal.SnapshotPreview
import aniyomi.domain.sync.causal.Stack
import aniyomi.domain.sync.causal.StoredOperation
import aniyomi.domain.sync.causal.SyncScope
import aniyomi.domain.sync.causal.SyncState
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.security.MessageDigest
import java.util.Base64
import java.util.UUID

internal class SnapshotArtifactInvalid(val snapshotId: String, cause: Throwable) :
    IllegalArgumentException("Snapshot requires preparation again", cause)

internal data class SnapshotRow(
    val id: String,
    val manifest: ByteArray,
    val source: ByteArray?,
    val phase: SnapshotPhase,
    val imported: Boolean,
    val expiresAt: Long,
    val generation: Long,
    val admission: SnapshotAdmission? = null,
    val activationCheckpoint: Map<String, Long>? = null,
)

internal interface SnapshotStore {
    fun rows(): List<SnapshotRow>
    fun row(id: String): SnapshotRow?
    fun insert(row: SnapshotRow)
    fun chunks(id: String): List<Pair<Long, ByteArray>>
    fun chunkCount(id: String): Long
    fun chunk(id: String, index: Long, bytes: ByteArray)
    fun phase(id: String, phase: SnapshotPhase, generation: Long = 0, checkpoint: Map<String, Long>? = null)
    fun eraseSource(id: String)
    fun invalidate(id: String)
}

@Serializable
internal data class SnapshotEvent(val bytes: String, val originalHash: String, val status: String)

@Serializable
internal data class SnapshotControl(val request: String, val receipt: String?)

@Serializable
internal data class SnapshotContents(val events: List<SnapshotEvent>, val controls: List<SnapshotControl>)

internal class DurableSnapshotEngine(
    private val scope: SyncScope,
    private val stack: Stack,
    private val engine: DurableSyncEngine,
    private val admissionVerifier: SnapshotAdmissionVerifier,
    private val clock: () -> Long,
    private val failpoint: (aniyomi.domain.sync.causal.PersistencePoint) -> Unit,
) {
    private val json = Json {
        encodeDefaults = true
        ignoreUnknownKeys = false
    }
    private val encoder = Base64.getEncoder()
    private val decoder = Base64.getDecoder()

    private fun hash(bytes: ByteArray): String = MessageDigest.getInstance("SHA-256").digest(bytes)
        .joinToString("") { byte ->
            val n = byte.toInt() and 255
            "${HEX[n ushr 4]}${HEX[n and 15]}"
        }
    private fun unresolvedPrivacy(events: List<Event>): Boolean = events.any {
        it.status == "pending" &&
            (
                it.decoded.payload is ClearHistory ||
                    it.decoded.payload is aniyomi.domain.sync.causal.AliasEdition ||
                    it.decoded.payload is aniyomi.domain.sync.causal.AliasItem
                )
    }
    private fun barriers(events: List<Event>): Set<String> = events.filter {
        it.decoded.payload is ClearHistory ||
            it.decoded.payload is aniyomi.domain.sync.causal.AliasEdition ||
            it.decoded.payload is aniyomi.domain.sync.causal.AliasItem
    }.mapTo(mutableSetOf()) { it.decoded.operationId }
    private fun barriers(store: SyncStore): Set<String> = barriers(store.events())
    private fun manifest(row: SnapshotRow): SnapshotManifest {
        require(row.manifest.size in 1..MAX_MANIFEST)
        val value = json.decodeFromString<SnapshotManifest>(row.manifest.toString(Charsets.UTF_8))
        require(json.encodeToString(value).toByteArray().contentEquals(row.manifest)) { "Noncanonical manifest" }
        require(value.version == 1 && value.capabilities == CAPABILITIES) { "Unsupported snapshot capabilities" }
        require(
            value.snapshotId == row.id &&
                value.collectionId == scope.collectionId &&
                value.dataEpoch == scope.dataEpoch &&
                value.stack == stack,
        ) { "Wrong snapshot scope" }
        require(
            value.createdAt >= 0 &&
                value.expiresAt > value.createdAt &&
                value.expiresAt - value.createdAt <= LOCAL_RETENTION_MS &&
                value.expiresAt == row.expiresAt,
        )
        if (row.imported) {
            require(admissionVerifier.verify(value, hash(row.manifest), requireNotNull(row.admission))) {
                "Snapshot admission is no longer trusted"
            }
        }
        require(value.snapshotId.matches(Regex("[A-Za-z0-9][A-Za-z0-9._:-]{0,127}")))
        require(value.head.size <= 4096 && value.head.values.all { it > 0 })
        require(value.operationCount in 0..MAX_EVENTS && value.byteCount in 1..MAX_BYTES)
        require(value.chunkHashes.size in 1..MAX_CHUNKS)
        require(value.chunkHashes.all { it.matches(Regex("[0-9a-f]{64}")) })
        require(value.chunkHashes.size == (value.byteCount + CHUNK_BYTES - 1) / CHUNK_BYTES)
        return value
    }

    private fun current(
        store: SyncStore,
        snapshots: SnapshotStore,
        row: SnapshotRow,
    ): Boolean {
        val events = store.events()
        return current(snapshots, row, clock(), unresolvedPrivacy(events), barriers(events))
    }

    private fun current(
        snapshots: SnapshotStore,
        row: SnapshotRow,
        now: Long,
        hasUnresolvedPrivacy: Boolean,
        currentBarriers: Set<String>,
    ): Boolean {
        if (row.phase == SnapshotPhase.INVALID) return false
        val value = try {
            manifest(row)
        } catch (error: IllegalArgumentException) {
            throw SnapshotArtifactInvalid(row.id, error)
        }
        if (now >= row.expiresAt ||
            hasUnresolvedPrivacy ||
            !value.barrierIds.containsAll(currentBarriers)
        ) {
            snapshots.invalidate(row.id)
            return false
        }
        return true
    }

    private fun row(snapshots: SnapshotStore, id: String): SnapshotRow =
        requireNotNull(snapshots.row(id)) { "Unknown snapshot" }

    private fun job(
        store: SyncStore,
        snapshots: SnapshotStore,
        row: SnapshotRow,
        requiresIncorporation: Boolean = engine.snapshotRequiresIncorporation(store),
    ): SnapshotJob {
        val value = runCatching { manifest(row) }.getOrNull()
        return SnapshotJob(
            row.id, scope, stack, value?.head.orEmpty(),
            if (value == null) SnapshotPhase.INVALID else row.phase, value?.chunkHashes?.size ?: 0,
            snapshots.chunkCount(row.id).toInt(), row.generation, hash(row.manifest), row.activationCheckpoint,
            requiresIncorporation,
        )
    }

    fun jobs(store: SyncStore, snapshots: SnapshotStore): List<SnapshotJob> {
        val initialRows = snapshots.rows()
        if (initialRows.isEmpty()) return emptyList()
        val events = store.events()
        val hasUnresolvedPrivacy = unresolvedPrivacy(events)
        val currentBarriers = barriers(events)
        val now = clock()
        initialRows.forEach {
            try {
                current(snapshots, it, now, hasUnresolvedPrivacy, currentBarriers)
            } catch (_: SnapshotArtifactInvalid) {
                snapshots.invalidate(it.id)
            }
        }
        val requiresIncorporation = engine.snapshotRequiresIncorporation(store)
        return snapshots.rows().map { job(store, snapshots, it, requiresIncorporation) }
    }

    fun prepare(store: SyncStore, snapshots: SnapshotStore, isCurrent: () -> Boolean): SnapshotJob {
        check(isCurrent()) { "Snapshot context expired" }
        require(snapshots.rows().count { it.phase != SnapshotPhase.INVALID } < 8) { "Snapshot retention full" }
        val events = store.events().sortedWith(compareBy({ it.decoded.deviceId }, { it.decoded.sequence }))
        require(events.size <= MAX_EVENTS)
        require(!unresolvedPrivacy(events)) { "Snapshot privacy frontier has unresolved control dependencies" }
        val receipts = store.controlReceipts().associateBy { it.requestDigest }
        val controlRequests = store.controlRequests()
        var budget = 1024L
        events.forEach {
            val encodedBytes = ((it.operation.bytes().size.toLong() + 2L) / 3L) * 4L
            budget += encodedBytes + 160L
            require(budget <= MAX_BYTES) { "Snapshot exceeds local resource limit" }
        }
        controlRequests.forEach { request ->
            val requestEncoded = ((request.bytes().size.toLong() + 2L) / 3L) * 4L
            val receiptBytes = receipts[request.digest]?.bytes()?.size?.toLong() ?: 0L
            val receiptEncoded = if (receiptBytes > 0L) ((receiptBytes + 2L) / 3L) * 4L else 0L
            budget += requestEncoded + receiptEncoded + 160L
            require(budget <= MAX_BYTES) { "Snapshot exceeds local resource limit" }
        }
        val contents = SnapshotContents(
            events.map {
                SnapshotEvent(encoder.encodeToString(it.operation.bytes()), it.originalHash, it.status)
            },
            controlRequests.map {
                SnapshotControl(
                    encoder.encodeToString(it.bytes()),
                    receipts[it.digest]?.let { receipt ->
                        encoder.encodeToString(receipt.bytes())
                    },
                )
            },
        )
        val source = json.encodeToString(contents).toByteArray()
        require(source.size <= MAX_BYTES) { "Snapshot exceeds local resource limit" }
        val chunks = (source.indices step CHUNK_BYTES).map { offset ->
            source.copyOfRange(offset, minOf(source.size, offset + CHUNK_BYTES))
        }
        val id = UUID.randomUUID().toString()
        val createdAt = clock()
        val expiresAt = Math.addExact(createdAt, LOCAL_RETENTION_MS)
        val value = SnapshotManifest(
            id, scope.collectionId, scope.dataEpoch, stack, store.checkpoints(),
            events.size, source.size, chunks.map(::hash), barriers(events), createdAt, expiresAt,
        )
        val row = SnapshotRow(
            id,
            json.encodeToString(value).toByteArray(),
            source,
            SnapshotPhase.CAPTURED,
            false,
            expiresAt,
            0,
        )
        check(isCurrent()) { "Snapshot context expired" }
        snapshots.insert(row)
        failpoint(aniyomi.domain.sync.causal.PersistencePoint.SNAPSHOT_CAPTURE)
        return job(store, snapshots, row)
    }

    fun resume(store: SyncStore, snapshots: SnapshotStore, id: String, isCurrent: () -> Boolean): SnapshotJob {
        check(isCurrent()) { "Snapshot context expired" }
        val row = row(snapshots, id)
        if (!current(store, snapshots, row)) return job(store, snapshots, row(snapshots, id))
        if (row.phase in setOf(SnapshotPhase.ACTIVE, SnapshotPhase.REVIEW, SnapshotPhase.VERIFIED)) {
            verify(store, snapshots, row)
            return job(store, snapshots, row)
        }
        val value = manifest(row)
        val writtenCount = snapshots.chunkCount(id)
        if (writtenCount < 0L || writtenCount > value.chunkHashes.size.toLong()) {
            throw SnapshotArtifactInvalid(id, IllegalArgumentException("Snapshot chunk count disagrees with manifest"))
        }
        val index = writtenCount.toInt()
        if (index < value.chunkHashes.size) {
            val bytes = try {
                val source = requireNotNull(row.source)
                require(source.size == value.byteCount)
                source.copyOfRange(index * CHUNK_BYTES, minOf(source.size, (index + 1) * CHUNK_BYTES)).also {
                    require(hash(it) == value.chunkHashes[index])
                }
            } catch (error: IllegalArgumentException) {
                throw SnapshotArtifactInvalid(id, error)
            }
            snapshots.chunk(id, index.toLong(), bytes)
            snapshots.phase(id, SnapshotPhase.BUILDING)
            failpoint(aniyomi.domain.sync.causal.PersistencePoint.SNAPSHOT_CHUNK)
        }
        if (index + 1 >= value.chunkHashes.size) {
            verify(store, snapshots, row)
            snapshots.phase(id, SnapshotPhase.VERIFIED)
            snapshots.eraseSource(id)
            failpoint(aniyomi.domain.sync.causal.PersistencePoint.SNAPSHOT_VERIFY)
        }
        check(isCurrent()) { "Snapshot context expired" }
        return job(store, snapshots, row(snapshots, id))
    }

    private fun validateChunks(value: SnapshotManifest, chunks: List<Pair<Long, ByteArray>>, complete: Boolean) {
        require(chunks.size <= value.chunkHashes.size && (!complete || chunks.size == value.chunkHashes.size))
        chunks.forEachIndexed { index, (ordinal, bytes) ->
            require(ordinal == index.toLong() && bytes.size in 1..CHUNK_BYTES)
            require(bytes.size == minOf(CHUNK_BYTES, value.byteCount - index * CHUNK_BYTES))
            require(hash(bytes) == value.chunkHashes[index]) { "Corrupt snapshot chunk" }
        }
    }

    private data class VerifiedSnapshot(
        val contents: SnapshotContents,
        val events: List<Event>,
        val controls: List<Pair<PrivacyControlRequest, PrivacyControlReceipt?>>,
    )

    private fun verify(store: SyncStore, snapshots: SnapshotStore, row: SnapshotRow): VerifiedSnapshot = try {
        verifyContents(store, snapshots, row)
    } catch (error: IllegalArgumentException) {
        throw SnapshotArtifactInvalid(row.id, error)
    }

    private fun verifyContents(store: SyncStore, snapshots: SnapshotStore, row: SnapshotRow): VerifiedSnapshot {
        require(current(store, snapshots, row)) { "Snapshot requires preparation again" }
        val value = manifest(row)
        val chunks = snapshots.chunks(row.id)
        validateChunks(value, chunks, complete = true)
        val bytes = ByteArray(value.byteCount)
        chunks.forEachIndexed { index, (_, chunk) -> chunk.copyInto(bytes, index * CHUNK_BYTES) }
        val contents = json.decodeFromString<SnapshotContents>(bytes.toString(Charsets.UTF_8))
        require(json.encodeToString(contents).toByteArray().contentEquals(bytes)) { "Noncanonical snapshot" }
        require(contents.events.size == value.operationCount && contents.controls.size <= MAX_EVENTS)
        val events = contents.events.map { event ->
            require(event.status in setOf("pending", "applied", "rejected"))
            val operation = StoredOperation.decode(decoder.decode(event.bytes))
            require(operation.operation.origin != Origin.INCOGNITO)
            require(
                operation.operation.collectionId == scope.collectionId &&
                    operation.operation.stack == stack &&
                    operation.operation.dataEpoch == scope.dataEpoch,
            )
            require(event.originalHash.matches(Regex("[0-9a-f]{64}")))
            val marker = operation.operation.payload as? RedactedActivity
            require(event.originalHash == (marker?.originalHash ?: operation.hash)) {
                "Snapshot original receipt hash differs from operation"
            }
            Event(operation, event.originalHash, event.status)
        }
        require(!unresolvedPrivacy(events)) { "Snapshot privacy frontier has unresolved control dependencies" }
        require(events.map { it.decoded.operationId }.distinct().size == events.size)
        require(events.map { it.decoded.dot }.distinct().size == events.size)
        val capturedBarriers = events.filter {
            it.decoded.payload is ClearHistory ||
                it.decoded.payload is aniyomi.domain.sync.causal.AliasEdition ||
                it.decoded.payload is aniyomi.domain.sync.causal.AliasItem
        }.map { it.decoded.operationId }.toSet()
        require(capturedBarriers == value.barrierIds) {
            "Snapshot privacy frontier disagrees with contents"
        }
        val controls = contents.controls.map {
            PrivacyControlRequest.decode(decoder.decode(it.request)) to
                it.receipt?.let { receipt -> PrivacyControlReceipt.decode(decoder.decode(receipt)) }
        }
        require(controls.map { it.first.digest }.distinct().size == controls.size)
        val capturedHead = events.filter { it.status == "applied" }.groupBy { it.decoded.deviceId }
            .mapValues { (_, applied) -> applied.maxOf { it.decoded.sequence } }
        require(capturedHead == value.head) {
            "Snapshot head disagrees with captured prefix"
        }
        engine.validateSnapshotEvents(store, events, controls, row.imported)
        return VerifiedSnapshot(contents, events, controls)
    }

    fun preview(store: SyncStore, snapshots: SnapshotStore, id: String, isCurrent: () -> Boolean): SnapshotPreview {
        check(isCurrent()) { "Snapshot context expired" }
        val row = row(snapshots, id)
        require(row.phase in setOf(SnapshotPhase.VERIFIED, SnapshotPhase.REVIEW, SnapshotPhase.ACTIVE))
        val verified = verify(store, snapshots, row)
        val state = engine.snapshotState(store, verified.events, verified.controls)
        engine.validateSnapshotLocalProjection(store, state)
        snapshots.phase(
            id,
            if (row.phase == SnapshotPhase.ACTIVE) SnapshotPhase.ACTIVE else SnapshotPhase.REVIEW,
            row.generation,
        )
        check(isCurrent()) { "Snapshot context expired" }
        val job = job(store, snapshots, row(snapshots, id)).copy(
            requiresIncorporation = engine.snapshotRequiresIncorporation(store, state),
        )
        return SnapshotPreview(job, store.checkpoints(), token(store), conflicts(state), state.pendingOperationIds)
    }

    private fun conflicts(state: SyncState): Set<String> =
        (state.registers.values + state.organization.registers.values).mapNotNull { it.conflictId }.toSet() +
            state.organization.seasonCycles.map { it.sorted().joinToString("|") }

    private fun token(store: SyncStore): String {
        val receipts = store.controlReceipts().associateBy { it.requestDigest }
        val contents = SnapshotContents(
            store.events().sortedBy { it.decoded.operationId }.map {
                SnapshotEvent(encoder.encodeToString(it.operation.bytes()), it.originalHash, it.status)
            },
            store.controlRequests().sortedBy { it.digest }.map { request ->
                SnapshotControl(
                    encoder.encodeToString(request.bytes()),
                    receipts[request.digest]?.let { encoder.encodeToString(it.bytes()) },
                )
            },
        )
        val local = store.outbox().map { it.hash }.sorted().toString() +
            store.held().sortedBy { it.operationId }.toString() + store.checkpoints().toSortedMap().toString() +
            store.bindings().sortedBy { it.stableId }.toString() + store.categoryBindings().toSortedMap().toString() +
            store.snapshotLocalFingerprint()
        return hash(json.encodeToString(contents).toByteArray() + local.toByteArray())
    }

    fun activate(
        store: SyncStore,
        snapshots: SnapshotStore,
        preview: SnapshotPreview,
        isCurrent: () -> Boolean,
    ): SnapshotJob {
        check(isCurrent()) { "Snapshot context expired" }
        require(preview.job.scope == scope && preview.job.stack == stack)
        val row = row(snapshots, preview.job.snapshotId)
        require(hash(row.manifest) == preview.job.digest)
        if (row.phase == SnapshotPhase.ACTIVE) {
            verify(store, snapshots, row)
            return job(store, snapshots, row)
        }
        require(
            row.phase == SnapshotPhase.REVIEW &&
                preview.reviewToken == token(store) &&
                preview.checkpoints == store.checkpoints(),
        ) { "Snapshot review expired" }
        val verified = verify(store, snapshots, row)
        val expected = engine.snapshotState(store, verified.events, verified.controls)
        engine.validateSnapshotLocalProjection(store, expected)
        require(
            conflicts(expected) == preview.conflictIds && expected.pendingOperationIds == preview.pendingOperationIds,
        )
        store.activatingSnapshot = row.id
        engine.mergeSnapshot(
            store,
            verified.events,
            verified.controls,
            row.imported,
            skipValidation = true,
            precomputedState = expected,
        )
        store.activatingSnapshot = null
        failpoint(aniyomi.domain.sync.causal.PersistencePoint.SNAPSHOT_REPLAY)
        require(engine.state(store) == expected) { "Snapshot replay changed state" }
        check(isCurrent()) { "Snapshot context expired" }
        val generation = Math.addExact(snapshots.rows().maxOfOrNull { it.generation } ?: 0L, 1L)
        snapshots.phase(row.id, SnapshotPhase.ACTIVE, generation, store.checkpoints())
        snapshots.eraseSource(row.id)
        failpoint(aniyomi.domain.sync.causal.PersistencePoint.SNAPSHOT_ACTIVATE)
        return job(store, snapshots, row(snapshots, row.id))
    }

    fun export(store: SyncStore, snapshots: SnapshotStore, id: String, isCurrent: () -> Boolean): SnapshotArtifact {
        check(isCurrent()) { "Snapshot context expired" }
        val row = row(snapshots, id)
        require(row.phase in setOf(SnapshotPhase.VERIFIED, SnapshotPhase.REVIEW, SnapshotPhase.ACTIVE))
        verify(store, snapshots, row)
        check(isCurrent()) { "Snapshot context expired" }
        return SnapshotArtifact(row.manifest.copyOf(), snapshots.chunks(id).map { it.second.copyOf() })
    }

    fun import(
        store: SyncStore,
        snapshots: SnapshotStore,
        artifact: SnapshotArtifact,
        admission: SnapshotAdmission,
        isCurrent: () -> Boolean,
    ): SnapshotJob {
        check(isCurrent()) { "Snapshot context expired" }
        require(artifact.manifest.size <= MAX_MANIFEST && artifact.chunks.size <= MAX_CHUNKS)
        require(artifact.chunks.all { it.size <= CHUNK_BYTES })
        val manifestBytes = artifact.manifest.copyOf()
        val decoded = json.decodeFromString<SnapshotManifest>(manifestBytes.toString(Charsets.UTF_8))
        require(decoded.createdAt <= clock() && decoded.expiresAt > clock()) { "Snapshot retention expired" }
        require(admission.authorityId.length in 1..128 && admission.proof.length in 1..4096)
        val row = SnapshotRow(
            decoded.snapshotId,
            manifestBytes,
            null,
            SnapshotPhase.CAPTURED,
            true,
            decoded.expiresAt,
            0,
            admission,
        )
        val value = manifest(row)
        require(admissionVerifier.verify(value, hash(manifestBytes), admission)) { "Untrusted snapshot admission" }
        require(value.barrierIds.containsAll(barriers(store))) { "Snapshot privacy frontier differs; rebuild required" }
        validateChunks(value, artifact.chunks.mapIndexed { index, bytes -> index.toLong() to bytes }, true)
        val existing = snapshots.rows().find { it.id == row.id }
        if (existing != null) {
            require(existing.manifest.contentEquals(manifestBytes) && existing.imported)
            verify(store, snapshots, existing)
            return job(store, snapshots, existing)
        }
        require(snapshots.rows().count { it.phase != SnapshotPhase.INVALID } < 8)
        snapshots.insert(row)
        artifact.chunks.forEachIndexed { index, bytes -> snapshots.chunk(row.id, index.toLong(), bytes.copyOf()) }
        verify(store, snapshots, row)
        snapshots.phase(row.id, SnapshotPhase.VERIFIED)
        failpoint(aniyomi.domain.sync.causal.PersistencePoint.SNAPSHOT_VERIFY)
        check(isCurrent()) { "Snapshot context expired" }
        return job(store, snapshots, row(snapshots, row.id))
    }

    companion object {
        private const val HEX = "0123456789abcdef"
        private const val CHUNK_BYTES = 65536
        private const val MAX_BYTES = 33554432
        private const val MAX_EVENTS = 100000
        private const val MAX_CHUNKS = MAX_BYTES / CHUNK_BYTES
        private const val MAX_MANIFEST = 1048576
        private const val LOCAL_RETENTION_MS = 3600000L
        private val CAPABILITIES = setOf("event-log-v1", "privacy-controls-v1")
    }
}
