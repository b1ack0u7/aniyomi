package eu.kanade.tachiyomi.sync.v3

import android.content.Context
import aniyomi.domain.sync.causal.PrivacyControlRequest
import aniyomi.domain.sync.causal.Stack
import aniyomi.domain.sync.causal.StoredOperation
import aniyomi.domain.sync.causal.SyncDeliveryCut
import aniyomi.domain.sync.causal.SyncDeliveryPrivacy
import aniyomi.domain.sync.v3.ServerScope
import eu.kanade.domain.sync.LibrarySyncPending
import eu.kanade.domain.sync.LibrarySyncPhase
import eu.kanade.domain.sync.LibrarySyncProgressUnit
import eu.kanade.domain.sync.LibrarySyncProgressUpdate
import eu.kanade.domain.sync.LibrarySyncV3Platform
import eu.kanade.tachiyomi.data.backup.limitBackupBytes
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import okio.buffer
import okio.gzip
import okio.source
import java.io.File
import java.util.Base64

internal class LatteSnapshotTransfer(
    private val context: Context,
    private val transport: LatteSyncTransport,
    private val admission: LatteServerAdmission,
    private val installationId: String,
    private val stack: Stack,
    private val fence: ServerScope,
    private val openedHead: Long,
    private val isCurrent: () -> Boolean,
    private val progress: (LibrarySyncProgressUpdate) -> Unit = {},
) {
    suspend fun download(): SyncDeliveryCut = withContext(Dispatchers.IO) {
        transferMutex.withLock { downloadLocked() }
    }

    private suspend fun downloadLocked(): SyncDeliveryCut {
        check(isCurrent())
        report(LibrarySyncProgressUpdate(LibrarySyncPhase.PREPARING))
        val requestId = admission.snapshotRequestId(fence, openedHead)
        val job = transport.execute(
            "/v3/stacks/${stack.name}/snapshots",
            request(requestId) {
                put("cutRevision", openedHead)
            },
        )
        admission.validate(job)
        var complete = job
        var attempts = 0
        while (complete.string("status") in setOf("pending", "running") && attempts++ < 60) {
            check(isCurrent())
            kotlinx.coroutines.delay(1_000)
            complete = transport.execute("/v3/jobs/${identifier(job.string("jobId"))}")
            admission.validate(complete)
        }
        if (complete.string("status") == "failed") {
            admission.snapshotFailed(fence, openedHead, requestId)
            val code = complete["error"]?.takeUnless { it == kotlinx.serialization.json.JsonNull }
                ?.jsonObject?.string("code") ?: "snapshot-failed"
            throw LatteSyncFailure(code)
        }
        if (complete.string("status") != "succeeded") throw LibrarySyncPending()
        check(isCurrent())
        val snapshotId = identifier(complete.string("resultId"))
        val path = "/v3/stacks/${stack.name}/snapshots/$snapshotId"
        val manifest = transport.execute(
            path,
            headers = (fence.headers() + ("X-Latte-InstallationId" to installationId)),
        )
        admission.scope(manifest, fence)
        require(manifest.string("artifactId") == snapshotId && manifest.long("cutRevision") == openedHead)
        val decodedSize = manifest.long("decodedSize")
        require(decodedSize in 0..268_435_456)
        val chunks = manifest.getValue("chunks").jsonArray.map { it.jsonObject }
        val expectedBytes = chunks.sumOf { chunk ->
            chunk.long("size").also { require(it in 1..65_536) }
        }
        require(expectedBytes <= 285_212_672)
        report(bytesProgress(LibrarySyncPhase.DOWNLOADING, 0, expectedBytes))
        LibrarySyncV3Platform.awaitStartupCacheCleanup()
        val directory = File(File(context.cacheDir, "latte-sync-v3-snapshots"), "${fence.namespace}-$snapshotId")
        check(directory.isDirectory || directory.mkdirs())
        try {
            val combined = File(directory, "snapshot.gz")
            var compressedSize = 0L
            combined.outputStream().use { output ->
                chunks.forEachIndexed { index, chunk ->
                    check(isCurrent())
                    require(chunk.long("index") == index.toLong() && chunk.long("size") in 1..65_536)
                    val file = File(directory, "$index.block")
                    val expected = chunk.string("sha256")
                    val bytes = file.takeIf { it.isFile && it.length() == chunk.long("size") }?.readBytes()
                        ?.takeIf { sha256(it) == expected }
                        ?: transport.bytes(
                            "$path/chunks/$index",
                            (fence.headers() + ("X-Latte-InstallationId" to installationId)),
                            65_536,
                        ).also { downloaded ->
                            require(sha256(downloaded) == expected && downloaded.size.toLong() == chunk.long("size"))
                            file.writeBytes(downloaded)
                        }
                    compressedSize += bytes.size
                    require(compressedSize <= 285_212_672)
                    output.write(bytes)
                    report(bytesProgress(LibrarySyncPhase.DOWNLOADING, compressedSize, expectedBytes, advanced = true))
                }
            }
            report(LibrarySyncProgressUpdate(LibrarySyncPhase.VERIFYING))
            val actualHash = combined.inputStream().use { input ->
                val digest = java.security.MessageDigest.getInstance("SHA-256")
                val bytes = ByteArray(65_536)
                while (true) {
                    val count = input.read(bytes)
                    if (count == -1) break
                    digest.update(bytes, 0, count)
                }
                digest.digest().joinToString("") { "%02x".format(it) }
            }
            require(actualHash == manifest.string("sha256"))
            val operations = mutableListOf<StoredOperation>()
            val controls = mutableListOf<SyncDeliveryPrivacy>()
            val eventIds = linkedSetOf<String>()
            var decoded = 0L
            var lastReported = 0L
            combined.source().gzip().limitBackupBytes(decodedSize).buffer().use { source ->
                while (!source.exhausted()) {
                    check(isCurrent())
                    val line = source.readUtf8LineStrict(262_144)
                    decoded += line.encodeToByteArray().size + 1
                    val value = kotlinx.serialization.json.Json.parseToJsonElement(line).jsonObject
                    value["operation"]?.takeUnless { it == kotlinx.serialization.json.JsonNull }?.let { encoded ->
                        val metadata = encoded.jsonObject
                        val bytes = Base64.getDecoder().decode(metadata.string("wireBase64"))
                        require(bytes.size <= 65_536)
                        val stored = StoredOperation.decode(bytes)
                        val confirmation = admission.confirmation(
                            value.getValue("confirmation").jsonObject,
                            fence,
                            stored,
                        )
                        require(confirmation.revision == eventIds.size + 1L)
                        require(eventIds.add(stored.operation.operationId))
                        operations += stored
                    }
                    value["privacy"]?.takeUnless { it == kotlinx.serialization.json.JsonNull }?.let { privacy ->
                        val request = PrivacyControlRequest.decode(
                            Base64.getDecoder().decode(
                                privacy.jsonObject.string("controlWireBase64"),
                            ),
                        )
                        val proof = admission.privacy(
                            privacy.jsonObject.getValue("confirmation").jsonObject,
                            fence,
                            request,
                        )
                        controls += SyncDeliveryPrivacy.fromServer(request, proof)
                    }
                    if (decoded - lastReported >= 65_536) {
                        report(bytesProgress(LibrarySyncPhase.VERIFYING, decoded, decodedSize, advanced = true))
                        lastReported = decoded
                    }
                }
            }
            require(decoded == decodedSize && eventIds.size.toLong() == openedHead)
            val known = operations.mapTo(mutableSetOf()) { it.operation.operationId }
            controls.forEach { control ->
                listOf(control.request.marker, control.request.barrier).forEach { technical ->
                    if (known.add(technical.operation.operationId)) operations += technical
                }
            }
            check(isCurrent())
            val witness = admission.snapshot(
                fence,
                snapshotId,
                manifest.string("manifestHash"),
                openedHead,
                eventIds,
                controls.mapTo(mutableSetOf()) { it.request.digest },
                operations,
            )
            report(bytesProgress(LibrarySyncPhase.VERIFYING, decoded, decodedSize, complete = true, advanced = true))
            return SyncDeliveryCut(
                snapshotId,
                manifest.string("manifestHash"),
                openedHead,
                openedHead,
                operations,
                controls,
                emptyList(),
                serverSnapshot = witness,
            )
        } finally {
            directory.deleteRecursively()
        }
    }

    private fun report(update: LibrarySyncProgressUpdate) {
        if (isCurrent()) progress(update)
    }

    private fun bytesProgress(
        phase: LibrarySyncPhase,
        verified: Long,
        total: Long,
        complete: Boolean = false,
        advanced: Boolean = false,
    ) = LibrarySyncProgressUpdate(
        phase,
        processed = verified,
        total = total.takeIf { it > 0 && (verified < it || complete) },
        unit = LibrarySyncProgressUnit.BYTES,
        advanced = advanced,
    )

    private fun request(id: String, block: kotlinx.serialization.json.JsonObjectBuilder.() -> Unit) =
        buildJsonObject {
            put("requestId", id)
            put("fence", fence.json())
            put("installationId", installationId)
            block()
        }

    private fun identifier(value: String): String = value.also {
        require(it.matches(IDENTIFIER_REGEX))
    }

    companion object {
        private val transferMutex = Mutex()
        private val IDENTIFIER_REGEX = Regex("[A-Za-z0-9][A-Za-z0-9._:-]{0,127}")
    }
}
