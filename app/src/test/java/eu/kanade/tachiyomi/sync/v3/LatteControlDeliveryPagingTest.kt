package eu.kanade.tachiyomi.sync.v3

import android.content.Context
import aniyomi.domain.sync.causal.Stack
import aniyomi.domain.sync.causal.SyncScope
import aniyomi.domain.sync.v3.ServerDeliveryPersistence
import io.kotest.matchers.shouldBe
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import org.junit.jupiter.api.Test

class LatteControlDeliveryPagingTest {
    @Test
    fun `control phase is acknowledged page by page before an unchanged revision is current`() = runBlocking<Unit> {
        val reads = mutableListOf<JsonObject>()
        val acknowledgements = mutableListOf<JsonObject>()
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            val request = chain.request()
            val buffer = Buffer()
            request.body?.writeTo(buffer)
            val body = if (buffer.size == 0L) null else Json.parseToJsonElement(buffer.readUtf8()).jsonObject
            val response = when {
                request.url.encodedPath == "/v3/session" -> envelope {
                    put("issuer", "https://issuer.fixture.invalid")
                    put("subject", "owner")
                    put("capabilities", JsonArray(emptyList()))
                }
                request.url.encodedPath.endsWith("/open") -> scope {
                    put("collectionId", "collection")
                    put("dataEpoch", "causal")
                    put("head", 0)
                    put("floor", 0)
                    put("writer", "phone")
                    put("bootstrap", "events")
                }
                request.url.encodedPath.endsWith("events:read") -> {
                    reads += requireNotNull(body)
                    acknowledgements.size shouldBe reads.size - 1
                    scope {
                        put("deliveryId", "page-${reads.size}")
                        put("upperRevision", 0)
                        put("throughRevision", 0)
                        put("events", JsonArray(emptyList()))
                        put("privacy", JsonArray(emptyList()))
                        put("privacyComplete", reads.size == 3)
                    }
                }
                request.url.encodedPath.endsWith("/acks") -> {
                    acknowledgements += requireNotNull(body)
                    envelope { put("requestId", body.string("requestId")) }
                }
                else -> error("Unexpected route ${request.url.encodedPath}")
            }
            Response.Builder().request(request).protocol(Protocol.HTTP_1_1).message("fixture").code(200)
                .body(response.toString().toResponseBody("application/json".toMediaType())).build()
        }.build()
        val tokens = object : LatteAccessTokens {
            override suspend fun accessToken(refresh: Boolean): String = "controlled-fixture"
            override fun invalidate() = Unit
            override fun reportFailure(code: String) = Unit
        }
        val transport = LatteSyncTransport("https://fixture.invalid", tokens, { true }, client)
        val admission = LatteServerAdmission.open(transport, "https://issuer.fixture.invalid") { true }
        val connection = LatteSyncConnection(
            mockk<Context>(),
            transport,
            admission,
            "installation",
            "collection",
        ) { true }
        val repository = mockk<ServerDeliveryPersistence>()
        every { repository.scope } returns SyncScope("collection", "causal", "phone")
        coEvery { repository.deliveryRevision(any()) } returns 0L
        coEvery { repository.applyServerDelivery(0, 0, emptyList(), emptyList(), any()) } returns 0L
        val pass = connection.open(Stack.MANGA) { true }.sync(repository, false) { true }
        pass.caughtUp shouldBe true
        reads.size shouldBe 3
        acknowledgements.size shouldBe 3
        reads.map { it.string("requestId") }.toSet().size shouldBe 3
        reads.drop(1).forEach { it.long("upperRevision") shouldBe 0L }
        acknowledgements.forEach { it.long("throughRevision") shouldBe 0L }
        coVerify(exactly = 3) { repository.applyServerDelivery(0, 0, emptyList(), emptyList(), any()) }
    }

    private fun envelope(block: kotlinx.serialization.json.JsonObjectBuilder.() -> Unit) = buildJsonObject {
        put("environment", "fixture")
        put("recoveryGeneration", "generation")
        block()
    }

    private fun scope(block: kotlinx.serialization.json.JsonObjectBuilder.() -> Unit) = envelope {
        put("scopeId", "scope")
        put("epoch", "http")
        put("privacyGeneration", 0)
        block()
    }
}
