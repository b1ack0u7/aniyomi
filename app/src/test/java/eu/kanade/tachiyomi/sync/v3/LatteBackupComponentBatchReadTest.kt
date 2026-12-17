package eu.kanade.tachiyomi.sync.v3

import eu.kanade.tachiyomi.data.backup.cloud.CloudBackupComponentRef
import eu.kanade.tachiyomi.data.backup.cloud.CloudBackupKind
import io.kotest.matchers.shouldBe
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
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test
import java.util.Base64
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger

class LatteBackupComponentBatchReadTest {

    @Test
    fun `admission parses backup-component-blocks-batch-v1 capability`() = runBlocking<Unit> {
        val supportedServer = BatchReadTestServer(advertiseCapability = true)
        supportedServer.openAdmission().supportsComponentBatchReads shouldBe true

        val legacyServer = BatchReadTestServer(advertiseCapability = false)
        legacyServer.openAdmission().supportsComponentBatchReads shouldBe false
    }

    @Test
    fun `readAll batches 52 settings descriptors into a single sequential blocks-batch request`() = runBlocking<Unit> {
        val server = BatchReadTestServer()
        val expected = (0 until 52).map { index ->
            val ref = CloudBackupComponentRef(CloudBackupKind.APP_SETTING, "pref-$index")
            val bytes = "setting-value-$index".encodeToByteArray()
            server.blocks[BlockKey("cut-settings", ref.kind.name, ref.key, 0)] = bytes
            ref to listOf(bytes)
        }
        val state = server.state("cut-settings", expected.associate { (ref, blocks) -> ref to blocks.map(::sha256) })
        val descriptors = expected.map { (ref, _) -> state.descriptors.getValue(ref) }

        val components = server.client(supportsBatch = true).readAll(state, descriptors)

        server.batchCalls.get() shouldBe 1
        server.singleBlockCalls.get() shouldBe 0
        server.maxConcurrent shouldBe 1
        server.batchRequests.single().getValue("blocks").jsonArray.size shouldBe 52
        server.batchRequests.single().string("requestId").isNotBlank() shouldBe true
        components.size shouldBe 52
        expected.zip(components).forEach { (want, actual) ->
            actual.kind shouldBe want.first.kind
            actual.key shouldBe want.first.key
            assertArrayEquals(want.second.single(), actual.payload)
        }
    }

    @Test
    fun `readAll and multi-block read advance by returned prefix across truncated responses sequentially`() =
        runBlocking<Unit> {
            val server = BatchReadTestServer(maxBlocksPerResponse = 3)
            val multiRef = CloudBackupComponentRef(CloudBackupKind.MANGA_ENTRY, "manga-multi")
            val multiBlocks = (0 until 7).map { idx -> "chunk-$idx-${"a".repeat(64)}".encodeToByteArray() }
            multiBlocks.forEachIndexed { idx, bytes ->
                server.blocks[BlockKey("cut-trunc", multiRef.kind.name, multiRef.key, idx)] = bytes
            }
            val singleRef = CloudBackupComponentRef(CloudBackupKind.APP_SETTING, "pref-tail")
            val singleBytes = "tail-setting".encodeToByteArray()
            server.blocks[BlockKey("cut-trunc", singleRef.kind.name, singleRef.key, 0)] = singleBytes

            val state = server.state(
                "cut-trunc",
                mapOf(
                    multiRef to multiBlocks.map(::sha256),
                    singleRef to listOf(sha256(singleBytes)),
                ),
            )

            // Single multi-block descriptor read() routes through :blocks-batch (7 blocks -> 3 + 3 + 1).
            val singleComponent = server.client(supportsBatch = true).read(state, state.descriptors.getValue(multiRef))
            server.batchCalls.get() shouldBe 3
            server.singleBlockCalls.get() shouldBe 0
            server.maxConcurrent shouldBe 1
            assertArrayEquals(multiBlocks.fold(ByteArray(0)) { acc, next -> acc + next }, singleComponent.payload)

            // readAll across both descriptors (8 blocks -> 3 + 3 + 2).
            server.resetCounts()
            val allComponents = server.client(supportsBatch = true).readAll(
                state,
                listOf(state.descriptors.getValue(multiRef), state.descriptors.getValue(singleRef)),
            )
            server.batchCalls.get() shouldBe 3
            server.singleBlockCalls.get() shouldBe 0
            server.maxConcurrent shouldBe 1
            allComponents.size shouldBe 2
            assertArrayEquals(multiBlocks.fold(ByteArray(0)) { acc, next -> acc + next }, allComponents[0].payload)
            assertArrayEquals(singleBytes, allComponents[1].payload)
        }

    @Test
    fun `readAll chunks above 64 blocks sequentially and deduplicates repeated descriptors`() = runBlocking<Unit> {
        val server = BatchReadTestServer()
        val entries = (0 until 70).map { index ->
            val ref = CloudBackupComponentRef(CloudBackupKind.APP_SETTING, "k-$index")
            val bytes = "v-$index".encodeToByteArray()
            server.blocks[BlockKey("cut-70", ref.kind.name, ref.key, 0)] = bytes
            ref to bytes
        }
        val state = server.state("cut-70", entries.associate { (ref, bytes) -> ref to listOf(sha256(bytes)) })
        val descriptors = entries.map { (ref, _) -> state.descriptors.getValue(ref) } +
            state.descriptors.getValue(entries.first().first)

        val components = server.client(supportsBatch = true).readAll(state, descriptors)

        server.batchCalls.get() shouldBe 2
        server.batchRequests.map { it.getValue("blocks").jsonArray.size } shouldBe listOf(64, 6)
        server.maxConcurrent shouldBe 1
        components.size shouldBe 71
        assertArrayEquals(entries.first().second, components.last().payload)
    }

    @Test
    fun `falls back to single readBlock when capability is absent or total blocks is one`() = runBlocking<Unit> {
        val server = BatchReadTestServer()
        val refA = CloudBackupComponentRef(CloudBackupKind.APP_SETTING, "a")
        val refB = CloudBackupComponentRef(CloudBackupKind.APP_SETTING, "b")
        val emptyRef = CloudBackupComponentRef(CloudBackupKind.APP_SETTING, "empty")
        val bytesA = "alpha".encodeToByteArray()
        val bytesB = "beta".encodeToByteArray()
        server.blocks[BlockKey("cut-fb", refA.kind.name, refA.key, 0)] = bytesA
        server.blocks[BlockKey("cut-fb", refB.kind.name, refB.key, 0)] = bytesB

        val state = server.state(
            "cut-fb",
            mapOf(
                refA to listOf(sha256(bytesA)),
                refB to listOf(sha256(bytesB)),
                emptyRef to emptyList(),
            ),
        )

        // Total blocks == 1 with capability enabled -> single readBlock.
        val oneBlock = server.client(supportsBatch = true).readAll(
            state,
            listOf(state.descriptors.getValue(refA), state.descriptors.getValue(emptyRef)),
        )
        server.batchCalls.get() shouldBe 0
        server.singleBlockCalls.get() shouldBe 1
        assertArrayEquals(bytesA, oneBlock[0].payload)
        oneBlock[1].payload.size shouldBe 0

        // Capability disabled with 2 blocks -> single readBlock fallback.
        server.resetCounts()
        val legacy = server.client(supportsBatch = false).readAll(
            state,
            listOf(state.descriptors.getValue(refA), state.descriptors.getValue(refB)),
        )
        server.batchCalls.get() shouldBe 0
        server.singleBlockCalls.get() shouldBe 2
        assertArrayEquals(bytesA, legacy[0].payload)
        assertArrayEquals(bytesB, legacy[1].payload)
    }

    @Test
    fun `blocks-batch rejects empty response truncated-false shortfall bad requestId wrong order and bad digest`() {
        val refA = CloudBackupComponentRef(CloudBackupKind.APP_SETTING, "a")
        val refB = CloudBackupComponentRef(CloudBackupKind.APP_SETTING, "b")
        val bytesA = "alpha".encodeToByteArray()
        val bytesB = "beta".encodeToByteArray()

        fun runCase(tamper: (JsonObject, JsonObject) -> JsonObject) {
            val server = BatchReadTestServer(tamperBatchResponse = tamper)
            server.blocks[BlockKey("cut-bad", refA.kind.name, refA.key, 0)] = bytesA
            server.blocks[BlockKey("cut-bad", refB.kind.name, refB.key, 0)] = bytesB
            val state = server.state(
                "cut-bad",
                mapOf(refA to listOf(sha256(bytesA)), refB to listOf(sha256(bytesB))),
            )
            assertThrows(IllegalArgumentException::class.java) {
                runBlocking {
                    server.client(supportsBatch = true).readAll(
                        state,
                        listOf(state.descriptors.getValue(refA), state.descriptors.getValue(refB)),
                    )
                }
            }
        }

        // Empty blocks list
        runCase { _, resp -> JsonObject(resp + ("blocks" to JsonArray(emptyList()))) }
        // truncated = false with fewer blocks than requested
        runCase { _, resp ->
            val firstOnly = listOf(resp.getValue("blocks").jsonArray.first())
            JsonObject(resp + ("blocks" to JsonArray(firstOnly)) + ("truncated" to JsonPrimitive(false)))
        }
        // Mismatched requestId
        runCase { _, resp -> JsonObject(resp + ("requestId" to JsonPrimitive("wrong-request-id"))) }
        // Mismatched revision
        runCase { _, resp -> JsonObject(resp + ("revision" to JsonPrimitive("wrong-revision"))) }
        // Swapped block order
        runCase { _, resp ->
            val reversed = resp.getValue("blocks").jsonArray.reversed()
            JsonObject(resp + ("blocks" to JsonArray(reversed)))
        }
        // Tampered payload bytes
        runCase { _, resp ->
            val blocks = resp.getValue("blocks").jsonArray.mapIndexed { idx, elem ->
                if (idx == 0) {
                    JsonObject(
                        elem.jsonObject + (
                            "bytesBase64" to JsonPrimitive(
                                Base64.getEncoder().encodeToString("corrupted".encodeToByteArray()),
                            )
                            ),
                    )
                } else {
                    elem
                }
            }
            JsonObject(resp + ("blocks" to JsonArray(blocks)))
        }
    }

    private data class BlockKey(val revision: String, val kind: String, val key: String, val index: Int)

    private class BatchReadTestServer(
        private val advertiseCapability: Boolean = true,
        private val maxBlocksPerResponse: Int = 64,
        private val tamperBatchResponse: ((JsonObject, JsonObject) -> JsonObject)? = null,
    ) {
        val blocks = ConcurrentHashMap<BlockKey, ByteArray>()
        val batchCalls = AtomicInteger(0)
        val singleBlockCalls = AtomicInteger(0)
        val batchRequests = mutableListOf<JsonObject>()
        private val active = AtomicInteger(0)
        private val maximum = AtomicInteger(0)
        val maxConcurrent: Int get() = maximum.get()

        fun resetCounts() {
            batchCalls.set(0)
            singleBlockCalls.set(0)
            batchRequests.clear()
            maximum.set(0)
        }

        fun state(
            revision: String,
            descriptors: Map<CloudBackupComponentRef, List<String>>,
        ): LatteComponentState {
            val payload = Json.parseToJsonElement(
                """
                {
                  "environment": "fixture",
                  "recoveryGeneration": "recovery",
                  "revision": "$revision",
                  "daily": false,
                  "controls": {},
                  "stackCuts": [
                    {
                      "stack": "MANGA",
                      "scopeId": "s-m",
                      "collectionId": "c",
                      "epoch": "e",
                      "dataEpoch": "d",
                      "privacyGeneration": 0,
                      "cutRevision": 1
                    },
                    {
                      "stack": "ANIME",
                      "scopeId": "s-a",
                      "collectionId": "c",
                      "epoch": "e",
                      "dataEpoch": "d",
                      "privacyGeneration": 0,
                      "cutRevision": 1
                    }
                  ]
                }
                """.trimIndent(),
            ).jsonObject
            return LatteComponentState(
                payload,
                descriptors.mapValues { (ref, hashes) ->
                    LatteComponentDescriptor(ref, "1", hashes, null)
                },
            )
        }

        private fun httpClient(): OkHttpClient = OkHttpClient.Builder().addInterceptor { chain ->
            val running = active.incrementAndGet()
            maximum.updateAndGet { maxOf(it, running) }
            try {
                val request = chain.request()
                val path = request.url.encodedPath
                when (path) {
                    "/v3/session" -> {
                        val capabilities = if (advertiseCapability) {
                            listOf(JsonPrimitive("backup-component-blocks-batch-v1"))
                        } else {
                            emptyList()
                        }
                        val payload = buildJsonObject {
                            put("environment", "fixture")
                            put("recoveryGeneration", "recovery")
                            put("issuer", "https://issuer.invalid")
                            put("subject", "owner")
                            put("capabilities", JsonArray(capabilities))
                        }
                        jsonResponse(request, payload)
                    }
                    "/v3/backup-components:blocks-batch" -> {
                        batchCalls.incrementAndGet()
                        val body = Json.parseToJsonElement(
                            request.body!!.let { Buffer().also(it::writeTo).readUtf8() },
                        ).jsonObject
                        synchronized(batchRequests) { batchRequests += body }
                        val revision = body.string("revision")
                        val requested = body.getValue("blocks").jsonArray.map { it.jsonObject }
                        val slice = requested.take(maxBlocksPerResponse)
                        val truncated = slice.size < requested.size
                        val responseBlocks = slice.map { item ->
                            val kind = item.string("kind")
                            val key = item.string("key")
                            val index = item.long("index").toInt()
                            val bytes = blocks.getValue(BlockKey(revision, kind, key, index))
                            buildJsonObject {
                                put("kind", kind)
                                put("key", key)
                                put("index", index)
                                put("sha256", sha256(bytes))
                                put("bytesBase64", Base64.getEncoder().encodeToString(bytes))
                            }
                        }
                        val base = buildJsonObject {
                            put("environment", "fixture")
                            put("recoveryGeneration", "recovery")
                            put("requestId", body.string("requestId"))
                            put("revision", revision)
                            put("blocks", JsonArray(responseBlocks))
                            put("truncated", truncated)
                        }
                        jsonResponse(request, tamperBatchResponse?.invoke(body, base) ?: base)
                    }
                    "/v3/backup-components:block" -> {
                        singleBlockCalls.incrementAndGet()
                        val body = Json.parseToJsonElement(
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
                    }
                    else -> error("Unexpected path $path")
                }
            } finally {
                active.decrementAndGet()
            }
        }.build()

        private fun jsonResponse(request: Request, body: JsonObject): Response = Response.Builder()
            .request(request)
            .protocol(Protocol.HTTP_1_1)
            .code(200)
            .message("OK")
            .body(body.toString().toResponseBody("application/json".toMediaType()))
            .build()

        private fun transport(current: () -> Boolean = { true }): LatteSyncTransport {
            val tokens = object : LatteAccessTokens {
                override suspend fun accessToken(refresh: Boolean) = "fixture-token"
                override fun invalidate() = Unit
                override fun reportFailure(code: String) = Unit
            }
            return LatteSyncTransport("https://fixture.invalid", tokens, current, httpClient())
        }

        suspend fun openAdmission(): LatteServerAdmission =
            LatteServerAdmission.open(transport(), "https://issuer.invalid") { true }

        fun client(supportsBatch: Boolean, current: () -> Boolean = { true }): LatteBackupComponents {
            val t = transport(current)
            val admission = LatteServerAdmission(
                t,
                "fixture",
                "recovery",
                "https://issuer.invalid",
                "owner",
                current,
                supportsComponentBatchReads = supportsBatch,
            )
            return LatteBackupComponents(t, admission, "installation", current = current)
        }
    }
}
