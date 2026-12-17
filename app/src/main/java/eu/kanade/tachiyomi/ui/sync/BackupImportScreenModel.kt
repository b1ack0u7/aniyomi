package eu.kanade.tachiyomi.ui.sync

import aniyomi.domain.sync.causal.BackupImportConstraint
import aniyomi.domain.sync.causal.BackupImportConstraintException
import aniyomi.domain.sync.causal.BackupImportPreview
import aniyomi.domain.sync.causal.BackupImportSource
import aniyomi.domain.sync.causal.ContentPrivacyBoundary
import aniyomi.domain.sync.causal.ContentSessions
import aniyomi.domain.sync.causal.ContentSyncProvider
import aniyomi.domain.sync.causal.LocalIncorporationJob
import aniyomi.domain.sync.causal.LocalIncorporationStatus
import aniyomi.domain.sync.causal.Stack
import aniyomi.domain.sync.causal.SyncPersistence
import aniyomi.domain.sync.causal.SyncScope
import cafe.adriel.voyager.core.model.StateScreenModel
import cafe.adriel.voyager.core.model.screenModelScope
import eu.kanade.domain.base.BasePreferences
import eu.kanade.domain.source.service.SourcePreferences
import eu.kanade.tachiyomi.data.backup.importer.DecodedBackupImport
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.yield
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.get
import java.util.UUID

data class BackupImportStackState(
    val available: Boolean = false,
    val privacyBlocked: Boolean = false,
    val hasIncognitoExtensions: Boolean = false,
    val busy: Boolean = false,
    val preview: BackupImportPreviewDecision? = null,
    val jobs: List<LocalIncorporationJob> = emptyList(),
    val source: BackupImportSource? = null,
    val failed: Boolean = false,
    val constraint: BackupImportConstraint? = null,
)

data class BackupImportScreenState(
    val isPrivate: Boolean = false,
    val reading: Boolean = false,
    val fileId: String? = null,
    val legacy: Boolean = false,
    val readFailed: Boolean = false,
    val stacks: Map<Stack, BackupImportStackState> = Stack.entries.associateWith { BackupImportStackState() },
)

class BackupImportPreviewDecision internal constructor(
    val preview: BackupImportPreview,
    internal val token: String,
    internal val context: BackupImportContext,
)

internal class BackupImportContext(
    val stack: Stack,
    val provider: ContentSyncProvider,
    val providerGeneration: Long,
    val privacyGeneration: Long,
    val repository: SyncPersistence,
    val scope: SyncScope,
)

class BackupImportScreenModel(
    private val preferences: BasePreferences = Injekt.get(),
    private val sourcePreferences: SourcePreferences = Injekt.get(),
    private val readDispatcher: CoroutineDispatcher = Dispatchers.IO,
) : StateScreenModel<BackupImportScreenState>(BackupImportScreenState()) {
    private var alive = true
    private var fileGeneration = 0L
    private val requests = Stack.entries.associateWith { 0L }.toMutableMap()

    init {
        screenModelScope.launch {
            val privacy = combine(
                preferences.incognitoMode().changes(),
                sourcePreferences.incognitoMangaExtensions().changes(),
                sourcePreferences.incognitoAnimeExtensions().changes(),
            ) { _, manga, anime ->
                mapOf(Stack.MANGA to manga.isNotEmpty(), Stack.ANIME to anime.isNotEmpty())
            }
            combine(
                privacy,
                ContentSessions.providerChanges,
                ContentPrivacyBoundary.changes,
            ) { incognitoExts, _, _ -> incognitoExts }
                .collect { incognitoExts ->
                    fileGeneration++
                    mutableState.update { it.copy(reading = false, fileId = null, readFailed = false) }
                    Stack.entries.forEach { stack ->
                        requests[stack] = requests.getValue(stack) + 1
                        update(stack) {
                            BackupImportStackState(
                                privacyBlocked = false,
                                hasIncognitoExtensions = incognitoExts.getValue(stack),
                            )
                        }
                    }
                    mutableState.update { it.copy(isPrivate = preferences.incognitoMode().get()) }
                    Stack.entries.forEach(::refresh)
                }
        }
    }

    override fun onDispose() {
        alive = false
        super.onDispose()
    }

    private fun update(stack: Stack, action: (BackupImportStackState) -> BackupImportStackState) {
        mutableState.update { it.copy(stacks = it.stacks + (stack to action(it.stacks.getValue(stack)))) }
    }

    private fun current(context: BackupImportContext): Boolean = alive &&
        !ContentPrivacyBoundary.isChanging &&
        context.privacyGeneration == ContentPrivacyBoundary.generation &&
        context.providerGeneration == ContentSessions.providerGeneration &&
        context.provider === ContentSessions.provider &&
        context.scope == context.repository.scope

    private suspend fun context(stack: Stack): BackupImportContext? {
        if (!alive || ContentPrivacyBoundary.isChanging) return null
        val provider = ContentSessions.provider ?: return null
        val providerGeneration = ContentSessions.providerGeneration
        val privacyGeneration = ContentPrivacyBoundary.generation
        val repository = provider.organizationTarget(stack) ?: return null
        val context = BackupImportContext(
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

    fun clearFile() {
        if (state.value.reading || state.value.stacks.values.any { it.busy }) return
        fileGeneration++
        Stack.entries.forEach { stack ->
            requests[stack] = requests.getValue(stack) + 1
            update(stack) { it.copy(source = null, preview = null, failed = false, constraint = null) }
        }
        mutableState.update { it.copy(fileId = null, readFailed = false) }
    }

    fun readFile(read: suspend () -> DecodedBackupImport) {
        if (!alive ||
            ContentPrivacyBoundary.isChanging ||
            state.value.reading ||
            state.value.stacks.values.any { it.busy }
        ) {
            return
        }
        val generation = ++fileGeneration
        val privacyGeneration = ContentPrivacyBoundary.generation
        val providerGeneration = ContentSessions.providerGeneration
        Stack.entries.forEach { stack ->
            requests[stack] = requests.getValue(stack) + 1
            update(stack) { it.copy(source = null, preview = null, failed = false, constraint = null) }
        }
        mutableState.update { it.copy(reading = true, fileId = null, readFailed = false) }
        screenModelScope.launch {
            try {
                val decoded = withContext(readDispatcher) { read() }
                if (!alive || generation != fileGeneration) return@launch
                check(
                    !ContentPrivacyBoundary.isChanging &&
                        ContentPrivacyBoundary.generation == privacyGeneration &&
                        ContentSessions.providerGeneration == providerGeneration,
                )
                check(
                    decoded.manga.stack == Stack.MANGA &&
                        decoded.anime.stack == Stack.ANIME &&
                        decoded.manga.importSourceId == decoded.importSourceId &&
                        decoded.anime.importSourceId == decoded.importSourceId,
                )
                update(Stack.MANGA) { it.copy(source = decoded.manga) }
                update(Stack.ANIME) { it.copy(source = decoded.anime) }
                mutableState.update {
                    it.copy(reading = false, fileId = decoded.importSourceId, legacy = decoded.isLegacy)
                }
            } catch (error: Exception) {
                if (error is CancellationException) throw error
                if (alive && generation == fileGeneration) {
                    mutableState.update { it.copy(reading = false, readFailed = true) }
                }
            }
        }
    }

    fun refresh(stack: Stack) {
        if (state.value.reading || state.value.stacks.getValue(stack).busy) return
        val request = requests.getValue(stack) + 1
        requests[stack] = request
        update(stack) { it.copy(busy = true, preview = null, failed = false, constraint = null) }
        screenModelScope.launch {
            try {
                val context = context(stack)
                val jobs = context?.repository?.backupImportJobs().orEmpty()
                if (requests[stack] != request || !alive) return@launch
                check(context == null || current(context))
                check(jobs.all { it.stack == stack && it.scope == context?.scope })
                update(stack) { it.copy(available = context != null, busy = false, jobs = jobs) }
            } catch (error: Exception) {
                if (error is CancellationException) throw error
                if (requests[stack] == request &&
                    alive
                ) {
                    update(stack) {
                        it.copy(
                            busy = false,
                            failed = true,
                            constraint = (error as? BackupImportConstraintException)?.constraint,
                        )
                    }
                }
            }
        }
    }

    fun preview(stack: Stack) {
        val source = state.value.stacks.getValue(stack).source ?: return
        if (state.value.reading || state.value.stacks.getValue(stack).busy) return
        val request = requests.getValue(stack) + 1
        requests[stack] = request
        update(stack) { it.copy(busy = true, preview = null, failed = false, constraint = null) }
        screenModelScope.launch {
            try {
                val context = requireNotNull(context(stack))
                val preview = context.repository.previewBackupImport(source) { current(context) }
                if (requests[stack] != request || !alive) return@launch
                check(
                    current(context) &&
                        preview.stack == stack &&
                        preview.scope == context.scope &&
                        preview.source == source,
                )
                update(stack) {
                    it.copy(
                        busy = false,
                        preview = BackupImportPreviewDecision(preview, UUID.randomUUID().toString(), context),
                    )
                }
            } catch (error: Exception) {
                if (error is CancellationException) throw error
                if (requests[stack] == request &&
                    alive
                ) {
                    update(stack) {
                        it.copy(
                            busy = false,
                            failed = true,
                            constraint = (error as? BackupImportConstraintException)?.constraint,
                        )
                    }
                }
            }
        }
    }

    fun dismiss(stack: Stack) {
        if (state.value.reading || state.value.stacks.getValue(stack).busy) return
        requests[stack] = requests.getValue(stack) + 1
        update(stack) { it.copy(preview = null) }
    }

    fun confirm(stack: Stack, decision: BackupImportPreviewDecision, recoverHistory: Set<String> = emptySet()) {
        val observed = state.value.stacks.getValue(stack)
        if (observed.busy || observed.preview !== decision || !current(decision.context)) return
        update(stack) { it.copy(busy = true, preview = null, failed = false, constraint = null) }
        execute(stack, decision.context) {
            decision.context.repository.startBackupImport(decision.preview, recoverHistory) {
                current(decision.context)
            }
        }
    }

    fun resume(stack: Stack, job: LocalIncorporationJob) {
        val observed = state.value.stacks.getValue(stack)
        if (observed.busy || job !in observed.jobs || job.status != LocalIncorporationStatus.RUNNING) return
        update(stack) { it.copy(busy = true, preview = null, failed = false, constraint = null) }
        screenModelScope.launch {
            try {
                val context = requireNotNull(context(stack))
                check(job.scope == context.scope && job.stack == stack)
                runBatches(stack, context, job)
            } catch (error: Exception) {
                if (error is CancellationException) throw error
                if (alive) {
                    update(stack) {
                        it.copy(
                            busy = false,
                            failed = true,
                            constraint = (error as? BackupImportConstraintException)?.constraint,
                        )
                    }
                }
            }
        }
    }

    private fun execute(
        stack: Stack,
        context: BackupImportContext,
        start: suspend () -> LocalIncorporationJob,
    ) {
        screenModelScope.launch {
            try {
                check(current(context))
                runBatches(stack, context, start())
            } catch (error: Exception) {
                if (error is CancellationException) throw error
                if (alive) {
                    update(stack) {
                        it.copy(
                            busy = false,
                            failed = true,
                            constraint = (error as? BackupImportConstraintException)?.constraint,
                        )
                    }
                }
            }
        }
    }

    private suspend fun runBatches(stack: Stack, context: BackupImportContext, initial: LocalIncorporationJob) {
        var job = initial
        while (true) {
            check(current(context) && job.scope == context.scope && job.stack == stack)
            update(stack) { it.copy(jobs = it.jobs.filterNot { previous -> previous.jobId == job.jobId } + job) }
            if (job.status != LocalIncorporationStatus.RUNNING) break
            val previous = job.completed
            val previousMessage = job.message
            job = context.repository.resumeBackupImport(job.jobId, batchSize = 8) { current(context) }
            check(
                job.status != LocalIncorporationStatus.RUNNING ||
                    job.completed > previous ||
                    job.message != previousMessage,
            )
            yield()
        }
        update(stack) { it.copy(busy = false) }
    }
}
