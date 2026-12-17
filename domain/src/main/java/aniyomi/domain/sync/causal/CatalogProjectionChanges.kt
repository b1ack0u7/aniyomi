package aniyomi.domain.sync.causal

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

/** Wakeups are hints; unmatched catalogue rows and causal state remain the durable work. */
object CatalogProjectionChanges {
    private val revisions = MutableStateFlow(Stack.entries.associateWith { 0L })
    val changes = revisions.asStateFlow()
    private val dirty = Stack.entries.associateWith { mutableSetOf<Long>() }
    private val all = mutableSetOf<Stack>()

    @Synchronized
    fun changed(stack: Stack, parentIds: Set<Long>? = null) {
        if (parentIds == null) all += stack else dirty.getValue(stack).addAll(parentIds)
        if (dirty.getValue(stack).size > 512 || stack in all) {
            all += stack
            dirty.getValue(stack).clear()
        }
        revisions.value = revisions.value + (stack to revisions.value.getValue(stack) + 1)
    }

    @Synchronized
    fun takeParents(stack: Stack): Set<Long>? {
        val pending = if (all.remove(stack)) null else dirty.getValue(stack).toSet()
        dirty.getValue(stack).clear()
        return pending
    }
}
