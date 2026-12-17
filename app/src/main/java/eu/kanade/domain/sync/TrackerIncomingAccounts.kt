package eu.kanade.domain.sync

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import tachiyomi.core.common.preference.Preference
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

/** Credential mutations expire incoming observations synchronously, including an account ABA. */
object TrackerIncomingAccounts {
    private class Revision {
        val generation = AtomicLong()
        val changing = AtomicInteger()
    }
    private val revisions = ConcurrentHashMap<Long, Revision>()
    private val updates = MutableStateFlow(0L)
    val changes = updates.asStateFlow()
    fun generation(serviceId: Long): Long = revisions.computeIfAbsent(serviceId) { Revision() }.generation.get()
    fun isChanging(serviceId: Long): Boolean = (revisions[serviceId]?.changing?.get() ?: 0) != 0

    private fun begin(revision: Revision) {
        revision.changing.incrementAndGet()
        revision.generation.incrementAndGet()
        updates.update { it + 1 }
    }

    private fun end(revision: Revision) {
        revision.generation.incrementAndGet()
        revision.changing.decrementAndGet()
        updates.update { it + 1 }
    }

    private fun change(serviceId: Long, block: () -> Unit) {
        val revision = revisions.computeIfAbsent(serviceId) { Revision() }
        begin(revision)
        try {
            block()
        } finally {
            end(revision)
        }
    }

    fun changeCredentials(serviceId: Long, write: () -> Unit) = change(serviceId, write)

    suspend fun <T> restoreStrings(keys: List<String>, write: suspend () -> T): T {
        val affected = keys.mapNotNull(::serviceForKey).distinct().map { serviceId ->
            revisions.computeIfAbsent(serviceId) { Revision() }
        }
        affected.forEach(::begin)
        return try {
            write()
        } finally {
            affected.asReversed().forEach(::end)
        }
    }

    private fun serviceForKey(key: String): Long? =
        listOf("pref_mangasync_username_", "pref_mangasync_password_", "track_token_")
            .firstNotNullOfOrNull { name ->
                val prefix = Preference.privateKey(name)
                if (!key.startsWith(prefix)) {
                    null
                } else {
                    val suffix = key.removePrefix(prefix)
                    suffix.toLongOrNull()?.takeIf { it.toString() == suffix }
                }
            }

    fun restoreString(key: String, write: () -> Unit) {
        val serviceId = serviceForKey(key)
        if (serviceId == null) write() else change(serviceId, write)
    }

    fun <T> protect(serviceId: Long, delegate: Preference<T>): Preference<T> = object : Preference<T> by delegate {
        override fun set(value: T) = change(serviceId) { delegate.set(value) }
        override fun delete() = change(serviceId) { delegate.delete() }
    }
}
