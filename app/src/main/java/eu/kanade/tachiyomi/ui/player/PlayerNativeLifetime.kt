package eu.kanade.tachiyomi.ui.player

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.withTimeoutOrNull

internal class PlayerNativeLifetime(private val teardownScope: CoroutineScope) {
    private val slot = Mutex()

    suspend fun acquire(timeoutMillis: Long): Lease? {
        val owner = Any()
        var acquired = false
        try {
            acquired = withTimeoutOrNull(timeoutMillis) {
                slot.lock(owner)
                true
            } == true
            return if (acquired) Lease(owner) else null
        } finally {
            if (!acquired && slot.holdsLock(owner)) slot.unlock(owner)
        }
    }

    inner class Lease internal constructor(private val owner: Any) {
        fun release() = slot.unlock(owner)

        fun destroyInBackground(destroy: suspend () -> Unit) {
            teardownScope.launch {
                try {
                    destroy()
                } finally {
                    release()
                }
            }
        }
    }
}
