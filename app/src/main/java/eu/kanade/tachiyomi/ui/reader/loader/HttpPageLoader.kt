package eu.kanade.tachiyomi.ui.reader.loader

import aniyomi.util.DataSaver
import aniyomi.util.DataSaver.Companion.getImage
import eu.kanade.domain.source.service.SourcePreferences
import eu.kanade.tachiyomi.data.cache.ChapterCache
import eu.kanade.tachiyomi.data.cache.InMemoryPageImageStore
import eu.kanade.tachiyomi.data.cache.PageImageStore
import eu.kanade.tachiyomi.data.database.models.manga.toDomainChapter
import eu.kanade.tachiyomi.network.HttpException
import eu.kanade.tachiyomi.network.SourceRequestCoordinator
import eu.kanade.tachiyomi.network.requireSourceSuccess
import eu.kanade.tachiyomi.source.model.Page
import eu.kanade.tachiyomi.source.online.HttpSource
import eu.kanade.tachiyomi.ui.reader.isSourceAccessError
import eu.kanade.tachiyomi.ui.reader.model.ReaderChapter
import eu.kanade.tachiyomi.ui.reader.model.ReaderPage
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import tachiyomi.core.common.util.lang.causeChain
import tachiyomi.core.common.util.lang.launchIO
import tachiyomi.core.common.util.lang.withIOContext
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.get
import java.net.SocketTimeoutException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit

/**
 * Loader used to load chapters from an online source.
 */
internal class HttpPageLoader(
    private val chapter: ReaderChapter,
    private val source: HttpSource,
    private val chapterCache: ChapterCache = Injekt.get(),
    // SY -->
    private val sourcePreferences: SourcePreferences = Injekt.get(),
    // SY <--
    private val canLoadAhead: () -> Boolean = { false },
    private val sourceRequests: SourceRequestCoordinator = Injekt.get(),
    private val coordinator: ReaderPageLoadCoordinator = SourcePageLoadCoordinator.instance,
    private val onSourceRecovered: (() -> Unit)? = null,
    private val scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.IO),
    private val privateSession: Boolean = false,
    imageStore: PageImageStore? = null,
) : PageLoader() {

    private val ownsImageStore = privateSession && imageStore == null
    private val imageStore: PageImageStore = imageStore ?: if (privateSession) {
        InMemoryPageImageStore()
    } else {
        chapterCache
    }
    private val storedImageUrls = ConcurrentHashMap.newKeySet<String>()

    private val scheduler = ReaderPageLoadScheduler(
        scope = scope,
        sourceId = source.id,
        canLoadAhead = canLoadAhead,
        coordinator = coordinator,
        requiresNetwork = { page -> page.imageUrl?.let { !this.imageStore.isImageInCache(it) } ?: true },
        loadCached = ::loadCachedPage,
        load = ::internalLoadPage,
    )

    // SY -->
    private val dataSaver = DataSaver(source, sourcePreferences)
    // SY <--

    override var isLocal: Boolean = false

    /**
     * Returns the page list for a chapter. It tries to return the page list from the local cache,
     * otherwise fallbacks to network.
     */
    override suspend fun getPages(): List<ReaderPage> {
        val pages = if (privateSession) {
            fetchPagesFromSource()
        } else {
            try {
                chapterCache.getPageListFromCache(chapter.chapter.toDomainChapter()!!)
            } catch (e: Throwable) {
                if (e is CancellationException && e !is TimeoutCancellationException) {
                    throw e
                }
                fetchPagesFromSource()
            }
        }
        return pages.mapIndexed { index, page ->
            // Don't trust sources and use our own indexing
            ReaderPage(index, page.url, page.imageUrl)
        }
    }

    private suspend fun fetchPagesFromSource(): List<Page> {
        return try {
            sourceRequests.withReaderRequest(source.id) { source.getPageList(chapter.chapter) }.also {
                if (coordinator.completeRecoveryProbe(source.id)) {
                    onSourceRecovered?.invoke()
                }
            }
        } catch (networkError: Throwable) {
            if (networkError.isSourceAccessError() || sourceRequests.readerTransientFailures(source.id) >= 3) {
                coordinator.enterRecoveryProbe(source.id)
            }
            throw networkError
        }
    }

    /**
     * Loads a page and schedules nearby pages, reloading images evicted from the cache.
     */
    override suspend fun loadPage(page: ReaderPage) = withIOContext {
        val imageUrl = page.imageUrl
        var wasEvicted = false

        // Check if the image has been deleted
        if (page.status == Page.State.READY &&
            imageUrl != null &&
            !imageStore.isImageInCache(imageUrl)
        ) {
            page.status = Page.State.QUEUE
            wasEvicted = true
        }

        scheduler.loadPage(page.chapter.pages.orEmpty(), page.index, forceReload = wasEvicted)
    }

    fun preloadPages(pages: List<ReaderPage>, index: Int) {
        scheduler.schedule(pages, index.coerceIn(pages.indices))
    }

    fun stopPreloading() {
        scheduler.deactivate()
    }

    override fun retryPage(page: ReaderPage) {
        scheduler.retry(page)
    }

    override fun recycle() {
        super.recycle()
        scope.cancel()

        if (privateSession) {
            storedImageUrls.forEach(imageStore::remove)
            storedImageUrls.clear()
            if (ownsImageStore) {
                imageStore.evictAll()
            }
            return
        }

        // Cache current page list progress for online chapters to allow a faster reopen
        chapter.pages?.let { pages ->
            launchIO {
                try {
                    // Convert to pages without reader information
                    val pagesToSave = pages.map { Page(it.index, it.url, it.imageUrl) }
                    chapterCache.putPageListToCache(
                        chapter.chapter.toDomainChapter()!!,
                        pagesToSave,
                    )
                } catch (e: Throwable) {
                    if (e is CancellationException) {
                        throw e
                    }
                }
            }
        }
    }

    private fun loadCachedPage(page: ReaderPage): Boolean {
        val imageUrl = page.imageUrl ?: return false
        try {
            if (!imageStore.isImageInCache(imageUrl)) return false
            page.errorFlow.value = null
            page.stream = { imageStore.openImageStream(imageUrl) }
            page.status = Page.State.READY
            return true
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            return false
        }
    }

    /**
     * Loads the page, retrieving the image URL and downloading the image if necessary.
     * Downloaded images are stored in the chapter cache.
     *
     * @param page the page whose source image has to be downloaded.
     * @param forceRefresh when true, bypasses the disk cache and refreshes expired image URLs when supported.
     */
    private suspend fun internalLoadPage(page: ReaderPage, forceRefresh: Boolean = false) {
        val previousError = page.errorFlow.value
        page.errorFlow.value = null
        try {
            if (page.imageUrl.isNullOrEmpty()) {
                page.status = Page.State.LOAD_PAGE
                page.imageUrl = sourceRequests.withReaderRequest(source.id) { source.getImageUrl(page) }
            } else if (forceRefresh && page.url.isNotEmpty() && shouldRefreshImageUrl(previousError)) {
                val previousImageUrl = page.imageUrl
                page.status = Page.State.LOAD_PAGE
                val refreshedUrl = try {
                    sourceRequests.withReaderRequest(source.id) { source.getImageUrl(page) }
                } catch (_: UnsupportedOperationException) {
                    previousImageUrl
                }
                page.imageUrl = refreshedUrl?.takeIf { it.isNotBlank() } ?: previousImageUrl
            }
            val imageUrl = page.imageUrl!!

            if (forceRefresh || !imageStore.isImageInCache(imageUrl)) {
                page.status = Page.State.DOWNLOAD_IMAGE
                val imageResponse = sourceRequests.withReaderRequest(source.id) {
                    source.getImage(page, dataSaver).requireSourceSuccess()
                }
                imageResponse.use { response ->
                    response.body.source().timeout().deadline(IMAGE_TRANSFER_TIMEOUT_MS, TimeUnit.MILLISECONDS)
                    // Close the response on cancellation so even overridden HttpSource.getImage reads abort promptly.
                    val cancelHandle = currentCoroutineContext()[Job]?.invokeOnCompletion(onCancelling = true) {
                        if (it != null) runCatching { response.close() }
                    }
                    try {
                        imageStore.putImageToCache(imageUrl, response)
                        if (privateSession) {
                            storedImageUrls.add(imageUrl)
                        }
                    } finally {
                        cancelHandle?.dispose()
                    }
                }
            }

            page.stream = { imageStore.openImageStream(imageUrl) }
            if (coordinator.completeRecoveryProbe(source.id)) {
                resumePausedSiblingPages(page)
                onSourceRecovered?.invoke()
            }
            page.status = Page.State.READY
        } catch (e: Throwable) {
            page.stream = null
            if (e is TimeoutCancellationException) {
                page.errorFlow.value = SocketTimeoutException(e.message ?: "Image transfer timed out").apply {
                    initCause(e)
                }
                page.status = Page.State.ERROR
                return
            }
            // Cancelling a call/response fails a stalled read with IOException while the coroutine is inactive.
            if (e is CancellationException || !currentCoroutineContext().isActive) {
                page.status = Page.State.QUEUE
                currentCoroutineContext().ensureActive()
                throw e
            }
            if (e.isSourceAccessError() || sourceRequests.readerTransientFailures(source.id) >= 3) {
                coordinator.enterRecoveryProbe(source.id)
            }
            page.errorFlow.value = e
            page.status = Page.State.ERROR
        }
    }

    private fun shouldRefreshImageUrl(previousError: Throwable?): Boolean {
        if (previousError == null) return true
        val http = previousError.causeChain().filterIsInstance<HttpException>().firstOrNull()
        return http?.code in REFRESH_IMAGE_URL_HTTP_CODES
    }

    private fun resumePausedSiblingPages(recoveredPage: ReaderPage) {
        val pages = chapter.pages ?: return
        var resetAny = false
        pages.forEach { sibling ->
            if (sibling !== recoveredPage &&
                sibling.status == Page.State.ERROR &&
                sibling.errorFlow.value.isSourceAccessError()
            ) {
                sibling.errorFlow.value = null
                sibling.status = Page.State.QUEUE
                resetAny = true
            }
        }
        if (resetAny) {
            scheduler.schedule(pages, recoveredPage.index.coerceIn(pages.indices), forceReplan = true)
        }
    }

    private companion object {
        const val IMAGE_TRANSFER_TIMEOUT_MS = 120_000L
        val REFRESH_IMAGE_URL_HTTP_CODES = setOf(403, 404, 410)
    }
}
