package eu.kanade.tachiyomi.sync.v3

import android.content.Context
import eu.kanade.domain.sync.isTransientSyncFailure
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldNotBeSameInstanceAs
import io.mockk.every
import io.mockk.mockk
import io.mockk.spyk
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import okhttp3.ConnectionPool
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.io.IOException
import java.io.InterruptedIOException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

class LatteSyncAccountResilienceTest {
    @TempDir
    lateinit var tempDir: File

    private class MemoryCredentialStore(
        initial: JsonObject?,
        private val onWrite: (Thread) -> Unit = {},
    ) : LatteCredentialPersistence {
        var current: JsonObject? = initial
        override fun read(): JsonObject? = current
        override fun write(value: JsonObject) {
            onWrite(Thread.currentThread())
            current = value
        }
    }

    private fun createAccount(store: MemoryCredentialStore, client: OkHttpClient): LatteSyncAccount {
        val context = mockk<Context>(relaxed = true)
        every { context.noBackupFilesDir } returns tempDir
        every { context.cacheDir } returns tempDir
        every { context.packageName } returns "xyz.b1ack0u7.aniyomi.mi.dev"
        val config = LatteSyncConfiguration(
            origin = "https://127.0.0.1:18443",
            issuer = "https://cognito-idp.localhost:18444/local-f0",
            clientId = "localf0client000000000001",
            loginOrigin = "https://127.0.0.1:18444/",
            scopes = setOf("latte-local-sync/sync.read", "latte-local-sync/sync.write", "openid"),
        )
        return LatteSyncAccount(context, config, store, client)
    }

    @Test
    fun `cognito token endpoint 429 and 5xx failures are retryable and preserve refresh token`() = runBlocking<Unit> {
        for (status in listOf(429, 502, 503)) {
            val store = MemoryCredentialStore(
                buildJsonObject {
                    put("installationId", "inst-1")
                    put("accessToken", "stale-token")
                    put("refreshToken", "keep-refresh")
                    put("expiresAt", 0L)
                },
            )
            val client = OkHttpClient.Builder().addInterceptor { chain ->
                Response.Builder()
                    .request(chain.request())
                    .protocol(Protocol.HTTP_1_1)
                    .message("fixture")
                    .code(status)
                    .header("Retry-After", "45")
                    .body("""{"error":"temporarily_unavailable"}""".toResponseBody("application/json".toMediaType()))
                    .build()
            }.build()
            val account = createAccount(store, client)
            val failure = runCatching { account.accessToken(refresh = false) }.exceptionOrNull() as LatteSyncFailure
            failure.code shouldBe "connection-temporarily-unavailable"
            failure.retryable shouldBe true
            failure.isTransientSyncFailure() shouldBe true
            failure.retryAfterSeconds shouldBe 45L
            failure.httpStatus shouldBe status
            store.current?.get("refreshToken")?.jsonPrimitive?.content shouldBe "keep-refresh"
        }
    }

    @Test
    fun `concurrent 401 refreshes for the same failed token fire only one refresh grant`() = runBlocking<Unit> {
        val store = MemoryCredentialStore(
            buildJsonObject {
                put("installationId", "inst-2")
                put("accessToken", "expired-1")
                put("refreshToken", "refresh-1")
                put("expiresAt", System.currentTimeMillis() / 1000 + 3600)
            },
        )
        val calls = AtomicInteger(0)
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            calls.incrementAndGet()
            entered.countDown()
            check(release.await(5, TimeUnit.SECONDS))
            Response.Builder()
                .request(chain.request())
                .protocol(Protocol.HTTP_1_1)
                .message("OK")
                .code(200)
                .body(
                    """{"token_type":"Bearer","access_token":"fresh-2","expires_in":3600}"""
                        .toResponseBody("application/json".toMediaType()),
                )
                .build()
        }.build()
        val account = createAccount(store, client)
        val first = async(Dispatchers.IO) { account.accessToken(refreshAfterToken = "expired-1") }
        check(entered.await(5, TimeUnit.SECONDS))
        val second = async(Dispatchers.IO) { account.accessToken(refreshAfterToken = "expired-1") }
        release.countDown()
        val tokens = awaitAll(first, second)
        tokens shouldBe listOf("fresh-2", "fresh-2")
        calls.get() shouldBe 1
    }

    @Test
    fun `invalidateAccessToken preserves refresh token while invalid_grant wipes it`() = runBlocking<Unit> {
        val store = MemoryCredentialStore(
            buildJsonObject {
                put("installationId", "inst-3")
                put("accessToken", "access-1")
                put("refreshToken", "refresh-1")
                put("expiresAt", System.currentTimeMillis() / 1000 + 3600)
            },
        )
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            Response.Builder()
                .request(chain.request())
                .protocol(Protocol.HTTP_1_1)
                .message("Bad Request")
                .code(400)
                .body("""{"error":"invalid_grant"}""".toResponseBody("application/json".toMediaType()))
                .build()
        }.build()
        val account = createAccount(store, client)

        account.invalidateAccessToken()
        account.status.value shouldBe "connection-temporarily-unavailable"
        account.hasResumableSession shouldBe true
        account.canAutomaticallyReconnect shouldBe true
        store.current?.get("accessToken").shouldBeNull()
        store.current?.get("refreshToken")?.jsonPrimitive?.content shouldBe "refresh-1"

        val failure = runCatching { account.accessToken(refresh = false) }.exceptionOrNull() as LatteSyncFailure
        failure.code shouldBe "unauthenticated"
        failure.retryable shouldBe false
        account.status.value shouldBe "unauthenticated"
        account.hasResumableSession shouldBe false
        account.canAutomaticallyReconnect shouldBe false
        store.current?.get("refreshToken").shouldBeNull()
    }

    @Test
    fun `transient 401 after invalidateAccessToken refreshes Cognito once and stays auto-reconnectable`() =
        runBlocking<Unit> {
            val store = MemoryCredentialStore(
                buildJsonObject {
                    put("installationId", "inst-3b")
                    put("accessToken", "stale-access")
                    put("refreshToken", "refresh-keep")
                    put("expiresAt", System.currentTimeMillis() / 1000 + 3600)
                },
            )
            val oauthCalls = AtomicInteger(0)
            val oauthClient = OkHttpClient.Builder().addInterceptor { chain ->
                val count = oauthCalls.incrementAndGet()
                Response.Builder()
                    .request(chain.request())
                    .protocol(Protocol.HTTP_1_1)
                    .message("OK")
                    .code(200)
                    .body(
                        """{"token_type":"Bearer","access_token":"fresh-$count","expires_in":3600}"""
                            .toResponseBody("application/json".toMediaType()),
                    )
                    .build()
            }.build()
            val account = createAccount(store, oauthClient)
            account.invalidateAccessToken()
            account.status.value shouldBe "connection-temporarily-unavailable"
            account.canAutomaticallyReconnect shouldBe true

            val backendClient = OkHttpClient.Builder().addInterceptor { chain ->
                Response.Builder()
                    .request(chain.request())
                    .protocol(Protocol.HTTP_1_1)
                    .message("Unauthorized")
                    .code(401)
                    .body("".toResponseBody())
                    .build()
            }.build()
            val transport = LatteSyncTransport(account.config.origin, account, { true }, backendClient)
            val failure = runCatching { transport.execute("/v3/session") }.exceptionOrNull() as LatteSyncFailure
            failure.code shouldBe "unauthenticated"
            oauthCalls.get() shouldBe 1
            account.status.value shouldBe "connection-temporarily-unavailable"
            account.canAutomaticallyReconnect shouldBe true
            store.current?.get("refreshToken")?.jsonPrimitive?.content shouldBe "refresh-keep"
            oauthClient.dispatcher.executorService.shutdown()
            backendClient.dispatcher.executorService.shutdown()
        }

    @Test
    fun `invalidateAccessToken without refreshToken transitions to unauthenticated`() {
        val store = MemoryCredentialStore(
            buildJsonObject {
                put("installationId", "inst-3c")
                put("accessToken", "only-access")
            },
        )
        val account = createAccount(store, LatteSyncAccount.defaultOAuthClient())
        account.invalidateAccessToken()
        account.status.value shouldBe "unauthenticated"
        account.hasResumableSession shouldBe false
        account.canAutomaticallyReconnect shouldBe false
    }

    @Test
    fun `default OAuth client configures bounded timeouts pingInterval and rotates pool on timeout or reset`() =
        runBlocking<Unit> {
            val client = LatteSyncAccount.defaultOAuthClient()
            client.connectTimeoutMillis shouldBe 15_000
            client.writeTimeoutMillis shouldBe 20_000
            client.callTimeoutMillis shouldBe 45_000
            client.readTimeoutMillis shouldBe 30_000
            client.pingIntervalMillis shouldBe 20_000

            val store = MemoryCredentialStore(
                buildJsonObject {
                    put("installationId", "inst-oauth-rot")
                    put("refreshToken", "refresh-1")
                },
            )
            val oauthClient = OkHttpClient.Builder().addInterceptor {
                throw InterruptedIOException("zombie oauth socket")
            }.build()
            val account = createAccount(store, oauthClient)
            val initialPool = account.currentOAuthConnectionPool()

            account.resetConnections()
            val afterResetPool = account.currentOAuthConnectionPool()
            afterResetPool shouldNotBeSameInstanceAs initialPool

            val timeoutError = runCatching { account.accessToken(refresh = false) }.exceptionOrNull()
            (timeoutError is InterruptedIOException) shouldBe true
            val afterTimeoutPool = account.currentOAuthConnectionPool()
            afterTimeoutPool shouldNotBeSameInstanceAs afterResetPool
            oauthClient.dispatcher.executorService.shutdown()
        }

    @Test
    fun `oauth resetConnections and evictIdleConnections dispatch pool eviction off caller thread`() =
        runBlocking<Unit> {
            val idleEvictThread = AtomicReference<Thread>()
            val idleEvictLatch = CountDownLatch(1)
            val resetEvictThread = AtomicReference<Thread>()
            val resetEvictLatch = CountDownLatch(1)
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
            val store = MemoryCredentialStore(buildJsonObject { put("installationId", "inst-oauth-main") })
            val oauthClient = OkHttpClient.Builder().connectionPool(initialPool).build()
            val account = createAccount(store, oauthClient)
            val callerExecutor = Executors.newSingleThreadExecutor { Thread(it, "fake-main-thread") }
            val callerDispatcher = callerExecutor.asCoroutineDispatcher()
            try {
                var callerThread: Thread? = null
                withContext(callerDispatcher) {
                    callerThread = Thread.currentThread()
                    account.evictIdleConnections()
                }
                check(idleEvictLatch.await(5, TimeUnit.SECONDS))
                (idleEvictThread.get() != callerThread) shouldBe true

                withContext(callerDispatcher) {
                    account.resetConnections()
                }
                check(resetEvictLatch.await(5, TimeUnit.SECONDS))
                (resetEvictThread.get() != callerThread) shouldBe true
            } finally {
                callerDispatcher.close()
                callerExecutor.shutdownNow()
                oauthClient.dispatcher.executorService.shutdown()
            }
        }

    @Test
    fun `reconnectAutomatically clears reconnecting status on early return`() = runBlocking<Unit> {
        val store = MemoryCredentialStore(
            buildJsonObject {
                put("installationId", "inst-4")
                put("refreshToken", "refresh-1")
                put("bound", true)
            },
        )
        val account = createAccount(store, LatteSyncAccount.defaultOAuthClient())
        account.disconnect()
        account.reconnectAutomatically()
        account.status.value shouldBe "disconnected"
    }

    @Test
    fun `parseLatteInstallation reads optional deviceLabel and lastSeenAt safely`() {
        val full = parseLatteInstallation(
            buildJsonObject {
                put("installationId", "inst-1")
                put("bindingVersion", 3L)
                put("revoked", false)
                put("deviceLabel", "Pixel 9")
                put("lastSeenAt", "2026-12-13T20:00:00Z")
            },
            currentInstallationId = "inst-1",
        )
        full shouldBe LatteInstallation(
            id = "inst-1",
            bindingVersion = 3L,
            revoked = false,
            thisDevice = true,
            deviceLabel = "Pixel 9",
            lastSeenAt = "2026-12-13T20:00:00Z",
        )

        val legacy = parseLatteInstallation(
            buildJsonObject {
                put("installationId", "inst-2")
                put("bindingVersion", 1L)
                put("revoked", true)
                put("deviceLabel", JsonNull)
                put("lastSeenAt", "   ")
            },
            currentInstallationId = "inst-1",
        )
        legacy shouldBe LatteInstallation(
            id = "inst-2",
            bindingVersion = 1L,
            revoked = true,
            thisDevice = false,
            deviceLabel = null,
            lastSeenAt = null,
        )
    }

    @Test
    fun `currentDeviceLabel trims sanitizes and bounds device model`() {
        currentDeviceLabel(null).shouldBeNull()
        currentDeviceLabel("   ").shouldBeNull()
        currentDeviceLabel("  Pixel\u0007 8 Pro  ") shouldBe "Pixel 8 Pro"
        currentDeviceLabel("a".repeat(120)) shouldBe "a".repeat(80)
    }

    @Test
    fun `invalidate marks sessionExpired and unauthenticated while disconnect clears it`() = runBlocking<Unit> {
        val store = MemoryCredentialStore(
            buildJsonObject {
                put("installationId", "inst-5")
                put("accessToken", "access-1")
                put("refreshToken", "refresh-1")
                put("expiresAt", System.currentTimeMillis() / 1000 + 3600)
                put("bound", true)
            },
        )
        val account = createAccount(store, LatteSyncAccount.defaultOAuthClient())

        account.invalidate()
        account.status.value shouldBe "unauthenticated"
        account.hasResumableSession shouldBe false
        store.current?.get("sessionExpired")?.jsonPrimitive?.content shouldBe "true"
        store.current?.get("refreshToken").shouldBeNull()

        val reloaded = createAccount(store, LatteSyncAccount.defaultOAuthClient())
        reloaded.preload()
        reloaded.status.value shouldBe "unauthenticated"

        reloaded.disconnect()
        reloaded.status.value shouldBe "disconnected"
        store.current?.get("sessionExpired").shouldBeNull()

        val afterDisconnect = createAccount(store, LatteSyncAccount.defaultOAuthClient())
        afterDisconnect.preload()
        afterDisconnect.status.value shouldBe ""
    }

    @Test
    fun `accessToken throws LatteSyncFailure unauthenticated when refreshToken is absent`() = runBlocking<Unit> {
        val store = MemoryCredentialStore(
            buildJsonObject {
                put("installationId", "inst-6")
            },
        )
        val account = createAccount(store, LatteSyncAccount.defaultOAuthClient())
        val failure = runCatching { account.accessToken(refresh = false) }.exceptionOrNull() as LatteSyncFailure
        failure.code shouldBe "unauthenticated"
    }

    @Test
    fun `actionFailed preserves retryable failures as temporarily unavailable`() {
        val store = MemoryCredentialStore(
            buildJsonObject {
                put("installationId", "inst-7")
            },
        )
        val account = createAccount(store, LatteSyncAccount.defaultOAuthClient())

        account.actionFailed(LatteSyncFailure("service-unavailable", retryable = true, httpStatus = 503))
        account.status.value shouldBe "connection-temporarily-unavailable"

        account.actionFailed(LatteSyncFailure("forbidden", retryable = false, httpStatus = 403))
        account.status.value shouldBe "forbidden"

        account.actionFailed(IOException("timeout"))
        account.status.value shouldBe "connection-failed"
    }

    private suspend fun attachManagement(account: LatteSyncAccount, client: OkHttpClient) {
        val transport = LatteSyncTransport(account.config.origin, account, { true }, client)
        val admission = LatteServerAdmission.open(transport, account.config.issuer) { true }
        val managementField = LatteSyncAccount::class.java.getDeclaredField("management").apply { isAccessible = true }
        managementField.set(account, transport to admission)
    }

    private fun revokeFixtureClient(
        issuer: String,
        revokeCode: Int = 200,
    ): OkHttpClient = OkHttpClient.Builder().addInterceptor { chain ->
        val path = chain.request().url.encodedPath
        val (code, payload) = when {
            path == "/v3/session" -> 200 to buildJsonObject {
                put("environment", "fixture")
                put("recoveryGeneration", "gen")
                put("issuer", issuer)
                put("subject", "owner")
                put("capabilities", JsonArray(emptyList()))
            }
            path.endsWith(":revoke") -> revokeCode to if (revokeCode == 200) {
                buildJsonObject {
                    put("environment", "fixture")
                    put("recoveryGeneration", "gen")
                }
            } else {
                buildJsonObject {
                    put("code", "connection-temporarily-unavailable")
                }
            }
            path == "/v3/installations" -> 200 to buildJsonObject {
                put("environment", "fixture")
                put("recoveryGeneration", "gen")
                put(
                    "installations",
                    JsonArray(
                        listOf(
                            buildJsonObject {
                                put("installationId", "inst-self")
                                put("bindingVersion", 1L)
                                put("revoked", false)
                            },
                            buildJsonObject {
                                put("installationId", "inst-other")
                                put("bindingVersion", 2L)
                                put("revoked", true)
                            },
                        ),
                    ),
                )
            }
            else -> error("Unexpected route $path")
        }
        Response.Builder()
            .request(chain.request())
            .protocol(Protocol.HTTP_1_1)
            .message(if (code == 200) "OK" else "Error")
            .code(code)
            .body(payload.toString().toResponseBody("application/json".toMediaType()))
            .build()
    }.build()

    @Test
    fun `revoking this device disconnects off caller thread and detaches only after revoke succeeds`() =
        runBlocking<Unit> {
            val writeThread = AtomicReference<Thread>()
            val store = MemoryCredentialStore(
                buildJsonObject {
                    put("installationId", "inst-self")
                    put("accessToken", "access-1")
                    put("refreshToken", "refresh-1")
                    put("expiresAt", System.currentTimeMillis() / 1000 + 3600)
                    put("bound", true)
                },
                onWrite = { writeThread.set(it) },
            )
            val account = createAccount(store, LatteSyncAccount.defaultOAuthClient())
            attachManagement(account, revokeFixtureClient(account.config.issuer))

            val callerExecutor = Executors.newSingleThreadExecutor { runnable ->
                Thread(runnable, "fake-main-thread")
            }
            val callerDispatcher = callerExecutor.asCoroutineDispatcher()
            try {
                var callerThread: Thread? = null
                var detachCalls = 0
                var statusAtDetach: String? = null
                val target = LatteInstallation("inst-self", bindingVersion = 1L, revoked = false, thisDevice = true)
                withContext(callerDispatcher) {
                    callerThread = Thread.currentThread()
                    revokeInstallationAndDetach(account, target) {
                        detachCalls++
                        statusAtDetach = account.status.value
                    }
                }
                (writeThread.get() != callerThread) shouldBe true
                detachCalls shouldBe 1
                statusAtDetach shouldBe "disconnected"
                account.status.value shouldBe "disconnected"
                account.connection.value.shouldBeNull()
                store.current?.get("accessToken").shouldBeNull()
                store.current?.get("refreshToken").shouldBeNull()
            } finally {
                callerDispatcher.close()
                callerExecutor.shutdownNow()
            }
        }

    @Test
    fun `failed revoke of this device does not disconnect or detach`() = runBlocking<Unit> {
        val store = MemoryCredentialStore(
            buildJsonObject {
                put("installationId", "inst-self")
                put("accessToken", "access-1")
                put("refreshToken", "refresh-1")
                put("expiresAt", System.currentTimeMillis() / 1000 + 3600)
                put("bound", true)
            },
        )
        val account = createAccount(store, LatteSyncAccount.defaultOAuthClient())
        attachManagement(account, revokeFixtureClient(account.config.issuer, revokeCode = 503))

        var detachCalls = 0
        val target = LatteInstallation("inst-self", bindingVersion = 1L, revoked = false, thisDevice = true)
        val error = runCatching {
            revokeInstallationAndDetach(account, target) { detachCalls++ }
        }.exceptionOrNull()

        (error is LatteSyncFailure) shouldBe true
        detachCalls shouldBe 0
        store.current?.get("refreshToken")?.jsonPrimitive?.content shouldBe "refresh-1"
        (account.status.value != "disconnected") shouldBe true
    }

    @Test
    fun `revoking a remote device refreshes installations without disconnecting or detaching`() = runBlocking<Unit> {
        val store = MemoryCredentialStore(
            buildJsonObject {
                put("installationId", "inst-self")
                put("accessToken", "access-1")
                put("refreshToken", "refresh-1")
                put("expiresAt", System.currentTimeMillis() / 1000 + 3600)
                put("bound", true)
            },
        )
        val account = createAccount(store, LatteSyncAccount.defaultOAuthClient())
        attachManagement(account, revokeFixtureClient(account.config.issuer))

        var detachCalls = 0
        val remote = LatteInstallation("inst-other", bindingVersion = 2L, revoked = false, thisDevice = false)
        revokeInstallationAndDetach(account, remote) { detachCalls++ }

        detachCalls shouldBe 0
        account.installations.value.single { it.id == "inst-other" }.revoked shouldBe true
        store.current?.get("refreshToken")?.jsonPrimitive?.content shouldBe "refresh-1"
        (account.status.value != "disconnected") shouldBe true
    }
}
