package eu.kanade.tachiyomi.ui.sync

import aniyomi.domain.sync.causal.ContentPrivacyBoundary
import aniyomi.domain.sync.causal.ContentSessions
import aniyomi.domain.sync.causal.ContentSyncProvider
import aniyomi.domain.sync.causal.IncorporationEntry
import aniyomi.domain.sync.causal.LocalIncorporationJob
import aniyomi.domain.sync.causal.LocalIncorporationPreview
import aniyomi.domain.sync.causal.LocalIncorporationStatus
import aniyomi.domain.sync.causal.Stack
import aniyomi.domain.sync.causal.SyncPersistence
import aniyomi.domain.sync.causal.SyncScope
import cafe.adriel.voyager.core.model.StateScreenModel
import cafe.adriel.voyager.core.model.screenModelScope
import eu.kanade.domain.base.BasePreferences
import eu.kanade.domain.source.service.SourcePreferences
import eu.kanade.domain.sync.LibrarySyncPlatform
import eu.kanade.domain.sync.LocalIncorporationRunState
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.yield
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.get
import java.util.UUID

data class IncorporationStackState(
    val available: Boolean = false,
    val privacyBlocked: Boolean = false,
    val hasIncognitoExtensions: Boolean = false,
    val busy: Boolean = false,
    val preview: IncorporationPreviewDecision? = null,
    val jobs: List<LocalIncorporationJob> = emptyList(),
    val entries: List<IncorporationEntry> = emptyList(),
    val failed: Boolean = false,
)

data class IncorporationScreenState(
    val isPrivate: Boolean = false,
    val stacks: Map<Stack, IncorporationStackState> = Stack.entries.associateWith { IncorporationStackState() },
)

class IncorporationPreviewDecision internal constructor(
    val preview: LocalIncorporationPreview,
    internal val token: String,
    internal val context: IncorporationContext,
)

internal class IncorporationContext(
    val stack: Stack,
    val provider: ContentSyncProvider,
    val providerGeneration: Long,
    val privacyGeneration: Long,
    val repository: SyncPersistence,
    val scope: SyncScope,
)

class LocalIncorporationScreenModel(
    private val preferences: BasePreferences = Injekt.get(),
    private val sourcePreferences: SourcePreferences = Injekt.get(),
    private val targetStack: Stack? = null,
) : StateScreenModel<IncorporationScreenState>(IncorporationScreenState()) {
    private val observedStacks = targetStack?.let(::listOf) ?: Stack.entries
    private var alive = true
    private val requests = Stack.entries.associateWith { 0L }.toMutableMap()
    private val observedCompletedAt = mutableMapOf<Stack, Long?>()
    private val observedRunning = Stack.entries.associateWith { false }.toMutableMap()

    init {
        LibrarySyncPlatform.runtime()?.let { runtime ->
            screenModelScope.launch {
                runtime.localIncorporationState.collect { runStates ->
                    observedStacks.forEach { stack ->
                        applyRuntimeRunState(stack, runStates[stack] ?: LocalIncorporationRunState())
                    }
                }
            }
        }
        screenModelScope.launch {
            val privacy = when (targetStack) {
                Stack.MANGA -> combine(
                    preferences.incognitoMode().changes(),
                    sourcePreferences.incognitoMangaExtensions().changes(),
                ) { _, manga -> mapOf(Stack.MANGA to manga.isNotEmpty()) }
                Stack.ANIME -> combine(
                    preferences.incognitoMode().changes(),
                    sourcePreferences.incognitoAnimeExtensions().changes(),
                ) { _, anime -> mapOf(Stack.ANIME to anime.isNotEmpty()) }
                null -> combine(
                    preferences.incognitoMode().changes(),
                    sourcePreferences.incognitoMangaExtensions().changes(),
                    sourcePreferences.incognitoAnimeExtensions().changes(),
                ) { _, manga, anime ->
                    mapOf(Stack.MANGA to manga.isNotEmpty(), Stack.ANIME to anime.isNotEmpty())
                }
            }
            combine(
                privacy,
                ContentSessions.providerChanges,
                ContentPrivacyBoundary.changes,
            ) { incognitoExts, _, _ -> incognitoExts }
                .collect { incognitoExts ->
                    val runtimeRuns = LibrarySyncPlatform.runtime()?.localIncorporationState?.value.orEmpty()
                    observedStacks.forEach { stack ->
                        requests[stack] = requests.getValue(stack) + 1
                        val runState = runtimeRuns[stack]
                        val running = runState?.running == true
                        update(stack) {
                            IncorporationStackState(
                                available = running,
                                privacyBlocked = false,
                                hasIncognitoExtensions = incognitoExts.getValue(stack),
                                busy = running,
                                jobs = listOfNotNull(runState?.job?.takeIf { running }),
                            )
                        }
                    }
                    mutableState.update { it.copy(isPrivate = preferences.incognitoMode().get()) }
                    observedStacks.forEach(::refresh)
                }
        }
    }

    private fun applyRuntimeRunState(stack: Stack, runState: LocalIncorporationRunState) {
        if (!alive) return
        val wasRunning = observedRunning.getValue(stack)
        observedRunning[stack] = runState.running
        val job = runState.job?.takeIf { it.stack == stack }
        if (runState.running) {
            update(stack) { current ->
                current.copy(
                    available = true,
                    busy = true,
                    preview = null,
                    failed = false,
                    jobs = if (job != null) {
                        current.jobs.filterNot { it.jobId == job.jobId } + job
                    } else {
                        current.jobs
                    },
                )
            }
            return
        }
        if (runState.failed) {
            update(stack) { current ->
                current.copy(
                    busy = false,
                    failed = true,
                    jobs = if (job != null) {
                        current.jobs.filterNot { it.jobId == job.jobId } + job
                    } else {
                        current.jobs
                    },
                )
            }
            return
        }
        val completedAt = runState.completedAt
        val newlyCompleted = wasRunning || (completedAt != null && observedCompletedAt[stack] != completedAt)
        if (newlyCompleted) {
            observedCompletedAt[stack] = completedAt
            update(stack) { current ->
                current.copy(
                    busy = false,
                    failed = false,
                    jobs = if (job != null) {
                        current.jobs.filterNot { it.jobId == job.jobId } + job
                    } else {
                        current.jobs
                    },
                )
            }
            refresh(stack)
        }
    }

    override fun onDispose() {
        alive = false
        super.onDispose()
    }

    private fun update(stack: Stack, action: (IncorporationStackState) -> IncorporationStackState) {
        mutableState.update { it.copy(stacks = it.stacks + (stack to action(it.stacks.getValue(stack)))) }
    }

    private fun current(context: IncorporationContext): Boolean = alive &&
        !ContentPrivacyBoundary.isChanging &&
        context.privacyGeneration == ContentPrivacyBoundary.generation &&
        context.providerGeneration == ContentSessions.providerGeneration &&
        context.provider === ContentSessions.provider &&
        context.scope == context.repository.scope

    private suspend fun context(stack: Stack): IncorporationContext? {
        if (!alive || ContentPrivacyBoundary.isChanging) return null
        val provider = ContentSessions.provider ?: return null
        val providerGeneration = ContentSessions.providerGeneration
        val privacyGeneration = ContentPrivacyBoundary.generation
        val repository = provider.organizationTarget(stack) ?: return null
        val context = IncorporationContext(
            stack,
            provider,
            providerGeneration,
            privacyGeneration,
            repository,
            repository.scope,
        )
        check(current(context) && repository.organizationStack == stack)
        return context
    }

    fun refresh(stack: Stack) {
        if (state.value.stacks.getValue(stack).busy) return
        if (LibrarySyncPlatform.runtime()?.localIncorporationState?.value?.get(stack)?.running == true) return
        val request = requests.getValue(stack) + 1
        requests[stack] = request
        update(stack) { it.copy(busy = true, preview = null, failed = false) }
        screenModelScope.launch {
            try {
                val context = context(stack)
                val jobs = context?.repository?.localIncorporationJobs().orEmpty()
                val entries = if (
                    context != null &&
                    jobs.isNotEmpty() &&
                    jobs.none { it.status == LocalIncorporationStatus.RUNNING }
                ) {
                    representedEntries(context)
                } else {
                    emptyList()
                }
                if (requests[stack] != request || !alive) return@launch
                check(context == null || current(context))
                check(jobs.all { it.stack == stack && it.scope == context?.scope })
                update(stack) { it.copy(available = context != null, busy = false, jobs = jobs, entries = entries) }
            } catch (error: Exception) {
                if (error is CancellationException) throw error
                if (requests[stack] == request && alive) update(stack) { it.copy(busy = false, failed = true) }
            }
        }
    }

    fun preview(stack: Stack) {
        if (state.value.stacks.getValue(stack).busy) return
        val request = requests.getValue(stack) + 1
        requests[stack] = request
        update(stack) { it.copy(busy = true, preview = null, failed = false) }
        screenModelScope.launch {
            try {
                val context = requireNotNull(context(stack))
                val preview = context.repository.previewLocalIncorporation { current(context) }
                if (requests[stack] != request || !alive) return@launch
                check(current(context) && preview.stack == stack && preview.scope == context.scope)
                update(stack) {
                    it.copy(
                        busy = false,
                        preview = IncorporationPreviewDecision(preview, UUID.randomUUID().toString(), context),
                    )
                }
            } catch (error: Exception) {
                if (error is CancellationException) throw error
                if (requests[stack] == request && alive) update(stack) { it.copy(busy = false, failed = true) }
            }
        }
    }

    fun dismiss(stack: Stack) {
        if (state.value.stacks.getValue(stack).busy) return
        requests[stack] = requests.getValue(stack) + 1
        update(stack) { it.copy(preview = null) }
    }

    fun confirm(stack: Stack, decision: IncorporationPreviewDecision) {
        val observed = state.value.stacks.getValue(stack)
        if (observed.busy || observed.preview !== decision || !current(decision.context)) return
        val runtime = LibrarySyncPlatform.runtime()
        if (runtime != null) {
            runtime.clearLocalIncorporationFailure(stack)
            val started = runtime.startLocalIncorporation(stack, decision.preview)
            update(stack) { it.copy(busy = started, preview = null, failed = !started) }
            return
        }
        update(stack) { it.copy(busy = true, preview = null, failed = false) }
        execute(stack, decision.context) {
            decision.context.repository.startLocalIncorporation(decision.preview) { current(decision.context) }
        }
    }

    fun confirm(decisions: Map<Stack, IncorporationPreviewDecision>) {
        decisions.forEach { (stack, decision) -> confirm(stack, decision) }
    }

    fun resume(stack: Stack, job: LocalIncorporationJob) {
        val observed = state.value.stacks.getValue(stack)
        if (observed.busy || job !in observed.jobs || job.status != LocalIncorporationStatus.RUNNING) return
        val runtime = LibrarySyncPlatform.runtime()
        if (runtime != null) {
            runtime.clearLocalIncorporationFailure(stack)
            val started = runtime.resumeLocalIncorporation(stack, job)
            update(stack) { it.copy(busy = started, preview = null, failed = !started) }
            return
        }
        update(stack) { it.copy(busy = true, preview = null, failed = false) }
        screenModelScope.launch {
            try {
                val context = requireNotNull(context(stack))
                check(job.scope == context.scope && job.stack == stack)
                withLibraryReview(stack) { runBatches(stack, context, job) }
            } catch (error: Exception) {
                if (error is CancellationException) throw error
                if (alive) update(stack) { it.copy(busy = false, failed = true) }
            }
        }
    }

    fun openEntry(stack: Stack, entry: IncorporationEntry, onOpen: (Long) -> Unit) {
        val observed = state.value.stacks.getValue(stack)
        if (observed.busy || entry !in observed.entries || !entry.incorporated || entry.localId == null) return
        val localId = requireNotNull(entry.localId)
        update(stack) { it.copy(busy = true, failed = false) }
        screenModelScope.launch {
            try {
                val context = requireNotNull(context(stack))
                val target = context.provider.target(stack, localId, -1L)
                check(
                    current(context) &&
                        target != null &&
                        target.repository === context.repository &&
                        target.catalogObservation == null &&
                        target.edition.stack == stack &&
                        target.edition.id == entry.stableId &&
                        target.edition.sourceId == entry.sourceId &&
                        target.edition.url == entry.url,
                )
                update(stack) { it.copy(busy = false) }
                onOpen(localId)
            } catch (error: Exception) {
                if (error is CancellationException) throw error
                if (alive) update(stack) { it.copy(busy = false, failed = true) }
            }
        }
    }

    private suspend fun representedEntries(context: IncorporationContext): List<IncorporationEntry> {
        val preview = context.repository.previewLocalIncorporation { current(context) }
        check(current(context) && preview.scope == context.scope && preview.stack == context.stack)
        return preview.entries.filter { it.incorporated && it.localId != null }
    }

    private fun execute(
        stack: Stack,
        context: IncorporationContext,
        start: suspend () -> LocalIncorporationJob,
    ) {
        screenModelScope.launch {
            try {
                check(current(context))
                withLibraryReview(stack) { runBatches(stack, context, start()) }
            } catch (error: Exception) {
                if (error is CancellationException) throw error
                if (alive) update(stack) { it.copy(busy = false, failed = true) }
            }
        }
    }

    private suspend fun runBatches(stack: Stack, context: IncorporationContext, initial: LocalIncorporationJob) {
        var job = initial
        while (true) {
            check(current(context) && job.scope == context.scope && job.stack == stack)
            update(stack) { it.copy(jobs = it.jobs.filterNot { previous -> previous.jobId == job.jobId } + job) }
            if (job.status != LocalIncorporationStatus.RUNNING) break
            val previous = job.completed
            job = context.repository.resumeLocalIncorporation(job.jobId, batchSize = 1) { current(context) }
            check(job.status != LocalIncorporationStatus.RUNNING || job.completed > previous)
            yield()
        }
        val entries = representedEntries(context)
        update(stack) { it.copy(busy = false, entries = entries) }
    }

    private suspend fun withLibraryReview(stack: Stack, block: suspend () -> Unit) {
        val runtime = LibrarySyncPlatform.runtime()
        if (runtime == null) block() else runtime.inReview(stack, block)
    }
}
