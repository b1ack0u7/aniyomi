package eu.kanade.domain.sync

import aniyomi.domain.sync.causal.Stack
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong

class TrackerIncomingOwner internal constructor(
    private val activateOwner: () -> Boolean,
    private val current: () -> Boolean,
) {
    val isCurrent get() = current()
    fun activate(): Boolean = activateOwner()
}

object TrackerIncomingOwners {
    private data class Key(val stack: Stack, val parentId: Long, val trackerId: Long)
    private class Owners {
        val sequence = AtomicLong()
        var active = 0L
    }
    private val owners = ConcurrentHashMap<Key, Owners>()
    fun reserve(stack: Stack, parentId: Long, trackerId: Long): TrackerIncomingOwner {
        val values = owners.computeIfAbsent(Key(stack, parentId, trackerId)) { Owners() }
        val ticket = values.sequence.incrementAndGet()
        return TrackerIncomingOwner(
            activateOwner = {
                synchronized(values) {
                    if (values.active > ticket) {
                        false
                    } else {
                        values.active = ticket
                        true
                    }
                }
            },
            current = { synchronized(values) { values.active == ticket } },
        )
    }

    fun begin(stack: Stack, parentId: Long, trackerId: Long): TrackerIncomingOwner =
        reserve(stack, parentId, trackerId).also { check(it.activate()) }
}
