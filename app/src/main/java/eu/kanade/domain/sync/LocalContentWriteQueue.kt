package eu.kanade.domain.sync

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import logcat.LogPriority
import tachiyomi.core.common.util.system.logcat

/** Accepted local writes outlive the viewer, run in order and finish before its sessions are released. */
internal class LocalContentWriteQueue(dispatcher: CoroutineDispatcher = Dispatchers.IO) {
    private class Write(
        val block: suspend CoroutineScope.() -> Unit,
        val coalesceKey: Any?,
        val closes: Boolean = false,
    ) {
        val waiters = mutableListOf(CompletableDeferred<Unit>())
        val result: CompletableDeferred<Unit> get() = waiters.first()
    }

    private val lock = Any()
    private val pending = ArrayDeque<Write>()
    private val wakeups = Channel<Unit>(Channel.CONFLATED)
    private val scope = CoroutineScope(SupervisorJob() + dispatcher)
    private var closing: CompletableDeferred<Unit>? = null

    init {
        scope.launch {
            try {
                while (true) {
                    val write = nextWrite() ?: run {
                        wakeups.receiveCatching().getOrNull() ?: break
                        continue
                    }
                    try {
                        coroutineScope { write.block(this) }
                        write.waiters.forEach { it.complete(Unit) }
                    } catch (error: Throwable) {
                        write.waiters.forEach { it.completeExceptionally(error) }
                        if (!isActive) throw error
                        logcat(LogPriority.ERROR, error) { "Could not persist a viewer content write" }
                    }
                    if (write.closes) break
                }
            } finally {
                wakeups.close()
                scope.cancel()
            }
        }
    }

    private fun nextWrite(): Write? = synchronized(lock) {
        pending.removeFirstOrNull()
    }

    /**
     * Enqueues a write. A non-null [coalesceKey] replaces only an adjacent pending tail write with the
     * same key so barriers (deliberate seeks, completions, marks, other items) keep strict FIFO order.
     */
    fun launch(
        coalesceKey: Any? = null,
        block: suspend CoroutineScope.() -> Unit,
    ): Job = synchronized(lock) {
        if (closing != null) return Job().also { it.cancel() }
        val write = Write(block, coalesceKey)
        val tail = pending.lastOrNull()
        if (coalesceKey != null && tail != null && !tail.closes && tail.coalesceKey == coalesceKey) {
            pending.removeLast()
            write.waiters.addAll(tail.waiters)
        }
        pending.addLast(write)
        wakeups.trySend(Unit)
        write.result
    }

    fun close(afterWrites: suspend () -> Unit): Job = synchronized(lock) {
        closing?.let { return it }
        val write = Write({ afterWrites() }, coalesceKey = null, closes = true)
        closing = write.result
        pending.addLast(write)
        wakeups.trySend(Unit)
        write.result
    }
}
