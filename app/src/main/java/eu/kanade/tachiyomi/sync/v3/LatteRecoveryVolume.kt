package eu.kanade.tachiyomi.sync.v3

import android.content.Context
import android.util.AtomicFile
import androidx.core.net.toUri
import eu.kanade.tachiyomi.data.backup.BackupFileValidator
import eu.kanade.tachiyomi.data.backup.create.BackupCreator
import eu.kanade.tachiyomi.data.backup.create.BackupOptions
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import java.io.File
import java.io.FileNotFoundException
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.StandardCopyOption

internal data class LatteRecoveryTarget(val environment: String, val generation: String, val accountId: String)

internal interface LatteRecoveryVolumeStore {
    fun read(): ByteArray?
    fun write(bytes: ByteArray)
}

private class AtomicRecoveryVolumeStore(file: File) : LatteRecoveryVolumeStore {
    private val selected = AtomicFile(file)

    override fun read(): ByteArray? = try {
        selected.readFully()
    } catch (_: FileNotFoundException) {
        null
    }

    override fun write(bytes: ByteArray) {
        val output = selected.startWrite()
        try {
            output.write(bytes)
            output.fd.sync()
            selected.finishWrite(output)
        } catch (error: Throwable) {
            selected.failWrite(output)
            throw error
        }
    }
}

/** Selecting a new database never overwrites the retained SQLite database or its outbox. */
internal class LatteRecoveryVolume(
    private val directory: File,
    private val namespace: String,
    private val store: LatteRecoveryVolumeStore,
    private val writeBackup: suspend (File) -> Unit,
    private val validateBackup: (File) -> Unit,
) {
    constructor(context: Context, namespace: String) : this(
        directory = context.noBackupFilesDir,
        namespace = namespace,
        store = AtomicRecoveryVolumeStore(File(context.noBackupFilesDir, "$namespace-recovery-volume")),
        writeBackup = { pending ->
            BackupCreator(context, isAutoBackup = false).backup(pending.toUri(), BackupOptions())
        },
        validateBackup = { file ->
            BackupFileValidator(context).validate(file.toUri())
        },
    )

    @Volatile
    private var selection: JsonObject? = store.read()?.let {
        Json.parseToJsonElement(it.decodeToString()).jsonObject
    }

    val suffix: String? get() = selection?.string("volume")?.also { require(it.matches(VOLUME_REGEX)) }
    val hasImport: Boolean
        get() {
            val current = selection ?: return false
            return importFile(current.string("volume")).isFile
        }

    fun readImport(): ByteArray {
        val current = requireNotNull(selection)
        val file = importFile(current.string("volume"))
        require(file.isFile && file.length() in 1..MAX_BACKUP_BYTES)
        return file.readBytes().also { require(sha256(it) == current.string("backupHash")) }
    }

    suspend fun archiveAndSelect(target: LatteRecoveryTarget) {
        val key = sha256(
            "$namespace:${target.environment}:${target.generation}:${target.accountId}".encodeToByteArray(),
        )
        if (key == suffix) {
            val current = selection
            require(current?.string("environment") == target.environment)
            require(current?.string("recoveryGeneration") == target.generation)
            require(current?.string("accountId") == target.accountId)
            readImport()
            return
        }
        val backup = importFile(key)
        val pending = File(directory, "$namespace-recovery-pending.tachibk")
        try {
            if (!canReuseBackup(backup)) {
                if (backup.exists()) {
                    check(backup.deleteRecursively()) { "Could not remove invalid recovery backup" }
                }
                preparePendingFile(pending)
                try {
                    writeBackup(pending)
                    require(pending.isFile && pending.length() in 1..MAX_BACKUP_BYTES)
                    validateBackup(pending)
                    moveAtomically(pending, backup)
                } catch (error: Throwable) {
                    pending.delete()
                    throw error
                }
            }
            require(backup.isFile && backup.length() in 1..MAX_BACKUP_BYTES)
            val hash = sha256(backup.readBytes())
            val metadata = buildJsonObject {
                put("volume", key)
                put("environment", target.environment)
                put("recoveryGeneration", target.generation)
                put("accountId", target.accountId)
                put("backupHash", hash)
            }
            store.write(metadata.toString().encodeToByteArray())
            selection = metadata
        } finally {
            pending.delete()
        }
    }

    private fun canReuseBackup(backup: File): Boolean {
        if (!backup.isFile || backup.length() !in 1..MAX_BACKUP_BYTES) return false
        return try {
            validateBackup(backup)
            true
        } catch (_: Exception) {
            false
        }
    }

    private fun preparePendingFile(pending: File) {
        val parent = pending.parentFile
        if (parent != null) {
            check(parent.isDirectory || parent.mkdirs()) { "Could not create recovery backup directory" }
        }
        if (pending.exists()) {
            check(pending.deleteRecursively()) { "Could not remove stale pending recovery backup" }
        }
        // BackupCreator requires UniFile.isFile on the destination URI, so create the regular file first.
        check(pending.createNewFile()) { "Could not create pending recovery backup file" }
    }

    private fun moveAtomically(source: File, target: File) {
        try {
            Files.move(
                source.toPath(),
                target.toPath(),
                StandardCopyOption.REPLACE_EXISTING,
                StandardCopyOption.ATOMIC_MOVE,
            )
        } catch (_: AtomicMoveNotSupportedException) {
            Files.move(source.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING)
        }
    }

    private fun importFile(key: String) = File(directory, "$namespace-recovery-$key.tachibk")

    companion object {
        private const val MAX_BACKUP_BYTES = 285_212_672L
        private val VOLUME_REGEX = Regex("[0-9a-f]{64}")
    }
}
