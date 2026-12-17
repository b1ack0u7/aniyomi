package eu.kanade.domain.sync

import java.util.concurrent.atomic.AtomicReference

internal class LibrarySyncTransportFence {
    private class Generation(val closed: Boolean = false)

    private val generation = AtomicReference(Generation())
    val closed: Boolean get() = generation.get().closed

    fun invalidate() {
        generation.updateAndGet { if (it.closed) it else Generation() }
    }

    fun close() {
        generation.set(Generation(closed = true))
    }

    fun capture(): () -> Boolean {
        val expected = generation.get()
        return { !expected.closed && generation.get() === expected }
    }
}
