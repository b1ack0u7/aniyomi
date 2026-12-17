package eu.kanade.tachiyomi.sync.v3

import android.util.AtomicFile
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
import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import java.io.File
import java.io.FileNotFoundException
import java.io.IOException
import java.io.RandomAccessFile
import java.lang.ref.WeakReference
import java.nio.file.Files
import java.security.MessageDigest
import java.util.UUID
import java.util.concurrent.TimeUnit

internal interface LatteBaselineSnapshotIO {
    fun read(file: File): ByteArray?
    fun write(file: File, bytes: ByteArray)

    fun append(file: File, bytes: ByteArray) {
        file.parentFile?.mkdirs()
        RandomAccessFile(file, "rw").use { output ->
            val previous = output.length()
            try {
                output.seek(previous)
                output.write(bytes)
                output.fd.sync()
            } catch (error: Throwable) {
                runCatching {
                    output.setLength(previous)
                    output.fd.sync()
                }.exceptionOrNull()?.let(error::addSuppressed)
                throw error
            }
        }
    }

    fun truncate(file: File, length: Long) {
        file.parentFile?.mkdirs()
        RandomAccessFile(file, "rw").use {
            it.setLength(length)
            it.fd.sync()
        }
    }
}

internal object AndroidLatteBaselineSnapshotIO : LatteBaselineSnapshotIO {
    override fun read(file: File): ByteArray? = try {
        AtomicFile(file).readFully()
    } catch (_: FileNotFoundException) {
        null
    }

    override fun write(file: File, bytes: ByteArray) {
        val atomic = AtomicFile(file)
        val output = atomic.startWrite()
        try {
            output.write(bytes)
            atomic.finishWrite(output)
        } catch (error: Throwable) {
            atomic.failWrite(output)
            throw error
        }
    }
}

internal class LatteComponentBaseline(
    directory: File,
    namespace: String,
    purpose: String,
    private val snapshotIO: LatteBaselineSnapshotIO = AndroidLatteBaselineSnapshotIO,
    private val onPersistence: ((String, Int) -> Unit)? = null,
) {
    private val legacy = File(directory, "$namespace-$purpose-baseline").canonicalFile
    private val snapshot = File(legacy.path + "-v2")
    private val journal = File(legacy.path + "-journal-v2")
    private val state = shared(legacy.path)

    fun read(): MutableMap<CloudBackupComponentRef, List<String>> = access {
        state.values.mapValuesTo(linkedMapOf()) { it.value.toList() }
    }

    fun update(changes: Map<CloudBackupComponentRef, List<String>>) = access {
        val delta = changes.filter { (ref, hashes) -> state.values[ref] != hashes }
            .mapValues { it.value.toList() }
        persistChanges(delta)
    }

    fun write(values: Map<CloudBackupComponentRef, List<String>>) = access {
        val delta = linkedMapOf<CloudBackupComponentRef, List<String>?>()
        state.values.keys.filter { it !in values }.forEach { delta[it] = null }
        values.forEach { (ref, hashes) ->
            if (state.values[ref] != hashes) delta[ref] = hashes.toList()
        }
        persistChanges(delta)
    }

    fun compact() = access { compactState() }

    private fun persistChanges(changes: Map<CloudBackupComponentRef, List<String>?>) {
        if (changes.isEmpty()) return
        val payload = buildJsonObject {
            put("generation", state.generation)
            put("changes", encode(changes))
        }.toString().encodeToByteArray()
        require(payload.size <= MAX_RECORD_BYTES) { "Baseline checkpoint is too large" }
        val bytes = ByteArrayOutputStream(payload.size + FRAME_OVERHEAD).also { buffer ->
            DataOutputStream(buffer).use {
                it.writeInt(payload.size)
                it.write(payload)
                it.write(digest(payload))
            }
        }.toByteArray()
        snapshotIO.append(journal, bytes)
        apply(changes)
        state.stamps = stamps()
        onPersistence?.invoke("journal", bytes.size)
        val length = journal.length()
        if (length >= COMPACTION_BYTES && length >= 2L * state.snapshotBytes) compactState()
    }

    private fun compactState() {
        // Loading validates the legacy export; an empty journal has no changes left to fold into it.
        if (legacy.isFile && journal.length() == 0L) return
        val legacyBytes = encode(state.values).toString().encodeToByteArray()
        // Export first: recovery can safely import this complete map if the v2 commit is interrupted.
        snapshotIO.write(legacy, legacyBytes)
        onPersistence?.invoke("legacy", legacyBytes.size)
        saveSnapshot(UUID.randomUUID().toString(), state.values, legacyBytes)
        snapshotIO.truncate(journal, 0)
        state.stamps = stamps()
    }

    private fun load() {
        val bytes = snapshotIO.read(snapshot)
        val legacyBytes = snapshotIO.read(legacy)
        if (bytes == null) {
            if (journal.exists() && journal.length() != 0L) throw IOException("Baseline journal has no snapshot")
            val values = legacyBytes?.let(::decode).orEmpty()
            saveSnapshot(UUID.randomUUID().toString(), values, legacyBytes)
        } else {
            val record = Json.parseToJsonElement(bytes.decodeToString()).jsonObject
            require(record.getValue("version").jsonPrimitive.content == "2") { "Unsupported baseline snapshot" }
            val generation = record.getValue("generation").jsonPrimitive.content
            require(generation.isNotBlank()) { "Missing baseline generation" }
            val expectedLegacyHash = record["legacyHash"]?.takeUnless { it == JsonNull }?.jsonPrimitive?.content
            val expectedLegacyModified = record["legacyModified"]?.takeUnless { it == JsonNull }
                ?.jsonPrimitive?.content?.toLong()
            val actualLegacyHash = legacyBytes?.let(::hexDigest)
            if (actualLegacyHash != expectedLegacyHash || stamp(legacy).modified != expectedLegacyModified) {
                val values = legacyBytes?.let(::decode).orEmpty()
                saveSnapshot(UUID.randomUUID().toString(), values, legacyBytes)
                snapshotIO.truncate(journal, 0)
            } else {
                state.values = decode(record.getValue("values").jsonObject)
                state.generation = generation
                state.snapshotBytes = bytes.size
                replay()
            }
        }
        state.stamps = stamps()
        state.loaded = true
    }

    private fun replay() {
        if (!journal.exists()) return
        RandomAccessFile(journal, "rw").use { input ->
            while (input.filePointer < input.length()) {
                val start = input.filePointer
                if (input.length() - start < Int.SIZE_BYTES) {
                    input.setLength(start)
                    break
                }
                val length = input.readInt()
                if (length !in 1..MAX_RECORD_BYTES ||
                    input.length() - input.filePointer < length.toLong() + DIGEST_BYTES
                ) {
                    input.setLength(start)
                    break
                }
                val payload = ByteArray(length).also(input::readFully)
                val checksum = ByteArray(DIGEST_BYTES).also(input::readFully)
                if (!MessageDigest.isEqual(checksum, digest(payload))) {
                    input.setLength(start)
                    break
                }
                val record = Json.parseToJsonElement(payload.decodeToString()).jsonObject
                if (record.getValue("generation").jsonPrimitive.content == state.generation) {
                    apply(decodeChanges(record.getValue("changes").jsonObject))
                }
            }
            // Also anchors a complete record recovered after an ambiguous previous fsync failure.
            input.fd.sync()
        }
    }

    private fun saveSnapshot(
        generation: String,
        values: Map<CloudBackupComponentRef, List<String>>,
        legacyBytes: ByteArray?,
    ) {
        val encoded = buildJsonObject {
            put("version", 2)
            put("generation", generation)
            put("legacyHash", legacyBytes?.let(::hexDigest)?.let(::JsonPrimitive) ?: JsonNull)
            put("legacyModified", stamp(legacy).modified?.let(::JsonPrimitive) ?: JsonNull)
            put("values", encode(values))
        }.toString().encodeToByteArray()
        snapshotIO.write(snapshot, encoded)
        state.generation = generation
        state.values = values.mapValuesTo(linkedMapOf()) { it.value.toList() }
        state.snapshotBytes = encoded.size
        onPersistence?.invoke("snapshot", encoded.size)
    }

    private fun apply(changes: Map<CloudBackupComponentRef, List<String>?>) {
        changes.forEach { (ref, hashes) ->
            if (hashes == null) state.values.remove(ref) else state.values[ref] = hashes.toList()
        }
    }

    private inline fun <T> access(block: () -> T): T = synchronized(state) {
        try {
            if (!state.loaded || state.stamps != stamps()) load()
            block()
        } catch (error: Throwable) {
            state.loaded = false
            throw error
        }
    }

    private fun stamps(): List<Stamp> = listOf(snapshot, legacy, journal).flatMap { file ->
        listOf(stamp(file), stamp(File(file.path + ".bak")), stamp(File(file.path + ".new")))
    }

    private class State {
        var loaded = false
        var generation = ""
        var values = linkedMapOf<CloudBackupComponentRef, List<String>>()
        var snapshotBytes = 0
        var stamps = emptyList<Stamp>()
    }

    private data class Stamp(val length: Long?, val modified: Long?)

    companion object {
        private const val DIGEST_BYTES = 32
        private const val FRAME_OVERHEAD = Int.SIZE_BYTES + DIGEST_BYTES
        private const val MAX_RECORD_BYTES = 64 * 1024 * 1024
        private const val COMPACTION_BYTES = 4 * 1024 * 1024L
        private val cache = mutableMapOf<String, WeakReference<State>>()

        private fun shared(path: String): State = synchronized(cache) {
            cache.entries.removeAll { it.value.get() == null }
            cache[path]?.get() ?: State().also { cache[path] = WeakReference(it) }
        }

        private fun stamp(file: File): Stamp = if (!file.exists()) {
            Stamp(null, null)
        } else {
            Stamp(file.length(), Files.getLastModifiedTime(file.toPath()).to(TimeUnit.NANOSECONDS))
        }

        private fun encode(values: Map<CloudBackupComponentRef, List<String>?>): JsonObject = JsonObject(
            values.entries.associate { (ref, hashes) ->
                "${ref.kind.name}:${ref.key}" to (hashes?.let { JsonArray(it.map(::JsonPrimitive)) } ?: JsonNull)
            },
        )

        private fun decode(bytes: ByteArray): LinkedHashMap<CloudBackupComponentRef, List<String>> =
            decode(Json.parseToJsonElement(bytes.decodeToString()).jsonObject)

        private fun decode(value: JsonObject): LinkedHashMap<CloudBackupComponentRef, List<String>> =
            decodeChanges(value).mapValuesTo(linkedMapOf()) { (_, hashes) ->
                requireNotNull(hashes) { "Null value in baseline snapshot" }
            }

        private fun decodeChanges(value: JsonObject): Map<CloudBackupComponentRef, List<String>?> =
            value.entries.associate { (key, hashes) ->
                require(':' in key) { "Invalid baseline reference" }
                CloudBackupComponentRef(CloudBackupKind.valueOf(key.substringBefore(':')), key.substringAfter(':')) to
                    hashes.takeUnless { it == JsonNull }?.jsonArray?.map { it.jsonPrimitive.content }
            }

        private fun digest(bytes: ByteArray): ByteArray = MessageDigest.getInstance("SHA-256").digest(bytes)
        private fun hexDigest(bytes: ByteArray): String = digest(bytes).joinToString("") { "%02x".format(it) }
    }
}
