package eu.kanade.tachiyomi.data.library

import android.content.Context
import androidx.work.WorkInfo
import aniyomi.domain.sync.causal.Stack
import eu.kanade.domain.entries.anime.model.isInitialCatalogHydration
import eu.kanade.domain.entries.manga.model.isInitialCatalogHydration
import eu.kanade.domain.source.anime.interactor.GetAnimeIncognitoState
import eu.kanade.domain.source.manga.interactor.GetMangaIncognitoState
import eu.kanade.domain.sync.LibrarySyncPlatform
import eu.kanade.tachiyomi.animesource.model.AnimeUpdateStrategy
import eu.kanade.tachiyomi.data.library.anime.AnimeLibraryUpdateJob
import eu.kanade.tachiyomi.data.library.anime.selectAnimeForLibraryUpdate
import eu.kanade.tachiyomi.data.library.manga.MangaLibraryUpdateJob
import eu.kanade.tachiyomi.source.model.UpdateStrategy
import eu.kanade.tachiyomi.util.system.workManager
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import logcat.LogPriority
import mihon.core.database.DatabaseInitializer
import tachiyomi.core.common.util.system.logcat
import tachiyomi.domain.entries.anime.interactor.GetLibraryAnime
import tachiyomi.domain.entries.manga.interactor.GetLibraryManga
import tachiyomi.domain.items.season.interactor.GetAnimeSeasonsByParentId
import tachiyomi.domain.source.anime.service.AnimeSourceManager
import tachiyomi.domain.source.manga.service.MangaSourceManager
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.get
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger

internal const val HYDRATION_BATCH_LIMIT = 25
internal const val HYDRATION_CONCURRENCY = 3
internal const val HYDRATION_NEXT_BATCH_DELAY_SECONDS = 5L
internal const val HYDRATION_SOURCE_DEBOUNCE_MS = 3_000L
internal const val HYDRATION_SYNC_DEBOUNCE_MS = 2_000L

internal data class HydrationSelection<T>(
    val batch: List<T>,
    val hasMore: Boolean,
)

internal fun <T> filterPublicLibraryItems(
    items: List<T>,
    sourceIdOf: (T) -> Long,
    isIncognito: (Long) -> Boolean,
): List<T> {
    if (items.isEmpty()) return emptyList()
    val cache = HashMap<Long, Boolean>()
    return items.filterNot { item ->
        val sourceId = sourceIdOf(item)
        cache.getOrPut(sourceId) { isIncognito(sourceId) }
    }
}

internal class PublicLibraryUpdateTracker<T>(
    items: List<T>,
    private val hydrationOnly: Boolean,
    private val sourceIdOf: (T) -> Long,
    private val titleOf: (T) -> String,
    private val isIncognito: (Long) -> Boolean,
) {
    val publicTotal: Int = if (hydrationOnly) {
        0
    } else {
        filterPublicLibraryItems(items, sourceIdOf, isIncognito).size
    }
    val hasPublicWork: Boolean get() = !hydrationOnly && publicTotal > 0

    private val completed = AtomicInteger(0)
    private val updatingPublic = CopyOnWriteArrayList<T>()

    fun onStart(
        item: T,
        onProgress: (current: Int, total: Int, title: String?) -> Unit,
        onNotify: (List<T>, Int, Int) -> Unit,
    ): Boolean {
        if (!hasPublicWork || isIncognito(sourceIdOf(item))) return false
        updatingPublic.add(item)
        val visibleBefore = filterPublicLibraryItems(updatingPublic, sourceIdOf, isIncognito)
        val current = completed.get()
        onProgress(current, publicTotal, titleOf(item))
        onNotify(visibleBefore, current, publicTotal)
        return true
    }

    fun onFinish(
        item: T,
        visibleAtStart: Boolean,
        onProgress: (current: Int, total: Int, title: String?) -> Unit,
        onNotify: (List<T>, Int, Int) -> Unit,
    ) {
        if (!visibleAtStart) return
        updatingPublic.remove(item)
        val current = completed.incrementAndGet()
        val visibleAfter = filterPublicLibraryItems(updatingPublic, sourceIdOf, isIncognito)
        onProgress(current, publicTotal, visibleAfter.firstOrNull()?.let(titleOf))
        onNotify(visibleAfter, current, publicTotal)
    }
}

internal fun <T> selectHydrationBatch(
    candidates: List<T>,
    limit: Int = HYDRATION_BATCH_LIMIT,
    idOf: (T) -> Long,
    sourceIdOf: (T) -> Long,
    titleOf: (T) -> String,
    isEligible: (T) -> Boolean,
): HydrationSelection<T> {
    val eligible = candidates
        .asSequence()
        .filter(isEligible)
        .distinctBy(idOf)
        .toList()
    if (eligible.isEmpty() || limit <= 0) {
        return HydrationSelection(emptyList(), false)
    }

    // Round-robin across sources so a single large source does not starve others or burst one host.
    val queues = eligible
        .groupBy(sourceIdOf)
        .toSortedMap()
        .values
        .map { group -> ArrayDeque(group.sortedBy(titleOf)) }
        .toMutableList()

    val selected = ArrayList<T>(minOf(limit, eligible.size))
    while (selected.size < limit && queues.isNotEmpty()) {
        val iterator = queues.iterator()
        while (iterator.hasNext() && selected.size < limit) {
            val queue = iterator.next()
            selected.add(queue.removeFirst())
            if (queue.isEmpty()) iterator.remove()
        }
    }
    return HydrationSelection(
        batch = selected,
        hasMore = eligible.size > selected.size,
    )
}

class SyncCatalogHydrationObserver(
    private val context: Context,
    private val databaseInitializer: DatabaseInitializer,
    private val mangaSourceManager: MangaSourceManager,
    private val animeSourceManager: AnimeSourceManager,
    private val getLibraryManga: GetLibraryManga,
    private val getLibraryAnime: GetLibraryAnime,
    private val getAnimeSeasonsByParentId: GetAnimeSeasonsByParentId,
    private val remoteMaterializations: Flow<Stack> = LibrarySyncPlatform.remoteMaterializations,
    private val enqueueManga: () -> Unit = { MangaLibraryUpdateJob.startHydration(context) },
    private val enqueueAnime: () -> Unit = { AnimeLibraryUpdateJob.startHydration(context) },
    private val isHydrationActive: (Stack) -> Boolean = { stack -> isHydrationWorkActive(context, stack) },
    private val isMangaIncognito: (Long) -> Boolean = { Injekt.get<GetMangaIncognitoState>().await(it) },
    private val isAnimeIncognito: (Long) -> Boolean = { Injekt.get<GetAnimeIncognitoState>().await(it) },
    private val sourceDebounceMs: Long = HYDRATION_SOURCE_DEBOUNCE_MS,
    private val syncDebounceMs: Long = HYDRATION_SYNC_DEBOUNCE_MS,
) {
    private val lock = Any()
    private var scope: CoroutineScope? = null
    private var started = false
    private val syncJobs = mutableMapOf<Stack, Job>()
    private val sourceJobs = mutableMapOf<Stack, Job>()
    private val pendingSourceIds = mutableMapOf<Stack, MutableSet<Long>>()

    fun start(observerScope: CoroutineScope) {
        synchronized(lock) {
            if (started) return
            started = true
            scope = observerScope
        }

        observerScope.launch {
            observeMangaSources()
        }
        observerScope.launch {
            observeAnimeSources()
        }
        observerScope.launch {
            remoteMaterializations.collect { stack ->
                requestHydration(stack)
            }
        }
    }

    fun requestHydration(stack: Stack) {
        val activeScope = synchronized(lock) { scope } ?: return
        synchronized(lock) {
            syncJobs[stack]?.cancel()
            syncJobs[stack] = activeScope.launch {
                delay(syncDebounceMs)
                triggerHydrationIfNeeded(stack, targetSourceIds = null)
            }
        }
    }

    private suspend fun observeMangaSources() {
        if (!databaseInitializer.awaitReadyOrFailure()) return
        mangaSourceManager.isInitialized.first { it }
        var previousIds: Set<Long>? = null
        mangaSourceManager.catalogueSources.collect { sources ->
            val currentIds = sources.mapTo(mutableSetOf()) { it.id }
            val added = previousIds?.let { prev -> currentIds - prev } ?: currentIds
            previousIds = currentIds
            if (added.isNotEmpty()) {
                scheduleSourceHydration(Stack.MANGA, added)
            }
        }
    }

    private suspend fun observeAnimeSources() {
        if (!databaseInitializer.awaitReadyOrFailure()) return
        animeSourceManager.isInitialized.first { it }
        var previousIds: Set<Long>? = null
        animeSourceManager.catalogueSources.collect { sources ->
            val currentIds = sources.mapTo(mutableSetOf()) { it.id }
            val added = previousIds?.let { prev -> currentIds - prev } ?: currentIds
            previousIds = currentIds
            if (added.isNotEmpty()) {
                scheduleSourceHydration(Stack.ANIME, added)
            }
        }
    }

    private fun scheduleSourceHydration(stack: Stack, addedIds: Set<Long>) {
        val activeScope = synchronized(lock) { scope } ?: return
        synchronized(lock) {
            pendingSourceIds.getOrPut(stack) { mutableSetOf() }.addAll(addedIds)
            sourceJobs[stack]?.cancel()
            sourceJobs[stack] = activeScope.launch {
                delay(sourceDebounceMs)
                val targetIds = synchronized(lock) {
                    pendingSourceIds.remove(stack)?.toSet().orEmpty()
                }
                if (targetIds.isNotEmpty()) {
                    triggerHydrationIfNeeded(stack, targetSourceIds = targetIds)
                }
            }
        }
    }

    private suspend fun triggerHydrationIfNeeded(stack: Stack, targetSourceIds: Set<Long>?) {
        runCatching {
            if (!databaseInitializer.awaitReadyOrFailure()) return
            if (isHydrationActive(stack)) return
            when (stack) {
                Stack.MANGA -> {
                    mangaSourceManager.isInitialized.first { it }
                    val incognitoBySource = HashMap<Long, Boolean>()
                    val hasEligible = getLibraryManga.await().any { entry ->
                        val manga = entry.manga
                        manga.isInitialCatalogHydration() &&
                            manga.updateStrategy == UpdateStrategy.ALWAYS_UPDATE &&
                            !incognitoBySource.getOrPut(manga.source) { isMangaIncognito(manga.source) } &&
                            (targetSourceIds == null || manga.source in targetSourceIds) &&
                            mangaSourceManager.get(manga.source) != null
                    }
                    if (hasEligible) {
                        enqueueManga()
                    }
                }
                Stack.ANIME -> {
                    animeSourceManager.isInitialized.first { it }
                    val candidates = selectAnimeForLibraryUpdate(
                        libraryAnime = getLibraryAnime.await(),
                        includeSeasons = true,
                        retryIds = null,
                        getSeasons = getAnimeSeasonsByParentId::await,
                    )
                    val incognitoBySource = HashMap<Long, Boolean>()
                    val hasEligible = candidates.any { entry ->
                        val anime = entry.anime
                        anime.isInitialCatalogHydration() &&
                            anime.updateStrategy == AnimeUpdateStrategy.ALWAYS_UPDATE &&
                            !incognitoBySource.getOrPut(anime.source) { isAnimeIncognito(anime.source) } &&
                            (targetSourceIds == null || anime.source in targetSourceIds) &&
                            animeSourceManager.get(anime.source) != null
                    }
                    if (hasEligible) {
                        enqueueAnime()
                    }
                }
            }
        }.onFailure { error ->
            logcat(LogPriority.WARN, error) { "Failed to check automatic catalog hydration for $stack" }
        }
    }
}

private fun isHydrationWorkActive(context: Context, stack: Stack): Boolean {
    val workName = when (stack) {
        Stack.MANGA -> MangaLibraryUpdateJob.WORK_NAME_HYDRATION
        Stack.ANIME -> AnimeLibraryUpdateJob.WORK_NAME_HYDRATION
    }
    return runCatching {
        context.workManager.getWorkInfosForUniqueWork(workName).get().any { info ->
            info.state == WorkInfo.State.RUNNING || info.state == WorkInfo.State.ENQUEUED
        }
    }.getOrDefault(false)
}
