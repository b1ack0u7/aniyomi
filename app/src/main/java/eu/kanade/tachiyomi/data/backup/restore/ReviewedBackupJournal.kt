package eu.kanade.tachiyomi.data.backup.restore

import android.content.Context
import android.util.AtomicFile
import eu.kanade.tachiyomi.data.backup.models.Backup
import eu.kanade.tachiyomi.data.backup.restore.restorers.ExtensionRestoreOutcome
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import okio.Buffer
import java.io.File
import java.io.FileNotFoundException
import java.io.IOException
import java.security.MessageDigest

internal class ReviewedBackupJournal(file: File) {
    private val file = AtomicFile(file)

    fun read(): ReviewedBackupCheckpoint? = synchronized(lock) {
        try {
            Json.decodeFromString<ReviewedBackupCheckpoint>(file.readFully().decodeToString())
        } catch (_: FileNotFoundException) {
            null
        } catch (_: IllegalArgumentException) {
            null
        }
    }

    fun read(identity: ReviewedBackupIdentity): ReviewedBackupCheckpoint? = read()?.takeIf { it.identity == identity }

    fun write(checkpoint: ReviewedBackupCheckpoint) = synchronized(lock) {
        val bytes = Json.encodeToString(checkpoint).encodeToByteArray()
        val stream = file.startWrite()
        try {
            stream.write(bytes)
            file.finishWrite(stream)
        } catch (error: IOException) {
            file.failWrite(stream)
            throw error
        }
    }

    fun clear() = synchronized(lock) { file.delete() }

    fun finishPublication(
        expected: ReviewedBackupPublication,
        updated: ReviewedBackupPublication?,
    ) = synchronized(lock) {
        val checkpoint = read()?.takeIf { it.backgroundPublication == expected } ?: return@synchronized
        if (updated == null) clear() else write(checkpoint.copy(backgroundPublication = updated))
    }

    companion object {
        private val lock = Any()

        private fun directory(context: Context) = File(context.noBackupFilesDir, "reviewed-backup-journals")

        fun open(
            context: Context,
            identity: ReviewedBackupIdentity,
            includeOutsideLibrary: Boolean,
        ): ReviewedBackupJournal {
            val key = identity.storageKey(includeOutsideLibrary)
            val directory = directory(context)
            val journal = ReviewedBackupJournal(File(directory, "$key.json"))
            synchronized(lock) {
                if (journal.read() == null) {
                    val name = if (includeOutsideLibrary) {
                        "reviewed-backup-restore.json"
                    } else {
                        "reviewed-backup-library.json"
                    }
                    val previous = ReviewedBackupJournal(File(context.noBackupFilesDir, name))
                    previous.read(identity)?.let {
                        journal.write(it)
                        previous.clear()
                    }
                }
            }
            return journal
        }

        fun pending(context: Context): List<Pair<ReviewedBackupJournal, ReviewedBackupPublication>> =
            directory(context).listFiles().orEmpty().asSequence()
                .filter { it.extension == "json" }
                .map(::ReviewedBackupJournal)
                .mapNotNull { journal -> journal.read()?.backgroundPublication?.let { journal to it } }
                .toList()

        fun pendingInOtherSelection(context: Context, identity: ReviewedBackupIdentity): Boolean =
            directory(context).listFiles().orEmpty().asSequence()
                .filter { it.extension == "json" }
                .map(::ReviewedBackupJournal)
                .mapNotNull { it.read() }
                .any { it.blocksOtherSelection(identity) }
    }
}

@Serializable
internal data class ReviewedBackupIdentity(
    val fileHash: String,
    val includePrivateSettings: Boolean,
    val includeExtensions: Boolean,
    val sections: Set<ReviewedBackupSection>? = null,
) {
    fun storageKey(includeOutsideLibrary: Boolean): String {
        val parts =
            mutableListOf(
                fileHash,
                includePrivateSettings.toString(),
                includeExtensions.toString(),
                includeOutsideLibrary.toString(),
            )
        sections?.let { selected -> parts += selected.map { it.name }.sorted().joinToString(",") }
        return parts.joinToString(":").encodeToByteArray().backupHash()
    }
}

internal fun ReviewedBackupCheckpoint.blocksOtherSelection(identity: ReviewedBackupIdentity): Boolean =
    this.identity != identity &&
        this.identity.fileHash == identity.fileHash &&
        this.identity.includePrivateSettings == identity.includePrivateSettings &&
        this.identity.includeExtensions == identity.includeExtensions &&
        (backgroundPublication != null || publication.isNotEmpty())

@Serializable
internal data class ReviewedBackupCheckpoint(
    val identity: ReviewedBackupIdentity,
    val decisions: Map<String, ReviewedBackupCheckpointDecision>,
    val completed: Set<String>,
    val publication: Map<String, String?> = emptyMap(),
    val backgroundPublication: ReviewedBackupPublication? = null,
    val preserved: Set<String> = emptySet(),
    val localRestoreComplete: Boolean = false,
    val extensions: Map<String, ExtensionRestoreOutcome> = emptyMap(),
)

internal fun ReviewedBackupCheckpoint.hasCompletedLibraryEntries(backup: Backup): Boolean =
    (backup.backupManga.map { it.reviewId() } + backup.backupAnime.map { it.reviewId() }).any {
        it.checkpointKey() in completed && it.checkpointKey() !in preserved
    }

@Serializable
internal data class ReviewedBackupCheckpointDecision(
    val observation: String?,
    val choice: ReviewedBackupChoice,
)

internal fun ReviewedBackupEntryId.checkpointKey(): String = Buffer().apply {
    for (value in listOf(section.name, scope, key)) {
        val bytes = value.encodeToByteArray()
        writeInt(bytes.size)
        write(bytes)
    }
}.readByteArray().backupHash()

internal fun ByteArray.backupHash(): String = MessageDigest.getInstance("SHA-256").digest(this).toHexString()
