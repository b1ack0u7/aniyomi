package eu.kanade.tachiyomi.ui.base.delegate

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.stateIn
import tachiyomi.core.common.preference.Preference
import tachiyomi.core.common.preference.PreferenceStore
import java.util.concurrent.ConcurrentHashMap

/**
 * In-memory [PreferenceStore] overlay for incognito Reader/Player sessions.
 * Reads fall through to [delegate] until overridden; writes never touch [delegate].
 */
class SessionOverlayPreferenceStore(
    private val delegate: PreferenceStore,
) : PreferenceStore {

    private sealed interface Entry {
        data class Value(val raw: Any?) : Entry
        data object Deleted : Entry
    }

    private val overrides = ConcurrentHashMap<String, MutableStateFlow<Entry?>>()

    private fun flowFor(key: String): MutableStateFlow<Entry?> =
        overrides.computeIfAbsent(key) { MutableStateFlow(null) }

    override fun getString(key: String, defaultValue: String): Preference<String> =
        OverlayPreference(
            delegate = delegate.getString(key, defaultValue),
            entryFlow = flowFor(key),
            decode = { it as? String ?: defaultValue },
            encode = { it },
        )

    override fun getLong(key: String, defaultValue: Long): Preference<Long> =
        OverlayPreference(
            delegate = delegate.getLong(key, defaultValue),
            entryFlow = flowFor(key),
            decode = { it as? Long ?: defaultValue },
            encode = { it },
        )

    override fun getInt(key: String, defaultValue: Int): Preference<Int> =
        OverlayPreference(
            delegate = delegate.getInt(key, defaultValue),
            entryFlow = flowFor(key),
            decode = { it as? Int ?: defaultValue },
            encode = { it },
        )

    override fun getFloat(key: String, defaultValue: Float): Preference<Float> =
        OverlayPreference(
            delegate = delegate.getFloat(key, defaultValue),
            entryFlow = flowFor(key),
            decode = { it as? Float ?: defaultValue },
            encode = { it },
        )

    override fun getBoolean(key: String, defaultValue: Boolean): Preference<Boolean> =
        OverlayPreference(
            delegate = delegate.getBoolean(key, defaultValue),
            entryFlow = flowFor(key),
            decode = { it as? Boolean ?: defaultValue },
            encode = { it },
        )

    @Suppress("UNCHECKED_CAST")
    override fun getStringSet(key: String, defaultValue: Set<String>): Preference<Set<String>> =
        OverlayPreference(
            delegate = delegate.getStringSet(key, defaultValue),
            entryFlow = flowFor(key),
            decode = { (it as? Set<String>) ?: defaultValue },
            encode = { it.toSet() },
        )

    override fun <T> getObject(
        key: String,
        defaultValue: T,
        serializer: (T) -> String,
        deserializer: (String) -> T,
    ): Preference<T> = OverlayPreference(
        delegate = delegate.getObject(key, defaultValue, serializer, deserializer),
        entryFlow = flowFor(key),
        decode = { raw -> (raw as? String)?.let(deserializer) ?: defaultValue },
        encode = serializer,
    )

    override fun getAll(): Map<String, *> {
        val result = delegate.getAll().toMutableMap()
        overrides.forEach { (key, state) ->
            when (val entry = state.value) {
                is Entry.Value -> result[key] = entry.raw
                Entry.Deleted -> result.remove(key)
                null -> Unit
            }
        }
        return result
    }

    private class OverlayPreference<T>(
        private val delegate: Preference<T>,
        private val entryFlow: MutableStateFlow<Entry?>,
        private val decode: (Any?) -> T,
        private val encode: (T) -> Any?,
    ) : Preference<T> {

        override fun key(): String = delegate.key()

        override fun get(): T = when (val entry = entryFlow.value) {
            is Entry.Value -> decode(entry.raw)
            Entry.Deleted -> delegate.defaultValue()
            null -> delegate.get()
        }

        override fun isSet(): Boolean = when (entryFlow.value) {
            is Entry.Value -> true
            Entry.Deleted -> false
            null -> delegate.isSet()
        }

        override fun delete() {
            entryFlow.value = Entry.Deleted
        }

        override fun defaultValue(): T = delegate.defaultValue()

        override fun changes(): Flow<T> = combine(delegate.changes(), entryFlow) { persisted, entry ->
            when (entry) {
                is Entry.Value -> decode(entry.raw)
                Entry.Deleted -> delegate.defaultValue()
                null -> persisted
            }
        }.distinctUntilChanged()

        override fun stateIn(scope: CoroutineScope): StateFlow<T> =
            changes().stateIn(scope, SharingStarted.Eagerly, get())

        override fun set(value: T) {
            entryFlow.value = Entry.Value(encode(value))
        }
    }
}
