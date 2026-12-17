package tachiyomi.core.common.preference

import android.content.Context
import android.content.SharedPreferences
import androidx.preference.PreferenceManager
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.callbackFlow
import tachiyomi.core.common.preference.AndroidPreference.BooleanPrimitive
import tachiyomi.core.common.preference.AndroidPreference.FloatPrimitive
import tachiyomi.core.common.preference.AndroidPreference.IntPrimitive
import tachiyomi.core.common.preference.AndroidPreference.LongPrimitive
import tachiyomi.core.common.preference.AndroidPreference.Object
import tachiyomi.core.common.preference.AndroidPreference.StringPrimitive
import tachiyomi.core.common.preference.AndroidPreference.StringSetPrimitive
import java.util.UUID

class AndroidPreferenceStore(
    context: Context,
    private val sharedPreferences: SharedPreferences = PreferenceManager.getDefaultSharedPreferences(context),
    private val protectCategoryReferences: Boolean = true,
) : PreferenceStore {

    private val keyFlow = sharedPreferences.keyFlow
    private var restoreProtectionObserved = false

    private fun observeRestoreProtection() = synchronized(CategoryPreferenceWitness.lock) {
        if (!restoreProtectionObserved) {
            PreferenceRestoreProtection.observe(sharedPreferences)
            restoreProtectionObserved = true
        }
    }

    override fun getString(key: String, defaultValue: String): Preference<String> {
        observeRestoreProtection()
        return StringPrimitive(sharedPreferences, keyFlow, key, defaultValue, protectCategoryReferences)
    }

    override fun getLong(key: String, defaultValue: Long): Preference<Long> {
        observeRestoreProtection()
        return LongPrimitive(sharedPreferences, keyFlow, key, defaultValue, protectCategoryReferences)
    }

    override fun getInt(key: String, defaultValue: Int): Preference<Int> {
        observeRestoreProtection()
        return IntPrimitive(sharedPreferences, keyFlow, key, defaultValue, protectCategoryReferences)
    }

    override fun getFloat(key: String, defaultValue: Float): Preference<Float> {
        observeRestoreProtection()
        return FloatPrimitive(sharedPreferences, keyFlow, key, defaultValue, protectCategoryReferences)
    }

    override fun getBoolean(key: String, defaultValue: Boolean): Preference<Boolean> {
        observeRestoreProtection()
        return BooleanPrimitive(sharedPreferences, keyFlow, key, defaultValue, protectCategoryReferences)
    }

    override fun getStringSet(key: String, defaultValue: Set<String>): Preference<Set<String>> {
        observeRestoreProtection()
        return StringSetPrimitive(sharedPreferences, keyFlow, key, defaultValue, protectCategoryReferences)
    }

    override fun <T> getObject(
        key: String,
        defaultValue: T,
        serializer: (T) -> String,
        deserializer: (String) -> T,
    ): Preference<T> {
        observeRestoreProtection()
        return Object(
            preferences = sharedPreferences,
            keyFlow = keyFlow,
            key = key,
            defaultValue = defaultValue,
            serializer = serializer,
            deserializer = deserializer,
            protectCategoryReferences = protectCategoryReferences,
        )
    }

    override fun getAll(): Map<String, *> {
        observeRestoreProtection()
        return sharedPreferences.all ?: emptyMap<String, Any>()
    }

    fun protectRestore(jobId: String, keys: Set<String>): Map<String, String> =
        synchronized(CategoryPreferenceWitness.lock) {
            PreferenceRestoreProtection.capture(sharedPreferences, jobId, keys)
        }

    fun isRestoreUnchanged(jobId: String, key: String, revision: String): Boolean =
        synchronized(CategoryPreferenceWitness.lock) {
            PreferenceRestoreProtection.unchanged(sharedPreferences, jobId, key, revision)
        }

    fun releaseRestore(jobId: String) = synchronized(CategoryPreferenceWitness.lock) {
        PreferenceRestoreProtection.release(sharedPreferences, jobId)
    }

    fun <T> restoring(block: () -> T): T = synchronized(CategoryPreferenceWitness.lock) {
        PreferenceRestoreProtection.restoring(block)
    }

    fun restoreAuthorization(): String = synchronized(CategoryPreferenceWitness.lock) {
        sharedPreferences.all.orEmpty()[RESTORE_AUTHORIZATION] as? String ?: ""
    }

    fun invalidateRestores() = synchronized(CategoryPreferenceWitness.lock) {
        check(sharedPreferences.edit().putString(RESTORE_AUTHORIZATION, UUID.randomUUID().toString()).commit()) {
            "Restoration authorization could not be invalidated"
        }
    }

    data class Comparison internal constructor(
        internal val values: Map<String, Any?>,
        internal val revisions: Map<String, Long>,
        private val unconfirmed: Set<String>,
    ) {
        fun contains(expected: Map<String, Any>): Boolean =
            expected.all { (key, value) -> values[key] == value && key !in unconfirmed }

        fun confirmedValues(): Map<String, Any?>? = values.takeIf { unconfirmed.isEmpty() }
    }

    enum class CommitResult { Changed, Saved, Unconfirmed }

    fun compareKeys(keys: Set<String>): Comparison = synchronized(CategoryPreferenceWitness.lock) {
        val all = getAll()
        Comparison(
            keys.associateWith(all::get),
            PreferenceComparison.observe(sharedPreferences, keys),
            PreferenceComparison.unconfirmed(sharedPreferences, keys),
        )
    }

    fun isCompared(expected: Comparison): Boolean = compareKeys(expected.values.keys) == expected

    fun commitReviewedValue(key: String, expected: Any?, value: Any?, isCurrent: () -> Boolean): Boolean =
        synchronized(CategoryPreferenceWitness.lock) {
            if (getAll()[key] != expected || !isCurrent()) return@synchronized false
            val proof = if (protectCategoryReferences) {
                CategoryPreferenceWitness.encode(key, value, CategoryPreferenceWitness.capture(key))
            } else {
                null
            }
            val editor = sharedPreferences.edit()
            when (value) {
                null -> editor.remove(key)
                is Boolean -> editor.putBoolean(key, value)
                is Int -> editor.putInt(key, value)
                is Long -> editor.putLong(key, value)
                is Float -> editor.putFloat(key, value)
                is String -> editor.putString(key, value)
                is Set<*> -> editor.putStringSet(key, value.map { it as String }.toSet())
                else -> error("Unsupported reviewed preference type")
            }
            if (proof != null) editor.putString(CategoryPreferenceWitness.PREFIX + key, proof)
            if (!isCurrent()) return@synchronized false
            PreferenceComparison.writing(sharedPreferences, key)
            PreferenceRestoreProtection.writing(sharedPreferences, key, editor)
            PreferenceComparison.committed(sharedPreferences, setOf(key), false)
            if (proof != null) CategoryPreferenceWitness.commitResult(key, false)
            val saved = editor.commit()
            PreferenceComparison.committed(sharedPreferences, setOf(key), saved)
            if (proof != null) CategoryPreferenceWitness.commitResult(key, saved)
            saved
        }

    fun commitCompared(
        expected: Comparison,
        values: Map<String, Any>,
        isCurrent: () -> Boolean,
    ): CommitResult = synchronized(CategoryPreferenceWitness.lock) {
        require(values.keys.all { it in expected.values && CategoryPreferenceWitness.capture(it) == null })
        if (compareKeys(expected.values.keys) != expected || !isCurrent()) {
            return@synchronized CommitResult.Changed
        }
        val editor = sharedPreferences.edit()
        values.forEach { (key, value) ->
            when (value) {
                is Boolean -> editor.putBoolean(key, value)
                is Long -> editor.putLong(key, value)
                is Int -> editor.putInt(key, value)
                else -> error("Unsupported compared preference type")
            }
        }
        if (!isCurrent()) return@synchronized CommitResult.Changed
        values.keys.forEach { PreferenceComparison.writing(sharedPreferences, it) }
        values.keys.forEach { PreferenceRestoreProtection.writing(sharedPreferences, it, editor) }
        PreferenceComparison.committed(sharedPreferences, values.keys, false)
        if (editor.commit()) {
            PreferenceComparison.committed(sharedPreferences, values.keys, true)
            CommitResult.Saved
        } else {
            CommitResult.Unconfirmed
        }
    }

    private companion object {
        const val RESTORE_AUTHORIZATION = "__APP_STATE_restore_authorization_v1"
    }
}

private val SharedPreferences.keyFlow
    get() = callbackFlow {
        val listener = SharedPreferences.OnSharedPreferenceChangeListener { _, key: String? ->
            trySend(
                key,
            )
        }
        registerOnSharedPreferenceChangeListener(listener)
        awaitClose {
            unregisterOnSharedPreferenceChangeListener(listener)
        }
    }
