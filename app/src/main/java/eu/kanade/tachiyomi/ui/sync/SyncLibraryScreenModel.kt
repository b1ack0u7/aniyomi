package eu.kanade.tachiyomi.ui.sync

import aniyomi.domain.sync.causal.Stack
import cafe.adriel.voyager.core.model.StateScreenModel
import cafe.adriel.voyager.core.model.screenModelScope
import eu.kanade.domain.sync.LibrarySyncRuntime
import eu.kanade.domain.sync.LibrarySyncSummary
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

internal data class SyncLibrarySummaryState(
    val summary: LibrarySyncSummary? = null,
    val loading: Boolean = true,
    val failed: Boolean = false,
    val generation: Long? = null,
) {
    fun refreshing(currentGeneration: Long, available: Boolean): SyncLibrarySummaryState =
        if (available && generation == currentGeneration) {
            copy(loading = true, failed = false)
        } else {
            SyncLibrarySummaryState(generation = currentGeneration)
        }
}

internal class SyncLibraryScreenModel(
    private val stack: Stack,
    private val runtime: LibrarySyncRuntime,
) : StateScreenModel<SyncLibrarySummaryState>(SyncLibrarySummaryState()) {
    private var request = 0L

    init {
        screenModelScope.launch {
            runtime.state.map {
                listOf(
                    it.catalogueGeneration,
                    it.authenticated,
                    it.enabled,
                    it.differentProfileOwner,
                    it.switchingProfile,
                    it.profileReadFailed,
                    it.stacks[stack],
                )
            }.distinctUntilChanged().collect { refresh() }
        }
    }

    fun refresh() {
        val current = ++request
        val state = runtime.state.value
        val generation = state.catalogueGeneration
        val available = !state.switchingProfile &&
            !state.differentProfileOwner &&
            !state.profileReadFailed
        mutableState.update { it.refreshing(generation, available) }
        screenModelScope.launch {
            try {
                val summary = runtime.summary(stack)
                if (current == request && generation == runtime.state.value.catalogueGeneration) {
                    mutableState.update { it.copy(summary = summary, loading = false) }
                }
            } catch (error: CancellationException) {
                throw error
            } catch (_: Exception) {
                if (current == request) mutableState.update { it.copy(loading = false, failed = true) }
            }
        }
    }
}
