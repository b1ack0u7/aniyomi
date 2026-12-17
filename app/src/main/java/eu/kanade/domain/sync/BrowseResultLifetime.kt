package eu.kanade.domain.sync

/** Refresh/search replaces a page generation; append keeps the generation already being displayed. */
class BrowseResultLifetime {
    @Volatile
    private var generation: Any = Any()

    class Lease internal constructor(private val current: () -> Boolean) {
        val isCurrent get() = current()
    }

    @Synchronized
    fun replace(): Lease {
        val observed = Any()
        generation = observed
        return Lease { generation === observed }
    }

    @Synchronized
    fun close() {
        generation = Any()
    }
}
