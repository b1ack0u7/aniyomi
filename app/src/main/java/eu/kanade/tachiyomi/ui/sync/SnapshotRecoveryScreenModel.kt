package eu.kanade.tachiyomi.ui.sync

import android.app.Application
import aniyomi.domain.sync.causal.ContentPrivacyBoundary
import aniyomi.domain.sync.causal.ContentSessions
import aniyomi.domain.sync.causal.ContentSyncProvider
import aniyomi.domain.sync.causal.SnapshotJob
import aniyomi.domain.sync.causal.SnapshotPhase
import aniyomi.domain.sync.causal.SnapshotPreview
import aniyomi.domain.sync.causal.Stack
import aniyomi.domain.sync.causal.SyncPersistence
import cafe.adriel.voyager.core.model.StateScreenModel
import cafe.adriel.voyager.core.model.screenModelScope
import eu.kanade.domain.base.BasePreferences
import eu.kanade.domain.source.service.SourcePreferences
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.get
import java.io.File

data class SnapshotStackState(
    val available: Boolean = false,
    val blocked: Boolean = false,
    val pendingClear: Boolean = false,
    val busy: Boolean = false,
    val failed: Boolean = false,
    val jobs: List<SnapshotJob> = emptyList(),
    val jobsObservation: Long = 0,
    val review: SnapshotRecoveryReview? = null,
)

data class SnapshotRecoveryState(
    val stacks: Map<Stack, SnapshotStackState> = Stack.entries.associateWith { SnapshotStackState() },
)

class SnapshotRecoveryReview internal constructor(
    val preview: SnapshotPreview,
    internal val repository: SyncPersistence,
    internal val current: () -> Boolean,
)

class SnapshotRecoveryScreenModel(
    private val preferences: BasePreferences = Injekt.get(),
    private val sourcePreferences: SourcePreferences = Injekt.get(),
    private val journal: HistoryClearJournal = HistoryClearJournal(
        File(Injekt.get<Application>().noBackupFilesDir, "sync-history-clear-v1.json"),
    ),
) : StateScreenModel<SnapshotRecoveryState>(SnapshotRecoveryState()) {
    private var alive = true
    private val requests = Stack.entries.associateWith { 0L }.toMutableMap()
    private val contexts = mutableMapOf<Stack, Context>()

    init {
        screenModelScope.launch {
            val privacy = combine(
                preferences.incognitoMode().changes(),
                sourcePreferences.incognitoMangaExtensions().changes(),
                sourcePreferences.incognitoAnimeExtensions().changes(),
            ) { _, _, _ -> Unit }
            combine(privacy, ContentSessions.providerChanges, ContentPrivacyBoundary.changes) { _, _, _ -> Unit }
                .collect {
                    Stack.entries.forEach { stack ->
                        requests[stack] = requests.getValue(stack) + 1
                        contexts.remove(stack)
                        update(stack) { SnapshotStackState(blocked = privateNow(stack)) }
                        refresh(stack)
                    }
                }
        }
    }

    override fun onDispose() {
        alive = false
        super.onDispose()
    }

    private fun update(stack: Stack, action: (SnapshotStackState) -> SnapshotStackState) {
        mutableState.update { it.copy(stacks = it.stacks + (stack to action(it.stacks.getValue(stack)))) }
    }

    private fun privateNow(stack: Stack) = preferences.incognitoMode().get() ||
        when (stack) {
            Stack.MANGA -> sourcePreferences.incognitoMangaExtensions().get().isNotEmpty()
            Stack.ANIME -> sourcePreferences.incognitoAnimeExtensions().get().isNotEmpty()
        }

    private fun pendingClear(stack: Stack, provider: ContentSyncProvider, repository: SyncPersistence): Boolean =
        journal.read().any { intent ->
            intent.parts[stack]?.let {
                it.owner == provider.historyIntentOwner(stack) &&
                    it.preview.scope == repository.scope &&
                    it.state != HistoryClearLocalState.LOCAL_COMMITTED
            } == true
        }

    private class Context(val repository: SyncPersistence, val current: () -> Boolean)

    private suspend fun context(stack: Stack): Context? {
        if (!alive || privateNow(stack) || ContentPrivacyBoundary.isChanging) return null
        val provider = ContentSessions.provider ?: return null
        val generation = ContentSessions.providerGeneration
        val privacy = ContentPrivacyBoundary.generation
        val owner = provider.historyIntentOwner(stack) ?: return null
        val repository = provider.organizationTarget(stack) ?: return null
        val scope = repository.scope
        val current = {
            alive &&
                !privateNow(stack) &&
                !ContentPrivacyBoundary.isChanging &&
                ContentPrivacyBoundary.generation == privacy &&
                ContentSessions.provider === provider &&
                ContentSessions.providerGeneration == generation &&
                provider.historyIntentOwner(stack) == owner &&
                repository.scope == scope &&
                repository.organizationStack == stack &&
                !pendingClear(stack, provider, repository)
        }
        if (pendingClear(stack, provider, repository)) {
            update(stack) { it.copy(pendingClear = true) }
            return null
        }
        check(current())
        return Context(repository, current)
    }

    private fun execute(
        stack: Stack,
        requireObserved: Boolean = true,
        action: suspend (SyncPersistence, () -> Boolean) -> Unit,
    ) {
        if (!alive || state.value.stacks.getValue(stack).busy) return
        val observed = contexts[stack]
        if (requireObserved && observed == null) return
        val request = requests.getValue(stack) + 1
        requests[stack] = request
        update(stack) { it.copy(busy = true, failed = false, review = null, pendingClear = false) }
        screenModelScope.launch {
            try {
                val context = if (requireObserved) {
                    observed?.also { check(it.current()) }
                } else {
                    context(stack)
                }
                if (context != null) {
                    action(context.repository, context.current)
                    check(context.current())
                }
                if (alive && requests[stack] == request) {
                    if (context == null) contexts.remove(stack) else contexts[stack] = context
                    update(stack) {
                        it.copy(
                            available = context != null,
                            busy = false,
                            blocked = privateNow(stack),
                            jobs = if (context == null) emptyList() else it.jobs,
                        )
                    }
                }
            } catch (error: Exception) {
                if (error is CancellationException) throw error
                if (alive && requests[stack] == request) {
                    contexts.remove(stack)
                    update(stack) {
                        it.copy(available = false, busy = false, failed = true, review = null, jobs = emptyList())
                    }
                }
            }
        }
    }

    fun refresh(stack: Stack) = execute(stack, requireObserved = false) { repository, current ->
        val jobs = repository.snapshots()
        check(current() && jobs.all { it.scope == repository.scope && it.stack == stack })
        update(stack) { it.copy(jobs = jobs, jobsObservation = Math.addExact(it.jobsObservation, 1)) }
    }

    fun prepare(stack: Stack) = execute(stack) { repository, current ->
        repository.prepareSnapshot(current)
        val jobs = repository.snapshots()
        check(current() && jobs.all { it.scope == repository.scope && it.stack == stack })
        update(stack) { it.copy(jobs = jobs, jobsObservation = Math.addExact(it.jobsObservation, 1)) }
    }

    fun resume(stack: Stack, id: String) = execute(stack) { repository, current ->
        repository.resumeSnapshot(id, current)
        val jobs = repository.snapshots()
        check(current() && jobs.all { it.scope == repository.scope && it.stack == stack })
        update(stack) { it.copy(jobs = jobs, jobsObservation = Math.addExact(it.jobsObservation, 1)) }
    }

    fun review(stack: Stack, id: String) = execute(stack) { repository, current ->
        val preview = repository.previewSnapshot(id, current)
        check(current() && preview.job.scope == repository.scope && preview.job.stack == stack)
        update(stack) { it.copy(review = SnapshotRecoveryReview(preview, repository, current)) }
    }

    fun openIncorporation(stack: Stack, job: SnapshotJob, navigate: () -> Unit) {
        val observed = contexts[stack] ?: return
        if (state.value.stacks.getValue(stack).busy ||
            state.value.stacks.getValue(stack).jobs.none { it === job } ||
            job.phase != SnapshotPhase.ACTIVE
        ) {
            return
        }
        val current = try {
            job.scope == observed.repository.scope && job.stack == stack && observed.current()
        } catch (error: Exception) {
            if (error is CancellationException) throw error
            contexts.remove(stack)
            update(stack) {
                it.copy(available = false, failed = true, review = null, jobs = emptyList())
            }
            false
        }
        if (current) navigate()
    }

    fun dismiss(stack: Stack, review: SnapshotRecoveryReview) {
        update(stack) { if (!it.busy && it.review === review) it.copy(review = null) else it }
    }

    fun activate(stack: Stack, review: SnapshotRecoveryReview) {
        if (state.value.stacks.getValue(stack).review !== review) return
        execute(stack) { repository, current ->
            check(
                repository === review.repository &&
                    review.current() &&
                    review.preview.job.scope == repository.scope &&
                    review.preview.job.stack == stack,
            )
            repository.activateSnapshot(review.preview) { current() && review.current() }
            val jobs = repository.snapshots()
            check(current() && jobs.all { it.scope == repository.scope && it.stack == stack })
            update(stack) { it.copy(jobs = jobs, jobsObservation = Math.addExact(it.jobsObservation, 1)) }
        }
    }
}
