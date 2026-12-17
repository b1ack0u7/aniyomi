package eu.kanade.tachiyomi.ui.library

import eu.kanade.domain.sync.SecondaryContentSnapshotExpiredException
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.retryWhen

internal fun <T> Flow<T>.retryLibrarySnapshots(): Flow<T> = retryWhen { cause, attempt ->
    if (cause !is SecondaryContentSnapshotExpiredException) return@retryWhen false
    delay(16L * minOf(attempt + 1, 16L))
    true
}
