package eu.kanade.tachiyomi.sync.v3

import eu.kanade.tachiyomi.data.backup.cloud.CloudBackupComponentRef
import eu.kanade.tachiyomi.data.backup.cloud.CloudBackupKind
import io.kotest.matchers.shouldBe
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.api.io.TempDir
import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.concurrent.ConcurrentLinkedQueue

class LatteComponentBaselineTest {
    @TempDir
    lateinit var directory: File

    private val io = DiskSnapshotIO()
    private fun file(suffix: String = "") = File(directory, "account-components-baseline$suffix")
    private fun ref(index: Int) = CloudBackupComponentRef(CloudBackupKind.MANGA_ITEM, "c.$index")
    private fun baseline(onPersistence: ((String, Int) -> Unit)? = null) =
        LatteComponentBaseline(directory, "account", "components", io, onPersistence)

    @Test
    fun `legacy maps import once and final compaction exports a readable downgrade baseline`() {
        io.write(file(), legacy(mapOf(ref(1) to listOf("old"))))
        val baseline = baseline()
        baseline.read() shouldBe mapOf(ref(1) to listOf("old"))
        baseline.update(mapOf(ref(2) to listOf("new")))
        baseline.compact()

        file().readBytes().contentEquals(legacy(mapOf(ref(1) to listOf("old"), ref(2) to listOf("new")))) shouldBe true
        baseline.read().size shouldBe 2
        file("-journal-v2").length() shouldBe 0L
    }

    @Test
    fun `compacting an already exported clean baseline performs no physical writes`() {
        val persisted = mutableListOf<String>()
        val baseline = baseline { kind, _ -> persisted += kind }
        baseline.update(mapOf(ref(1) to listOf("one")))
        baseline.compact()
        persisted.clear()
        io.failNextTruncate = true

        baseline.compact()

        persisted shouldBe emptyList()
        io.failNextTruncate shouldBe true
        baseline.read() shouldBe mapOf(ref(1) to listOf("one"))
    }

    @Test
    fun `an empty initial baseline still exports legacy data on its first final compaction`() {
        val persisted = mutableListOf<String>()
        val baseline = baseline { kind, _ -> persisted += kind }
        baseline.read() shouldBe emptyMap()
        file().exists() shouldBe false
        persisted.clear()

        baseline.compact()

        file().readText() shouldBe "{}"
        persisted shouldBe listOf("legacy", "snapshot")
        baseline.read() shouldBe emptyMap()
    }

    @Test
    fun `overlapping instances share one append order without reloading the full map per ACK`() {
        val first = baseline()
        first.update(mapOf(ref(0) to listOf("start")))
        val readsAfterLoad = io.reads
        val second = baseline()
        val failures = ConcurrentLinkedQueue<Throwable>()
        val threads = listOf(first, second).mapIndexed { owner, baseline ->
            Thread {
                try {
                    repeat(100) { index -> baseline.update(mapOf(ref(owner * 100 + index + 1) to listOf("hash"))) }
                } catch (error: Throwable) {
                    failures += error
                }
            }.apply { start() }
        }
        threads.forEach { it.join() }

        failures.toList() shouldBe emptyList()
        first.read().size shouldBe 201
        second.read() shouldBe first.read()
        io.reads shouldBe readsAfterLoad
        val defensive = second.read()
        defensive[ref(1)] = listOf("mutated")
        defensive.clear()
        first.read().getValue(ref(1)) shouldBe listOf("hash")
        val source = mutableListOf("left", "right")
        first.update(mapOf(ref(300) to source))
        source.add("mutated")
        (second.read().getValue(ref(300)) as MutableList<String>).add("changed")
        first.read().getValue(ref(300)) shouldBe listOf("left", "right")
    }

    @Test
    fun `a torn tail is truncated while every earlier confirmed checkpoint is retained`() {
        val baseline = baseline()
        baseline.update(mapOf(ref(1) to listOf("one")))
        baseline.update(mapOf(ref(2) to listOf("two")))
        val committedLength = file("-journal-v2").length()
        FileOutputStream(file("-journal-v2"), true).use { it.write(byteArrayOf(0, 0)) }

        baseline.read() shouldBe mapOf(ref(1) to listOf("one"), ref(2) to listOf("two"))
        file("-journal-v2").length() shouldBe committedLength
        baseline.update(mapOf(ref(3) to listOf("three")))
        baseline.read().size shouldBe 3
    }

    @Test
    fun `checksum failure discards only the broken tail instead of an earlier committed batch`() {
        val baseline = baseline()
        baseline.update(mapOf(ref(1) to listOf("one"), ref(2) to listOf("two")))
        val committedLength = file("-journal-v2").length()
        val generation = snapshot().getValue("generation").jsonPrimitive.content
        val payload = buildJsonObject {
            put("generation", generation)
            put("changes", Json.parseToJsonElement(legacy(mapOf(ref(3) to listOf("bad"))).decodeToString()))
        }.toString().encodeToByteArray()
        val broken = ByteArrayOutputStream().also { bytes ->
            DataOutputStream(bytes).use {
                it.writeInt(payload.size)
                it.write(payload)
                it.write(ByteArray(32))
            }
        }.toByteArray()
        FileOutputStream(file("-journal-v2"), true).use { it.write(broken) }

        baseline.read() shouldBe mapOf(ref(1) to listOf("one"), ref(2) to listOf("two"))
        file("-journal-v2").length() shouldBe committedLength
    }

    @Test
    fun `empty snapshots cannot resurrect old deltas after two compaction crashes`() {
        val baseline = baseline()
        baseline.read() shouldBe emptyMap()
        val originalGeneration = snapshot().getValue("generation").jsonPrimitive.content
        baseline.update(mapOf(ref(1) to listOf("one")))
        io.failNextTruncate = true
        assertThrows<IOException> { baseline.compact() }
        baseline.write(emptyMap())
        io.failNextTruncate = true
        assertThrows<IOException> { baseline.compact() }

        baseline.read() shouldBe emptyMap()
        (snapshot().getValue("generation").jsonPrimitive.content == originalGeneration) shouldBe false
        file("-journal-v2").length().let { it > 0 } shouldBe true
        baseline.update(mapOf(ref(2) to listOf("two")))
        baseline.read() shouldBe mapOf(ref(2) to listOf("two"))
    }

    @Test
    fun `a legacy export committed before an interrupted v2 snapshot is imported without losing ACKs`() {
        val baseline = baseline()
        baseline.update(mapOf(ref(1) to listOf("one")))
        io.failNextSnapshot = true
        assertThrows<IOException> { baseline.compact() }

        baseline.read() shouldBe mapOf(ref(1) to listOf("one"))
        file("-journal-v2").length() shouldBe 0L
        baseline.update(mapOf(ref(2) to listOf("two")))
        baseline.read().size shouldBe 2
    }

    @Test
    fun `an external legacy rewrite rotates the snapshot generation and does not replay the retired map`() {
        val baseline = baseline()
        baseline.update(mapOf(ref(1) to listOf("one")))
        baseline.compact()
        baseline.update(mapOf(ref(2) to listOf("two")))
        io.write(file(), legacy(mapOf(ref(3) to listOf("three"))))

        baseline.read() shouldBe mapOf(ref(3) to listOf("three"))
        baseline.compact()
        baseline.read() shouldBe mapOf(ref(3) to listOf("three"))
    }

    @Test
    fun `replace records removals independently of an empty hash list`() {
        val baseline = baseline()
        baseline.update(mapOf(ref(1) to listOf("one"), ref(2) to listOf("two")))
        baseline.write(mapOf(ref(1) to emptyList()))

        baseline.read() shouldBe mapOf(ref(1) to emptyList())
        baseline.compact()
        baseline.read() shouldBe mapOf(ref(1) to emptyList())
    }

    @Test
    fun `a partial append failure preserves prior ACKs and accepts an idempotent retry`() {
        val baseline = baseline()
        baseline.update(mapOf(ref(1) to listOf("one")))
        io.failNextAppend = true
        assertThrows<IOException> { baseline.update(mapOf(ref(2) to listOf("two"))) }

        baseline.read() shouldBe mapOf(ref(1) to listOf("one"))
        baseline.update(mapOf(ref(2) to listOf("two")))
        baseline.read() shouldBe mapOf(ref(1) to listOf("one"), ref(2) to listOf("two"))
    }

    @Test
    fun `a fully committed append with a lost return is recovered before retrying the ACK batch`() {
        val baseline = baseline()
        baseline.update(mapOf(ref(1) to listOf("one")))
        io.failAfterNextAppend = true
        assertThrows<IOException> { baseline.update(mapOf(ref(2) to listOf("two"))) }
        val appendCalls = io.appends
        baseline.update(mapOf(ref(2) to listOf("two")))

        io.appends shouldBe appendCalls
        baseline.read().size shouldBe 2
    }

    @Test
    fun `a missing v2 snapshot with an existing journal is an explicit error rather than an empty ACK map`() {
        val baseline = baseline()
        baseline.update(mapOf(ref(1) to listOf("one")))
        file("-v2").delete() shouldBe true

        assertThrows<IOException> { baseline.read() }
    }

    @Test
    fun `twenty thousand ACKs persist bounded batch deltas instead of repeatedly rewriting the growing baseline`() {
        var bytes = 0L
        var appends = 0
        val baseline = baseline { kind, size ->
            bytes += size
            if (kind == "journal") appends++
            check(bytes < 32_000_000) { "Persistence exceeded the linear write budget" }
        }
        (0 until 20_000).chunked(128).forEach { batch ->
            baseline.update(batch.associate { ref(it) to listOf(it.toString().padStart(64, '0')) })
        }
        baseline.compact()

        baseline.read().size shouldBe 20_000
        appends shouldBe 157
        (bytes < 12_000_000) shouldBe true
        println("Cloud baseline persistence: entries=20000, journalBatches=$appends, bytes=$bytes")
    }

    @Test
    fun `automatic compaction waits for a large journal and keeps subsequent checkpoints valid`() {
        val baseline = baseline()
        val hashes = List(1024) { it.toString().padStart(64, '0') }
        repeat(80) { baseline.update(mapOf(ref(it) to hashes)) }

        file().exists() shouldBe true
        (file("-journal-v2").length() < 4 * 1024 * 1024) shouldBe true
        baseline.read().size shouldBe 80
    }

    private fun snapshot(): JsonObject = Json.parseToJsonElement(file("-v2").readText()).jsonObject

    private fun legacy(values: Map<CloudBackupComponentRef, List<String>>) = JsonObject(
        values.entries.associate { (ref, hashes) ->
            "${ref.kind.name}:${ref.key}" to JsonArray(hashes.map(::JsonPrimitive))
        },
    ).toString().encodeToByteArray()

    private class DiskSnapshotIO : LatteBaselineSnapshotIO {
        var reads = 0
        var appends = 0
        var failNextTruncate = false
        var failNextSnapshot = false
        var failNextAppend = false
        var failAfterNextAppend = false

        override fun read(file: File): ByteArray? {
            reads++
            return file.takeIf { it.exists() }?.readBytes()
        }

        override fun write(file: File, bytes: ByteArray) {
            if (file.name.endsWith("-v2") && !file.name.endsWith("journal-v2") && failNextSnapshot) {
                failNextSnapshot = false
                throw IOException("Injected snapshot failure")
            }
            file.parentFile?.mkdirs()
            val temporary = File(file.path + ".test-new")
            FileOutputStream(temporary).use {
                it.write(bytes)
                it.fd.sync()
            }
            Files.move(
                temporary.toPath(),
                file.toPath(),
                StandardCopyOption.ATOMIC_MOVE,
                StandardCopyOption.REPLACE_EXISTING,
            )
        }

        override fun append(file: File, bytes: ByteArray) {
            appends++
            if (failNextAppend) {
                failNextAppend = false
                FileOutputStream(file, true).use {
                    it.write(bytes, 0, bytes.size / 2)
                    it.fd.sync()
                }
                throw IOException("Injected partial append failure")
            }
            super.append(file, bytes)
            if (failAfterNextAppend) {
                failAfterNextAppend = false
                throw IOException("Injected lost append return")
            }
        }

        override fun truncate(file: File, length: Long) {
            if (failNextTruncate) {
                failNextTruncate = false
                throw IOException("Injected compaction interruption")
            }
            super.truncate(file, length)
        }
    }
}
