package eu.kanade.tachiyomi.ui.reader.loader

import eu.kanade.domain.source.service.SourcePreferences
import eu.kanade.tachiyomi.data.cache.ChapterCache
import eu.kanade.tachiyomi.data.cache.InMemoryPageImageStore
import eu.kanade.tachiyomi.data.cache.PageImageStore
import eu.kanade.tachiyomi.data.database.models.manga.Chapter
import eu.kanade.tachiyomi.network.HttpException
import eu.kanade.tachiyomi.network.SourceAccessRestriction
import eu.kanade.tachiyomi.network.SourceRequestCoordinator
import eu.kanade.tachiyomi.network.SourceRequestPausedException
import eu.kanade.tachiyomi.source.model.Page
import eu.kanade.tachiyomi.source.online.HttpSource
import eu.kanade.tachiyomi.ui.reader.collectSourceAccessWarnings
import eu.kanade.tachiyomi.ui.reader.model.InsertPage
import eu.kanade.tachiyomi.ui.reader.model.ReaderChapter
import eu.kanade.tachiyomi.ui.reader.model.ReaderPage
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.just
import io.mockk.mockk
import io.mockk.runs
import io.mockk.verify
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.MediaType
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import okio.BufferedSource
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import java.io.IOException
import java.net.SocketTimeoutException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

class HttpPageLoaderTest {
    @ParameterizedTest
    @ValueSource(ints = [403, 429])
    fun `image access errors retain their cause for both fresh and cached page lists`(code: Int) = runBlocking {
        for (cachedPages in listOf(false, true)) {
            val fixture = Fixture(cachedPages)
            coEvery { fixture.source.getImage(any()) } returns Response.Builder()
                .request(Request.Builder().url("https://example.test/image").build())
                .protocol(Protocol.HTTP_1_1)
                .code(code)
                .message("Rejected")
                .header("Retry-After", "60")
                .body("rejected".toResponseBody())
                .build()
            try {
                val page = fixture.loader.getPages().single()
                fixture.loader.preloadPages(listOf(page), 0)
                withTimeout(5_000) { page.statusFlow.first { it == Page.State.ERROR } }

                page.errorFlow.value.shouldBeInstanceOf<HttpException>().code shouldBe code
                val restriction = if (code == 403) {
                    SourceAccessRestriction.Forbidden()
                } else {
                    SourceAccessRestriction.RateLimited(60_000)
                }
                val warning = CompletableDeferred<SourceAccessRestriction>()
                val observer = launch {
                    page.collectSourceAccessWarnings(flowOf(restriction), flowOf(true)) {
                        warning.complete(it)
                        true
                    }
                }
                try {
                    withTimeout(5_000) { warning.await() } shouldBe restriction
                } finally {
                    observer.cancelAndJoin()
                }
                coVerify(exactly = if (cachedPages) 0 else 1) { fixture.source.getPageList(any()) }
                coVerify(exactly = 1) { fixture.source.getImage(any()) }
            } finally {
                fixture.loader.recycle()
            }
        }
    }

    @Test
    fun `cached images remain readable without source requests or source access errors`() = runBlocking {
        val fixture = Fixture(cachedPages = true, cachedImage = true)
        try {
            val page = fixture.loader.getPages().single()
            fixture.loader.preloadPages(listOf(page), 0)
            withTimeout(5_000) { page.statusFlow.first { it == Page.State.READY } }

            page.errorFlow.value shouldBe null
            coVerify(exactly = 0) { fixture.requests.withReaderRequest<Any?>(any(), any()) }
            coVerify(exactly = 0) { fixture.source.getImage(any()) }
        } finally {
            fixture.loader.recycle()
        }
    }

    @Test
    fun `cache eviction cannot admit a third network transfer`() = runBlocking<Unit> {
        val sourceId = 8_765_432_101L
        val release = CompletableDeferred<Unit>()
        val admitted = List(2) { CompletableDeferred<Unit>() }
        val occupants = admitted.map { signal ->
            launch(Dispatchers.IO) {
                SourcePageLoadCoordinator.instance.withPermit(sourceId, foreground = true) {
                    signal.complete(Unit)
                    release.await()
                }
            }
        }
        withTimeout(5_000) { admitted.forEach { it.await() } }
        val classifiedCached = CompletableDeferred<Unit>()
        val imageRequested = CompletableDeferred<Unit>()
        val checks = AtomicInteger()
        val fixture = Fixture(
            cachedPages = true,
            sourceId = sourceId,
            cachePresence = {
                val present = checks.incrementAndGet() == 1
                if (present) classifiedCached.complete(Unit)
                present
            },
        )
        coEvery { fixture.source.getImage(any()) } coAnswers {
            imageRequested.complete(Unit)
            throw HttpException(403)
        }
        try {
            val page = fixture.loader.getPages().single()
            fixture.loader.preloadPages(listOf(page), 0)
            withTimeout(5_000) { classifiedCached.await() }
            withTimeoutOrNull(500) { imageRequested.await() } shouldBe null
            checks.get() shouldBe 2

            release.complete(Unit)
            withTimeout(5_000) { page.statusFlow.first { it == Page.State.ERROR } }
            coVerify(exactly = 1) { fixture.source.getImage(any()) }
        } finally {
            fixture.loader.recycle()
            release.complete(Unit)
            occupants.forEach { it.join() }
        }
    }

    @Test
    fun `cancelling a stalled image body read closes the response, resets page to QUEUE, and releases permits`() =
        runBlocking<Unit> {
            val coordinator = ReaderPageLoadCoordinator()
            val fixture = Fixture(cachedPages = true, coordinator = coordinator)
            val bodyReadEntered = CountDownLatch(1)
            val closeLatch = CountDownLatch(1)
            val responseClosed = AtomicBoolean(false)
            val body = object : ResponseBody() {
                override fun contentLength(): Long = -1L
                override fun contentType(): MediaType? = null
                override fun source(): BufferedSource = Buffer()
                override fun close() {
                    responseClosed.set(true)
                    closeLatch.countDown()
                }
            }
            coEvery { fixture.source.getImage(any()) } returns Response.Builder()
                .request(Request.Builder().url("https://example.test/image").build())
                .protocol(Protocol.HTTP_1_1)
                .code(200)
                .message("OK")
                .body(body)
                .build()
            every { fixture.cache.putImageToCache(any(), any()) } answers {
                bodyReadEntered.countDown()
                closeLatch.await(5, TimeUnit.SECONDS)
                throw IOException("Stream closed")
            }

            try {
                val page = fixture.loader.getPages().single()
                fixture.loader.preloadPages(listOf(page), 0)
                bodyReadEntered.await(5, TimeUnit.SECONDS) shouldBe true

                fixture.loader.recycle()
                closeLatch.await(5, TimeUnit.SECONDS) shouldBe true
                withTimeout(5_000) { page.statusFlow.first { it == Page.State.QUEUE } }

                responseClosed.get() shouldBe true
                page.status shouldBe Page.State.QUEUE
                val bothAcquired = List(2) { CompletableDeferred<Unit>() }
                val releaseBoth = CompletableDeferred<Unit>()
                val jobs = bothAcquired.map { signal ->
                    launch(Dispatchers.IO) {
                        coordinator.withPermit(1L, foreground = true) {
                            signal.complete(Unit)
                            releaseBoth.await()
                        }
                    }
                }
                withTimeout(5_000) { bothAcquired.forEach { it.await() } }
                releaseBoth.complete(Unit)
                jobs.forEach { it.join() }
            } finally {
                closeLatch.countDown()
                fixture.loader.recycle()
            }
        }

    @Test
    fun `timeout cancellation during image load marks page ERROR with SocketTimeoutException and releases permit`() =
        runBlocking<Unit> {
            val coordinator = ReaderPageLoadCoordinator()
            val fixture = Fixture(cachedPages = true, coordinator = coordinator)
            coEvery { fixture.source.getImage(any()) } coAnswers {
                withTimeout(10) { delay(5_000) }
                error("Unreachable")
            }

            try {
                val page = fixture.loader.getPages().single()
                fixture.loader.preloadPages(listOf(page), 0)
                withTimeout(5_000) { page.statusFlow.first { it == Page.State.ERROR } }

                page.errorFlow.value.shouldBeInstanceOf<SocketTimeoutException>()
                var permitReleased = false
                withTimeout(5_000) {
                    coordinator.withPermit(1L, foreground = true) { permitReleased = true }
                }
                permitReleased shouldBe true
            } finally {
                fixture.loader.recycle()
            }
        }

    @Test
    fun `retryPage bypasses corrupt cache and refreshes imageUrl with UnsupportedOperationException fallback`() =
        runBlocking<Unit> {
            val coordinator = ReaderPageLoadCoordinator()
            val fixture = Fixture(cachedPages = true, cachedImage = true, coordinator = coordinator)
            every { fixture.cache.putImageToCache(any(), any()) } just runs
            coEvery { fixture.source.getImage(any()) } answers {
                Response.Builder()
                    .request(Request.Builder().url("https://example.test/image").build())
                    .protocol(Protocol.HTTP_1_1)
                    .code(200)
                    .message("OK")
                    .body("fresh-bytes".toResponseBody())
                    .build()
            }

            try {
                // Case 1: decode error (errorFlow == null) refreshes expired imageUrl and bypasses corrupt cache
                val refreshedPage = ReaderPage(
                    index = 0,
                    url = "https://example.test/page/1",
                    imageUrl = "https://cdn.example/expired.jpg",
                )
                coEvery { fixture.source.getImageUrl(refreshedPage) } returns "https://cdn.example/fresh.jpg"

                fixture.loader.retryPage(refreshedPage)
                withTimeout(5_000) { refreshedPage.statusFlow.first { it == Page.State.READY } }

                refreshedPage.imageUrl shouldBe "https://cdn.example/fresh.jpg"
                coVerify(exactly = 1) { fixture.source.getImageUrl(refreshedPage) }
                verify(exactly = 1) { fixture.cache.putImageToCache("https://cdn.example/fresh.jpg", any()) }

                // Case 2: HTTP 404 with UnsupportedOperationException from getImageUrl falls back to previous imageUrl
                val fallbackPage = ReaderPage(
                    index = 1,
                    url = "https://example.test/page/2",
                    imageUrl = "https://cdn.example/direct.jpg",
                ).apply {
                    errorFlow.value = HttpException(404)
                    status = Page.State.ERROR
                }
                coEvery { fixture.source.getImageUrl(fallbackPage) } throws UnsupportedOperationException("Not used")

                fixture.loader.retryPage(fallbackPage)
                withTimeout(5_000) { fallbackPage.statusFlow.first { it == Page.State.READY } }

                fallbackPage.imageUrl shouldBe "https://cdn.example/direct.jpg"
                verify(exactly = 1) { fixture.cache.putImageToCache("https://cdn.example/direct.jpg", any()) }
            } finally {
                fixture.loader.recycle()
            }
        }

    @Test
    fun `successful recovery probe exits probe mode, requeues paused siblings, and invokes callback`() =
        runBlocking<Unit> {
            val coordinator = ReaderPageLoadCoordinator()
            val recoveredCount = AtomicInteger()
            val fixture = Fixture(
                cachedPages = true,
                coordinator = coordinator,
                onSourceRecovered = { recoveredCount.incrementAndGet() },
            )
            every { fixture.cache.putImageToCache(any(), any()) } just runs
            coEvery { fixture.source.getImage(any()) } answers {
                Response.Builder()
                    .request(Request.Builder().url("https://example.test/image").build())
                    .protocol(Protocol.HTTP_1_1)
                    .code(200)
                    .message("OK")
                    .body("ok".toResponseBody())
                    .build()
            }

            try {
                val page0 = ReaderPage(0, imageUrl = "https://cdn.example/0.jpg").apply {
                    chapter = fixture.chapter
                    errorFlow.value = SourceRequestPausedException(challenge = true)
                    status = Page.State.ERROR
                }
                val page1 = ReaderPage(1, imageUrl = "https://cdn.example/1.jpg").apply {
                    chapter = fixture.chapter
                    errorFlow.value = SourceRequestPausedException(challenge = true)
                    status = Page.State.ERROR
                }
                fixture.chapter.state = ReaderChapter.State.Loaded(listOf(page0, page1))
                coordinator.enterRecoveryProbe(1L)

                fixture.loader.retryPage(page0)
                withTimeout(5_000) { page0.statusFlow.first { it == Page.State.READY } }

                coordinator.isInRecoveryProbe(1L) shouldBe false
                recoveredCount.get() shouldBe 1
                withTimeout(5_000) { page1.statusFlow.first { it == Page.State.READY } }
            } finally {
                fixture.loader.recycle()
            }
        }

    @Test
    fun `incognito loader uses RAM store with zero ChapterCache access, supports InsertPage, and clears on recycle`() =
        runBlocking<Unit> {
            val coordinator = ReaderPageLoadCoordinator()
            val memoryStore = InMemoryPageImageStore(maxSizeBytes = 1024)
            val fixture = Fixture(
                cachedPages = true,
                coordinator = coordinator,
                privateSession = true,
                imageStore = memoryStore,
            )
            coEvery { fixture.source.getImage(any()) } answers {
                Response.Builder()
                    .request(Request.Builder().url("https://example.test/image").build())
                    .protocol(Protocol.HTTP_1_1)
                    .code(200)
                    .message("OK")
                    .body("incognito-image-bytes".toResponseBody())
                    .build()
            }

            try {
                val pages = fixture.loader.getPages()
                val page = pages.single()
                page.chapter = fixture.chapter
                fixture.chapter.state = ReaderChapter.State.Loaded(pages)

                fixture.loader.preloadPages(pages, 0)
                withTimeout(5_000) { page.statusFlow.first { it == Page.State.READY } }

                val primaryBytes = page.stream!!.invoke().use { it.readBytes().decodeToString() }
                primaryBytes shouldBe "incognito-image-bytes"

                val insertPage = InsertPage(page)
                val splitBytes = insertPage.stream!!.invoke().use { it.readBytes().decodeToString() }
                splitBytes shouldBe "incognito-image-bytes"

                fixture.loader.recycle()

                memoryStore.isImageInCache(page.imageUrl!!) shouldBe false
                shouldThrow<IOException> {
                    page.stream!!.invoke()
                }
                verify(exactly = 0) { fixture.cache.getPageListFromCache(any()) }
                verify(exactly = 0) { fixture.cache.putPageListToCache(any(), any()) }
                verify(exactly = 0) { fixture.cache.isImageInCache(any()) }
                verify(exactly = 0) { fixture.cache.putImageToCache(any(), any()) }
                verify(exactly = 0) { fixture.cache.getImageFile(any()) }
                coVerify(exactly = 1) { fixture.source.getPageList(any()) }
            } finally {
                fixture.loader.recycle()
            }
        }

    @Test
    fun `incognito LRU eviction throws IOException on stale stream and reloads cleanly on loadPage`() =
        runBlocking<Unit> {
            val coordinator = ReaderPageLoadCoordinator()
            val memoryStore = InMemoryPageImageStore(maxSizeBytes = 10)
            val pageList = listOf(
                Page(0, imageUrl = "https://example.test/0.jpg"),
                Page(1, imageUrl = "https://example.test/1.jpg"),
            )
            val fixture = Fixture(
                cachedPages = false,
                coordinator = coordinator,
                privateSession = true,
                imageStore = memoryStore,
                pages = pageList,
            )
            val page0Fetches = AtomicInteger(0)
            coEvery { fixture.source.getImage(any()) } answers {
                val requested = firstArg<Page>()
                val payload = if (requested.index == 0) {
                    page0Fetches.incrementAndGet()
                    "page0!"
                } else {
                    "page1!"
                }
                Response.Builder()
                    .request(Request.Builder().url(requested.imageUrl!!).build())
                    .protocol(Protocol.HTTP_1_1)
                    .code(200)
                    .message("OK")
                    .body(payload.toResponseBody())
                    .build()
            }

            try {
                val pages = fixture.loader.getPages().onEach { it.chapter = fixture.chapter }
                fixture.chapter.state = ReaderChapter.State.Loaded(pages)
                val page0 = pages[0]
                val page1 = pages[1]

                fixture.loader.preloadPages(listOf(page0), 0)
                withTimeout(5_000) { page0.statusFlow.first { it == Page.State.READY } }
                page0.stream!!.invoke().use { it.readBytes().decodeToString() } shouldBe "page0!"

                fixture.loader.preloadPages(pages, 1)
                withTimeout(5_000) { page1.statusFlow.first { it == Page.State.READY } }
                page1.stream!!.invoke().use { it.readBytes().decodeToString() } shouldBe "page1!"

                // 6 + 6 > 10 evicted page0; opening its old stream throws IOException
                memoryStore.isImageInCache(page0.imageUrl!!) shouldBe false
                shouldThrow<IOException> {
                    page0.stream!!.invoke()
                }

                // Requesting page0 again detects eviction and reloads from source cleanly
                val reloadJob = launch { fixture.loader.loadPage(page0) }
                try {
                    withTimeout(5_000) {
                        page0.statusFlow.first {
                            it == Page.State.READY && memoryStore.isImageInCache(page0.imageUrl!!)
                        }
                    }
                    page0Fetches.get() shouldBe 2
                    page0.stream!!.invoke().use { it.readBytes().decodeToString() } shouldBe "page0!"
                } finally {
                    reloadJob.cancelAndJoin()
                }
            } finally {
                fixture.loader.recycle()
            }
        }

    @Test
    fun `oversized incognito image fails without evicting valid cached pages`() {
        val store = InMemoryPageImageStore(maxSizeBytes = 10)
        val smallResponse = Response.Builder()
            .request(Request.Builder().url("https://example.test/small.jpg").build())
            .protocol(Protocol.HTTP_1_1)
            .code(200)
            .message("OK")
            .body("123456".toResponseBody())
            .build()
        store.putImageToCache("https://example.test/small.jpg", smallResponse)
        store.isImageInCache("https://example.test/small.jpg") shouldBe true

        val oversizedResponse = Response.Builder()
            .request(Request.Builder().url("https://example.test/huge.jpg").build())
            .protocol(Protocol.HTTP_1_1)
            .code(200)
            .message("OK")
            .body("0123456789ABCDEF".toResponseBody())
            .build()
        shouldThrow<IOException> {
            store.putImageToCache("https://example.test/huge.jpg", oversizedResponse)
        }

        store.isImageInCache("https://example.test/huge.jpg") shouldBe false
        store.isImageInCache("https://example.test/small.jpg") shouldBe true
        store.openImageStream("https://example.test/small.jpg").use { it.readBytes().decodeToString() } shouldBe
            "123456"
    }

    @Test
    fun `evicted non-focused page reloads cleanly via loadPage without changing focus`() =
        runBlocking<Unit> {
            val coordinator = ReaderPageLoadCoordinator()
            val memoryStore = InMemoryPageImageStore(maxSizeBytes = 10)
            val pageList = listOf(
                Page(0, imageUrl = "https://example.test/0.jpg"),
                Page(1, imageUrl = "https://example.test/1.jpg"),
            )
            val fixture = Fixture(
                cachedPages = false,
                coordinator = coordinator,
                privateSession = true,
                imageStore = memoryStore,
                pages = pageList,
            )
            val page1Fetches = AtomicInteger(0)
            coEvery { fixture.source.getImage(any()) } answers {
                val requested = firstArg<Page>()
                val payload = if (requested.index == 1) {
                    page1Fetches.incrementAndGet()
                    "page1!"
                } else {
                    "page0!"
                }
                Response.Builder()
                    .request(Request.Builder().url(requested.imageUrl!!).build())
                    .protocol(Protocol.HTTP_1_1)
                    .code(200)
                    .message("OK")
                    .body(payload.toResponseBody())
                    .build()
            }

            try {
                val pages = fixture.loader.getPages().onEach { it.chapter = fixture.chapter }
                fixture.chapter.state = ReaderChapter.State.Loaded(pages)
                val page1 = pages[1]

                // Focus on page 0; preload populates both page 0 and page 1 (evicting page 0 due to 10-byte cap).
                fixture.loader.preloadPages(pages, 0)
                withTimeout(5_000) { page1.statusFlow.first { it == Page.State.READY } }
                memoryStore.remove(page1.imageUrl!!)
                memoryStore.isImageInCache(page1.imageUrl!!) shouldBe false

                // Requesting evicted non-focused page 1 reloads it cleanly.
                val reloadJob = launch { fixture.loader.loadPage(page1) }
                try {
                    withTimeout(5_000) {
                        page1.statusFlow.first {
                            it == Page.State.READY && memoryStore.isImageInCache(page1.imageUrl!!)
                        }
                    }
                    page1Fetches.get() shouldBe 2
                } finally {
                    reloadJob.cancelAndJoin()
                }
            } finally {
                fixture.loader.recycle()
            }
        }

    @Test
    fun `InMemoryPageImageStore default cap respects min of 32 MiB and maxMemory divided by 8`() {
        InMemoryPageImageStore.defaultMaxSizeBytes(maxMemoryBytes = 128L * 1024 * 1024) shouldBe 16 * 1024 * 1024
        InMemoryPageImageStore.defaultMaxSizeBytes(maxMemoryBytes = 512L * 1024 * 1024) shouldBe 32 * 1024 * 1024
    }

    private class Fixture(
        cachedPages: Boolean,
        cachedImage: Boolean = false,
        sourceId: Long = 1L,
        cachePresence: () -> Boolean = { cachedImage },
        coordinator: ReaderPageLoadCoordinator = SourcePageLoadCoordinator.instance,
        onSourceRecovered: (() -> Unit)? = null,
        privateSession: Boolean = false,
        imageStore: PageImageStore? = null,
        private val pages: List<Page> = listOf(Page(0, imageUrl = "https://example.test/image")),
    ) {
        val source = mockk<HttpSource> { every { id } returns sourceId }
        val requests = mockk<SourceRequestCoordinator>()
        val cache = mockk<ChapterCache> {
            every { isImageInCache(any()) } answers { cachePresence() }
            if (cachedPages) {
                every { getPageListFromCache(any()) } returns pages
            } else {
                every { getPageListFromCache(any()) } throws IllegalStateException("Cache miss")
            }
        }
        private val preferences = mockk<SourcePreferences> {
            every { dataSaver() } returns mockk { every { get() } returns SourcePreferences.DataSaver.NONE }
        }
        val chapter = ReaderChapter(
            mockk<Chapter>(relaxed = true) {
                every { id } returns 1L
                every { manga_id } returns 1L
            },
        )
        val loader = HttpPageLoader(
            chapter = chapter,
            source = source,
            chapterCache = cache,
            sourcePreferences = preferences,
            sourceRequests = requests,
            coordinator = coordinator,
            onSourceRecovered = onSourceRecovered,
            privateSession = privateSession,
            imageStore = imageStore,
        )

        init {
            coEvery { source.getPageList(any()) } returns pages
            every { requests.readerTransientFailures(any()) } returns 0
            coEvery { requests.withReaderRequest<Any?>(any(), any()) } coAnswers {
                secondArg<suspend () -> Any?>().invoke()
            }
        }
    }
}
