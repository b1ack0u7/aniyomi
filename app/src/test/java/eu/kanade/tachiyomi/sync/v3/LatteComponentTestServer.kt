package eu.kanade.tachiyomi.sync.v3

import eu.kanade.tachiyomi.data.backup.cloud.CloudBackupComponent
import eu.kanade.tachiyomi.data.backup.cloud.CloudBackupComponentRef
import eu.kanade.tachiyomi.data.backup.cloud.CloudBackupKind
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger

internal class LatteComponentTestServer {
    data class Version(val revision: String, val hashes: List<String>)
    val remote = linkedMapOf<CloudBackupComponentRef, Version>()
    val blobs = mutableSetOf<String>()
    val counts = ConcurrentHashMap<String, AtomicInteger>()
    val requests = mutableListOf<Pair<String, JsonObject>>()
    val receipts = mutableMapOf<String, JsonObject>()
    var nextRevision = 1L
    var epoch = "epoch"
    var permission = "permission"
    var failAfterCommit = false
    var failBeforeCommit = 0
    var wrongAck = false
    var wrongPublicationAck = false
    var afterUpload: (() -> Unit)? = null
    var afterCommit: (() -> Unit)? = null
    val invalidCuts = mutableSetOf<String>()
    var failUpload = false
    var beforePublish: (() -> Unit)? = null
    var latencyMillis = 0L
    val active = AtomicInteger()
    val maximumActive = AtomicInteger()
    lateinit var transportForTest: LatteSyncTransport
    private val cuts = mutableMapOf<String, List<Map.Entry<CloudBackupComponentRef, Version>>>()

    fun client(
        batch: Boolean = true,
        pages: Boolean = true,
        metrics: LatteBackupMetrics? = null,
        current: () -> Boolean = { true },
    ): LatteBackupComponents {
        val http = OkHttpClient.Builder().addInterceptor { chain ->
            val running = active.incrementAndGet()
            maximumActive.updateAndGet { maxOf(it, running) }
            try {
                if (latencyMillis > 0) Thread.sleep(latencyMillis)
                val request = chain.request()
                val body = Json.parseToJsonElement(
                    request.body!!.let {
                        Buffer().also(it::writeTo).readUtf8()
                    },
                ).jsonObject
                val (code, result) = synchronized(this) { handle(request.url.encodedPath, body) }
                response(request, code, result)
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
        transportForTest = transport
        val admission = LatteServerAdmission(
            transport,
            "fixture",
            "recovery",
            "https://issuer.invalid",
            "owner",
            current,
            supportsComponentBatchUploads = batch,
            supportsComponentReadPages = pages,
        )
        return LatteBackupComponents(transport, admission, "installation", metrics, current)
    }

    fun count(path: String) = counts[path]?.get() ?: 0

    private fun handle(path: String, body: JsonObject): Pair<Int, JsonObject> {
        counts.getOrPut(path) { AtomicInteger() }.incrementAndGet()
        requests += path to body
        if (body.encodedSize() > 524_288) return failure("request-too-large")
        return when (path.substringAfterLast(':')) {
            "read" -> read(body)
            "upload", "upload-batch" -> upload(path, body)
            "publish" -> publish(body)
            else -> error("Unexpected component request")
        }
    }

    private fun read(body: JsonObject): Pair<Int, JsonObject> {
        val kinds = body.getValue("kinds").jsonArray.map { CloudBackupKind.valueOf(it.jsonPrimitive.content) }.toSet()
        val revision = body["revision"]?.jsonPrimitive?.content ?: "cut-${cuts.size}".also { cut ->
            cuts[cut] = remote.filterKeys { it.kind in kinds }.toMap().entries.toList()
        }
        val all = cuts.getValue(revision)
        val start = body["afterKey"]?.jsonPrimitive?.content?.toInt() ?: 0
        val limit = body.long("limit").toInt()
        val page = all.drop(start).take(limit)
        return 200 to envelope {
            put("revision", revision)
            put("daily", false)
            put(
                "controls",
                buildJsonObject {
                    for (kind in LatteComponentState.OPT_INS) {
                        put(
                            kind.name,
                            buildJsonObject {
                                put("enabled", true)
                                put("generation", permission)
                            },
                        )
                    }
                },
            )
            put(
                "stackCuts",
                JsonArray(
                    listOf("MANGA", "ANIME").map { stack ->
                        buildJsonObject {
                            put("stack", stack)
                            put("scopeId", stack)
                            put("epoch", epoch)
                            put("dataEpoch", "data")
                            put("privacyGeneration", 0)
                            put("collectionId", "collection")
                            put("cutRevision", 0)
                        }
                    },
                ),
            )
            put(
                "components",
                JsonArray(
                    page.map { (ref, version) ->
                        buildJsonObject {
                            put("kind", ref.kind.name)
                            put("key", ref.key)
                            put("revision", version.revision)
                            put("hashes", JsonArray(version.hashes.map(::JsonPrimitive)))
                            put(
                                "permissionGeneration",
                                if (ref.kind in
                                    LatteComponentState.OPT_INS
                                ) {
                                    JsonPrimitive(permission)
                                } else {
                                    JsonNull
                                },
                            )
                        }
                    },
                ),
            )
            put(
                "nextKey",
                if (start + page.size <
                    all.size
                ) {
                    JsonPrimitive((start + page.size).toString())
                } else {
                    JsonNull
                },
            )
        }
    }

    private fun upload(path: String, body: JsonObject): Pair<Int, JsonObject> {
        if (failUpload) return failure("temporarily-unavailable", 503)
        val uploads = if (path.endsWith("upload-batch")) {
            body.getValue("uploads").jsonArray.map {
                it.jsonObject
            }
        } else {
            listOf(body)
        }
        val decoded = uploads.map { java.util.Base64.getDecoder().decode(it.string("bytesBase64")) }
        require(uploads.size in 1..128)
        require(decoded.all { it.size in 1..65_536 })
        if (path.endsWith("upload-batch")) require(decoded.sumOf { it.size } <= 393_216)
        uploads.zip(decoded).forEach { (upload, bytes) ->
            require(sha256(bytes) == upload.string("sha256"))
            blobs += blobKey(upload, upload.string("sha256"))
        }
        afterUpload?.invoke()
        return 200 to envelope {
            put("requestId", if (wrongAck) "wrong-request" else body.string("requestId"))
            if (path.endsWith("upload-batch")) {
                put(
                    "confirmations",
                    JsonArray(
                        uploads.map { upload ->
                            JsonObject(upload.filterKeys { it in setOf("kind", "permissionGeneration", "sha256") })
                        },
                    ),
                )
            } else {
                put("revision", body.string("sha256"))
            }
        }
    }

    private fun publish(body: JsonObject): Pair<Int, JsonObject> {
        if (failBeforeCommit > 0) {
            failBeforeCommit--
            throw IOException("Fixture interrupted before commit")
        }
        beforePublish?.also { beforePublish = null }?.invoke()
        val id = body.string("requestId")
        if (body.string("readRevision") in invalidCuts) return failure("privacy-changed")
        receipts[id]?.let { return 200 to it }
        val changes = body.getValue("changes").jsonArray.map { it.jsonObject }
        require(changes.size in 1..128)
        if (changes.any { change ->
                val ref = reference(change)
                remote[ref]?.revision != change["baseRevision"]?.jsonPrimitive?.content
            }
        ) {
            return failure("component-conflict")
        }
        if (changes.any { change ->
                change.getValue("blocks").jsonArray.any { blobKey(change, it.jsonObject.string("sha256")) !in blobs }
            }
        ) {
            return failure("artifact-unavailable")
        }
        val revision = (nextRevision++).toString()
        changes.forEach { change ->
            remote[reference(change)] =
                Version(revision, change.getValue("blocks").jsonArray.map { it.jsonObject.string("sha256") })
        }
        val result = envelope {
            put("requestId", if (wrongPublicationAck) "wrong-request" else id)
            put("revision", revision)
        }
        receipts[id] = result
        afterCommit?.invoke()
        if (failAfterCommit) {
            failAfterCommit = false
            throw IOException("A fixture committed and lost its response")
        }
        return 200 to result
    }

    private fun reference(value: JsonObject) =
        CloudBackupComponentRef(CloudBackupKind.valueOf(value.string("kind")), value.string("key"))

    private fun blobKey(value: JsonObject, hash: String) =
        "${value.string("kind")}:${value["permissionGeneration"]?.jsonPrimitive?.content}:$hash"

    private fun envelope(block: kotlinx.serialization.json.JsonObjectBuilder.() -> Unit) = buildJsonObject {
        put("environment", "fixture")
        put("recoveryGeneration", "recovery")
        block()
    }

    private fun failure(code: String, status: Int = 409) = status to buildJsonObject { put("code", code) }
    private fun response(request: Request, code: Int, body: JsonObject) = Response.Builder()
        .request(request).protocol(Protocol.HTTP_1_1).code(code).message("Fixture")
        .body(body.toString().toResponseBody("application/json".toMediaType())).build()
}

internal fun component(index: Int, kind: CloudBackupKind = CloudBackupKind.APP_SETTING, bytes: ByteArray? = null) =
    CloudBackupComponent(kind, "key-$index", bytes ?: "value-$index".encodeToByteArray())

internal class MemoryPublicationStore : LatteComponentPublicationStore {
    var pending: LattePendingComponentPublication? = null
    var writes = 0
    override fun read() = pending
    override fun write(publication: LattePendingComponentPublication) {
        writes++
        pending = publication
    }
    override fun clear() {
        pending = null
    }
}
