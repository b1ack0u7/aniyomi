package aniyomi.data.sync.causal

import data.SyncQueries as MangaSyncQueries
import data.SyncSecondaryQueries as MangaSyncSecondaryQueries
import dataanime.SyncQueries as AnimeSyncQueries
import dataanime.SyncSecondaryQueries as AnimeSyncSecondaryQueries

data class SyncBindingSnapshot(
    val collectionId: String,
    val dataEpoch: String,
    val entityKind: String,
    val stableId: String,
    val localId: Long?,
    val sourceId: Long?,
    val parentStableId: String?,
    val urlFingerprint: String,
) {
    // Matches the pre-F-11 SQLDelight Sync_binding data-class toString() for cross-query proofs.
    override fun toString(): String =
        "Sync_binding(" +
            "collection_id=$collectionId, " +
            "data_epoch=$dataEpoch, " +
            "entity_kind=$entityKind, " +
            "stable_id=$stableId, " +
            "local_id=$localId, " +
            "source_id=$sourceId, " +
            "parent_stable_id=$parentStableId, " +
            "url_fingerprint=$urlFingerprint)"
}

fun MangaSyncQueries.getBindingSnapshotsForLocal(entityKind: String, localId: Long): List<SyncBindingSnapshot> =
    getBindingsForLocal(entityKind, localId, ::SyncBindingSnapshot).executeAsList()

fun AnimeSyncQueries.getBindingSnapshotsForLocal(entityKind: String, localId: Long): List<SyncBindingSnapshot> =
    getBindingsForLocal(entityKind, localId, ::SyncBindingSnapshot).executeAsList()

fun MangaSyncSecondaryQueries.rowBindingSnapshots(kind: String, localIds: Collection<Long>): List<SyncBindingSnapshot> =
    rowBindings(kind, localIds, ::SyncBindingSnapshot).executeAsList()

fun AnimeSyncSecondaryQueries.rowBindingSnapshots(kind: String, localIds: Collection<Long>): List<SyncBindingSnapshot> =
    rowBindings(kind, localIds, ::SyncBindingSnapshot).executeAsList()
