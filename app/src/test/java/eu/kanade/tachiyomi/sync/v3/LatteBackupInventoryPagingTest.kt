package eu.kanade.tachiyomi.sync.v3

import io.kotest.matchers.shouldBe
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.jupiter.api.Test

class LatteBackupInventoryPagingTest {
    @Test
    fun `inventory reads bounded summary pages without requiring chunk manifests`() = runBlocking<Unit> {
        val cursors = mutableListOf<String?>()
        val next = "opaque/next+cursor=="
        val transport = transport { cursor ->
            cursors += cursor
            when (cursor) {
                null -> inventory("first", next)
                next -> inventory("second", null)
                else -> error("Unexpected cursor")
            }
        }
        val admission = LatteServerAdmission.open(transport, "https://issuer.fixture.invalid") { true }
        val summaries = LatteBackupTransfer(transport, admission, "installation") { true }.list()
        cursors shouldBe listOf(null, next)
        summaries.map { it.string("backupId") } shouldBe listOf("first", "second")
        summaries.all { "chunks" !in it } shouldBe true
        summaries.map { it.string("createdAt") } shouldBe List(2) { "2026-11-25T04:00:00Z" }
    }

    @Test
    fun `inventory rejects cursor cycles rather than fetching an unbounded repeated page`() = runBlocking<Unit> {
        var pages = 0
        val transport = transport {
            pages++
            inventory("copy-$pages", if (pages == 2) "cursor-b" else "cursor-a")
        }
        val admission = LatteServerAdmission.open(transport, "https://issuer.fixture.invalid") { true }
        val transfer = LatteBackupTransfer(transport, admission, "installation") { true }
        (runCatching { transfer.list() }.exceptionOrNull() is IllegalArgumentException) shouldBe true
        pages shouldBe 3
    }

    private fun transport(page: (String?) -> JsonObject): LatteSyncTransport {
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            val request = chain.request()
            val response = when (request.url.encodedPath) {
                "/v3/session" -> envelope {
                    put("issuer", "https://issuer.fixture.invalid")
                    put("subject", "owner")
                    put("capabilities", JsonArray(emptyList()))
                }
                "/v3/backups" -> {
                    request.method shouldBe "GET"
                    request.url.queryParameter("limit") shouldBe "64"
                    request.header("X-Latte-Environment") shouldBe "fixture"
                    request.header("X-Latte-Recovery-Generation") shouldBe "generation"
                    request.header("X-Latte-InstallationId") shouldBe "installation"
                    page(request.url.queryParameter("cursor"))
                }
                else -> error("Unexpected route")
            }
            Response.Builder().request(request).protocol(Protocol.HTTP_1_1).message("fixture").code(200)
                .body(response.toString().toResponseBody("application/json".toMediaType())).build()
        }.build()
        val tokens = object : LatteAccessTokens {
            override suspend fun accessToken(refresh: Boolean): String = "controlled-fixture"
            override fun invalidate() = Unit
            override fun reportFailure(code: String) = Unit
        }
        return LatteSyncTransport("https://fixture.invalid", tokens, { true }, client)
    }

    private fun inventory(id: String, cursor: String?): JsonObject = envelope {
        put(
            "backups",
            JsonArray(
                listOf(
                    envelope {
                        put("backupId", id)
                        put("sha256", "0".repeat(64))
                        put("size", 1)
                        put("createdAt", "2026-11-25T04:00:00Z")
                        put("manifestHash", "1".repeat(64))
                        put("permissions", buildJsonObject {})
                    },
                ),
            ),
        )
        if (cursor == null) put("nextCursor", JsonNull) else put("nextCursor", cursor)
    }

    private fun envelope(block: kotlinx.serialization.json.JsonObjectBuilder.() -> Unit) = buildJsonObject {
        put("environment", "fixture")
        put("recoveryGeneration", "generation")
        block()
    }
}
