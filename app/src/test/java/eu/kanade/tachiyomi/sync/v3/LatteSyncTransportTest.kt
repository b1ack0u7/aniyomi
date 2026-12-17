package eu.kanade.tachiyomi.sync.v3

import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldNotBeSameInstanceAs
import io.mockk.every
import io.mockk.spyk
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import okhttp3.Call
import okhttp3.ConnectionPool
import okhttp3.EventListener
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import org.junit.jupiter.api.Test
import java.io.IOException
import java.io.InterruptedIOException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

class LatteSyncTransportTest {
    @Test
    fun `cancelling a sync pass cancels its request without waiting for the backend`() = runBlocking<Unit> {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val call = AtomicReference<Call>()
        val client = OkHttpClient.Builder().eventListener(object : EventListener() {
            override fun callStart(started: Call) {
                call.set(started)
            }
        }).addInterceptor {
            entered.countDown()
            check(release.await(10, TimeUnit.SECONDS))
            throw IOException("Stopped fixture")
        }.build()
        val transport = LatteSyncTransport("https://sync.example.org", Tokens(), { true }, client)
        val pass = launch { transport.execute("/v3/session") }
        try {
            withContext(Dispatchers.IO) { entered.await(5, TimeUnit.SECONDS) } shouldBe true
            pass.cancel()
            withTimeout(2_000) { pass.join() }
            call.get().isCanceled() shouldBe true
        } finally {
            release.countDown()
            pass.cancel()
            client.dispatcher.executorService.shutdown()
        }
    }

    @Test
    fun `credentials cannot be sent to an insecure or credentialed origin`() {
        val invalidOrigins = listOf(
            "http://sync.example.org",
            "https://user:secret@sync.example.org",
            "https://sync.example.org/other",
            "https://sync.example.org?token=secret",
            "https://sync.example.org#fragment",
        )
        for (origin in invalidOrigins) {
            val tokens = Tokens()
            val failure = runCatching { LatteSyncTransport(origin, tokens, { true }) }.exceptionOrNull()
            (failure is IllegalArgumentException) shouldBe true
            tokens.refreshes shouldBe emptyList()
        }
    }

    @Test
    fun `all routes reject legacy and external destinations before obtaining credentials`() = runBlocking<Unit> {
        val tokens = Tokens()
        val client = OkHttpClient.Builder().addInterceptor { error("Invalid route reached the network") }.build()
        val transport = LatteSyncTransport("https://sync.example.org", tokens, { true }, client)
        val invalidPaths = listOf(
            "/v1/events",
            "/v2/devices",
            "https://other.example.org/v3/session",
            "//other.example.org/v3/session",
            "/v3/session?token=secret",
            "/v3/session#fragment",
        )
        for (path in invalidPaths) {
            for (route in 0..2) {
                val failure = runCatching {
                    when (route) {
                        0 -> transport.execute(path)
                        1 -> transport.documentBytes(path, buildJsonObject {}, 1024)
                        else -> transport.bytes(path, emptyMap(), 1024)
                    }
                }.exceptionOrNull()
                (failure is IllegalArgumentException) shouldBe true
                tokens.refreshes shouldBe emptyList()
            }
        }
    }

    @Test
    fun `artifact refresh retries retain the exact upload bytes and privacy fence headers`() = runBlocking<Unit> {
        val tokens = Tokens()
        val bodies = mutableListOf<List<Byte>>()
        val headers = mutableListOf<Pair<String?, String?>>()
        val upload = byteArrayOf(0, 1, 127, -1)
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            val request = chain.request()
            request.method shouldBe "PUT"
            val buffer = Buffer()
            requireNotNull(request.body).writeTo(buffer)
            bodies += buffer.readByteArray().toList()
            headers += request.header("X-Latte-Privacy-Generation") to request.header("X-Latte-Epoch")
            Response.Builder().request(request).protocol(Protocol.HTTP_1_1).message("fixture")
                .code(if (bodies.size == 1) 401 else 200)
                .body(upload.toResponseBody("application/octet-stream".toMediaType())).build()
        }.build()
        val transport = LatteSyncTransport("https://sync.example.org", tokens, { true }, client)
        transport.bytes(
            "/v3/backups/copy/chunks/0",
            mapOf("X-Latte-Privacy-Generation" to "7", "X-Latte-Epoch" to "epoch"),
            1024,
            upload,
        ).toList() shouldBe upload.toList()
        bodies shouldBe listOf(upload.toList(), upload.toList())
        headers shouldBe listOf("7" to "epoch", "7" to "epoch")
        tokens.refreshes shouldBe listOf(false, true)
        tokens.invalidated shouldBe false
    }

    @Test
    fun `production read timeout permits the server append prefix budget`() {
        val client = LatteSyncTransport.defaultClient()
        client.connectTimeoutMillis shouldBe 15_000
        client.writeTimeoutMillis shouldBe 20_000
        client.readTimeoutMillis shouldBe 45_000
        client.callTimeoutMillis shouldBe 45_000
        client.pingIntervalMillis shouldBe 20_000
    }

    private class Tokens : LatteAccessTokens {
        val refreshes = mutableListOf<Boolean>()
        var invalidated = false
        override suspend fun accessToken(refresh: Boolean): String {
            refreshes += refresh
            return if (refresh) "renewed-access" else "initial-access"
        }
        override fun invalidate() {
            invalidated = true
        }
        val failures = mutableListOf<String>()
        override fun reportFailure(code: String) {
            failures += code
        }
    }

    @Test
    fun `401 renews once and retries exact mutation body and request id`() = runBlocking<Unit> {
        val tokens = Tokens()
        val requests = mutableListOf<Pair<String, String?>>()
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            val request = chain.request()
            val buffer = Buffer()
            requireNotNull(request.body).writeTo(buffer)
            requests += buffer.readUtf8() to request.header("Authorization")
            val status = if (requests.size == 1) 401 else 200
            Response.Builder().request(request).protocol(Protocol.HTTP_1_1).message("fixture").code(status)
                .body("{}".toResponseBody("application/json".toMediaType())).build()
        }.build()
        val transport = LatteSyncTransport("https://sync.example.org", tokens, { true }, client)
        val body = buildJsonObject {
            put("requestId", "stable-request")
            put("wireBase64", "AQID")
        }
        transport.execute("/v3/stacks/MANGA/events:append", body)
        requests.map { it.first } shouldBe listOf(body.toString(), body.toString())
        requests.map { it.second } shouldBe listOf("Bearer initial-access", "Bearer renewed-access")
        tokens.refreshes shouldBe listOf(false, true)
        tokens.invalidated shouldBe false
    }

    @Test
    fun `forbidden permission preserves the saved session`() = runBlocking<Unit> {
        val tokens = Tokens()
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).message("fixture").code(403)
                .body(
                    """{"code":"forbidden","correlationId":"fixture"}"""
                        .toResponseBody("application/json".toMediaType()),
                ).build()
        }.build()
        val transport = LatteSyncTransport("https://sync.example.org", tokens, { true }, client)
        val failure = runCatching { transport.execute("/v3/session") }.exceptionOrNull()
        (failure as LatteSyncFailure).code shouldBe "forbidden"
        tokens.invalidated shouldBe false
    }

    @Test
    fun `all transfer routes retain credentials on transient server errors without JSON bodies`() = runBlocking<Unit> {
        for (status in listOf(429, 500, 503)) {
            for (route in 0..2) {
                val tokens = Tokens()
                val client = OkHttpClient.Builder().addInterceptor { chain ->
                    Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1)
                        .message("fixture").code(status).header("Retry-After", "60")
                        .body("temporarily unavailable".toResponseBody("text/plain".toMediaType())).build()
                }.build()
                val transport = LatteSyncTransport("https://sync.example.org", tokens, { true }, client)
                val error = runCatching {
                    when (route) {
                        0 -> transport.execute("/v3/session")
                        1 -> transport.documentBytes("/v3/test", buildJsonObject {}, 1024)
                        else -> transport.bytes("/v3/test", emptyMap(), 1024)
                    }
                }.exceptionOrNull() as LatteSyncFailure
                error.code shouldBe "connection-temporarily-unavailable"
                error.retryAfterSeconds shouldBe 60L
                tokens.refreshes shouldBe listOf(false)
                tokens.invalidated shouldBe false
            }
        }
    }

    @Test
    fun `401 after refresh requires login even without a JSON error body`() = runBlocking<Unit> {
        for (route in 0..2) {
            val tokens = Tokens()
            val client = OkHttpClient.Builder().addInterceptor { chain ->
                Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1)
                    .message("fixture").code(401).body("".toResponseBody()).build()
            }.build()
            val transport = LatteSyncTransport("https://sync.example.org", tokens, { true }, client)
            val error = runCatching {
                when (route) {
                    0 -> transport.execute("/v3/session")
                    1 -> transport.documentBytes("/v3/test", buildJsonObject {}, 1024)
                    else -> transport.bytes("/v3/test", emptyMap(), 1024)
                }
            }.exceptionOrNull() as LatteSyncFailure
            error.code shouldBe "unauthenticated"
            tokens.refreshes shouldBe listOf(false, true)
            tokens.invalidated shouldBe true
        }
    }

    @Test
    fun `503 preserves review gates while maintenance remains retryable`() = runBlocking<Unit> {
        for (code in listOf("recovery-review-required", "maintenance")) {
            val tokens = Tokens()
            val client = OkHttpClient.Builder().addInterceptor { chain ->
                Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1)
                    .message("fixture").code(503)
                    .body("{\"code\":\"$code\",\"retryAfterSeconds\":30}".toResponseBody()).build()
            }.build()
            val transport = LatteSyncTransport("https://sync.example.org", tokens, { true }, client)
            val failure = runCatching { transport.execute("/v3/session") }.exceptionOrNull() as LatteSyncFailure
            failure.code shouldBe code
            failure.retryable shouldBe (code == "maintenance")
            failure.retryAfterSeconds shouldBe 30L
            tokens.failures shouldBe listOf(code)
            tokens.invalidated shouldBe false
        }
    }

    @Test
    fun `owner switch while response is in flight rejects response before decoder apply`() = runBlocking<Unit> {
        val tokens = Tokens()
        var current = true
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            current = false
            Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).message("fixture").code(200)
                .body("{}".toResponseBody("application/json".toMediaType())).build()
        }.build()
        val transport = LatteSyncTransport("https://sync.example.org", tokens, { current }, client)
        (runCatching { transport.execute("/v3/session") }.exceptionOrNull() is IllegalStateException) shouldBe true
    }

    @Test
    fun `http 408 and non-json proxy error pages do not crash JSON parsing`() = runBlocking<Unit> {
        for ((status, expectedRetryable) in listOf(408 to true, 403 to false)) {
            val tokens = Tokens()
            val client = OkHttpClient.Builder().addInterceptor { chain ->
                Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1)
                    .message("fixture").code(status)
                    .body("<html><body>Gateway error</body></html>".toResponseBody("text/html".toMediaType()))
                    .build()
            }.build()
            val transport = LatteSyncTransport("https://sync.example.org", tokens, { true }, client)
            val failure = runCatching { transport.execute("/v3/session") }.exceptionOrNull() as LatteSyncFailure
            failure.retryable shouldBe expectedRetryable
            failure.httpStatus shouldBe status
            tokens.invalidated shouldBe false
        }
    }

    @Test
    fun `generic 401 calls invalidateAccessToken while session-revoked calls full invalidate`() = runBlocking<Unit> {
        class SplitTokens : LatteAccessTokens {
            var fullInvalidated = false
            var accessInvalidated = false
            override suspend fun accessToken(refresh: Boolean): String = if (refresh) "t2" else "t1"
            override fun invalidate() {
                fullInvalidated = true
            }
            override fun invalidateAccessToken() {
                accessInvalidated = true
            }
            override fun reportFailure(code: String) = Unit
        }

        val genericTokens = SplitTokens()
        val genericClient = OkHttpClient.Builder().addInterceptor { chain ->
            Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1)
                .message("fixture").code(401).body("".toResponseBody()).build()
        }.build()
        val genericFailure = runCatching {
            LatteSyncTransport("https://sync.example.org", genericTokens, { true }, genericClient)
                .execute("/v3/session")
        }.exceptionOrNull() as LatteSyncFailure
        genericFailure.code shouldBe "unauthenticated"
        genericTokens.accessInvalidated shouldBe true
        genericTokens.fullInvalidated shouldBe false

        val revokedTokens = SplitTokens()
        val revokedClient = OkHttpClient.Builder().addInterceptor { chain ->
            Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1)
                .message("fixture").code(401)
                .body("""{"code":"session-revoked"}""".toResponseBody("application/json".toMediaType()))
                .build()
        }.build()
        val revokedFailure = runCatching {
            LatteSyncTransport("https://sync.example.org", revokedTokens, { true }, revokedClient)
                .execute("/v3/session")
        }.exceptionOrNull() as LatteSyncFailure
        revokedFailure.code shouldBe "session-revoked"
        revokedTokens.fullInvalidated shouldBe true
        revokedTokens.accessInvalidated shouldBe false
    }

    @Test
    fun `executeLongPoll enforces minimum read and call timeouts for 25s server waits`() = runBlocking<Unit> {
        val observedReadTimeout = AtomicReference<Int>()
        val shortClient = OkHttpClient.Builder()
            .readTimeout(10, TimeUnit.SECONDS)
            .callTimeout(10, TimeUnit.SECONDS)
            .addInterceptor { chain ->
                observedReadTimeout.set(chain.readTimeoutMillis())
                Response.Builder()
                    .request(chain.request())
                    .protocol(Protocol.HTTP_1_1)
                    .message("OK")
                    .code(200)
                    .body("""{"timedOut":true}""".toResponseBody("application/json".toMediaType()))
                    .build()
            }
            .build()
        val transport = LatteSyncTransport("https://sync.example.org", Tokens(), { true }, shortClient)
        transport.executeLongPoll("/v3/wait", buildJsonObject { put("timeoutSeconds", 25) })
        observedReadTimeout.get() shouldBe 35_000
    }

    @Test
    fun `resetConnections rotates standard and long-poll pools and cancels only long-poll calls`() = runBlocking<Unit> {
        val longPollEntered = CountDownLatch(1)
        val appendEntered = CountDownLatch(1)
        val releaseAppend = CountDownLatch(1)
        val longPollCall = AtomicReference<Call>()
        val appendCall = AtomicReference<Call>()
        val shortClient = OkHttpClient.Builder()
            .readTimeout(10, TimeUnit.SECONDS)
            .callTimeout(10, TimeUnit.SECONDS)
            .eventListener(
                object : EventListener() {
                    override fun callStart(call: Call) {
                        when (call.request().url.encodedPath) {
                            "/v3/wait" -> longPollCall.set(call)
                            "/v3/stacks/MANGA/events:append" -> appendCall.set(call)
                        }
                    }
                },
            )
            .addInterceptor { chain ->
                val path = chain.request().url.encodedPath
                if (path == "/v3/wait") {
                    longPollEntered.countDown()
                    val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
                    while (!chain.call().isCanceled() && System.nanoTime() < deadline) {
                        Thread.sleep(10)
                    }
                    throw IOException("Canceled")
                }
                appendEntered.countDown()
                check(releaseAppend.await(5, TimeUnit.SECONDS))
                Response.Builder()
                    .request(chain.request())
                    .protocol(Protocol.HTTP_1_1)
                    .message("OK")
                    .code(200)
                    .body("{}".toResponseBody("application/json".toMediaType()))
                    .build()
            }
            .build()
        val transport = LatteSyncTransport("https://sync.example.org", Tokens(), { true }, shortClient)
        val initialStandardPool = transport.currentConnectionPool()
        val initialLongPollPool = transport.currentLongPollConnectionPool()

        val longPollJob = launch {
            runCatching { transport.executeLongPoll("/v3/wait", buildJsonObject { put("timeoutSeconds", 25) }) }
        }
        val appendJob = async {
            transport.execute("/v3/stacks/MANGA/events:append", buildJsonObject { put("requestId", "r1") })
        }
        try {
            withContext(Dispatchers.IO) {
                longPollEntered.await(5, TimeUnit.SECONDS) shouldBe true
                appendEntered.await(5, TimeUnit.SECONDS) shouldBe true
            }
            transport.resetConnections(cancelLongPoll = true)

            withTimeout(2_000) { longPollJob.join() }
            longPollCall.get().isCanceled() shouldBe true
            appendCall.get().isCanceled() shouldBe false
            transport.currentConnectionPool() shouldNotBeSameInstanceAs initialStandardPool
            transport.currentLongPollConnectionPool() shouldNotBeSameInstanceAs initialLongPollPool
            transport.currentLongPollConnectionPool() shouldBe transport.currentConnectionPool()
            transport.clientGeneration() shouldBe 1L

            releaseAppend.countDown()
            withTimeout(2_000) { appendJob.await() }
        } finally {
            releaseAppend.countDown()
            longPollJob.cancel()
            appendJob.cancel()
            shortClient.dispatcher.executorService.shutdown()
        }
    }

    @Test
    fun `consecutive InterruptedIOExceptions rotate pool once across execute documentBytes and bytes`() =
        runBlocking<Unit> {
            for (route in 0..2) {
                val attempts = AtomicInteger(0)
                val client = OkHttpClient.Builder().addInterceptor { chain ->
                    val callNumber = attempts.incrementAndGet()
                    if (callNumber == 1 || callNumber == 3 || callNumber == 4) {
                        throw InterruptedIOException("timeout-$callNumber")
                    }
                    val media = if (route == 0) "application/json" else "application/octet-stream"
                    val payload = if (route == 0) "{}" else "ok"
                    Response.Builder()
                        .request(chain.request())
                        .protocol(Protocol.HTTP_1_1)
                        .message("OK")
                        .code(200)
                        .body(payload.toResponseBody(media.toMediaType()))
                        .build()
                }.build()
                val transport = LatteSyncTransport("https://sync.example.org", Tokens(), { true }, client)
                suspend fun invokeRoute() {
                    when (route) {
                        0 -> transport.execute("/v3/session")
                        1 -> transport.documentBytes("/v3/snapshots/1", buildJsonObject {}, 1024)
                        else -> transport.bytes("/v3/backups/1/chunks/0", emptyMap(), 1024)
                    }
                }
                val initialPool = transport.currentConnectionPool()
                // 1st timeout does not rotate yet; subsequent success resets counter.
                (runCatching { invokeRoute() }.exceptionOrNull() is InterruptedIOException) shouldBe true
                transport.currentConnectionPool() shouldBe initialPool
                invokeRoute()
                transport.currentConnectionPool() shouldBe initialPool

                // 2 consecutive timeouts rotate the pool once.
                (runCatching { invokeRoute() }.exceptionOrNull() is InterruptedIOException) shouldBe true
                transport.currentConnectionPool() shouldBe initialPool
                (runCatching { invokeRoute() }.exceptionOrNull() is InterruptedIOException) shouldBe true
                transport.currentConnectionPool() shouldNotBeSameInstanceAs initialPool
                transport.clientGeneration() shouldBe 1L
                client.dispatcher.executorService.shutdown()
            }
        }

    @Test
    fun `freshly minted token receiving 401 does not trigger a second refresh on attempt 1`() = runBlocking<Unit> {
        for (route in 0..2) {
            val leaseCalls = AtomicInteger(0)
            var accessInvalidated = false
            val tokens = object : LatteAccessTokens {
                override suspend fun accessToken(refresh: Boolean): String = "fresh-token"
                override suspend fun accessTokenLease(refreshAfterToken: String?): LatteAccessTokenLease {
                    leaseCalls.incrementAndGet()
                    return LatteAccessTokenLease("fresh-token", freshlyMinted = true)
                }
                override fun invalidate() = error("Generic 401 must not wipe refreshToken")
                override fun invalidateAccessToken() {
                    accessInvalidated = true
                }
                override fun reportFailure(code: String) = Unit
            }
            val client = OkHttpClient.Builder().addInterceptor { chain ->
                Response.Builder()
                    .request(chain.request())
                    .protocol(Protocol.HTTP_1_1)
                    .message("Unauthorized")
                    .code(401)
                    .body("".toResponseBody())
                    .build()
            }.build()
            val transport = LatteSyncTransport("https://sync.example.org", tokens, { true }, client)
            val failure = runCatching {
                when (route) {
                    0 -> transport.execute("/v3/session")
                    1 -> transport.documentBytes("/v3/snapshots/1", buildJsonObject {}, 1024)
                    else -> transport.bytes("/v3/backups/1/chunks/0", emptyMap(), 1024)
                }
            }.exceptionOrNull() as LatteSyncFailure
            failure.code shouldBe "unauthenticated"
            leaseCalls.get() shouldBe 1
            accessInvalidated shouldBe true
            client.dispatcher.executorService.shutdown()
        }
    }

    @Test
    fun `resetConnections and evictIdleConnections dispatch pool eviction and long-poll cancel off caller thread`() =
        runBlocking<Unit> {
            val idleEvictThread = AtomicReference<Thread>()
            val idleEvictLatch = CountDownLatch(1)
            val resetEvictThread = AtomicReference<Thread>()
            val resetEvictLatch = CountDownLatch(1)
            val cancelThread = AtomicReference<Thread>()
            val cancelLatch = CountDownLatch(1)
            val longPollEntered = CountDownLatch(1)
            val evictCalls = AtomicInteger(0)
            val initialPool = spyk(ConnectionPool(5, 60, TimeUnit.SECONDS))
            every { initialPool.evictAll() } answers {
                if (evictCalls.incrementAndGet() == 1) {
                    idleEvictThread.set(Thread.currentThread())
                    idleEvictLatch.countDown()
                } else {
                    resetEvictThread.set(Thread.currentThread())
                    resetEvictLatch.countDown()
                }
                callOriginal()
            }
            val client = OkHttpClient.Builder()
                .connectionPool(initialPool)
                .eventListener(
                    object : EventListener() {
                        override fun canceled(call: Call) {
                            cancelThread.set(Thread.currentThread())
                            cancelLatch.countDown()
                        }
                    },
                )
                .addInterceptor { chain ->
                    longPollEntered.countDown()
                    val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
                    while (!chain.call().isCanceled() && System.nanoTime() < deadline) {
                        Thread.sleep(10)
                    }
                    throw IOException("Canceled")
                }
                .build()
            val transport = LatteSyncTransport("https://sync.example.org", Tokens(), { true }, client)
            val callerExecutor = Executors.newSingleThreadExecutor { Thread(it, "fake-main-thread") }
            val callerDispatcher = callerExecutor.asCoroutineDispatcher()
            val longPollJob = launch(Dispatchers.IO) {
                runCatching { transport.executeLongPoll("/v3/wait", buildJsonObject { put("timeoutSeconds", 25) }) }
            }
            try {
                withContext(Dispatchers.IO) {
                    check(longPollEntered.await(5, TimeUnit.SECONDS))
                }
                var callerThread: Thread? = null
                withContext(callerDispatcher) {
                    callerThread = Thread.currentThread()
                    transport.evictIdleConnections()
                }
                check(idleEvictLatch.await(5, TimeUnit.SECONDS))
                (idleEvictThread.get() != callerThread) shouldBe true

                withContext(callerDispatcher) {
                    transport.resetConnections(cancelLongPoll = true)
                }
                check(cancelLatch.await(5, TimeUnit.SECONDS))
                check(resetEvictLatch.await(5, TimeUnit.SECONDS))
                (cancelThread.get() != callerThread) shouldBe true
                (resetEvictThread.get() != callerThread) shouldBe true
            } finally {
                longPollJob.cancel()
                callerDispatcher.close()
                callerExecutor.shutdownNow()
                client.dispatcher.executorService.shutdown()
            }
        }
}
