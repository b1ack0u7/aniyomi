package eu.kanade.tachiyomi.sync.v3

import android.content.Context
import aniyomi.domain.sync.causal.DeclareEdition
import aniyomi.domain.sync.causal.EditionKey
import aniyomi.domain.sync.causal.Operation
import aniyomi.domain.sync.causal.Stack
import aniyomi.domain.sync.causal.StoredOperation
import aniyomi.domain.sync.causal.SyncScope
import aniyomi.domain.sync.v3.ServerDeliveryPersistence
import eu.kanade.domain.sync.LibrarySyncManualServerReviewRequired
import io.kotest.matchers.shouldBe
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource

class LatteStackReviewIsolationTest {
    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `review metadata never reads its payload while the other stack applies a delta`(blocked: Stack) =
        runBlocking<Unit> {
            assertIndependentStacks(blocked, reviewAtOpen = true)
        }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `review during delivery preserves the other stack delta admission`(blocked: Stack) = runBlocking<Unit> {
        assertIndependentStacks(blocked, reviewAtOpen = false)
    }

    private suspend fun assertIndependentStacks(blocked: Stack, reviewAtOpen: Boolean) {
        val healthy = Stack.entries.single { it != blocked }
        val delta = StoredOperation.create(
            Operation(
                "collection",
                healthy,
                "causal",
                "peer",
                1,
                "remote-delta",
                DeclareEdition(EditionKey("collection", healthy, 1, "/title"), "Title", "Source"),
                context = emptyMap(),
            ),
        )
        var appliedRevision = 0L
        val failures = mutableListOf<String>()
        val payloads = mutableListOf<String>()
        var current = true
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            val request = chain.request()
            val path = request.url.encodedPath
            var status = 200
            val response = when {
                path == "/v3/session" -> envelope {
                    put("issuer", "https://issuer.fixture.invalid")
                    put("subject", "owner")
                    put("capabilities", JsonArray(emptyList()))
                }
                path.endsWith("/open") -> scope(path) {
                    put("collectionId", "collection")
                    put("dataEpoch", "causal")
                    put("head", if ("/${healthy.name}/" in path) 1 else 0)
                    put("floor", 0)
                    put("writer", "phone")
                    put(
                        "bootstrap",
                        if ("/${blocked.name}/" in path && reviewAtOpen) "manual-review-required" else "events",
                    )
                }
                path.endsWith("events:read") -> {
                    payloads += path
                    if ("/${blocked.name}/" in path) {
                        status = 503
                        buildJsonObject {
                            put("code", "recovery-review-required")
                            put("correlationId", "fixture")
                        }
                    } else {
                        scope(path) {
                            put("deliveryId", "healthy-delivery")
                            put("upperRevision", 1)
                            put("throughRevision", 1)
                            put(
                                "events",
                                JsonArray(
                                    listOf(
                                        buildJsonObject {
                                            put("operation", latteOperationWire(delta))
                                            put(
                                                "confirmation",
                                                buildJsonObject {
                                                    put("scopeId", "${healthy.name.lowercase()}-scope")
                                                    put("operationId", delta.operation.operationId)
                                                    put("writer", delta.operation.deviceId)
                                                    put("sequence", delta.operation.sequence)
                                                    put("operationHash", delta.hash)
                                                    put("revision", 1)
                                                    put("commitId", "commit")
                                                },
                                            )
                                        },
                                    ),
                                ),
                            )
                            put("privacy", JsonArray(emptyList()))
                            put("privacyComplete", true)
                        }
                    }
                }
                path.endsWith("/acks") -> {
                    ("/${healthy.name}/" in path) shouldBe true
                    appliedRevision shouldBe 1L
                    payloads += path
                    envelope { put("requestId", "ack") }
                }
                else -> error("Unexpected route $path")
            }
            Response.Builder().request(request).protocol(Protocol.HTTP_1_1).message("fixture").code(status)
                .body(response.toString().toResponseBody("application/json".toMediaType())).build()
        }.build()
        val tokens = object : LatteAccessTokens {
            override suspend fun accessToken(refresh: Boolean): String = "controlled-fixture"
            override fun invalidate() {
                current = false
            }
            override fun reportFailure(code: String) {
                failures += code
            }
        }
        val transport = LatteSyncTransport("https://fixture.invalid", tokens, { current }, client)
        val admission = LatteServerAdmission.open(transport, "https://issuer.fixture.invalid") { current }
        val connection = LatteSyncConnection(
            mockk<Context>(),
            transport,
            admission,
            "installation",
            "collection",
        ) { current }
        val blockedRepository = mockk<ServerDeliveryPersistence>()
        every { blockedRepository.scope } returns SyncScope("collection", "causal", "phone")
        coEvery { blockedRepository.deliveryRevision(any()) } returns 0L
        val blockedStream = connection.open(blocked) { current }
        (
            runCatching { blockedStream.sync(blockedRepository, reviewAtOpen) { current } }.exceptionOrNull()
                is LibrarySyncManualServerReviewRequired
            ) shouldBe true
        payloads.count { "/${blocked.name}/" in it } shouldBe if (reviewAtOpen) 0 else 1
        coVerify(exactly = 0) {
            blockedRepository.applyServerDelivery(any(), any(), any(), any(), any())
            blockedRepository.confirmServerPublications(any(), any())
            blockedRepository.nextPublication(any())
            blockedRepository.nextPublications(any(), any(), any())
        }
        current shouldBe true
        connection.isCurrent() shouldBe true
        val healthyRepository = mockk<ServerDeliveryPersistence>()
        every { healthyRepository.scope } returns SyncScope("collection", "causal", "phone")
        coEvery { healthyRepository.deliveryRevision(any()) } answers { appliedRevision }
        coEvery { healthyRepository.applyServerDelivery(0, 1, any(), emptyList(), any()) } coAnswers {
            appliedRevision = 1L
            appliedRevision
        }
        val result = connection.open(healthy) { current }.sync(healthyRepository, false) { current }
        result.caughtUp shouldBe true
        result.appliedRevision shouldBe 1L
        coVerify(exactly = 1) {
            healthyRepository.applyServerDelivery(
                0,
                1,
                match { records ->
                    records.size == 1 &&
                        records.single().stored == delta &&
                        records.single().originalHash == delta.hash &&
                        records.single().revision == 1L
                },
                emptyList(),
                any(),
            )
        }
        payloads.count { "/${healthy.name}/" in it && it.endsWith("/acks") } shouldBe 1
        current shouldBe true
        connection.isCurrent() shouldBe true
        failures shouldBe listOf("recovery-review-required")
    }

    private fun envelope(block: kotlinx.serialization.json.JsonObjectBuilder.() -> Unit): JsonObject = buildJsonObject {
        put("environment", "fixture")
        put("recoveryGeneration", "generation")
        block()
    }

    private fun scope(path: String, block: kotlinx.serialization.json.JsonObjectBuilder.() -> Unit) = envelope {
        put("scopeId", if ("/MANGA/" in path) "manga-scope" else "anime-scope")
        put("epoch", "http")
        put("privacyGeneration", 0)
        block()
    }
}
