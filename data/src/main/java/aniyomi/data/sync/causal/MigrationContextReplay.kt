package aniyomi.data.sync.causal

import aniyomi.domain.sync.causal.SyncState

internal class MigrationContextReplay(
    val events: List<Event>,
    private val reduce: (List<Event>) -> SyncState,
) {
    fun at(context: Map<String, Long>): SyncState? {
        val cut = events.filter { event ->
            event.status != "applied" || event.decoded.sequence <= (context[event.decoded.deviceId] ?: 0L)
        }
        val state = reduce(cut)
        return state.takeIf {
            cut.none { event -> event.status == "applied" && event.decoded.operationId !in state.appliedOperationIds }
        }
    }
}
