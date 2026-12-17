package eu.kanade.tachiyomi.ui.library

import java.lang.ref.ReferenceQueue
import java.lang.ref.WeakReference

/** Values must not reference their key; observations live only as long as the rendered row or callback. */
internal class WeakIdentityMap<K : Any, V : Any> {
    private class Key<T : Any>(value: T, queue: ReferenceQueue<T>? = null) : WeakReference<T>(value, queue) {
        private val hash = System.identityHashCode(value)

        override fun hashCode(): Int = hash

        override fun equals(other: Any?): Boolean {
            if (this === other) return true
            val value = get() ?: return false
            return other is Key<*> && value === other.get()
        }
    }

    private val queue = ReferenceQueue<K>()
    private val values = mutableMapOf<Key<K>, V>()

    @Suppress("UNCHECKED_CAST")
    private fun discardCollected() {
        while (true) {
            val key = queue.poll() as Key<K>? ?: return
            values.remove(key)
        }
    }

    @Synchronized
    operator fun get(key: K): V? {
        discardCollected()
        return values[Key(key)]
    }

    @Synchronized
    operator fun set(key: K, value: V) {
        discardCollected()
        values[Key(key, queue)] = value
    }

    @Synchronized
    fun clear() {
        values.clear()
        while (queue.poll() != null) Unit
    }
}
