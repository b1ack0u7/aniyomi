package tachiyomi.core.common.preference

import android.content.SharedPreferences
import java.util.UUID
import java.util.WeakHashMap

internal object PreferenceRestoreProtection {
    private const val OWNER = "__APP_STATE_restore_owner_v1_"
    private const val REVISION = "__APP_STATE_restore_revision_v1_"
    private val restoring = ThreadLocal<Boolean>()
    private val protectedKeys = WeakHashMap<SharedPreferences, Set<String>>()

    fun observe(preferences: SharedPreferences) = synchronized(CategoryPreferenceWitness.lock) {
        protectedKeys[preferences] = preferences.all.orEmpty().keys.filter { it.startsWith(OWNER) }
            .map { it.removePrefix(OWNER) }.toSet()
    }

    fun capture(preferences: SharedPreferences, jobId: String, keys: Set<String>): Map<String, String> {
        if (keys.isEmpty()) return emptyMap()
        val values = preferences.all.orEmpty()
        require(keys.none { Preference.isAppState(it) })
        check(keys.all { values[OWNER + it] == null || values[OWNER + it] == jobId }) {
            "Another restoration is protecting these settings"
        }
        val revisions = keys.associateWith { values[REVISION + it] as? String ?: UUID.randomUUID().toString() }
        val editor = preferences.edit()
        revisions.forEach { (key, revision) ->
            editor.putString(OWNER + key, jobId)
            editor.putString(REVISION + key, revision)
        }
        check(editor.commit()) { "Restoration settings protection could not be saved" }
        observe(preferences)
        return revisions
    }

    fun unchanged(preferences: SharedPreferences, jobId: String, key: String, revision: String): Boolean {
        val values = preferences.all.orEmpty()
        return values[OWNER + key] == jobId && values[REVISION + key] == revision
    }

    fun release(preferences: SharedPreferences, jobId: String) {
        val owned = preferences.all.orEmpty().filter { (key, value) -> key.startsWith(OWNER) && value == jobId }
        if (owned.isEmpty()) return
        val editor = preferences.edit()
        owned.keys.forEach { key ->
            editor.remove(key)
            editor.remove(REVISION + key.removePrefix(OWNER))
        }
        check(editor.commit()) { "Restoration settings protection could not be released" }
        observe(preferences)
    }

    fun writing(preferences: SharedPreferences, key: String, editor: SharedPreferences.Editor): Boolean {
        if (restoring.get() == true || key !in protectedKeys[preferences].orEmpty()) return false
        editor.putString(REVISION + key, UUID.randomUUID().toString())
        return true
    }

    fun <T> restoring(block: () -> T): T {
        val previous = restoring.get()
        restoring.set(true)
        return try {
            block()
        } finally {
            restoring.set(previous)
        }
    }
}
