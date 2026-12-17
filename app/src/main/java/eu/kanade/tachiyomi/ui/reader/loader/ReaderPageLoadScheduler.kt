package eu.kanade.tachiyomi.ui.reader.loader

import eu.kanade.tachiyomi.source.model.Page
import eu.kanade.tachiyomi.ui.reader.model.ReaderPage
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import java.net.SocketTimeoutException
import java.util.concurrent.ConcurrentHashMap

internal class ReaderPageLoadScheduler(
    private val scope: CoroutineScope,
    private val sourceId: Long,
    private val canLoadAhead: () -> Boolean,
    private val coordinator: ReaderPageLoadCoordinator = SourcePageLoadCoordinator.instance,
    private val requiresNetwork: (ReaderPage) -> Boolean = { true },
    private val loadCached: ((ReaderPage) -> Boolean)? = null,
    private val load: suspend (ReaderPage, Boolean) -> Unit,
) {
    constructor(
        scope: CoroutineScope,
        sourceId: Long,
        canLoadAhead: () -> Boolean,
        coordinator: ReaderPageLoadCoordinator,
        requiresNetwork: (ReaderPage) -> Boolean,
        loadCached: ((ReaderPage) -> Boolean)?,
        load: suspend (ReaderPage) -> Unit,
    ) : this(
        scope = scope,
        sourceId = sourceId,
        canLoadAhead = canLoadAhead,
        coordinator = coordinator,
        requiresNetwork = requiresNetwork,
        loadCached = loadCached,
        load = { page, _ -> load(page) },
    )

    private val lock = Any()
    private val downloads = mutableMapOf<Int, Load>()
    private val pendingLoads = mutableMapOf<Int, MutableSet<Job>>()
    private val consecutiveFailures = mutableMapOf<Int, Int>()
    private val nextRetryAt = mutableMapOf<Int, Long>()
    private var planningJob: Job? = null
    private var plan: Plan? = null
    private var focusedIndex: Int? = null
    private var plannedIndices: Set<Int> = emptySet()

    suspend fun loadPage(pages: List<ReaderPage>, index: Int, forceReload: Boolean = false) {
        if (index !in pages.indices) return
        synchronized(lock) {
            if (forceReload) {
                launchOnce(pages[index], foreground = index == focusedIndex)
            }
            focusedIndex?.let { schedule(pages, it, forceReplan = forceReload) }
        }
        awaitCancellation()
    }

    fun schedule(pages: List<ReaderPage>, index: Int, forceReplan: Boolean = false) {
        if (index !in pages.indices) return
        synchronized(lock) {
            focusedIndex = index
            val nextPlan = Plan(pages, index, canLoadAhead())
            if (plan != nextPlan) {
                downloads.filter { (page, request) -> page != index && !request.started }
                    .values.forEach { it.job.cancel() }
            }
            launchOnce(pages[index], foreground = true)
            if (!forceReplan && plan == nextPlan && planningJob?.isActive == true) return
            plan = nextPlan
            val ordered = buildList {
                add(pages[index])
                pages.getOrNull(index - 1)?.let(::add)
                pages.getOrNull(index + 1)?.let(::add)
                addAll(pages.drop(index + 2))
                addAll(pages.take((index - 1).coerceAtLeast(0)).asReversed())
            }
            val permitted = if (nextPlan.loadAhead) ordered else ordered.filter { it.index in (index - 1)..(index + 4) }
            plannedIndices = permitted.mapTo(HashSet()) { it.index }
            // Let an admitted transfer finish; only discard work that has not reached the network.
            downloads.filter { (page, request) -> page !in plannedIndices && !request.started }
                .values.forEach { it.job.cancel() }
            planningJob?.cancel()
            planningJob = scope.launch {
                for (page in permitted) {
                    if (!canLoadAhead() && page.index !in (index - 1)..(index + 4)) continue
                    val job = synchronized(lock) {
                        coroutineContext.ensureActive()
                        if (plan !== nextPlan) return@launch
                        launchOnce(page, foreground = page.index == focusedIndex)
                    }
                    job?.join()
                }
            }
        }
    }

    fun retry(page: ReaderPage) {
        synchronized(lock) {
            val previous = downloads[page.index]
            if (previous != null && previous.isManualRetry && !previous.job.isCancelled && !previous.job.isCompleted) {
                return
            }
            previous?.job?.cancel()
            page.status = Page.State.QUEUE
            launchOnce(page, foreground = true, retry = true)
        }
    }

    fun deactivate() {
        synchronized(lock) {
            focusedIndex = null
            plan = null
            plannedIndices = emptySet()
            planningJob?.cancel()
            planningJob = null
            downloads.values.filterNot { it.started }.forEach { it.job.cancel() }
        }
    }

    private fun launchOnce(page: ReaderPage, foreground: Boolean, retry: Boolean = false): Job? {
        val previous = downloads[page.index]
        if (!retry && previous != null && !previous.job.isCancelled && !previous.job.isCompleted) {
            if (!foreground || previous.foreground || previous.started) return previous.job
            previous.job.cancel()
        }
        val predecessors = pendingLoads[page.index].orEmpty().filterNot { it.isCompleted }
        if (!retry && predecessors.isEmpty() && page.status != Page.State.QUEUE) return null
        val request = Load(foreground, isManualRetry = retry)
        val pageRetryAt = if (retry) nextRetryAt[page.index] ?: 0L else 0L
        val job = scope.launch(start = CoroutineStart.LAZY) {
            predecessors.joinAll()
            try {
                coroutineContext.ensureActive()
                val network = retry || requiresNetwork(page)
                // A cache hit can disappear before loading; a miss or explicit retry still needs network admission.
                if (!retry && !network && loadCached?.invoke(page) == true) return@launch
                val begin = {
                    synchronized(lock) {
                        coroutineContext.ensureActive()
                        request.started = true
                    }
                }
                val runLoad: suspend () -> Unit = {
                    load(page, retry)
                    recordPageOutcome(page)
                }
                if (network || loadCached != null) {
                    coordinator.withPermit(
                        sourceId = sourceId,
                        foreground = foreground,
                        onStart = begin,
                        manualRetry = retry,
                        minStartAt = pageRetryAt,
                        block = runLoad,
                    )
                } else {
                    begin()
                    runLoad()
                }
            } catch (e: CancellationException) {
                if (e is TimeoutCancellationException) {
                    page.stream = null
                    page.errorFlow.value = SocketTimeoutException(e.message ?: "Image transfer timed out").apply {
                        initCause(e)
                    }
                    page.status = Page.State.ERROR
                    recordPageOutcome(page)
                    return@launch
                }
                page.stream = null
                page.status = Page.State.QUEUE
                throw e
            }
        }
        request.job = job
        downloads[page.index] = request
        pendingLoads.getOrPut(page.index) { mutableSetOf() }.add(job)
        job.invokeOnCompletion {
            synchronized(lock) {
                if (downloads[page.index] === request) downloads.remove(page.index)
                pendingLoads[page.index]?.let { pending ->
                    pending.remove(job)
                    if (pending.isEmpty()) pendingLoads.remove(page.index)
                }
            }
        }
        job.start()
        return job
    }

    private fun recordPageOutcome(page: ReaderPage) {
        synchronized(lock) {
            when (page.status) {
                Page.State.READY -> {
                    consecutiveFailures.remove(page.index)
                    nextRetryAt.remove(page.index)
                }
                Page.State.ERROR -> {
                    val failures = ((consecutiveFailures[page.index] ?: 0) + 1).coerceAtMost(4)
                    consecutiveFailures[page.index] = failures
                    nextRetryAt[page.index] = coordinator.currentTimeMillis() + retryBackoffMillis(failures)
                }
                else -> Unit
            }
        }
    }

    private data class Plan(val pages: List<ReaderPage>, val index: Int, val loadAhead: Boolean)

    private class Load(val foreground: Boolean, val isManualRetry: Boolean = false) {
        lateinit var job: Job
        var started = false
    }

    companion object {
        internal fun retryBackoffMillis(consecutiveFailures: Int): Long = when {
            consecutiveFailures <= 0 -> 0L
            consecutiveFailures == 1 -> 1_000L
            consecutiveFailures == 2 -> 2_000L
            consecutiveFailures == 3 -> 4_000L
            else -> 8_000L
        }
    }
}

internal object SourcePageLoadCoordinator {
    val instance = ReaderPageLoadCoordinator()
}

internal class ReaderPageLoadCoordinator(
    private val now: () -> Long = { System.nanoTime() / 1_000_000 },
) {
    private val sources = ConcurrentHashMap<Long, Source>()

    internal fun currentTimeMillis(): Long = now()

    fun enterRecoveryProbe(sourceId: Long) {
        sources.getOrPut(sourceId) { Source() }.recovering.value = true
    }

    fun isInRecoveryProbe(sourceId: Long): Boolean = sources[sourceId]?.recovering?.value == true

    fun completeRecoveryProbe(sourceId: Long): Boolean {
        val source = sources[sourceId] ?: return false
        return synchronized(source) {
            if (source.recovering.value) {
                source.recovering.value = false
                true
            } else {
                false
            }
        }
    }

    suspend fun <T> withPermit(
        sourceId: Long,
        foreground: Boolean,
        onStart: () -> Unit = {},
        manualRetry: Boolean = false,
        minStartAt: Long = 0L,
        block: suspend () -> T,
    ): T {
        val source = sources.getOrPut(sourceId) { Source() }
        if (foreground) {
            if (manualRetry) {
                awaitManualRetryPacing(source, minStartAt)
            }
            val execute: suspend () -> T = {
                source.transfers.withPermit {
                    synchronized(source) { source.lastStart = now() }
                    onStart()
                    block()
                }
            }
            return if (source.recovering.value) {
                source.probe.withPermit { execute() }
            } else {
                execute()
            }
        }
        return source.preloads.withPermit {
            while (true) {
                if (source.recovering.value) {
                    source.recovering.first { !it }
                }
                val wait = synchronized(source) { source.lastStart?.let { it + PRELOAD_INTERVAL_MS - now() } ?: 0L }
                if (wait > 0) delay(wait)
                if (source.recovering.value) continue
                source.transfers.acquire()
                val admitted = synchronized(source) {
                    if (!source.recovering.value &&
                        source.lastStart?.let { now() - it >= PRELOAD_INTERVAL_MS } != false
                    ) {
                        source.lastStart = now()
                        true
                    } else {
                        false
                    }
                }
                if (!admitted) {
                    source.transfers.release()
                    continue
                }
                try {
                    onStart()
                    return@withPermit block()
                } finally {
                    source.transfers.release()
                }
            }
            @Suppress("UNREACHABLE_CODE")
            error("Unreachable")
        }
    }

    private suspend fun awaitManualRetryPacing(source: Source, minStartAt: Long) {
        while (true) {
            val wait = synchronized(source) {
                val currentTime = now()
                val sourceWait = source.lastManualRetryStart?.let { it + RETRY_MIN_INTERVAL_MS - currentTime } ?: 0L
                val pageWait = minStartAt - currentTime
                maxOf(sourceWait, pageWait, 0L)
            }
            if (wait > 0L) delay(wait)
            val admitted = synchronized(source) {
                val currentTime = now()
                val sourceReady = source.lastManualRetryStart?.let {
                    currentTime - it >= RETRY_MIN_INTERVAL_MS
                } != false
                val pageReady = currentTime >= minStartAt
                if (sourceReady && pageReady) {
                    source.lastManualRetryStart = currentTime
                    true
                } else {
                    false
                }
            }
            if (admitted) return
        }
    }

    private class Source {
        val transfers = Semaphore(2)
        val preloads = Semaphore(1)
        val probe = Semaphore(1)
        val recovering = MutableStateFlow(false)
        var lastStart: Long? = null
        var lastManualRetryStart: Long? = null
    }

    private companion object {
        const val PRELOAD_INTERVAL_MS = 1_000L
        const val RETRY_MIN_INTERVAL_MS = 1_000L
    }
}
