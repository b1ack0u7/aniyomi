package aniyomi.data.sync.causal

import aniyomi.domain.sync.causal.SnapshotAdmission
import aniyomi.domain.sync.causal.SnapshotPhase
import aniyomi.domain.sync.causal.SyncScope
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import tachiyomi.mi.data.AnimeDatabase

internal class AnimeSnapshotStore(private val db: AnimeDatabase, private val scope: SyncScope) : SnapshotStore {
    private val q get() = db.syncSnapshotsQueries
    override fun rows() = q.getJobs(scope.collectionId, scope.dataEpoch, scope.deviceId).executeAsList().map {
        SnapshotRow(
            it.snapshot_id, it.manifest, null, SnapshotPhase.valueOf(it.phase),
            it.imported != 0L, it.expires_at, it.generation,
            it.admission_authority?.let { authority ->
                SnapshotAdmission(authority, requireNotNull(it.admission_proof))
            },
            it.activated_checkpoint?.let { checkpoint -> Json.decodeFromString<Map<String, Long>>(checkpoint) },
        )
    }
    override fun row(id: String) = q.getJob(scope.collectionId, scope.dataEpoch, scope.deviceId, id)
        .executeAsOneOrNull()?.let {
            SnapshotRow(
                it.snapshot_id, it.manifest, it.source, SnapshotPhase.valueOf(it.phase),
                it.imported != 0L, it.expires_at, it.generation,
                it.admission_authority?.let { authority ->
                    SnapshotAdmission(authority, requireNotNull(it.admission_proof))
                },
                it.activated_checkpoint?.let { checkpoint -> Json.decodeFromString<Map<String, Long>>(checkpoint) },
            )
        }
    override fun insert(row: SnapshotRow) = q.insertJob(
        scope.collectionId, scope.dataEpoch, row.id, scope.deviceId,
        row.manifest, row.source, row.phase.name, if (row.imported) 1L else 0L, row.expiresAt,
        row.admission?.authorityId, row.admission?.proof,
    )
    override fun chunks(id: String) = q.getChunks(scope.collectionId, scope.dataEpoch, id).executeAsList()
        .map { it.chunk_index to it.bytes }
    override fun chunkCount(id: String) = q.countChunks(scope.collectionId, scope.dataEpoch, id).executeAsOne()
    override fun chunk(id: String, index: Long, bytes: ByteArray) =
        q.insertChunk(scope.collectionId, scope.dataEpoch, id, index, bytes)
    override fun phase(id: String, phase: SnapshotPhase, generation: Long, checkpoint: Map<String, Long>?) =
        q.setPhase(
            phase.name,
            generation,
            checkpoint?.let { Json.encodeToString(it) },
            scope.collectionId,
            scope.dataEpoch,
            id,
        )
    override fun eraseSource(id: String) = q.eraseSource(scope.collectionId, scope.dataEpoch, id)
    override fun invalidate(id: String) {
        q.invalidateJob(scope.collectionId, scope.dataEpoch, id)
        q.eraseJobChunks(scope.collectionId, scope.dataEpoch, id)
    }
}
