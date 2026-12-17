package aniyomi.data.sync.causal

import aniyomi.domain.sync.causal.Field
import aniyomi.domain.sync.causal.FieldRef
import aniyomi.domain.sync.causal.RegisterState
import aniyomi.domain.sync.causal.SyncState
import aniyomi.domain.sync.causal.Value
import java.util.IdentityHashMap

internal class MigrationRegisterGroups(private val kinds: Set<Field>) {
    private val snapshots = IdentityHashMap<SyncState, Map<String?, List<Pair<FieldRef, RegisterState<Value>>>>>()
    private val recent = mutableListOf<SyncState>()
    internal val snapshotCount: Int get() = snapshots.size

    fun fields(state: SyncState, itemId: String): List<Pair<FieldRef, RegisterState<Value>>> {
        val grouped = snapshots[state] ?: state.registers.entries.filter { it.key.kind in kinds }
            .groupBy({ it.key.itemId }, { it.key to it.value }).also {
                if (snapshots.size == 4) snapshots.remove(recent.removeAt(0))
                snapshots[state] = it
            }
        val previous = recent.indexOfFirst { it === state }
        if (previous >= 0) recent.removeAt(previous)
        recent += state
        return grouped[itemId].orEmpty()
    }
}
