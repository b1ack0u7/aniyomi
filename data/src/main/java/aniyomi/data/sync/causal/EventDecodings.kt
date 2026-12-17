package aniyomi.data.sync.causal

import aniyomi.domain.sync.causal.StoredOperation
import aniyomi.domain.sync.causal.SyncState

internal data class EventProjection(
    val operationId: String,
    val bytes: ByteArray,
    val originalHash: String,
    val status: String,
)

internal data class SyncStateCacheKey(
    val syncRevision: Long,
    val controlFingerprint: String,
)

internal class SyncStateCache {
    private var entry: Pair<SyncStateCacheKey, SyncState>? = null

    @Synchronized
    fun get(key: SyncStateCacheKey): SyncState? = entry?.takeIf { it.first == key }?.second

    @Synchronized
    fun put(key: SyncStateCacheKey, state: SyncState) {
        val current = entry
        if (current == null || key.syncRevision >= current.first.syncRevision) {
            entry = key to state
        }
    }

    @Synchronized
    fun clear() {
        entry = null
    }
}

internal class EventDecodings(
    private val maxEntries: Int = MAX_ENTRIES,
    private val maxEncodedBytes: Long = MAX_ENCODED_BYTES,
) {
    private class Entry(val bytes: ByteArray, val event: Event)

    private val entries = LinkedHashMap<String, Entry>(16, 0.75f, true)
    private var encodedBytes = 0L

    fun decode(rows: List<EventProjection>): List<Event> = decodeAll(rows) {}

    // Full scans prune absent rows and avoid evicting earlier rows of the same scan (prevents LRU scan thrashing).
    fun decodeAll(rows: List<EventProjection>, checkCurrent: () -> Unit): List<Event> {
        val currentIds = rows.mapTo(HashSet(rows.size * 2)) { it.operationId }
        pruneNotIn(currentIds)
        return rows.map {
            checkCurrent()
            decodeInternal(it, evict = false)
        }
    }

    fun decode(row: EventProjection): Event = decodeInternal(row, evict = true)

    @Synchronized
    private fun pruneNotIn(currentIds: Set<String>) {
        val iterator = entries.entries.iterator()
        while (iterator.hasNext()) {
            val entry = iterator.next()
            if (entry.key !in currentIds) {
                encodedBytes -= entry.value.bytes.size
                iterator.remove()
            }
        }
    }

    @Synchronized
    private fun decodeInternal(row: EventProjection, evict: Boolean): Event {
        val previous = entries[row.operationId]
        if (previous != null &&
            previous.event.originalHash == row.originalHash &&
            previous.event.status == row.status &&
            previous.bytes.contentEquals(row.bytes)
        ) {
            return previous.event
        }
        entries.remove(row.operationId)?.let { encodedBytes -= it.bytes.size }
        val bytes = row.bytes.copyOf()
        val event = Event(StoredOperation.decode(bytes), row.originalHash, row.status)
        if (maxEntries > 0 && bytes.size.toLong() <= maxEncodedBytes) {
            if (evict) {
                val iterator = entries.entries.iterator()
                while (
                    (entries.size >= maxEntries || encodedBytes + bytes.size > maxEncodedBytes) &&
                    iterator.hasNext()
                ) {
                    val eldest = iterator.next()
                    encodedBytes -= eldest.value.bytes.size
                    iterator.remove()
                }
            }
            if (entries.size < maxEntries && encodedBytes + bytes.size <= maxEncodedBytes) {
                entries[row.operationId] = Entry(bytes, event)
                encodedBytes += bytes.size
            }
        }
        return event
    }

    @Synchronized
    fun clear() {
        entries.clear()
        encodedBytes = 0L
    }

    private companion object {
        const val MAX_ENTRIES = 16_384
        const val MAX_ENCODED_BYTES = 16L * 1024 * 1024
    }
}
