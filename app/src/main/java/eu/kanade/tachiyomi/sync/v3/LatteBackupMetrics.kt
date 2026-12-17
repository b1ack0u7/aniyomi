package eu.kanade.tachiyomi.sync.v3

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

internal class LatteBackupMetrics {
    private val active = AtomicReference<Session?>()

    fun begin() {
        check(active.compareAndSet(null, Session()))
    }

    fun add(name: String, value: Long = 1) {
        active.get()?.counts?.getOrPut(name) { AtomicLong() }?.addAndGet(value)
    }

    fun persistence(kind: String, bytes: Int) {
        add("${kind}Writes")
        add("${kind}Bytes", bytes.toLong())
    }

    fun encoded(kind: eu.kanade.tachiyomi.data.backup.cloud.CloudBackupKind, bytes: Int) {
        add("encodedComponents")
        add("encoded${kind.name}")
        add("encodedBytes", bytes.toLong())
    }

    suspend fun <T> timed(name: String, block: suspend () -> T): T {
        val start = System.nanoTime()
        return try {
            block()
        } finally {
            add("${name}Nanos", System.nanoTime() - start)
        }
    }

    fun uploadStarted() {
        val session = active.get() ?: return
        val running = session.uploads.incrementAndGet()
        session.maximumUploads.updateAndGet { maxOf(it, running) }
    }

    fun uploadFinished() {
        active.get()?.uploads?.decrementAndGet()
    }

    fun finish(success: Boolean): JsonObject {
        val session = checkNotNull(active.getAndSet(null))
        return buildJsonObject {
            put("success", success)
            put("elapsedNanos", System.nanoTime() - session.started)
            put("maximumUploadRequests", session.maximumUploads.get())
            put("counts", JsonObject(session.counts.toSortedMap().mapValues { JsonPrimitive(it.value.get()) }))
        }
    }

    private class Session {
        val started = System.nanoTime()
        val counts = ConcurrentHashMap<String, AtomicLong>()
        val uploads = AtomicLong()
        val maximumUploads = AtomicLong()
    }
}
