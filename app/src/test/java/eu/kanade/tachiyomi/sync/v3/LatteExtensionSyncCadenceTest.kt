package eu.kanade.tachiyomi.sync.v3

import android.content.Context
import android.content.SharedPreferences
import aniyomi.domain.sync.causal.ContentPrivacyBoundary
import eu.kanade.domain.base.BasePreferences
import eu.kanade.domain.source.service.SourcePreferences
import eu.kanade.domain.sync.LibrarySyncRuntime
import eu.kanade.domain.sync.LibrarySyncState
import eu.kanade.tachiyomi.extension.anime.AnimeExtensionManager
import eu.kanade.tachiyomi.extension.manga.MangaExtensionManager
import eu.kanade.tachiyomi.extension.sync.ExtensionSyncRegistry
import io.kotest.matchers.shouldBe
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import tachiyomi.core.common.preference.Preference
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

class LatteExtensionSyncCadenceTest {

    @Test
    fun `default extension poll interval and refresh debounce are configured`() {
        LatteExtensionSyncService.EXTENSION_SYNC_INTERVAL_MS shouldBe 300_000L
        LatteExtensionSyncService.EXTENSION_REFRESH_DEBOUNCE_MS shouldBe 1_500L
    }

    @Test
    fun `extension sync skips background polling and syncs immediately on foreground resume`() = runBlocking<Unit> {
        val foreground = AtomicBoolean(false)
        val extensionReads = AtomicInteger(0)
        val foregroundReadDone = CountDownLatch(1)
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            val path = chain.request().url.encodedPath
            val payload = when (path) {
                "/v3/session" -> buildJsonObject {
                    put("environment", "fixture")
                    put("recoveryGeneration", "gen")
                    put("issuer", "https://issuer.fixture.invalid")
                    put("subject", "owner")
                    put(
                        "capabilities",
                        JsonArray(listOf(JsonPrimitive("extension-catalog-v1"))),
                    )
                }
                "/v3/extensions:read" -> {
                    extensionReads.incrementAndGet()
                    foregroundReadDone.countDown()
                    buildJsonObject {
                        put("environment", "fixture")
                        put("recoveryGeneration", "gen")
                        put("revision", "rev-1")
                        put(
                            "permission",
                            buildJsonObject {
                                put("enabled", false)
                                put("generation", "1")
                            },
                        )
                        put("retirements", JsonArray(emptyList()))
                        put("entries", JsonArray(emptyList()))
                    }
                }
                else -> error("Unexpected route $path")
            }
            Response.Builder()
                .request(chain.request())
                .protocol(Protocol.HTTP_1_1)
                .message("OK")
                .code(200)
                .body(payload.toString().toResponseBody("application/json".toMediaType()))
                .build()
        }.build()

        val tokens = object : LatteAccessTokens {
            override suspend fun accessToken(refresh: Boolean) = "token"
            override fun invalidate() = Unit
            override fun reportFailure(code: String) = Unit
        }
        val transport = LatteSyncTransport("https://fixture.invalid", tokens, { true }, client)
        val admission = LatteServerAdmission.open(transport, "https://issuer.fixture.invalid") { true }

        val sharedPrefs = mockk<SharedPreferences>(relaxed = true) {
            every { getString(any(), any()) } returns null
        }
        val context = mockk<Context>(relaxed = true) {
            every { getSharedPreferences(any(), any()) } returns sharedPrefs
        }
        val state = MutableStateFlow(LibrarySyncState(authenticated = true, enabled = true, ready = true))
        val runtime = mockk<LibrarySyncRuntime>(relaxed = true) {
            every { this@mockk.state } returns state
            every { ownsExtensions(any()) } returns true
        }
        val incognito = mockk<Preference<Boolean>> { every { get() } returns false }
        val basePrefs = mockk<BasePreferences> { every { incognitoMode() } returns incognito }
        val emptySetPref = mockk<Preference<Set<String>>> { every { get() } returns emptySet() }
        val sourcePrefs = mockk<SourcePreferences> {
            every { incognitoAnimeExtensions() } returns emptySetPref
            every { incognitoMangaExtensions() } returns emptySetPref
        }
        val anime = mockk<AnimeExtensionManager>(relaxed = true)
        val manga = mockk<MangaExtensionManager>(relaxed = true)

        val service = LatteExtensionSyncService(
            context = context,
            runtime = runtime,
            transport = transport,
            admission = admission,
            installationId = "inst-1",
            sessionCurrent = { true },
            isForeground = { foreground.get() },
            isOnline = { true },
            pollIntervalMs = 50L,
            refreshDebounceMs = 20L,
            preferences = basePrefs,
            sources = sourcePrefs,
            anime = anime,
            manga = manga,
            bootstrapIncognitoExtensions = { true },
        )
        try {
            service.start()
            delay(200)
            extensionReads.get() shouldBe 0

            foreground.set(true)
            service.refresh()
            foregroundReadDone.await(5, TimeUnit.SECONDS) shouldBe true
            (extensionReads.get() >= 1) shouldBe true
        } finally {
            service.close()
        }
    }

    @Test
    fun `rapid refresh bursts coalesce into one catalog read and chunk uploads use upload-batch`(
        @TempDir tempDir: File,
    ) = runBlocking<Unit> {
        val extensionReads = AtomicInteger(0)
        val firstReadDone = CountDownLatch(1)
        val uploadBatchCalls = AtomicInteger(0)
        val uploadedBlocks = AtomicInteger(0)
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            val path = chain.request().url.encodedPath
            val body = chain.request().body?.let { reqBody ->
                Json.parseToJsonElement(Buffer().also(reqBody::writeTo).readUtf8()).jsonObject
            }
            val payload = when (path) {
                "/v3/session" -> buildJsonObject {
                    put("environment", "fixture")
                    put("recoveryGeneration", "gen")
                    put("issuer", "https://issuer.fixture.invalid")
                    put("subject", "owner")
                    put(
                        "capabilities",
                        JsonArray(
                            listOf(
                                JsonPrimitive("extension-catalog-v1"),
                                JsonPrimitive("backup-component-upload-batch-v1"),
                            ),
                        ),
                    )
                }
                "/v3/extensions:read" -> {
                    extensionReads.incrementAndGet()
                    firstReadDone.countDown()
                    buildJsonObject {
                        put("environment", "fixture")
                        put("recoveryGeneration", "gen")
                        put("revision", "rev-1")
                        put(
                            "permission",
                            buildJsonObject {
                                put("enabled", false)
                                put("generation", "1")
                            },
                        )
                        put("retirements", JsonArray(emptyList()))
                        put("entries", JsonArray(emptyList()))
                    }
                }
                "/v3/backup-components:upload-batch" -> {
                    uploadBatchCalls.incrementAndGet()
                    val uploads = body!!.getValue("uploads").jsonArray.map { it.jsonObject }
                    uploadedBlocks.addAndGet(uploads.size)
                    buildJsonObject {
                        put("environment", "fixture")
                        put("recoveryGeneration", "gen")
                        put("requestId", body.string("requestId"))
                        put(
                            "confirmations",
                            JsonArray(
                                uploads.map { upload ->
                                    JsonObject(
                                        upload.filterKeys {
                                            it in setOf("kind", "permissionGeneration", "sha256")
                                        },
                                    )
                                },
                            ),
                        )
                    }
                }
                else -> error("Unexpected route $path")
            }
            Response.Builder()
                .request(chain.request())
                .protocol(Protocol.HTTP_1_1)
                .message("OK")
                .code(200)
                .body(payload.toString().toResponseBody("application/json".toMediaType()))
                .build()
        }.build()

        val tokens = object : LatteAccessTokens {
            override suspend fun accessToken(refresh: Boolean) = "token"
            override fun invalidate() = Unit
            override fun reportFailure(code: String) = Unit
        }
        val transport = LatteSyncTransport("https://fixture.invalid", tokens, { true }, client)
        val admission = LatteServerAdmission.open(transport, "https://issuer.fixture.invalid") { true }
        val sharedPrefs = mockk<SharedPreferences>(relaxed = true) {
            every { getString(any(), any()) } returns null
        }
        val context = mockk<Context>(relaxed = true) {
            every { getSharedPreferences(any(), any()) } returns sharedPrefs
        }
        val state = MutableStateFlow(LibrarySyncState(authenticated = true, enabled = true, ready = true))
        val runtime = mockk<LibrarySyncRuntime>(relaxed = true) {
            every { this@mockk.state } returns state
            every { ownsExtensions(any()) } returns true
        }
        val incognito = mockk<Preference<Boolean>> { every { get() } returns false }
        val basePrefs = mockk<BasePreferences> { every { incognitoMode() } returns incognito }
        val emptySetPref = mockk<Preference<Set<String>>> { every { get() } returns emptySet() }
        val sourcePrefs = mockk<SourcePreferences> {
            every { incognitoAnimeExtensions() } returns emptySetPref
            every { incognitoMangaExtensions() } returns emptySetPref
        }
        val service = LatteExtensionSyncService(
            context = context,
            runtime = runtime,
            transport = transport,
            admission = admission,
            installationId = "inst-1",
            sessionCurrent = { true },
            isForeground = { true },
            isOnline = { true },
            pollIntervalMs = 60_000L,
            refreshDebounceMs = 150L,
            preferences = basePrefs,
            sources = sourcePrefs,
            anime = mockk(relaxed = true),
            manga = mockk(relaxed = true),
            bootstrapIncognitoExtensions = { true },
        )
        try {
            service.start()
            repeat(8) {
                delay(25)
                service.refresh()
            }
            firstReadDone.await(5, TimeUnit.SECONDS) shouldBe true
            delay(250)
            extensionReads.get() shouldBe 1

            // 5 distinct 64 KB chunks fit inside a single /v3/backup-components:upload-batch request.
            val fakeApk = File(tempDir, "ext.apk").apply {
                outputStream().use { out ->
                    repeat(5) { chunkIndex ->
                        out.write(ByteArray(65_536) { (chunkIndex * 31 + it).toByte() })
                    }
                }
            }
            val hashes = service.uploadExtensionBlocks(fakeApk, "1") { true }
            hashes.size shouldBe 5
            uploadBatchCalls.get() shouldBe 1
            uploadedBlocks.get() shouldBe 5
        } finally {
            service.close()
        }
    }

    @Test
    fun `extension sync skips catalog reads while extension installs are active and syncs once after drain`() =
        runBlocking<Unit> {
            val installsActive = AtomicBoolean(true)
            val extensionReads = AtomicInteger(0)
            val readAfterDrain = CountDownLatch(1)
            val client = OkHttpClient.Builder().addInterceptor { chain ->
                val path = chain.request().url.encodedPath
                val payload = when (path) {
                    "/v3/session" -> buildJsonObject {
                        put("environment", "fixture")
                        put("recoveryGeneration", "gen")
                        put("issuer", "https://issuer.fixture.invalid")
                        put("subject", "owner")
                        put("capabilities", JsonArray(listOf(JsonPrimitive("extension-catalog-v1"))))
                    }
                    "/v3/extensions:read" -> {
                        extensionReads.incrementAndGet()
                        readAfterDrain.countDown()
                        buildJsonObject {
                            put("environment", "fixture")
                            put("recoveryGeneration", "gen")
                            put("revision", "rev-1")
                            put(
                                "permission",
                                buildJsonObject {
                                    put("enabled", false)
                                    put("generation", "1")
                                },
                            )
                            put("retirements", JsonArray(emptyList()))
                            put("entries", JsonArray(emptyList()))
                        }
                    }
                    else -> error("Unexpected route $path")
                }
                Response.Builder()
                    .request(chain.request())
                    .protocol(Protocol.HTTP_1_1)
                    .message("OK")
                    .code(200)
                    .body(payload.toString().toResponseBody("application/json".toMediaType()))
                    .build()
            }.build()

            val tokens = object : LatteAccessTokens {
                override suspend fun accessToken(refresh: Boolean) = "token"
                override fun invalidate() = Unit
                override fun reportFailure(code: String) = Unit
            }
            val transport = LatteSyncTransport("https://fixture.invalid", tokens, { true }, client)
            val admission = LatteServerAdmission.open(transport, "https://issuer.fixture.invalid") { true }
            val sharedPrefs = mockk<SharedPreferences>(relaxed = true) {
                every { getString(any(), any()) } returns null
            }
            val context = mockk<Context>(relaxed = true) {
                every { getSharedPreferences(any(), any()) } returns sharedPrefs
            }
            val state = MutableStateFlow(LibrarySyncState(authenticated = true, enabled = true, ready = true))
            val runtime = mockk<LibrarySyncRuntime>(relaxed = true) {
                every { this@mockk.state } returns state
                every { ownsExtensions(any()) } returns true
            }
            val incognito = mockk<Preference<Boolean>> { every { get() } returns false }
            val basePrefs = mockk<BasePreferences> { every { incognitoMode() } returns incognito }
            val emptySetPref = mockk<Preference<Set<String>>> { every { get() } returns emptySet() }
            val sourcePrefs = mockk<SourcePreferences> {
                every { incognitoAnimeExtensions() } returns emptySetPref
                every { incognitoMangaExtensions() } returns emptySetPref
            }
            val service = LatteExtensionSyncService(
                context = context,
                runtime = runtime,
                transport = transport,
                admission = admission,
                installationId = "inst-1",
                sessionCurrent = { true },
                isForeground = { true },
                isOnline = { true },
                pollIntervalMs = 300L,
                refreshDebounceMs = 20L,
                preferences = basePrefs,
                sources = sourcePrefs,
                anime = mockk(relaxed = true),
                manga = mockk(relaxed = true),
                hasActiveInstalls = { installsActive.get() },
                bootstrapIncognitoExtensions = { true },
            )
            try {
                service.start()
                repeat(5) {
                    delay(30)
                    service.refresh()
                }
                delay(350)
                extensionReads.get() shouldBe 0

                installsActive.set(false)
                service.refresh()
                readAfterDrain.await(5, TimeUnit.SECONDS) shouldBe true
                delay(80)
                extensionReads.get() shouldBe 1
            } finally {
                service.close()
            }
        }

    @Test
    fun `privacy toggle does not clear ExtensionSyncRegistry and bootstrap gates shared extension exposure`() =
        runBlocking<Unit> {
            val bootstrapped = AtomicBoolean(false)
            val exposed = CountDownLatch(1)
            val sha = "a".repeat(64)
            val client = OkHttpClient.Builder().addInterceptor { chain ->
                val path = chain.request().url.encodedPath
                val payload = when (path) {
                    "/v3/session" -> buildJsonObject {
                        put("environment", "fixture")
                        put("recoveryGeneration", "gen")
                        put("issuer", "https://issuer.fixture.invalid")
                        put("subject", "owner")
                        put("capabilities", JsonArray(listOf(JsonPrimitive("extension-catalog-v1"))))
                    }
                    "/v3/extensions:read" -> {
                        exposed.countDown()
                        buildJsonObject {
                            put("environment", "fixture")
                            put("recoveryGeneration", "gen")
                            put("revision", "rev-1")
                            put(
                                "permission",
                                buildJsonObject {
                                    put("enabled", true)
                                    put("generation", "1")
                                },
                            )
                            put(
                                "retirements",
                                JsonArray(
                                    listOf(
                                        buildJsonObject {
                                            put("packageName", "pkg.retired.incognito")
                                            put("generation", "2")
                                            put("retired", true)
                                        },
                                    ),
                                ),
                            )
                            put(
                                "entries",
                                JsonArray(
                                    listOf(
                                        buildJsonObject {
                                            put("artifactId", sha)
                                            put("hashes", JsonArray(listOf(JsonPrimitive(sha))))
                                            put(
                                                "metadata",
                                                buildJsonObject {
                                                    put("packageName", "pkg.incognito")
                                                    put("versionCode", 1)
                                                    put("versionName", "1.0")
                                                    put("name", "Incognito Ext")
                                                    put("libVersion", 1.5)
                                                    put("lang", "en")
                                                    put("isNsfw", false)
                                                    put("stacks", JsonArray(listOf(JsonPrimitive("MANGA"))))
                                                    put("signatureHashes", JsonArray(listOf(JsonPrimitive("sig"))))
                                                    put("sha256", sha)
                                                    put("size", 128)
                                                    put("minSdk", 26)
                                                    put("abis", JsonArray(emptyList()))
                                                    put("sources", JsonArray(emptyList()))
                                                },
                                            )
                                        },
                                    ),
                                ),
                            )
                        }
                    }
                    else -> error("Unexpected route $path")
                }
                Response.Builder()
                    .request(chain.request())
                    .protocol(Protocol.HTTP_1_1)
                    .message("OK")
                    .code(200)
                    .body(payload.toString().toResponseBody("application/json".toMediaType()))
                    .build()
            }.build()

            val tokens = object : LatteAccessTokens {
                override suspend fun accessToken(refresh: Boolean) = "token"
                override fun invalidate() = Unit
                override fun reportFailure(code: String) = Unit
            }
            val transport = LatteSyncTransport("https://fixture.invalid", tokens, { true }, client)
            val admission = LatteServerAdmission.open(transport, "https://issuer.fixture.invalid") { true }
            val sharedPrefs = mockk<SharedPreferences>(relaxed = true) {
                every { getString(any(), any()) } returns null
            }
            val context = mockk<Context>(relaxed = true) {
                every { getSharedPreferences(any(), any()) } returns sharedPrefs
            }
            val state = MutableStateFlow(
                LibrarySyncState(authenticated = true, enabled = true, ready = true, globalIncognito = true),
            )
            val runtime = mockk<LibrarySyncRuntime>(relaxed = true) {
                every { this@mockk.state } returns state
                every { ownsExtensions(any()) } returns true
                coEvery { ensureIncognitoExtensionsBootstrapped() } answers { bootstrapped.get() }
            }
            val incognito = mockk<Preference<Boolean>> { every { get() } returns true }
            val basePrefs = mockk<BasePreferences> { every { incognitoMode() } returns incognito }
            val incognitoSet = mockk<Preference<Set<String>>> {
                every { get() } returns setOf("pkg.incognito", "pkg.retired.incognito")
            }
            val sourcePrefs = mockk<SourcePreferences> {
                every { incognitoAnimeExtensions() } returns incognitoSet
                every { incognitoMangaExtensions() } returns incognitoSet
            }
            val service = LatteExtensionSyncService(
                context = context,
                runtime = runtime,
                transport = transport,
                admission = admission,
                installationId = "inst-1",
                sessionCurrent = { true },
                isForeground = { true },
                isOnline = { true },
                pollIntervalMs = 60_000L,
                refreshDebounceMs = 20L,
                preferences = basePrefs,
                sources = sourcePrefs,
                anime = mockk(relaxed = true),
                manga = mockk(relaxed = true),
            )
            try {
                service.start()
                delay(150)
                ExtensionSyncRegistry.candidates.value shouldBe emptyList()

                bootstrapped.set(true)
                service.refresh()
                exposed.await(5, TimeUnit.SECONDS) shouldBe true
                delay(100)

                ExtensionSyncRegistry.candidates.value.map { it.packageName } shouldBe listOf("pkg.incognito")
                service.state.value.packages.map { it.packageName to it.retired } shouldBe listOf(
                    "pkg.incognito" to false,
                    "pkg.retired.incognito" to true,
                )

                val authorityBefore = ExtensionSyncRegistry.authority.value
                ContentPrivacyBoundary.change {}
                delay(100)
                ExtensionSyncRegistry.authority.value shouldBe authorityBefore
                ExtensionSyncRegistry.candidates.value.map { it.packageName } shouldBe listOf("pkg.incognito")
            } finally {
                service.close()
            }
        }

    @Test
    fun `transient 503 maintenance backs off briefly and recovers without waiting full poll interval`() =
        runBlocking<Unit> {
            val reads = AtomicInteger(0)
            val recovered = CountDownLatch(1)
            val client = OkHttpClient.Builder().addInterceptor { chain ->
                val path = chain.request().url.encodedPath
                when (path) {
                    "/v3/session" -> Response.Builder()
                        .request(chain.request())
                        .protocol(Protocol.HTTP_1_1)
                        .message("OK")
                        .code(200)
                        .body(
                            buildJsonObject {
                                put("environment", "fixture")
                                put("recoveryGeneration", "gen")
                                put("issuer", "https://issuer.fixture.invalid")
                                put("subject", "owner")
                                put("capabilities", JsonArray(listOf(JsonPrimitive("extension-catalog-v1"))))
                            }.toString().toResponseBody("application/json".toMediaType()),
                        )
                        .build()
                    "/v3/extensions:read" -> {
                        if (reads.incrementAndGet() == 1) {
                            Response.Builder()
                                .request(chain.request())
                                .protocol(Protocol.HTTP_1_1)
                                .message("Service Unavailable")
                                .code(503)
                                .body(
                                    buildJsonObject {
                                        put("code", "maintenance")
                                        put("retryAfterSeconds", 1)
                                    }.toString().toResponseBody("application/json".toMediaType()),
                                )
                                .build()
                        } else {
                            recovered.countDown()
                            Response.Builder()
                                .request(chain.request())
                                .protocol(Protocol.HTTP_1_1)
                                .message("OK")
                                .code(200)
                                .body(
                                    buildJsonObject {
                                        put("environment", "fixture")
                                        put("recoveryGeneration", "gen")
                                        put("revision", "rev-1")
                                        put(
                                            "permission",
                                            buildJsonObject {
                                                put("enabled", false)
                                                put("generation", "1")
                                            },
                                        )
                                        put("retirements", JsonArray(emptyList()))
                                        put("entries", JsonArray(emptyList()))
                                    }.toString().toResponseBody("application/json".toMediaType()),
                                )
                                .build()
                        }
                    }
                    else -> error("Unexpected route $path")
                }
            }.build()

            val tokens = object : LatteAccessTokens {
                override suspend fun accessToken(refresh: Boolean) = "token"
                override fun invalidate() = Unit
                override fun reportFailure(code: String) = Unit
            }
            val transport = LatteSyncTransport("https://fixture.invalid", tokens, { true }, client)
            val admission = LatteServerAdmission.open(transport, "https://issuer.fixture.invalid") { true }
            val sharedPrefs = mockk<SharedPreferences>(relaxed = true) {
                every { getString(any(), any()) } returns null
            }
            val context = mockk<Context>(relaxed = true) {
                every { getSharedPreferences(any(), any()) } returns sharedPrefs
            }
            val state = MutableStateFlow(LibrarySyncState(authenticated = true, enabled = true, ready = true))
            val runtime = mockk<LibrarySyncRuntime>(relaxed = true) {
                every { this@mockk.state } returns state
                every { ownsExtensions(any()) } returns true
            }
            val incognito = mockk<Preference<Boolean>> { every { get() } returns false }
            val basePrefs = mockk<BasePreferences> { every { incognitoMode() } returns incognito }
            val emptySetPref = mockk<Preference<Set<String>>> { every { get() } returns emptySet() }
            val sourcePrefs = mockk<SourcePreferences> {
                every { incognitoAnimeExtensions() } returns emptySetPref
                every { incognitoMangaExtensions() } returns emptySetPref
            }
            val service = LatteExtensionSyncService(
                context = context,
                runtime = runtime,
                transport = transport,
                admission = admission,
                installationId = "inst-1",
                sessionCurrent = { true },
                isForeground = { true },
                isOnline = { true },
                pollIntervalMs = 60_000L,
                refreshDebounceMs = 20L,
                preferences = basePrefs,
                sources = sourcePrefs,
                anime = mockk(relaxed = true),
                manga = mockk(relaxed = true),
                bootstrapIncognitoExtensions = { true },
            )
            try {
                service.start()
                recovered.await(5, TimeUnit.SECONDS) shouldBe true
                reads.get() shouldBe 2
                delay(80)
                service.state.value.failed shouldBe false
            } finally {
                service.close()
            }
        }
}
