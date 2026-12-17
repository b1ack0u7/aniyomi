package aniyomi.domain.sync.causal

import java.util.WeakHashMap

/** A source refresh may retire a row after its reader/player has released it. */
object CatalogSessionRetention {
    private data class Key(val stack: Stack, val edition: Long, val item: Long, val generation: Long)
    private val pins = WeakHashMap<Any, Key>()

    @Synchronized
    internal fun retain(stack: Stack, edition: Long, item: Long, generation: Long): () -> Unit {
        val token = Any()
        if (item > 0 && generation == ContentSessions.providerGeneration) {
            pins[token] = Key(stack, edition, item, generation)
        }
        return {
            synchronized(this) {
                pins.remove(token)
                Unit
            }
        }
    }

    @Synchronized
    fun isInUse(stack: Stack, edition: Long, item: Long): Boolean =
        pins.values.any { it == Key(stack, edition, item, ContentSessions.providerGeneration) }

    @Synchronized
    internal fun clear() = pins.clear()
}
