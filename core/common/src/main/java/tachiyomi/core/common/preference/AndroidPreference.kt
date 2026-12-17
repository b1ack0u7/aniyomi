package tachiyomi.core.common.preference

import android.content.SharedPreferences
import android.content.SharedPreferences.Editor
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.onStart
import kotlinx.coroutines.flow.stateIn
import tachiyomi.core.common.util.system.logcat

sealed class AndroidPreference<T>(
    private val preferences: SharedPreferences,
    private val keyFlow: Flow<String?>,
    private val key: String,
    private val defaultValue: T,
    private val protectCategoryReferences: Boolean = true,
) : Preference<T> {

    private val categoryWitness = if (protectCategoryReferences) CategoryPreferenceWitness.capture(key) else null
    private val categoryContext = if (categoryWitness == null) null else CategoryPreferenceWitness.captureContext(key)

    abstract fun read(preferences: SharedPreferences, key: String, defaultValue: T): T

    abstract fun write(key: String, value: T): Editor.() -> Unit

    override fun key(): String {
        return key
    }

    override fun get(): T {
        return try {
            read(preferences, key, defaultValue)
        } catch (e: ClassCastException) {
            logcat { "Invalid value for $key" }
            if (protectCategoryReferences && CategoryPreferenceWitness.capture(key) != null) {
                CategoryPreferenceWitness.onWrite?.invoke(key)
            } else {
                delete()
            }
            defaultValue
        }
    }

    override fun set(value: T) = synchronized(CategoryPreferenceWitness.lock) {
        val proof = if (protectCategoryReferences) {
            CategoryPreferenceWitness.encode(key, value, categoryWitness, categoryContext)
        } else {
            null
        }
        PreferenceComparison.writing(preferences, key)
        if (proof == null) {
            val editor = preferences.edit()
            write(key, value).invoke(editor)
            if (PreferenceRestoreProtection.writing(preferences, key, editor)) {
                check(editor.commit()) { "Settings changed during restoration could not be saved" }
            } else {
                editor.apply()
            }
        } else {
            val editor = preferences.edit()
            write(key, value).invoke(editor)
            editor.putString(CategoryPreferenceWitness.PREFIX + key, proof)
            PreferenceRestoreProtection.writing(preferences, key, editor)
            CategoryPreferenceWitness.commitResult(key, false)
            val committed = try {
                editor.commit()
            } catch (error: Exception) {
                CategoryPreferenceWitness.commitResult(key, false)
                throw error
            }
            CategoryPreferenceWitness.commitResult(key, committed)
            check(committed) { "Category settings could not be saved" }
        }
    }

    override fun isSet(): Boolean {
        return preferences.contains(key)
    }

    override fun delete() = synchronized(CategoryPreferenceWitness.lock) {
        val proof = if (protectCategoryReferences) {
            CategoryPreferenceWitness.encode(key, defaultValue, categoryWitness, categoryContext)
        } else {
            null
        }
        PreferenceComparison.writing(preferences, key)
        if (proof == null) {
            val editor = preferences.edit().remove(key)
            if (PreferenceRestoreProtection.writing(preferences, key, editor)) {
                check(editor.commit()) { "Settings changed during restoration could not be saved" }
            } else {
                editor.apply()
            }
        } else {
            CategoryPreferenceWitness.commitResult(key, false)
            val committed = try {
                val editor = preferences.edit().remove(key).putString(CategoryPreferenceWitness.PREFIX + key, proof)
                PreferenceRestoreProtection.writing(preferences, key, editor)
                editor.commit()
            } catch (error: Exception) {
                CategoryPreferenceWitness.commitResult(key, false)
                throw error
            }
            CategoryPreferenceWitness.commitResult(key, committed)
            check(committed) { "Category settings could not be saved" }
        }
    }

    override fun defaultValue(): T {
        return defaultValue
    }

    override fun changes(): Flow<T> {
        return keyFlow
            .filter { it == key || it == null }
            .onStart { emit("ignition") }
            .map { get() }
            .conflate()
    }

    override fun stateIn(scope: CoroutineScope): StateFlow<T> {
        return changes().stateIn(scope, SharingStarted.Eagerly, get())
    }

    class StringPrimitive(
        preferences: SharedPreferences,
        keyFlow: Flow<String?>,
        key: String,
        defaultValue: String,
        protectCategoryReferences: Boolean = true,
    ) : AndroidPreference<String>(preferences, keyFlow, key, defaultValue, protectCategoryReferences) {
        override fun read(
            preferences: SharedPreferences,
            key: String,
            defaultValue: String,
        ): String {
            return preferences.getString(key, defaultValue) ?: defaultValue
        }

        override fun write(key: String, value: String): Editor.() -> Unit = {
            putString(key, value)
        }
    }

    class LongPrimitive(
        preferences: SharedPreferences,
        keyFlow: Flow<String?>,
        key: String,
        defaultValue: Long,
        protectCategoryReferences: Boolean = true,
    ) : AndroidPreference<Long>(preferences, keyFlow, key, defaultValue, protectCategoryReferences) {
        override fun read(preferences: SharedPreferences, key: String, defaultValue: Long): Long {
            return preferences.getLong(key, defaultValue)
        }

        override fun write(key: String, value: Long): Editor.() -> Unit = {
            putLong(key, value)
        }
    }

    class IntPrimitive(
        preferences: SharedPreferences,
        keyFlow: Flow<String?>,
        key: String,
        defaultValue: Int,
        protectCategoryReferences: Boolean = true,
    ) : AndroidPreference<Int>(preferences, keyFlow, key, defaultValue, protectCategoryReferences) {
        override fun read(preferences: SharedPreferences, key: String, defaultValue: Int): Int {
            return preferences.getInt(key, defaultValue)
        }

        override fun write(key: String, value: Int): Editor.() -> Unit = {
            putInt(key, value)
        }
    }

    class FloatPrimitive(
        preferences: SharedPreferences,
        keyFlow: Flow<String?>,
        key: String,
        defaultValue: Float,
        protectCategoryReferences: Boolean = true,
    ) : AndroidPreference<Float>(preferences, keyFlow, key, defaultValue, protectCategoryReferences) {
        override fun read(preferences: SharedPreferences, key: String, defaultValue: Float): Float {
            return preferences.getFloat(key, defaultValue)
        }

        override fun write(key: String, value: Float): Editor.() -> Unit = {
            putFloat(key, value)
        }
    }

    class BooleanPrimitive(
        preferences: SharedPreferences,
        keyFlow: Flow<String?>,
        key: String,
        defaultValue: Boolean,
        protectCategoryReferences: Boolean = true,
    ) : AndroidPreference<Boolean>(preferences, keyFlow, key, defaultValue, protectCategoryReferences) {
        override fun read(
            preferences: SharedPreferences,
            key: String,
            defaultValue: Boolean,
        ): Boolean {
            return preferences.getBoolean(key, defaultValue)
        }

        override fun write(key: String, value: Boolean): Editor.() -> Unit = {
            putBoolean(key, value)
        }
    }

    class StringSetPrimitive(
        preferences: SharedPreferences,
        keyFlow: Flow<String?>,
        key: String,
        defaultValue: Set<String>,
        protectCategoryReferences: Boolean = true,
    ) : AndroidPreference<Set<String>>(preferences, keyFlow, key, defaultValue, protectCategoryReferences) {
        override fun read(
            preferences: SharedPreferences,
            key: String,
            defaultValue: Set<String>,
        ): Set<String> {
            return preferences.getStringSet(key, defaultValue) ?: defaultValue
        }

        override fun write(key: String, value: Set<String>): Editor.() -> Unit = {
            putStringSet(key, value)
        }
    }

    class Object<T>(
        preferences: SharedPreferences,
        keyFlow: Flow<String?>,
        key: String,
        defaultValue: T,
        val serializer: (T) -> String,
        val deserializer: (String) -> T,
        protectCategoryReferences: Boolean = true,
    ) : AndroidPreference<T>(preferences, keyFlow, key, defaultValue, protectCategoryReferences) {
        override fun read(preferences: SharedPreferences, key: String, defaultValue: T): T {
            return try {
                preferences.getString(key, null)?.let(deserializer) ?: defaultValue
            } catch (e: Exception) {
                defaultValue
            }
        }

        override fun write(key: String, value: T): Editor.() -> Unit = {
            putString(key, serializer(value))
        }
    }
}
