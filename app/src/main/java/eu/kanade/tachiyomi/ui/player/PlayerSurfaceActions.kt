package eu.kanade.tachiyomi.ui.player

internal class PlayerSurfaceActions(private val ready: () -> Boolean) {
    enum class Update { PIP, VOLUME }

    private val pending = linkedMapOf<Update, () -> Unit>()
    private var generation = 0L
    private var flushing = false
    private var closed = false

    fun request(update: Update, action: () -> Unit) {
        if (closed) return
        pending[update] = action
        flush()
    }

    fun flush() {
        if (closed || flushing || !ready()) return
        val current = generation
        val actions = pending.toMap()
        pending.clear()
        flushing = true
        try {
            for ((update, action) in actions) {
                if (closed || current != generation) return
                if (ready()) action() else pending.putIfAbsent(update, action)
            }
        } finally {
            flushing = false
        }
    }

    fun clear() {
        generation++
        pending.clear()
    }

    fun close() {
        closed = true
        clear()
    }
}
