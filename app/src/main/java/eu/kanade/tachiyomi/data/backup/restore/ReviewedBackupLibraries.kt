package eu.kanade.tachiyomi.data.backup.restore

import aniyomi.domain.sync.causal.Stack
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import java.util.concurrent.atomic.AtomicBoolean

internal suspend fun restoreReviewedLibraries(
    restore: suspend (Stack, checkRunning: () -> Unit) -> Unit,
): Unit = coroutineScope {
    val stopping = AtomicBoolean()
    val failures = Stack.entries.map { stack ->
        async {
            try {
                restore(stack) { if (stopping.get()) throw LibraryPaused() }
                null
            } catch (_: LibraryPaused) {
                null
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                // Let the other database finish and record its current transaction before returning.
                stopping.set(true)
                error
            }
        }
    }.awaitAll().filterNotNull()

    failures.firstOrNull { it !is ReviewedUnitChanged }?.let { throw it }
    if (failures.isNotEmpty()) {
        throw ReviewedUnitChanged(failures.filterIsInstance<ReviewedUnitChanged>().flatMap { it.ids }.toSet())
    }
}

private class LibraryPaused : IllegalStateException()
