package aniyomi.domain.sync.causal

import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/** Shares only continuation writes committed by this selection, without observing background changes. */
class ContentCompletionBatch {
    private val mutex = Mutex()
    private var previous: AuthoredCompletionContinuation? = null

    suspend fun completion(
        session: ContentSession,
        value: Boolean,
        manual: Boolean = true,
        resetPosition: Boolean = false,
    ): Boolean = mutex.withLock {
        if (!resetPosition) {
            previous = null
            return@withLock session.completion(value, manual, false)
        }
        val result = session.completeForBatch(value, manual, resetPosition, previous, captureContinuation = true)
        previous = result.continuation
        result.handled
    }
}

internal class AuthoredCompletionContinuation(
    val repository: SyncPersistence,
    val scope: SyncScope,
    val edition: EditionKey,
    val field: FieldRef,
    val operationId: String,
    val isCurrent: () -> Boolean,
)

internal data class ContentCompletionResult(
    val handled: Boolean,
    val continuation: AuthoredCompletionContinuation? = null,
)
