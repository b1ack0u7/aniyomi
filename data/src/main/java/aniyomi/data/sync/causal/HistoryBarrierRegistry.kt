package aniyomi.data.sync.causal

import aniyomi.domain.sync.causal.Stack
import aniyomi.domain.sync.causal.SyncScope
import kotlinx.coroutines.sync.Mutex
import java.lang.ref.ReferenceQueue
import java.lang.ref.WeakReference

internal class HistoryBarrierState {
    val projectionMigration = Mutex()
    val eventDecodings = EventDecodings()
    val stateCache = SyncStateCache()
    val conflictSummaryCache = ConflictSummaryCache()
    val controlCache = ControlSnapshotCache()
    val backupProjectionCache = BackupImportProjectionCache()

    @Volatile
    var materializedRemoteRevision: String? = null

    @Volatile
    var scrubEpoch: Long = 0L
        private set

    private val scrubbedBarriersByAliasKey = LinkedHashMap<String, MutableSet<String>>()

    @Synchronized
    fun needsIncorporationHistoryScrub(aliasKey: String, barrierIds: Set<String>): Boolean {
        if (barrierIds.isEmpty()) return false
        val scrubbed = scrubbedBarriersByAliasKey[aliasKey] ?: return true
        return !scrubbed.containsAll(barrierIds)
    }

    @Synchronized
    fun recordIncorporationHistoryScrubbed(aliasKey: String, barrierIds: Set<String>, expectedEpoch: Long) {
        if (expectedEpoch != scrubEpoch || barrierIds.isEmpty()) return
        if (aliasKey !in scrubbedBarriersByAliasKey && scrubbedBarriersByAliasKey.size >= 8) {
            scrubbedBarriersByAliasKey.clear()
        }
        scrubbedBarriersByAliasKey.getOrPut(aliasKey) { HashSet() }.addAll(barrierIds)
    }

    @Synchronized
    fun invalidateIncorporationHistoryScrub() {
        scrubEpoch++
        scrubbedBarriersByAliasKey.clear()
    }

    private var mutations = 0
    private var revision = 0L
    val generation: Long
        get() = synchronized(this) { if (mutations != 0) -1L else revision }

    @Synchronized
    fun begin() {
        mutations++
        revision++
    }

    @Synchronized
    fun end() {
        revision++
        mutations--
    }
}

internal object HistoryBarrierRegistry {
    private data class Key(val collectionId: String, val dataEpoch: String, val stack: Stack)
    private class HandlerReference(
        handler: Any,
        queue: ReferenceQueue<Any>? = null,
    ) : WeakReference<Any>(handler, queue) {
        private val identity = System.identityHashCode(handler)
        override fun hashCode() = identity
        override fun equals(other: Any?) = this === other ||
            other is HandlerReference &&
            get()?.let { it === other.get() } == true
    }
    private val queue = ReferenceQueue<Any>()
    private val handlers = mutableMapOf<HandlerReference, MutableMap<Key, HistoryBarrierState>>()

    @Synchronized
    fun state(handler: Any, scope: SyncScope, stack: Stack): HistoryBarrierState {
        while (true) {
            val expired = queue.poll() ?: break
            if (expired is HandlerReference) handlers.remove(expired)
        }
        val reference = HandlerReference(handler)
        val scopes = handlers[reference] ?: mutableMapOf<Key, HistoryBarrierState>().also {
            handlers[HandlerReference(handler, queue)] = it
        }
        return scopes.getOrPut(Key(scope.collectionId, scope.dataEpoch, stack)) { HistoryBarrierState() }
    }
}
