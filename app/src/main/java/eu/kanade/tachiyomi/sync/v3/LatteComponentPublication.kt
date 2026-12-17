package eu.kanade.tachiyomi.sync.v3

import aniyomi.domain.sync.causal.Stack
import eu.kanade.tachiyomi.data.backup.cloud.CloudBackupComponent
import eu.kanade.tachiyomi.data.backup.cloud.CloudBackupComponentRef
import eu.kanade.tachiyomi.data.backup.cloud.CloudBackupConflict
import eu.kanade.tachiyomi.data.backup.cloud.CloudBackupKind
import eu.kanade.tachiyomi.data.backup.cloud.ref
import eu.kanade.tachiyomi.data.backup.cloud.shouldPublishBackupComponent
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import java.io.File

internal data class LattePendingComponentPublication(val request: JsonObject, val authority: JsonObject)

internal interface LatteComponentPublicationStore {
    fun read(): LattePendingComponentPublication?
    fun write(publication: LattePendingComponentPublication)
    fun clear()
}

internal class LatteAtomicComponentPublicationStore(
    directory: File,
    namespace: String,
    private val onWrite: ((String, Int) -> Unit)? = null,
    private val snapshotIO: LatteBaselineSnapshotIO = AndroidLatteBaselineSnapshotIO,
) : LatteComponentPublicationStore {
    private val file = File(directory, "$namespace-pending-components")

    override fun read(): LattePendingComponentPublication? {
        val bytes = snapshotIO.read(file) ?: return null
        val value = Json.parseToJsonElement(bytes.decodeToString()).jsonObject
        return LattePendingComponentPublication(
            value.getValue("request").jsonObject,
            value.getValue("authority").jsonObject,
        )
    }

    override fun write(publication: LattePendingComponentPublication) {
        val bytes = buildJsonObject {
            put("request", publication.request)
            put("authority", publication.authority)
        }.toString().encodeToByteArray()
        snapshotIO.write(file, bytes)
        onWrite?.invoke("pendingPublication", bytes.size)
    }

    override fun clear() {
        file.delete()
        File(file.path + ".bak").delete()
        File(file.path + ".new").delete()
    }
}

internal class LatteComponentPublication(
    private val components: LatteBackupComponents,
    private val store: LatteComponentPublicationStore,
    private val checkpoint: (Map<CloudBackupComponentRef, List<String>>) -> Unit,
    private val current: () -> Boolean,
    private val metrics: LatteBackupMetrics? = null,
) {
    suspend fun publishSelected(
        state: LatteComponentState,
        payloads: Sequence<CloudBackupComponent>,
        baseline: LatteComponentBaseline,
        reviewed: (CloudBackupComponentRef) -> List<String>? = { null },
        onConflict: ((CloudBackupComponentRef) -> Unit)? = null,
    ) {
        val shared = baseline.read()
        val agreed = linkedMapOf<CloudBackupComponentRef, List<String>>()
        fun checkpointAgreed() {
            if (agreed.isEmpty()) return
            acknowledge(agreed)
            agreed.clear()
        }
        val prepared = payloads.mapNotNull { component ->
            check(current())
            val item = components.prepare(state, component, component.ref)
            val remote = state.descriptors[item.ref]?.hashes
            val changed = try {
                shouldPublishBackupComponent(item.hashes, remote, shared[item.ref], reviewed(item.ref))
            } catch (conflict: CloudBackupConflict) {
                if (onConflict == null) throw conflict
                metrics?.add("componentConflicts")
                onConflict(item.ref)
                return@mapNotNull null
            }
            if (changed) {
                item
            } else {
                metrics?.add("unchangedComponents")
                if (remote == item.hashes) agreed[item.ref] = item.hashes
                if (agreed.size == LatteBackupComponents.MAX_CHANGES) checkpointAgreed()
                null
            }
        }
        components.batches(state, prepared).forEach { batch ->
            checkpointAgreed()
            publish(state, batch, onConflict)
        }
        checkpointAgreed()
        check(current())
        val compactStarted = System.nanoTime()
        try {
            baseline.compact()
        } finally {
            metrics?.add("checkpointNanos", System.nanoTime() - compactStarted)
        }
        check(current())
    }

    suspend fun recover(onConflict: ((CloudBackupComponentRef) -> Unit)? = null) {
        check(current())
        val pending = store.read() ?: return
        require(components.ownsRequest(pending.request)) { "Pending publication belongs to a different installation" }
        val changes = pending.request.publicationChanges()
        val kinds = changes.keys.mapTo(mutableSetOf()) { it.kind }
        val fresh = components.state(kinds)
        requireAuthority(pending.authority, fresh, changes.keys)
        if (changes.all { (ref, hashes) -> fresh.descriptors[ref]?.hashes == hashes }) {
            acknowledge(changes)
            store.clear()
            metrics?.add("recoveredComponents", changes.size.toLong())
            return
        }
        try {
            components.commit(pending.request, current)
            acknowledge(changes)
            store.clear()
            metrics?.add("recoveredComponents", changes.size.toLong())
        } catch (failure: LatteSyncFailure) {
            if (failure.code in setOf("artifact-unavailable", "not-found")) {
                store.clear()
                return
            }
            if (failure.code !in RECONCILABLE) throw failure
            val latest = components.state(kinds)
            requireAuthority(pending.authority, latest, changes.keys)
            val confirmed = changes.filter { (ref, hashes) -> latest.descriptors[ref]?.hashes == hashes }
            if (confirmed.isNotEmpty()) acknowledge(confirmed)
            store.clear()
            val raw = pending.request.getValue("changes").jsonArray.map { it.jsonObject }
            val remaining = raw.filter { change -> change.reference() !in confirmed }
            val safe = remaining.filter { change ->
                val original = change["baseRevision"]?.jsonPrimitive?.content
                latest.descriptors[change.reference()]?.revision == original
            }
            val conflicted = remaining - safe.toSet()
            if (conflicted.isNotEmpty() && onConflict == null) throw CloudBackupConflict()
            conflicted.forEach { onConflict?.invoke(it.reference()) }
            if (safe.isNotEmpty()) {
                val prepared = safe.map { change ->
                    val ref = change.reference()
                    LattePreparedComponent(
                        null,
                        ref,
                        changes.getValue(ref),
                        latest.permission(ref.kind),
                        change,
                    )
                }
                commit(latest, prepared, onConflict)
            }
        }
    }

    suspend fun publish(
        state: LatteComponentState,
        changes: List<LattePreparedComponent>,
        onConflict: ((CloudBackupComponentRef) -> Unit)? = null,
    ) {
        check(current())
        components.upload(changes, current)
        commit(state, changes, onConflict)
    }

    private suspend fun commit(
        state: LatteComponentState,
        changes: List<LattePreparedComponent>,
        onConflict: ((CloudBackupComponentRef) -> Unit)?,
    ) {
        check(current())
        require(changes.size in 1..LatteBackupComponents.MAX_CHANGES)
        val body = components.publicationRequest(state, changes)
        require(body.encodedSize() <= LatteBackupComponents.MAX_REQUEST_BYTES)
        store.write(LattePendingComponentPublication(body, state.publicationAuthority()))
        try {
            components.commit(body, current)
        } catch (failure: LatteSyncFailure) {
            if (failure.code !in setOf("component-conflict", "binding-conflict")) throw failure
            store.clear()
            if (onConflict == null) throw failure
            val latest = components.state(changes.mapTo(mutableSetOf()) { it.ref.kind })
            requireAuthority(state.publicationAuthority(), latest, changes.mapTo(mutableSetOf()) { it.ref })
            val agreed = changes.filter { latest.descriptors[it.ref]?.hashes == it.hashes }
            if (agreed.isNotEmpty()) acknowledge(agreed.associate { it.ref to it.hashes })
            val remaining = changes - agreed.toSet()
            val divergent = remaining.filter {
                latest.descriptors[it.ref]?.revision !=
                    state.descriptors[it.ref]?.revision
            }
            divergent.forEach {
                metrics?.add("componentConflicts")
                onConflict(it.ref)
            }
            val unchanged = remaining - divergent.toSet()
            if (unchanged.isEmpty()) return
            if (agreed.isNotEmpty() || divergent.isNotEmpty()) {
                commit(state, unchanged, onConflict)
            } else if (unchanged.size == 1) {
                metrics?.add("componentConflicts")
                onConflict(unchanged.single().ref)
            } else {
                val middle = unchanged.size / 2
                commit(state, unchanged.take(middle), onConflict)
                commit(state, unchanged.drop(middle), onConflict)
            }
            return
        }
        acknowledge(changes.associate { it.ref to it.hashes })
        store.clear()
    }

    private fun acknowledge(changes: Map<CloudBackupComponentRef, List<String>>) {
        check(current())
        checkpoint(changes)
        check(current())
        metrics?.add("confirmedComponents", changes.size.toLong())
    }

    private fun requireAuthority(
        expected: JsonObject,
        latest: LatteComponentState,
        references: Collection<CloudBackupComponentRef>,
    ) {
        check(current())
        val actual = latest.publicationAuthority()
        val permissionChanged = references.any { ref ->
            !latest.enabled(ref.kind) ||
                ref.kind in LatteComponentState.OPT_INS &&
                expected.getValue("permissions").jsonObject[ref.kind.name] !=
                actual.getValue("permissions").jsonObject[ref.kind.name]
        }
        if (JsonObject(expected - "permissions") != JsonObject(actual - "permissions") || permissionChanged) {
            store.clear()
            throw LatteSyncFailure("privacy-changed")
        }
    }

    companion object {
        private val RECONCILABLE = setOf("component-conflict", "binding-conflict", "privacy-changed")
    }
}

private fun JsonObject.reference() = CloudBackupComponentRef(CloudBackupKind.valueOf(string("kind")), string("key"))

private fun JsonObject.publicationChanges(): Map<CloudBackupComponentRef, List<String>> =
    getValue("changes").jsonArray.also { require(it.size in 1..LatteBackupComponents.MAX_CHANGES) }.associate { raw ->
        val change = raw.jsonObject
        CloudBackupComponentRef(CloudBackupKind.valueOf(change.string("kind")), change.string("key")) to
            change.getValue("blocks").jsonArray.map { it.jsonObject.string("sha256") }
    }.also { require(it.size == getValue("changes").jsonArray.size) }

private fun LatteComponentState.publicationAuthority(): JsonObject = buildJsonObject {
    put("environment", value.string("environment"))
    put("recoveryGeneration", value.string("recoveryGeneration"))
    put(
        "scopes",
        JsonArray(
            Stack.entries.map { stack ->
                val scope = scope(stack)
                buildJsonObject {
                    put("stack", stack.name)
                    put("scopeId", scope.scopeId)
                    put("epoch", scope.epoch)
                    put("privacyGeneration", scope.privacyGeneration)
                    put("collectionId", scope.collectionId)
                    put("dataEpoch", scope.dataEpoch)
                }
            },
        ),
    )
    put("permissions", value.getValue("controls"))
}
