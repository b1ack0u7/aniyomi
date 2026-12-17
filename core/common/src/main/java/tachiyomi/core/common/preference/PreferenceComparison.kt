package tachiyomi.core.common.preference

import android.content.SharedPreferences
import java.util.WeakHashMap

/** Used under the preference write lock to detect a change followed by a return to the same value. */
internal object PreferenceComparison {
    private val observed = WeakHashMap<SharedPreferences, MutableMap<String, Long>>()
    private val unconfirmed = WeakHashMap<SharedPreferences, MutableSet<String>>()

    fun observe(preferences: SharedPreferences, keys: Set<String>): Map<String, Long> {
        val revisions = observed.getOrPut(preferences, ::mutableMapOf)
        return keys.associateWith { key -> revisions.getOrPut(key) { 0L } }
    }

    fun writing(preferences: SharedPreferences, key: String) {
        val revisions = observed[preferences] ?: return
        revisions[key]?.let { revisions[key] = it + 1 }
    }

    fun unconfirmed(preferences: SharedPreferences, keys: Set<String>): Set<String> =
        unconfirmed[preferences]?.intersect(keys).orEmpty()

    fun committed(preferences: SharedPreferences, keys: Set<String>, success: Boolean) {
        val pending = unconfirmed.getOrPut(preferences, ::mutableSetOf)
        if (success) pending.removeAll(keys) else pending.addAll(keys)
    }
}
