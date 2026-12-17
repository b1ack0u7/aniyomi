package tachiyomi.core.common.preference

import java.util.UUID

/** Local row witnesses are app state, never backup data or shared organization. */
object CategoryPreferenceWitness {
    val lock = Any()
    private class FrozenIdentities(identities: Map<Long, String>) : AbstractMap<Long, String>() {
        private val immutable = java.util.Collections.unmodifiableMap(LinkedHashMap(identities))
        override val entries: Set<Map.Entry<Long, String>> get() = immutable.entries
    }

    fun freeze(identities: Map<Long, String>): Map<Long, String> =
        if (identities is FrozenIdentities) identities else FrozenIdentities(identities)

    private data class Observation(val identities: Map<Long, String>, val context: String)
    private val observation = ThreadLocal<Observation>()
    private val untrustedWrite = ThreadLocal<Boolean>()

    fun <T> withObservation(identities: Map<Long, String>, context: String, block: () -> T): T {
        val previous = observation.get()
        observation.set(Observation(freeze(identities), context))
        return try {
            block()
        } finally {
            observation.set(previous)
        }
    }

    fun captureContext(key: String): String? = observation.get()?.context ?: context?.invoke(key)
    private val failedWrites = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()

    fun <T> untrusted(block: () -> T): T {
        val previous = untrustedWrite.get()
        untrustedWrite.set(true)
        return try {
            block()
        } finally {
            untrustedWrite.set(previous)
        }
    }

    fun commitResult(key: String, committed: Boolean) {
        if (committed) failedWrites.remove(key) else failedWrites.add(key)
    }

    fun hasFailed(keys: Set<String>): Boolean = keys.any { it in failedWrites }

    @Volatile
    var context: ((String) -> String?)? = null

    @Volatile
    var onWrite: ((String) -> Unit)? = null

    const val PREFIX = "__APP_STATE_category_reference_v1_"

    @Volatile
    var identities: ((String) -> Map<Long, String>?)? = null

    fun capture(key: String): Map<Long, String>? {
        val current = identities?.invoke(key) ?: return null
        return freeze(observation.get()?.identities ?: current)
    }

    fun encode(
        key: String,
        value: Any?,
        observed: Map<Long, String>?,
        observedContext: String? = context?.invoke(key),
    ): String? {
        val provider = identities
        val current = provider?.invoke(key)
        if (current == null) {
            check(observation.get() == null) { "Category reference storage is unavailable" }
            return null
        }
        check(context == null || observedContext != null && observedContext == context?.invoke(key)) {
            "Category settings context changed; reopen settings"
        }
        if (untrustedWrite.get() == true) {
            onWrite?.invoke(key)
            return UUID.randomUUID().toString()
        }
        check(observed == current) { "Category rows changed; reopen settings" }
        val ids = ids(value)
        check(ids.all { it == 0L || observed?.get(it) == current[it] && current[it] != null }) {
            "Category selection changed; reopen category settings"
        }
        onWrite?.invoke(key)
        return (
            listOf(UUID.randomUUID().toString()) +
                ids.filter { it > 0 }.sorted().map { "$it=${current.getValue(it)}" }
            )
            .joinToString("\n")
    }

    fun ids(value: Any?): Set<Long> = when (value) {
        is Int -> {
            require(value >= -1)
            if (value >= 0) setOf(value.toLong()) else emptySet()
        }
        is Set<*> -> value.map {
            requireNotNull((it as? String)?.toLongOrNull()).also { id -> require(id >= 0) }
        }.toSet()
        else -> {
            require(value == null)
            emptySet()
        }
    }

    fun matches(value: Any?, proof: String?, current: Map<Long, String>): Boolean = runCatching {
        val ids = ids(value).filter { it > 0 }.toSet()
        if (ids.isEmpty()) return@runCatching true
        val lines = proof?.lines() ?: return@runCatching false
        require(lines.first().isNotBlank())
        val recorded = lines.drop(1).associate {
            val parts = it.split('=', limit = 2)
            require(parts.size == 2)
            parts[0].toLong() to parts[1]
        }
        recorded.keys == ids && ids.all { recorded[it] == current[it] && current[it] != null }
    }.getOrDefault(false)
}
