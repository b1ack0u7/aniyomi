package eu.kanade.tachiyomi.sync.v3

import aniyomi.domain.sync.causal.Stack
import aniyomi.domain.sync.v3.ServerScope
import eu.kanade.tachiyomi.data.backup.cloud.CloudBackupComponent
import eu.kanade.tachiyomi.data.backup.cloud.CloudBackupComponentRef
import eu.kanade.tachiyomi.data.backup.cloud.CloudBackupKind
import eu.kanade.tachiyomi.data.backup.cloud.ref
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.launch
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import okio.Buffer
import java.io.IOException
import java.util.Base64
import java.util.concurrent.atomic.AtomicLong

internal data class LatteComponentDescriptor(
    val ref: CloudBackupComponentRef,
    val revision: String,
    val hashes: List<String>,
    val permissionGeneration: String?,
)

internal class LatteComponentState(
    val value: JsonObject,
    val descriptors: Map<
        CloudBackupComponentRef,
        LatteComponentDescriptor,
        >,
) {
    val revision: String get() = value.string("revision")
    val daily: Boolean get() = value.getValue("daily").jsonPrimitive.content.toBooleanStrict()
    val cuts: JsonArray get() = value.getValue("stackCuts").jsonArray
    fun enabled(kind: CloudBackupKind): Boolean = kind !in OPT_INS ||
        value.getValue("controls").jsonObject.getValue(kind.name).jsonObject.getValue("enabled")
            .jsonPrimitive.content.toBooleanStrict()
    fun permission(kind: CloudBackupKind): String? = when (kind) {
        CloudBackupKind.MANGA_ACTIVITY -> historyGeneration(Stack.MANGA)
        CloudBackupKind.ANIME_ACTIVITY -> historyGeneration(Stack.ANIME)
        in OPT_INS -> value.getValue("controls").jsonObject.getValue(kind.name).jsonObject.string("generation")
        else -> null
    }

    private fun historyGeneration(stack: Stack): String = scope(stack).let {
        "${it.scopeId}:${it.epoch}:${it.privacyGeneration}"
    }

    fun scope(stack: Stack): ServerScope {
        val cut = cuts.map { it.jsonObject }.single { it.string("stack") == stack.name }
        return ServerScope(
            value.string("environment"),
            value.string("recoveryGeneration"),
            cut.string("scopeId"),
            cut.string("epoch"),
            stack,
            cut.long("privacyGeneration"),
            cut.string("collectionId"),
            cut.string("dataEpoch"),
        )
    }
    fun head(stack: Stack): Long =
        cuts.map { it.jsonObject }.single { it.string("stack") == stack.name }.long("cutRevision")
    fun heads(): Map<Stack, Pair<String, Long>> = Stack.entries.associateWith { scope(it).dataEpoch to head(it) }
    companion object {
        val OPT_INS = setOf(CloudBackupKind.PRIVATE_SETTINGS, CloudBackupKind.EXTENSION_APKS)
    }
}

internal class LatteBackupComponents(
    private val transport: LatteSyncTransport,
    private val admission: LatteServerAdmission,
    private val installationId: String,
    private val metrics: LatteBackupMetrics? = null,
    private val current: () -> Boolean,
) {
    suspend fun state(kinds: Set<CloudBackupKind>): LatteComponentState {
        var first: JsonObject? = null
        var after: String? = null
        val descriptors = linkedMapOf<CloudBackupComponentRef, LatteComponentDescriptor>()
        val cursors = mutableSetOf<String>()
        val limit = if (admission.supportsComponentReadPages) 512 else 64
        do {
            check(current())
            metrics?.add("componentReadRequests")
            val response = transport.execute(
                "/v3/backup-components:read",
                request {
                    put("kinds", JsonArray(kinds.sortedBy { it.name }.map { JsonPrimitive(it.name) }))
                    first?.let { put("revision", it.string("revision")) }
                    after?.let { put("afterKey", it) }
                    put("limit", limit)
                    put("requestId", java.util.UUID.randomUUID().toString())
                },
            )
            admission.validate(response)
            if (first == null) first = response else require(response.string("revision") == first.string("revision"))
            val page = response.getValue("components").jsonArray
            require(page.size <= limit) { "Component inventory page exceeds requested limit" }
            page.forEach { raw ->
                val item = raw.jsonObject
                val kind = CloudBackupKind.valueOf(item.string("kind"))
                require(kind in kinds)
                val ref = CloudBackupComponentRef(kind, item.string("key"))
                require(ref !in descriptors) { "Duplicate component descriptor" }
                descriptors[ref] = LatteComponentDescriptor(
                    ref,
                    item.string("revision"),
                    item.getValue("hashes").jsonArray.map { it.jsonPrimitive.content },
                    item["permissionGeneration"]?.takeUnless { it == JsonNull }?.jsonPrimitive?.content,
                )
            }
            val next = response["nextKey"]?.takeUnless { it == JsonNull }?.jsonPrimitive?.content
            require(next == null || cursors.add(next)) { "Component pagination repeated a cursor" }
            after = next
        } while (after != null)
        check(current())
        return LatteComponentState(checkNotNull(first), descriptors)
    }

    suspend fun read(state: LatteComponentState, descriptor: LatteComponentDescriptor): CloudBackupComponent {
        validateRead(state, descriptor)
        val hashes = descriptor.hashes
        if (hashes.isEmpty()) {
            check(current())
            return CloudBackupComponent(descriptor.ref.kind, descriptor.ref.key, ByteArray(0))
        }
        if (hashes.size == 1) {
            val bytes = readBlock(state, descriptor, 0, hashes[0])
            require(bytes.size <= MAX_COMPONENT_BYTES)
            check(current())
            return CloudBackupComponent(descriptor.ref.kind, descriptor.ref.key, bytes)
        }
        val blocks = arrayOfNulls<ByteArray>(hashes.size)
        val totalBytes = AtomicLong(0L)
        if (admission.supportsComponentBatchReads) {
            readBlocksBatched(state, listOf(descriptor), arrayOf(blocks), arrayOf(totalBytes))
        } else {
            coroutineScope {
                val queue = Channel<Int>(UPLOAD_REQUESTS)
                val workers = List(minOf(UPLOAD_REQUESTS, hashes.size)) {
                    launch {
                        for (index in queue) {
                            val bytes = readBlock(state, descriptor, index, hashes[index])
                            require(totalBytes.addAndGet(bytes.size.toLong()) <= MAX_COMPONENT_BYTES)
                            blocks[index] = bytes
                        }
                    }
                }
                try {
                    for (index in hashes.indices) queue.send(index)
                } finally {
                    queue.close()
                }
                workers.joinAll()
            }
        }
        check(current())
        val buffer = Buffer()
        blocks.forEach { buffer.write(requireNotNull(it)) }
        return CloudBackupComponent(descriptor.ref.kind, descriptor.ref.key, buffer.readByteArray())
    }

    suspend fun readAll(
        state: LatteComponentState,
        descriptors: List<LatteComponentDescriptor>,
    ): List<CloudBackupComponent> {
        if (descriptors.isEmpty()) return emptyList()
        if (descriptors.size == 1) return listOf(read(state, descriptors.single()))
        check(current())
        descriptors.forEach { validateRead(state, it) }
        val blocksByDescriptor = Array(descriptors.size) { index ->
            arrayOfNulls<ByteArray>(descriptors[index].hashes.size)
        }
        val totalBytesByDescriptor = Array(descriptors.size) { AtomicLong(0L) }
        val totalTasks = descriptors.sumOf { it.hashes.size }
        if (totalTasks == 1) {
            val descriptorIndex = descriptors.indexOfFirst { it.hashes.isNotEmpty() }
            val descriptor = descriptors[descriptorIndex]
            val bytes = readBlock(state, descriptor, 0, descriptor.hashes[0])
            require(totalBytesByDescriptor[descriptorIndex].addAndGet(bytes.size.toLong()) <= MAX_COMPONENT_BYTES)
            blocksByDescriptor[descriptorIndex][0] = bytes
        } else if (totalTasks > 1 && admission.supportsComponentBatchReads) {
            readBlocksBatched(state, descriptors, blocksByDescriptor, totalBytesByDescriptor)
        } else if (totalTasks > 1) {
            coroutineScope {
                val queue = Channel<BlockReadTask>(UPLOAD_REQUESTS)
                val workers = List(minOf(UPLOAD_REQUESTS, totalTasks)) {
                    launch {
                        for (task in queue) {
                            val descriptor = descriptors[task.descriptorIndex]
                            val bytes = readBlock(
                                state,
                                descriptor,
                                task.blockIndex,
                                descriptor.hashes[task.blockIndex],
                            )
                            require(
                                totalBytesByDescriptor[task.descriptorIndex].addAndGet(bytes.size.toLong()) <=
                                    MAX_COMPONENT_BYTES,
                            )
                            blocksByDescriptor[task.descriptorIndex][task.blockIndex] = bytes
                        }
                    }
                }
                try {
                    for (descriptorIndex in descriptors.indices) {
                        val hashes = descriptors[descriptorIndex].hashes
                        for (blockIndex in hashes.indices) {
                            queue.send(BlockReadTask(descriptorIndex, blockIndex))
                        }
                    }
                } finally {
                    queue.close()
                }
                workers.joinAll()
            }
        }
        check(current())
        return descriptors.mapIndexed { index, descriptor ->
            val blocks = blocksByDescriptor[index]
            val payload = when (blocks.size) {
                0 -> ByteArray(0)
                1 -> requireNotNull(blocks[0])
                else -> Buffer().apply {
                    blocks.forEach { write(requireNotNull(it)) }
                }.readByteArray()
            }
            CloudBackupComponent(descriptor.ref.kind, descriptor.ref.key, payload)
        }
    }

    private suspend fun readBlocksBatched(
        state: LatteComponentState,
        descriptors: List<LatteComponentDescriptor>,
        blocksByDescriptor: Array<Array<ByteArray?>>,
        totalBytesByDescriptor: Array<AtomicLong>,
    ) {
        val uniqueByCoordinate = linkedMapOf<BlockCoordinate, UniqueBlockBatchTask>()
        for (descriptorIndex in descriptors.indices) {
            val descriptor = descriptors[descriptorIndex]
            for (blockIndex in descriptor.hashes.indices) {
                val coordinate = BlockCoordinate(descriptor.ref.kind, descriptor.ref.key, blockIndex)
                val expectedHash = descriptor.hashes[blockIndex]
                val existing = uniqueByCoordinate[coordinate]
                if (existing != null) {
                    require(existing.expectedHash == expectedHash) { "Conflicting block hash for duplicate coordinate" }
                    existing.targets += BlockReadTask(descriptorIndex, blockIndex)
                } else {
                    uniqueByCoordinate[coordinate] = UniqueBlockBatchTask(
                        coordinate = coordinate,
                        expectedHash = expectedHash,
                        targets = mutableListOf(BlockReadTask(descriptorIndex, blockIndex)),
                    )
                }
            }
        }
        val tasks = uniqueByCoordinate.values.toList()
        if (tasks.size == 1) {
            val only = tasks[0]
            val firstTarget = only.targets[0]
            val bytes = readBlock(
                state,
                descriptors[firstTarget.descriptorIndex],
                only.coordinate.index,
                only.expectedHash,
            )
            for (target in only.targets) {
                require(
                    totalBytesByDescriptor[target.descriptorIndex].addAndGet(bytes.size.toLong()) <=
                        MAX_COMPONENT_BYTES,
                )
                blocksByDescriptor[target.descriptorIndex][target.blockIndex] = bytes
            }
            return
        }
        var cursor = 0
        while (cursor < tasks.size) {
            check(current())
            val chunk = tasks.subList(cursor, minOf(cursor + MAX_BLOCK_BATCH_ITEMS, tasks.size))
            val payload = request {
                put("revision", state.revision)
                put(
                    "blocks",
                    JsonArray(
                        chunk.map { item ->
                            buildJsonObject {
                                put("kind", item.coordinate.kind.name)
                                put("key", item.coordinate.key)
                                put("index", item.coordinate.index)
                            }
                        },
                    ),
                )
            }
            val expectedRequestId = payload.string("requestId")
            val response = transport.execute("/v3/backup-components:blocks-batch", payload)
            check(current())
            admission.validate(response)
            require(response.string("requestId") == expectedRequestId) { "Unexpected component batch requestId" }
            require(response.string("revision") == state.revision) { "Unexpected component batch revision" }
            val truncated = response.boolean("truncated")
            val returned = response.getValue("blocks").jsonArray
            require(returned.isNotEmpty() && returned.size <= chunk.size) { "Invalid component block batch size" }
            require(truncated || returned.size == chunk.size) { "Incomplete non-truncated component block batch" }
            for (index in returned.indices) {
                val item = returned[index].jsonObject
                val expected = chunk[index]
                require(item.string("kind") == expected.coordinate.kind.name) { "Unexpected component block kind" }
                require(item.string("key") == expected.coordinate.key) { "Unexpected component block key" }
                require(item.long("index") == expected.coordinate.index.toLong()) { "Unexpected component block index" }
                val bytes = Base64.getDecoder().decode(item.string("bytesBase64"))
                require(bytes.size <= BLOCK_SIZE) { "Component block exceeds maximum block size" }
                val digest = sha256(bytes)
                require(item.string("sha256") == expected.expectedHash && digest == expected.expectedHash) {
                    "Component block digest mismatch"
                }
                for (target in expected.targets) {
                    require(
                        totalBytesByDescriptor[target.descriptorIndex].addAndGet(bytes.size.toLong()) <=
                            MAX_COMPONENT_BYTES,
                    )
                    blocksByDescriptor[target.descriptorIndex][target.blockIndex] = bytes
                }
            }
            cursor += returned.size
        }
        check(current())
    }

    private fun validateRead(state: LatteComponentState, descriptor: LatteComponentDescriptor) {
        check(current())
        check(state.enabled(descriptor.ref.kind))
        require(descriptor.permissionGeneration == state.permission(descriptor.ref.kind))
    }

    private suspend fun readBlock(
        state: LatteComponentState,
        descriptor: LatteComponentDescriptor,
        index: Int,
        digest: String,
    ): ByteArray {
        check(current())
        val bytes = transport.documentBytes(
            "/v3/backup-components:block",
            request {
                put("revision", state.revision)
                put("kind", descriptor.ref.kind.name)
                put("key", descriptor.ref.key)
                put("index", index)
            },
            BLOCK_SIZE.toLong(),
        )
        require(sha256(bytes) == digest)
        check(current())
        return bytes
    }

    private data class BlockReadTask(val descriptorIndex: Int, val blockIndex: Int)
    private data class BlockCoordinate(val kind: CloudBackupKind, val key: String, val index: Int)
    private data class UniqueBlockBatchTask(
        val coordinate: BlockCoordinate,
        val expectedHash: String,
        val targets: MutableList<BlockReadTask>,
    )

    fun prepare(
        state: LatteComponentState,
        component: CloudBackupComponent?,
        ref: CloudBackupComponentRef,
    ): LattePreparedComponent {
        require(component == null || component.ref == ref)
        require(state.enabled(ref.kind))
        val started = System.nanoTime()
        val hashes = component?.payload?.let(::componentBlockHashes).orEmpty()
        metrics?.add("hashNanos", System.nanoTime() - started)
        val change = buildJsonObject {
            put("kind", ref.kind.name)
            put("key", ref.key)
            state.descriptors[ref]?.let { put("baseRevision", it.revision) }
            state.permission(ref.kind)?.let { put("permissionGeneration", it) }
            put("blocks", JsonArray(hashes.map { hash -> buildJsonObject { put("sha256", hash) } }))
        }
        return LattePreparedComponent(component, ref, hashes, state.permission(ref.kind), change)
    }

    fun batches(
        state: LatteComponentState,
        changes: Sequence<LattePreparedComponent>,
    ): Sequence<List<LattePreparedComponent>> = sequence {
        val overhead = publicationRequest(state, emptyList()).encodedSize()
        var bytes = overhead
        var batch = mutableListOf<LattePreparedComponent>()
        val references = mutableSetOf<CloudBackupComponentRef>()
        for (change in changes) {
            require(references.add(change.ref)) { "Duplicate component publication" }
            val size = change.change.encodedSize()
            require(overhead + size <= MAX_REQUEST_BYTES) { "Component descriptor exceeds publication limit" }
            val added = size + if (batch.isEmpty()) 0 else 1
            if (batch.size == MAX_CHANGES || bytes + added > MAX_REQUEST_BYTES) {
                yield(batch)
                batch = mutableListOf()
                bytes = overhead
            }
            bytes += size + if (batch.isEmpty()) 0 else 1
            batch += change
        }
        if (batch.isNotEmpty()) yield(batch)
    }

    fun publicationRequest(state: LatteComponentState, changes: List<LattePreparedComponent>): JsonObject = request {
        put("readRevision", state.revision)
        put("changes", JsonArray(changes.map { it.change }))
    }

    suspend fun publish(
        state: LatteComponentState,
        component: CloudBackupComponent?,
        ref: CloudBackupComponentRef,
        eligible: () -> Boolean = current,
    ): List<String> {
        val prepared = prepare(state, component, ref)
        upload(listOf(prepared), eligible)
        commit(publicationRequest(state, listOf(prepared)), eligible)
        return prepared.hashes
    }

    suspend fun upload(changes: List<LattePreparedComponent>, eligible: () -> Boolean) {
        val blocks = sequence {
            val seen = mutableSetOf<LatteBlockIdentity>()
            changes.forEach { change ->
                val payload = change.component?.payload ?: return@forEach
                change.hashes.forEachIndexed { index, digest ->
                    val identity = LatteBlockIdentity(change.ref.kind, change.permissionGeneration, digest)
                    if (seen.add(identity)) {
                        yield(LatteUploadBlock(identity, payload, index * BLOCK_SIZE))
                    }
                }
            }
        }
        val requests = uploadRequests(blocks).iterator()
        if (!requests.hasNext()) return
        val first = requests.next()
        if (!requests.hasNext()) {
            sendUpload(first, eligible)
            return
        }
        coroutineScope {
            val queue = Channel<JsonObject>(UPLOAD_REQUESTS)
            val workers = List(UPLOAD_REQUESTS) {
                launch { for (body in queue) sendUpload(body, eligible) }
            }
            try {
                queue.send(first)
                while (requests.hasNext()) queue.send(requests.next())
            } finally {
                queue.close()
            }
            workers.joinAll()
        }
    }

    private suspend fun sendUpload(body: JsonObject, eligible: () -> Boolean) {
        check(eligible() && current())
        metrics?.uploadStarted()
        try {
            val path = if (admission.supportsComponentBatchUploads) {
                "/v3/backup-components:upload-batch"
            } else {
                "/v3/backup-components:upload"
            }
            val response = executePublicationRequest(path, body, eligible)
            if (admission.supportsComponentBatchUploads) {
                val expected = body.getValue("uploads").jsonArray.map { it.jsonObject.blockIdentity() }
                val confirmed = response.getValue("confirmations").jsonArray.map { it.jsonObject.blockIdentity() }
                require(confirmed == expected) { "Component upload confirmation mismatch" }
            } else {
                require(response.string("revision") == body.string("sha256")) { "Component upload digest mismatch" }
            }
            check(eligible() && current())
        } finally {
            metrics?.uploadFinished()
        }
    }

    fun ownsRequest(body: JsonObject): Boolean =
        body.string("installationId") == installationId && body.getValue("fence") == admission.fence()

    suspend fun commit(body: JsonObject, eligible: () -> Boolean = current) {
        require(body.encodedSize() <= MAX_REQUEST_BYTES)
        require(ownsRequest(body))
        val changes = body.getValue("changes").jsonArray
        require(changes.size in 1..MAX_CHANGES)
        val response = executePublicationRequest("/v3/backup-components:publish", body, eligible)
        require(response.string("revision").toLongOrNull()?.let { it > 0 } == true) {
            "Invalid component publication revision"
        }
        check(eligible() && current())
    }

    private suspend fun executePublicationRequest(path: String, body: JsonObject, eligible: () -> Boolean): JsonObject {
        repeat(2) { attempt ->
            check(eligible() && current())
            try {
                val upload = path != "/v3/backup-components:publish"
                metrics?.add(if (upload) "componentUploadRequests" else "componentPublishRequests")
                metrics?.add(
                    if (upload) "componentUploadRequestBytes" else "componentPublishRequestBytes",
                    body.encodedSize().toLong(),
                )
                val response = transport.execute(path, body)
                admission.validate(response)
                require(response.string("requestId") == body.string("requestId")) { "Component request mismatch" }
                check(eligible() && current())
                return response
            } catch (failure: IOException) {
                if (attempt != 0 || failure is LatteSyncFailure || !eligible() || !current()) throw failure
                metrics?.add("componentResponseRetries")
            }
        }
        error("Unreachable component request state")
    }

    private fun uploadRequests(blocks: Sequence<LatteUploadBlock>): Sequence<JsonObject> = sequence {
        val overhead = uploadRequest(emptyList()).encodedSize()
        var bytes = overhead
        var decoded = 0
        var batch = mutableListOf<JsonObject>()
        for (block in blocks) {
            val size = minOf(BLOCK_SIZE, block.payload.size - block.offset)
            val encoded = buildJsonObject {
                put("kind", block.identity.kind.name)
                block.identity.permissionGeneration?.let { put("permissionGeneration", it) }
                put("sha256", block.identity.sha256)
                put(
                    "bytesBase64",
                    Base64.getEncoder().encodeToString(
                        block.payload.copyOfRange(
                            block.offset,
                            block.offset + size,
                        ),
                    ),
                )
            }
            metrics?.add("uniqueUploadBlocksPrepared")
            metrics?.add("uniqueUploadBytesPrepared", size.toLong())
            if (!admission.supportsComponentBatchUploads) {
                yield(request { encoded.forEach { (key, value) -> put(key, value) } })
                continue
            }
            val added = encoded.encodedSize() + if (batch.isEmpty()) 0 else 1
            if (batch.isNotEmpty() &&
                (batch.size == MAX_CHANGES || bytes + added > MAX_REQUEST_BYTES || decoded + size > MAX_UPLOAD_BYTES)
            ) {
                yield(uploadRequest(batch))
                batch = mutableListOf()
                bytes = overhead
                decoded = 0
            }
            bytes += encoded.encodedSize() + if (batch.isEmpty()) 0 else 1
            decoded += size
            batch += encoded
        }
        if (batch.isNotEmpty()) yield(uploadRequest(batch))
    }

    private fun uploadRequest(uploads: List<JsonObject>) = request { put("uploads", JsonArray(uploads)) }

    suspend fun control(state: LatteComponentState, kind: CloudBackupKind, enabled: Boolean) {
        check(current())
        require(kind in LatteComponentState.OPT_INS)
        val response = transport.execute(
            "/v3/backup-components:control",
            request {
                put("kind", kind.name)
                put("expectedGeneration", requireNotNull(state.permission(kind)))
                put("enabled", enabled)
            },
        )
        admission.validate(response)
    }

    suspend fun daily(enabled: Boolean) {
        check(current())
        val response = transport.execute(
            "/v3/backup-components:daily",
            request {
                put("enabled", enabled)
                put("requestId", java.util.UUID.randomUUID().toString())
            },
        )
        admission.validate(response)
    }

    companion object {
        internal const val MAX_CHANGES = 128
        internal const val MAX_BLOCK_BATCH_ITEMS = 64
        internal const val MAX_REQUEST_BYTES = 491_520
        private const val MAX_UPLOAD_BYTES = 393_216
        private const val UPLOAD_REQUESTS = 4
        private const val BLOCK_SIZE = 65_536
        private const val MAX_COMPONENT_BYTES = 268_435_456L
    }

    private fun request(block: kotlinx.serialization.json.JsonObjectBuilder.() -> Unit): JsonObject {
        val value = buildJsonObject {
            put("fence", admission.fence())
            put("installationId", installationId)
            block()
        }
        return if ("requestId" in value) {
            value
        } else {
            JsonObject(
                value + ("requestId" to JsonPrimitive(sha256(value.toString().encodeToByteArray()))),
            )
        }
    }
}

internal data class LattePreparedComponent(
    val component: CloudBackupComponent?,
    val ref: CloudBackupComponentRef,
    val hashes: List<String>,
    val permissionGeneration: String?,
    val change: JsonObject,
)

private data class LatteBlockIdentity(val kind: CloudBackupKind, val permissionGeneration: String?, val sha256: String)
private data class LatteUploadBlock(val identity: LatteBlockIdentity, val payload: ByteArray, val offset: Int)

private fun JsonObject.blockIdentity() = LatteBlockIdentity(
    CloudBackupKind.valueOf(string("kind")),
    get("permissionGeneration")?.takeUnless { it == JsonNull }?.jsonPrimitive?.content,
    string("sha256"),
)

internal fun JsonObject.encodedSize(): Int = toString().encodeToByteArray().size

private fun JsonObject.boolean(key: String): Boolean = requireNotNull(get(key)) { "Missing $key" }.jsonPrimitive.let {
    require(!it.isString)
    it.content.toBooleanStrict()
}

internal fun componentBlockHashes(payload: ByteArray): List<String> = (payload.indices step 65_536).map { offset ->
    sha256(payload, offset, minOf(65_536, payload.size - offset))
}
