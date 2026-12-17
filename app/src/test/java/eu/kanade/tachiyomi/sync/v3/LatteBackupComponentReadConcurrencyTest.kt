package eu.kanade.tachiyomi.sync.v3

import eu.kanade.tachiyomi.data.backup.cloud.CloudBackupComponentRef
import eu.kanade.tachiyomi.data.backup.cloud.CloudBackupKind
import io.kotest.matchers.ints.shouldBeGreaterThan
import io.kotest.matchers.ints.shouldBeLessThanOrEqual
import io.kotest.matchers.shouldBe
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger

class LatteBackupComponentReadConcurrencyTest {
    @Test
    fun `read downloads multi-block component concurrently with bounded pool and strict hash verification`() =
        runBlocking<Unit> {
            val blockPayloads = (0 until 12).map { index ->
                "block-$index-${"x".repeat(120)}".encodeToByteArray()
            }
            val blockHashes = blockPayloads.map(::sha256)
            val server = BlockTestServer(latencyMillis = 25L)
            val ref = CloudBackupComponentRef(CloudBackupKind.MANGA_ENTRY, "manga-1")
            blockPayloads.forEachIndexed { index, bytes ->
                server.blocks[BlockKey("cut-1", ref.kind.name, ref.key, index)] = bytes
            }
            val state = server.state("cut-1", mapOf(ref to blockHashes))
            val descriptor = state.descriptors.getValue(ref)

            val component = server.client().read(state, descriptor)

            server.maxConcurrent shouldBeGreaterThan 1
            server.maxConcurrent shouldBeLessThanOrEqual 4
            assertArrayEquals(
                blockPayloads.fold(ByteArray(0)) { acc, next -> acc + next },
                component.payload,
            )
        }

    @Test
    fun `readAll downloads multiple components concurrently with bounded pool and preserves order`() =
        runBlocking<Unit> {
            val server = BlockTestServer(latencyMillis = 20L)
            val expected = (0 until 16).map { index ->
                val ref = CloudBackupComponentRef(CloudBackupKind.APP_SETTING, "key-$index")
                val blocks = if (index % 4 == 0) {
                    listOf("part0-$index".encodeToByteArray(), "part1-$index".encodeToByteArray())
                } else {
                    listOf("single-$index".encodeToByteArray())
                }
                blocks.forEachIndexed { blockIdx, bytes ->
                    server.blocks[BlockKey("cut-2", ref.kind.name, ref.key, blockIdx)] = bytes
                }
                ref to blocks
            }
            val state = server.state(
                "cut-2",
                expected.associate { (ref, blocks) -> ref to blocks.map(::sha256) },
            )
            val descriptors = expected.map { (ref, _) -> state.descriptors.getValue(ref) }

            val components = server.client().readAll(state, descriptors)

            server.maxConcurrent shouldBeGreaterThan 1
            server.maxConcurrent shouldBeLessThanOrEqual 4
            components.size shouldBe expected.size
            expected.zip(components).forEach { (want, actual) ->
                actual.kind shouldBe want.first.kind
                actual.key shouldBe want.first.key
                assertArrayEquals(
                    want.second.fold(ByteArray(0)) { acc, next -> acc + next },
                    actual.payload,
                )
            }
        }

    @Test
    fun `read rejects corrupt block digest even during parallel fetch`() {
        val server = BlockTestServer(latencyMillis = 10L)
        val ref = CloudBackupComponentRef(CloudBackupKind.MANGA_ENTRY, "corrupt")
        server.blocks[BlockKey("cut-3", ref.kind.name, ref.key, 0)] = "good-0".encodeToByteArray()
        server.blocks[BlockKey("cut-3", ref.kind.name, ref.key, 1)] = "tampered-1".encodeToByteArray()
        val hashes = listOf(sha256("good-0".encodeToByteArray()), sha256("expected-1".encodeToByteArray()))
        val state = server.state("cut-3", mapOf(ref to hashes))

        assertThrows(IllegalArgumentException::class.java) {
            runBlocking { server.client().read(state, state.descriptors.getValue(ref)) }
        }
    }

    @Test
    fun `read rejects stale session when current returns false`() {
        val server = BlockTestServer(latencyMillis = 10L)
        val ref = CloudBackupComponentRef(CloudBackupKind.MANGA_ENTRY, "cancelled")
        val bytes = "block-0".encodeToByteArray()
        server.blocks[BlockKey("cut-4", ref.kind.name, ref.key, 0)] = bytes
        server.blocks[BlockKey("cut-4", ref.kind.name, ref.key, 1)] = bytes
        val state = server.state("cut-4", mapOf(ref to listOf(sha256(bytes), sha256(bytes))))
        var active = true
        val client = server.client { active }
        active = false

        assertThrows(IllegalStateException::class.java) {
            runBlocking { client.read(state, state.descriptors.getValue(ref)) }
        }
    }

    private data class BlockKey(val revision: String, val kind: String, val key: String, val index: Int)

    private class BlockTestServer(private val latencyMillis: Long) {
        val blocks = ConcurrentHashMap<BlockKey, ByteArray>()
        private val active = AtomicInteger()
        private val maximum = AtomicInteger()
        val maxConcurrent: Int get() = maximum.get()

        fun state(
            revision: String,
            descriptors: Map<CloudBackupComponentRef, List<String>>,
        ): LatteComponentState {
            val payload = LatteComponentStateFixtures.stateJson(revision)
            return LatteComponentState(
                payload,
                descriptors.mapValues { (ref, hashes) ->
                    LatteComponentDescriptor(ref, "1", hashes, null)
                },
            )
        }

        fun client(current: () -> Boolean = { true }): LatteBackupComponents {
            val http = OkHttpClient.Builder().addInterceptor { chain ->
                val running = active.incrementAndGet()
                maximum.updateAndGet { maxOf(it, running) }
                try {
                    if (latencyMillis > 0) Thread.sleep(latencyMillis)
                    val request: Request = chain.request()
                    val body: JsonObject = Json.parseToJsonElement(
                        request.body!!.let { Buffer().also(it::writeTo).readUtf8() },
                    ).jsonObject
                    val key = BlockKey(
                        body.string("revision"),
                        body.string("kind"),
                        body.string("key"),
                        body.long("index").toInt(),
                    )
                    val bytes = blocks.getValue(key)
                    Response.Builder()
                        .request(request)
                        .protocol(Protocol.HTTP_1_1)
                        .code(200)
                        .message("OK")
                        .body(bytes.toResponseBody("application/octet-stream".toMediaType()))
                        .build()
                } finally {
                    active.decrementAndGet()
                }
            }.build()
            val tokens = object : LatteAccessTokens {
                override suspend fun accessToken(refresh: Boolean) = "fixture-token"
                override fun invalidate() = Unit
                override fun reportFailure(code: String) = Unit
            }
            val transport = LatteSyncTransport("https://fixture.invalid", tokens, current, http)
            val admission = LatteServerAdmission(
                transport,
                "fixture",
                "recovery",
                "https://issuer.invalid",
                "owner",
                current,
            )
            return LatteBackupComponents(transport, admission, "installation", current = current)
        }
    }
}

private object LatteComponentStateFixtures {
    fun stateJson(revision: String): JsonObject = Json.parseToJsonElement(
        """
        {
          "environment": "fixture",
          "recoveryGeneration": "recovery",
          "revision": "$revision",
          "daily": false,
          "controls": {},
          "stackCuts": [
            {"stack": "MANGA", "scopeId": "s-m", "collectionId": "c", "epoch": "e", "dataEpoch": "d", "privacyGeneration": 0, "cutRevision": 1},
            {"stack": "ANIME", "scopeId": "s-a", "collectionId": "c", "epoch": "e", "dataEpoch": "d", "privacyGeneration": 0, "cutRevision": 1}
          ]
        }
        """.trimIndent(),
    ).jsonObject
}
