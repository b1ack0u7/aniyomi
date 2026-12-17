package eu.kanade.tachiyomi.data.backup.cloud

import android.content.Context
import android.net.Uri
import eu.kanade.tachiyomi.data.backup.BackupFileValidator
import eu.kanade.tachiyomi.data.backup.BackupWriter
import eu.kanade.tachiyomi.data.backup.create.BackupOptions
import eu.kanade.tachiyomi.data.backup.models.Backup
import eu.kanade.tachiyomi.data.backup.restore.ReviewedBackupEntryId
import eu.kanade.tachiyomi.data.backup.restore.ReviewedBackupPlan
import eu.kanade.tachiyomi.data.backup.restore.ReviewedBackupPublication
import eu.kanade.tachiyomi.data.backup.restore.ReviewedBackupPublicationSelection
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.Transient
import kotlinx.serialization.protobuf.ProtoBuf
import okio.buffer
import okio.gzip
import okio.sink
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.get
import java.time.Instant

internal interface CloudBackupService {
    val supportsExtensionStore: Boolean get() = false
    suspend fun syncSettings(
        isCurrent: () -> Boolean,
        resolution: CloudSettingsResolution? = null,
    ): CloudSettingsSyncStatus
    suspend fun create(options: BackupOptions): CloudBackupCopy
    suspend fun list(): CloudBackupOverview
    suspend fun read(copyId: String?, privateSettings: Boolean, extensions: Boolean): CloudBackupRead
    suspend fun validate(read: CloudBackupRead)
    suspend fun publishRestored(
        plan: ReviewedBackupPlan,
        accepted: Set<ReviewedBackupEntryId>,
        read: CloudBackupRead?,
    )
    suspend fun publishRestored(
        publication: ReviewedBackupPublication,
        isCurrent: () -> Boolean,
    ): Set<CloudBackupComponentRef>
    fun ownsRestore(publication: ReviewedBackupPublication): Boolean
    suspend fun reviewRestored(publication: ReviewedBackupPublication): List<CloudBackupRestoredReview>
    suspend fun setDaily(enabled: Boolean)
    suspend fun revokePrivateSettings()
    suspend fun revokeExtensions()
}

internal data class CloudBackupRestoredReview(
    val ref: CloudBackupComponentRef,
    val label: String,
    val localChanged: Boolean,
    val cloudChanged: Boolean,
    val version: ReviewedBackupPublicationSelection.Version?,
    val permissionGeneration: String?,
)

internal data class CloudBackupOverview(
    val copies: List<CloudBackupCopy>,
    val daily: Boolean,
    val privateSettings: Boolean,
    val extensions: Boolean,
)

internal data class CloudBackupCopy(val id: String, val createdAt: Instant)

internal class CloudBackupConflict : IllegalStateException("A cloud component changed on another installation")

internal fun shouldPublishBackupComponent(
    local: List<String>,
    cloud: List<String>?,
    baseline: List<String>?,
    reviewed: List<String>?,
): Boolean = when {
    cloud == local -> false
    cloud == null || cloud == baseline || cloud == reviewed -> true
    reviewed == null && local == baseline -> false
    else -> throw CloudBackupConflict()
}

@Serializable
internal class CloudBackupRead(
    @Transient val backup: Backup = Backup(),
    val id: String?,
    val identity: String,
    val includePrivateSettings: Boolean,
    val includeExtensions: Boolean,
    val observed: Map<Pair<CloudBackupKind, String>, List<String>> = emptyMap(),
    val permissionGenerations: Map<CloudBackupKind, String> = emptyMap(),
)

internal suspend fun CloudBackupService.download(
    context: Context,
    copyId: String,
    uri: Uri,
    privateSettings: Boolean,
    extensions: Boolean,
) = withContext(Dispatchers.IO) {
    val read = read(copyId, privateSettings, extensions)
    validate(read)
    val resolver = context.contentResolver
    try {
        val stream = checkNotNull(resolver.openOutputStream(uri, "wt"))
        stream.sink().gzip().buffer().use { sink ->
            val writer = BackupWriter(sink, Injekt.get<ProtoBuf>())
            read.backup.backupAnime.forEach(writer::writeAnimeEntry)
            read.backup.backupManga.forEach(writer::writeEntry)
            writer.writeMetadata(read.backup.copy(backupManga = emptyList(), backupAnime = emptyList()))
            check(!writer.isEmpty)
        }
        BackupFileValidator(context).validate(uri, reviewable = true)
        validate(read)
    } catch (error: Exception) {
        runCatching { resolver.delete(uri, null, null) }
        throw error
    }
}
