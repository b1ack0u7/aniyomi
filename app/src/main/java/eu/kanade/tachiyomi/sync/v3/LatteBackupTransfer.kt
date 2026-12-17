package eu.kanade.tachiyomi.sync.v3

import android.util.AtomicFile
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import java.io.File
import java.io.FileNotFoundException
import java.security.MessageDigest
import java.util.UUID

/** Transfers opaque existing .tachibk files; it grants no Sync confirmation to imported JSON. */
internal class LatteBackupTransfer(
    private val transport: LatteSyncTransport,
    private val admission: LatteServerAdmission,
    private val installationId: String,
    private val current: () -> Boolean,
) {
    suspend fun upload(
        file: File,
        cuts: JsonArray,
        permissions: JsonObject,
        pending: AtomicFile,
    ): JsonObject = withContext(Dispatchers.IO) {
        check(current())
        val chunks = file.inputStream().use { input ->
            buildList {
                val block = ByteArray(BLOCK_SIZE)
                var index = 0
                while (true) {
                    val count = input.readBlock(block)
                    if (count == 0) break
                    val hash = sha256(block.copyOf(count))
                    add(
                        buildJsonObject {
                            put("index", index++)
                            put("sha256", hash)
                            put("size", count)
                        },
                    )
                }
            }
        }
        val digest = fileHash(file)
        val existing = try {
            Json.parseToJsonElement(pending.readFully().decodeToString()).jsonObject
        } catch (_: FileNotFoundException) {
            null
        }
        val body = existing ?: buildJsonObject {
            put("requestId", UUID.randomUUID().toString())
            put("fence", admission.fence())
            put("installationId", installationId)
            put("sha256", digest)
            put("size", file.length())
            put("chunks", JsonArray(chunks))
            put("cuts", cuts)
            put("format", "tachibk")
            put("permissions", permissions)
        }.also { intent ->
            val output = pending.startWrite()
            try {
                output.write(intent.toString().encodeToByteArray())
                pending.finishWrite(output)
            } catch (error: Throwable) {
                pending.failWrite(output)
                throw error
            }
        }
        require(
            body.string("sha256") == digest &&
                body.long("size") == file.length(),
        ) { "Backup upload source changed" }
        require(body.getValue("chunks") == JsonArray(chunks) && body.getValue("cuts") == cuts)
        require(body.getValue("permissions") == permissions)
        check(current())
        val upload = transport.execute("/v3/backups", body)
        check(current())
        admission.validate(upload)
        val id = identifier(upload.string("backupId"))
        val missing = upload.getValue("missingChunks").jsonArray.map { it.toString().toInt() }.toSet()
        require(missing.all { it in chunks.indices })
        file.inputStream().use { input ->
            chunks.forEachIndexed { index, metadata ->
                check(current())
                val block = ByteArray(metadata.long("size").toInt())
                require(input.readBlock(block) == block.size)
                require(sha256(block) == metadata.string("sha256"))
                if (index in missing) {
                    val requestId = sha256("$id:$index:${metadata.string("sha256")}".encodeToByteArray())
                    val response = transport.bytes(
                        "/v3/backups/$id/chunks/$index",
                        headers() + mapOf(
                            "X-Latte-InstallationId" to installationId,
                            "X-Latte-RequestId" to requestId,
                            "X-Latte-Chunk-SHA256" to metadata.string("sha256"),
                        ),
                        65_536,
                        block,
                    )
                    admission.validate(Json.parseToJsonElement(response.decodeToString()).jsonObject)
                }
            }
        }
        check(current())
        val committed = transport.execute(
            "/v3/backups/$id:commit",
            buildJsonObject {
                put("requestId", sha256("commit:$id".encodeToByteArray()))
                put("fence", admission.fence())
                put("installationId", installationId)
                put("manifestHash", upload.string("manifestHash"))
            },
        )
        admission.validate(committed)
        require(committed.string("backupId") == id && committed.string("sha256") == digest)
        require(committed.long("size") == file.length() && committed.getValue("chunks") == JsonArray(chunks))
        check(current())
        pending.delete()
        committed
    }

    suspend fun list(): List<JsonObject> {
        var cursor: String? = null
        val cursors = mutableSetOf<String>()
        val ids = mutableSetOf<String>()
        val summaries = mutableListOf<JsonObject>()
        do {
            check(current())
            val query = buildMap {
                put("limit", "64")
                cursor?.let { put("cursor", it) }
            }
            val response = transport.execute("/v3/backups", headers = headers(), query = query)
            check(current())
            admission.validate(response)
            val page = response.getValue("backups").jsonArray
            require(page.size <= 64) { "Backup inventory page exceeds its requested limit" }
            page.forEach { value ->
                val summary = value.jsonObject
                admission.validate(summary)
                require(ids.add(summary.string("backupId"))) { "Backup inventory repeated an entry" }
                summaries += summary
            }
            cursor = response["nextCursor"]?.takeUnless { it == JsonNull }?.jsonPrimitive?.let {
                require(it.isString && it.content.isNotEmpty()) { "Invalid backup inventory cursor" }
                it.content
            }
            cursor?.let { require(cursors.add(it)) { "Backup inventory cursor repeated" } }
        } while (cursor != null)
        check(current())
        return summaries
    }

    suspend fun open(id: String): JsonObject {
        check(current())
        val response = transport.execute("/v3/backups/${identifier(id)}", headers = headers())
        admission.validate(response)
        require(response.string("backupId") == id)
        check(current())
        return response
    }

    suspend fun download(id: String, destination: File): JsonObject = withContext(Dispatchers.IO) {
        val manifest = open(id)
        val chunks = manifest.getValue("chunks").jsonArray.map { it.jsonObject }
        require(manifest.long("size") in 1..285_212_672)
        var size = 0L
        try {
            destination.outputStream().use { output ->
                chunks.forEachIndexed { index, chunk ->
                    check(current())
                    require(chunk.long("index") == index.toLong() && chunk.long("size") in 1..BLOCK_SIZE)
                    val bytes = transport.bytes(
                        "/v3/backups/${identifier(id)}/chunks/$index",
                        headers(),
                        BLOCK_SIZE.toLong(),
                    )
                    require(bytes.size.toLong() == chunk.long("size") && sha256(bytes) == chunk.string("sha256"))
                    size += bytes.size
                    require(size <= manifest.long("size"))
                    output.write(bytes)
                }
            }
            require(size == manifest.long("size") && fileHash(destination) == manifest.string("sha256"))
            val fresh = open(id)
            require(fresh == manifest) { "Backup changed while downloading" }
            check(current())
            manifest
        } catch (error: Throwable) {
            destination.delete()
            throw error
        }
    }

    suspend fun delete(id: String) {
        check(current())
        val result = transport.execute(
            "/v3/backups/${identifier(id)}:delete",
            buildJsonObject {
                put("requestId", sha256("delete:$id".encodeToByteArray()))
                put("fence", admission.fence())
                put("installationId", installationId)
            },
        )
        admission.validate(result)
    }

    private fun headers() = mapOf(
        "X-Latte-Environment" to admission.environment,
        "X-Latte-Recovery-Generation" to admission.recoveryGeneration,
        "X-Latte-InstallationId" to installationId,
    )

    private fun identifier(value: String): String = value.also {
        require(it.matches(IDENTIFIER_REGEX))
    }

    companion object {
        private const val BLOCK_SIZE = 65_536
        private val IDENTIFIER_REGEX = Regex("[A-Za-z0-9][A-Za-z0-9._:-]{0,127}")

        private fun fileHash(file: File): String = file.inputStream().use { input ->
            val digest = MessageDigest.getInstance("SHA-256")
            val block = ByteArray(BLOCK_SIZE)
            while (true) {
                val count = input.read(block)
                if (count == -1) break
                digest.update(block, 0, count)
            }
            digest.digest().joinToString("") { "%02x".format(it) }
        }
    }
}

private fun java.io.InputStream.readBlock(target: ByteArray): Int {
    var count = 0
    while (count < target.size) {
        val read = read(target, count, target.size - count)
        if (read == -1) break
        require(read > 0)
        count += read
    }
    return count
}
