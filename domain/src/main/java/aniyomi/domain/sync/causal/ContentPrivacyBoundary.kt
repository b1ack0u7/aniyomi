package aniyomi.domain.sync.causal

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

/** Privacy mode changes invalidate callbacks synchronously, before conflated UI flows can lose a transition. */
object ContentPrivacyBoundary {
    private val revision = AtomicLong()
    private val transitions = AtomicInteger()
    private val revisions = MutableStateFlow(0L)
    val changes = revisions.asStateFlow()
    val generation: Long get() = revision.get()
    val isChanging: Boolean get() = transitions.get() != 0

    fun invalidate() {
        val next = revision.incrementAndGet()
        revisions.update { maxOf(it, next) }
    }

    fun <T> change(block: () -> T): T {
        transitions.incrementAndGet()
        return try {
            invalidate()
            block()
        } finally {
            transitions.decrementAndGet()
            invalidate()
        }
    }
}
