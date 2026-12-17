package eu.kanade.domain.sync

import aniyomi.domain.sync.causal.ContentPrivacyBoundary
import aniyomi.domain.sync.causal.LocalIncorporationJob
import aniyomi.domain.sync.causal.LocalIncorporationPreview
import aniyomi.domain.sync.causal.LocalIncorporationStatus
import aniyomi.domain.sync.causal.Stack
import aniyomi.domain.sync.causal.SyncDeliveryPersistence
import aniyomi.domain.sync.causal.SyncScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.yield

data class LocalIncorporationRunState(
    val running: Boolean = false,
    val job: LocalIncorporationJob? = null,
    val failed: Boolean = false,
    val completedAt: Long? = null,
)

internal class LibrarySyncIncorporationRunner(
    private val scope: CoroutineScope,
    private val repositoryFor: (Stack) -> SyncDeliveryPersistence?,
    private val captureGeneration: () -> Long,
    private val authorizationRevision: () -> Long,
    private val captureAllowed: () -> Boolean,
    private val isPrivate: (Stack) -> Boolean = { false },
    private val inReview: suspend (Stack, suspend () -> Unit) -> Unit,
    private val onCompleted: () -> Unit,
) {
    private val lock = Any()
    private val activeJobs = mutableMapOf<Stack, Job>()
    private val mutableState = MutableStateFlow(Stack.entries.associateWith { LocalIncorporationRunState() })
    val state: StateFlow<Map<Stack, LocalIncorporationRunState>> = mutableState.asStateFlow()

    fun start(stack: Stack, preview: LocalIncorporationPreview): Boolean =
        launchFor(stack, preview.scope, initialJobState = null) { repo, isCurrent ->
            repo.startLocalIncorporation(preview, isCurrent)
        }

    fun resume(stack: Stack, job: LocalIncorporationJob): Boolean {
        if (job.status != LocalIncorporationStatus.RUNNING || job.stack != stack) return false
        return launchFor(stack, job.scope, initialJobState = job) { _, _ -> job }
    }

    fun clearFailure(stack: Stack) {
        update(stack) { if (it.running) it else it.copy(failed = false) }
    }

    fun cancelAll() {
        val toCancel = synchronized(lock) {
            activeJobs.values.toList().also { activeJobs.clear() }
        }
        toCancel.forEach { it.cancel() }
        mutableState.value = Stack.entries.associateWith { LocalIncorporationRunState() }
    }

    private fun launchFor(
        stack: Stack,
        expectedScope: SyncScope,
        initialJobState: LocalIncorporationJob? = null,
        initialJob: suspend (SyncDeliveryPersistence, () -> Boolean) -> LocalIncorporationJob,
    ): Boolean {
        val repository = repositoryFor(stack) ?: return false
        if (repository.scope != expectedScope || !captureAllowed() || isPrivate(stack)) return false
        val capture = captureGeneration()
        val authorization = authorizationRevision()
        val privacy = ContentPrivacyBoundary.generation
        val eligible = {
            captureGeneration() == capture &&
                authorizationRevision() == authorization &&
                captureAllowed() &&
                ContentPrivacyBoundary.generation == privacy &&
                !isPrivate(stack) &&
                repositoryFor(stack) === repository &&
                repository.scope == expectedScope
        }
        if (!eligible()) return false
        synchronized(lock) {
            if (activeJobs[stack]?.isActive == true) return false
            update(stack) { it.copy(running = true, job = initialJobState, failed = false) }
            val launched = scope.launch(Dispatchers.IO) {
                try {
                    inReview(stack) {
                        var currentJob = initialJob(repository, eligible)
                        while (true) {
                            check(eligible() && currentJob.scope == expectedScope && currentJob.stack == stack)
                            if (currentJob.status != LocalIncorporationStatus.RUNNING) break
                            update(stack) { it.copy(running = true, job = currentJob, failed = false) }
                            val previous = currentJob.completed
                            currentJob = repository.resumeLocalIncorporation(
                                currentJob.jobId,
                                batchSize = INCORPORATION_BATCH_SIZE,
                                isCurrent = eligible,
                            )
                            check(
                                currentJob.status != LocalIncorporationStatus.RUNNING ||
                                    currentJob.completed > previous,
                            )
                            yield()
                        }
                        update(stack) {
                            it.copy(
                                running = false,
                                job = currentJob,
                                failed = false,
                                completedAt = System.currentTimeMillis(),
                            )
                        }
                    }
                    onCompleted()
                } catch (error: CancellationException) {
                    update(stack) { it.copy(running = false) }
                    throw error
                } catch (_: Exception) {
                    update(stack) { it.copy(running = false, failed = true) }
                } finally {
                    synchronized(lock) {
                        if (activeJobs[stack] === coroutineContext[Job]) {
                            activeJobs.remove(stack)
                        }
                    }
                }
            }
            activeJobs[stack] = launched
        }
        return true
    }

    private fun update(stack: Stack, transform: (LocalIncorporationRunState) -> LocalIncorporationRunState) {
        mutableState.update { current ->
            current + (stack to transform(current.getValue(stack)))
        }
    }

    private companion object {
        const val INCORPORATION_BATCH_SIZE = 8
    }
}
