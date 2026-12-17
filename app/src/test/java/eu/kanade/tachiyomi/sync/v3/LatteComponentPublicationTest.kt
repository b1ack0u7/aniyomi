package eu.kanade.tachiyomi.sync.v3

import eu.kanade.tachiyomi.data.backup.cloud.CloudBackupComponentRef
import eu.kanade.tachiyomi.data.backup.cloud.CloudBackupKind
import eu.kanade.tachiyomi.data.backup.cloud.ref
import io.kotest.matchers.shouldBe
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.Random
import java.util.concurrent.atomic.AtomicBoolean

class LatteComponentPublicationTest {
    @TempDir
    lateinit var directory: File
    private val io = PublicationDiskIO()
    private fun baseline() = LatteComponentBaseline(directory, "owner", "components", io)
    private val kinds = setOf(CloudBackupKind.APP_SETTING, CloudBackupKind.EXTENSION_APKS)
    private val upload = "/v3/backup-components:upload"
    private val batchUpload = "/v3/backup-components:upload-batch"
    private val publish = "/v3/backup-components:publish"

    @Test
    fun `129 small components use two uploads two commits and two delta checkpoints`() = runBlocking<Unit> {
        val server = LatteComponentTestServer()
        val client = server.client()
        val baseline = baseline()
        var checkpoints = 0
        val publication = LatteComponentPublication(client, MemoryPublicationStore(), {
            checkpoints++
            baseline.update(it)
        }, { true })
        publication.publishSelected(client.state(kinds), (0..128).map(::component).asSequence(), baseline)

        server.count(batchUpload) shouldBe 2
        server.count(publish) shouldBe 2
        checkpoints shouldBe 2
        baseline.read().size shouldBe 129
        server.remote.size shouldBe 129
        server.requests.filter { it.first == publish }.map { it.second.getValue("changes").jsonArray.size } shouldBe
            listOf(128, 1)
    }

    @Test
    fun `an unchanged copy does not upload commit or persist any delta`() = runBlocking<Unit> {
        val server = LatteComponentTestServer()
        val client = server.client()
        val baseline = baseline()
        val publication = LatteComponentPublication(client, MemoryPublicationStore(), baseline::update, { true })
        val payloads = (0..130).map(::component)
        publication.publishSelected(client.state(kinds), payloads.asSequence(), baseline)
        val requests = server.count(publish) to server.count(batchUpload)
        var writes = 0
        val second = LatteComponentBaseline(directory, "owner", "components", io) { _, _ -> writes++ }
        val retry = LatteComponentPublication(client, MemoryPublicationStore(), second::update, { true })
        retry.publishSelected(client.state(kinds), payloads.asSequence(), second)

        (server.count(publish) to server.count(batchUpload)) shouldBe requests
        writes shouldBe 0
    }

    @Test
    fun `a conflict never refreshes the conflicting base revision or confirms its value`() = runBlocking<Unit> {
        val server = LatteComponentTestServer()
        val client = server.client()
        val captured = client.state(kinds)
        val payloads = (0..127).map(::component)
        val foreign = payloads[41].ref
        server.beforePublish = {
            server.remote[foreign] = LatteComponentTestServer.Version("99", listOf("foreign"))
        }
        val baseline = baseline()
        val conflicts = mutableListOf<CloudBackupComponentRef>()
        val publication = LatteComponentPublication(client, MemoryPublicationStore(), baseline::update, { true })
        publication.publishSelected(captured, payloads.asSequence(), baseline, onConflict = { conflicts += it })

        conflicts shouldBe listOf(foreign)
        baseline.read().size shouldBe 127
        (foreign in baseline.read()) shouldBe false
        server.remote.getValue(foreign).hashes shouldBe listOf("foreign")
        server.remote.size shouldBe 128
        captured.descriptors shouldBe emptyMap()
    }

    @Test
    fun `commit with a lost response retries the identical immutable request once`() = runBlocking<Unit> {
        val server = LatteComponentTestServer().apply { failAfterCommit = true }
        val client = server.client()
        val baseline = baseline()
        val store = MemoryPublicationStore()
        val publication = LatteComponentPublication(client, store, baseline::update, { true })
        publication.publishSelected(client.state(kinds), sequenceOf(component(1)), baseline)

        server.count(publish) shouldBe 2
        server.nextRevision shouldBe 2L
        val requests = server.requests.filter { it.first == publish }.map { it.second }
        requests[0] shouldBe requests[1]
        baseline.read().size shouldBe 1
        store.pending shouldBe null
    }

    @Test
    fun `restart after commit before checkpoint reconciles durable intent without republishing`() = runBlocking<Unit> {
        val server = LatteComponentTestServer()
        val client = server.client()
        val store = LatteAtomicComponentPublicationStore(directory, "owner", snapshotIO = io)
        val baseline = baseline()
        val interrupted =
            LatteComponentPublication(client, store, { throw IOException("fixture checkpoint failure") }, { true })
        assertSuspendThrows<IOException> {
            interrupted.publishSelected(client.state(kinds), sequenceOf(component(1), component(2)), baseline)
        }
        (store.read() != null) shouldBe true
        baseline.read().size shouldBe 0
        val reopened = LatteAtomicComponentPublicationStore(directory, "owner", snapshotIO = io)
        LatteComponentPublication(client, reopened, baseline::update, { true }).recover()

        baseline.read().size shouldBe 2
        server.count(publish) shouldBe 1
        reopened.read() shouldBe null
    }

    @Test
    fun `privacy or epoch changes invalidate a pending checkpoint instead of acknowledging it`() = runBlocking<Unit> {
        val server = LatteComponentTestServer()
        val client = server.client()
        val store = MemoryPublicationStore()
        val baseline = baseline()
        assertSuspendThrows<IOException> {
            LatteComponentPublication(client, store, { throw IOException("fixture failure") }, { true })
                .publishSelected(client.state(kinds), sequenceOf(component(1)), baseline)
        }
        server.epoch = "new-epoch"
        assertSuspendThrows<LatteSyncFailure> {
            LatteComponentPublication(client, store, baseline::update, { true }).recover()
        }.code shouldBe "privacy-changed"
        baseline.read().size shouldBe 0
        store.pending shouldBe null
    }

    @Test
    fun `wrong publication acknowledgement cannot advance the baseline`() = runBlocking<Unit> {
        val server = LatteComponentTestServer()
        val client = server.client()
        val state = client.state(kinds)
        val item = client.prepare(state, component(1), component(1).ref)
        client.upload(listOf(item)) { true }
        server.wrongPublicationAck = true
        val store = MemoryPublicationStore()
        val baseline = baseline()
        assertSuspendThrows<IllegalArgumentException> {
            LatteComponentPublication(client, store, baseline::update, { true }).publish(state, listOf(item))
        }
        baseline.read().size shouldBe 0
        (store.pending != null) shouldBe true
    }

    @Test
    fun `deduplication respects kind namespace and retains repeated ordered block references`() = runBlocking<Unit> {
        val server = LatteComponentTestServer()
        val client = server.client()
        val state = client.state(kinds)
        val block = ByteArray(65_536) { 9 }
        val repeated = component(1, bytes = block + block)
        val duplicate = component(2, bytes = block)
        val private = component(3, CloudBackupKind.EXTENSION_APKS, block)
        val items = listOf(repeated, duplicate, private).map { client.prepare(state, it, it.ref) }
        val baseline = baseline()
        LatteComponentPublication(client, MemoryPublicationStore(), baseline::update, { true }).publish(state, items)

        server.blobs.size shouldBe 2
        server.remote.getValue(repeated.ref).hashes.size shouldBe 2
        server.remote.getValue(repeated.ref).hashes.distinct().size shouldBe 1
        server.requests.filter {
            it.first == batchUpload
        }.sumOf { it.second.getValue("uploads").jsonArray.size } shouldBe
            2
    }

    @Test
    fun `large uploads obey actual UTF8 decoded byte limits and bounded concurrency`() = runBlocking<Unit> {
        val server = LatteComponentTestServer().apply { latencyMillis = 5 }
        val client = server.client()
        val state = client.state(kinds)
        val payload = ByteArray(65_536 * 36).also { Random(13).nextBytes(it) }
        val item = component(1, bytes = payload)
        val prepared = client.prepare(state, item, item.ref)
        client.upload(listOf(prepared)) { true }
        val uploads = server.requests.filter { it.first == batchUpload }.map { it.second }

        uploads.size shouldBe 8
        uploads.all { it.encodedSize() <= LatteBackupComponents.MAX_REQUEST_BYTES } shouldBe true
        (server.maximumActive.get() in 2..4) shouldBe true
        prepared.hashes.size shouldBe 36
        server.active.get() shouldBe 0
    }

    @Test
    fun `old servers use single uploads and page size64 without changing payload hashes`() = runBlocking<Unit> {
        val server = LatteComponentTestServer()
        val client = server.client(batch = false, pages = false)
        val state = client.state(kinds)
        val baseline = baseline()
        LatteComponentPublication(client, MemoryPublicationStore(), baseline::update, { true })
            .publishSelected(state, (0..128).map(::component).asSequence(), baseline)

        server.count(upload) shouldBe 129
        server.count(batchUpload) shouldBe 0
        server.count(publish) shouldBe 2
        server.requests.first().second.long("limit") shouldBe 64L
        server.remote.getValue(component(128).ref).hashes shouldBe componentBlockHashes(component(128).payload)
    }

    @Test
    fun `publication batches split on byte size before reaching128 references`() = runBlocking<Unit> {
        val client = LatteComponentTestServer().client()
        val state = client.state(kinds)
        val hashes = List(1_024) { "a".repeat(64) }
        val prepared = (0..12).map { index ->
            val ref = CloudBackupComponentRef(CloudBackupKind.APP_SETTING, "${"😀".repeat(500)}$index")
            val change = buildJsonObject {
                put("kind", ref.kind.name)
                put("key", ref.key)
                put("blocks", JsonArray(hashes.map { hash -> buildJsonObject { put("sha256", hash) } }))
            }
            LattePreparedComponent(null, ref, hashes, null, change)
        }
        val batches = client.batches(state, prepared.asSequence()).toList()
        (batches.size > 1) shouldBe true
        batches.flatten() shouldBe prepared
        batches.all {
            client.publicationRequest(state, it).encodedSize() <= LatteBackupComponents.MAX_REQUEST_BYTES
        } shouldBe
            true
    }

    @Test
    fun `an expired pending cut can only retry unchanged original bases`() = runBlocking<Unit> {
        val server = LatteComponentTestServer()
        val client = server.client()
        val state = client.state(kinds)
        val items = (0..2).map { index -> component(index).let { client.prepare(state, it, it.ref) } }
        client.upload(items) { true }
        val request = client.publicationRequest(state, items)
        val store = MemoryPublicationStore()
        val baseline = baseline()
        val interrupted = LatteComponentPublication(client, store, { throw IOException("fixture") }, { true })
        server.failBeforeCommit = 2
        assertSuspendThrows<IOException> { interrupted.publish(state, items) }
        server.nextRevision shouldBe 1L
        server.remote.size shouldBe 0
        server.invalidCuts += request.string("readRevision")
        server.remote[items[1].ref] = LatteComponentTestServer.Version("99", listOf("foreign"))
        val conflicts = mutableListOf<CloudBackupComponentRef>()
        LatteComponentPublication(client, store, baseline::update, { true }).recover { conflicts += it }

        conflicts shouldBe listOf(items[1].ref)
        baseline.read().keys shouldBe setOf(items[0].ref, items[2].ref)
        server.remote.getValue(items[1].ref).hashes shouldBe listOf("foreign")
        server.requests.filter { it.first == publish }.flatMap { it.second.getValue("changes").jsonArray }
            .map { it.jsonObject }.filter { it.string("key") == items[1].ref.key }
            .all { "baseRevision" !in it } shouldBe true
    }

    @Test
    fun `a changed current guard during uploads cannot publish or acknowledge`() = runBlocking<Unit> {
        val valid = AtomicBoolean(true)
        val server = LatteComponentTestServer().apply {
            latencyMillis = 5
            afterUpload = { valid.set(false) }
        }
        val client = server.client(current = valid::get)
        val state = client.state(kinds)
        val item = component(1, bytes = ByteArray(65_536 * 40).also { Random(4).nextBytes(it) })
        val baseline = baseline()
        assertSuspendThrows<Exception> {
            LatteComponentPublication(client, MemoryPublicationStore(), baseline::update, valid::get)
                .publishSelected(state, sequenceOf(item), baseline)
        }
        withTimeout(2_000) { while (server.active.get() != 0) delay(5) }
        server.count(publish) shouldBe 0
        baseline.read().size shouldBe 0
        (server.maximumActive.get() <= 4) shouldBe true
    }

    @Test
    fun `a changed guard after server commit retains intent without advancing checkpoint`() = runBlocking<Unit> {
        val valid = AtomicBoolean(true)
        val server = LatteComponentTestServer().apply { afterCommit = { valid.set(false) } }
        val client = server.client(current = valid::get)
        val state = client.state(kinds)
        val baseline = baseline()
        val store = MemoryPublicationStore()
        assertSuspendThrows<IllegalStateException> {
            LatteComponentPublication(client, store, baseline::update, valid::get)
                .publishSelected(state, sequenceOf(component(1)), baseline)
        }
        server.remote.size shouldBe 1
        baseline.read().size shouldBe 0
        (store.pending != null) shouldBe true
    }

    @Test
    fun `hash output and cache cleanup retain protocol compatibility`() {
        sha256("abc".encodeToByteArray()) shouldBe "ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad"
        val prefix = "latte-backup-v3-${"a".repeat(64)}-pending"
        listOf(".tachibk", "-upload", "-upload.bak", "-upload.new", "-components", "-components.new").forEach {
            isPendingBackupCacheFile(prefix + it) shouldBe true
        }
        isPendingBackupCacheFile(prefix + "-components-other") shouldBe false
    }
}

internal class PublicationDiskIO : LatteBaselineSnapshotIO {
    override fun read(file: File): ByteArray? = file.takeIf { it.exists() }?.readBytes()
    override fun write(file: File, bytes: ByteArray) {
        file.parentFile?.mkdirs()
        val pending = File(file.path + ".tmp")
        FileOutputStream(pending).use { output ->
            output.write(bytes)
            output.fd.sync()
        }
        Files.move(pending.toPath(), file.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
    }
}

private suspend inline fun <reified T : Throwable> assertSuspendThrows(block: suspend () -> Unit): T {
    try {
        block()
    } catch (failure: Throwable) {
        if (failure is T) return failure
        throw failure
    }
    error("Expected ${T::class.simpleName}")
}
