package eu.kanade.tachiyomi.data.backup.restore

import android.content.Context
import eu.kanade.domain.sync.LibrarySyncPlatform
import eu.kanade.domain.sync.LibrarySyncRestoreCut
import eu.kanade.tachiyomi.data.backup.cloud.CloudBackupCodec
import eu.kanade.tachiyomi.data.backup.cloud.CloudBackupComponentRef
import eu.kanade.tachiyomi.data.backup.cloud.CloudBackupKind
import eu.kanade.tachiyomi.data.backup.cloud.CloudBackupRead
import eu.kanade.tachiyomi.data.backup.cloud.ref
import eu.kanade.tachiyomi.data.backup.create.BackupCreator
import eu.kanade.tachiyomi.data.backup.create.BackupOptions
import eu.kanade.tachiyomi.data.backup.models.Backup
import eu.kanade.tachiyomi.data.backup.models.BackupAnime
import eu.kanade.tachiyomi.data.backup.models.BackupManga
import kotlinx.serialization.Serializable
import kotlinx.serialization.protobuf.ProtoBuf
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.get

@Serializable
internal data class ReviewedBackupPublication(
    val cut: LibrarySyncRestoreCut,
    val selection: ReviewedBackupPublicationSelection? = null,
    val requiresReview: Set<CloudBackupComponentRef> = emptySet(),
    val capturePending: Boolean = false,
    val createdAt: Long = 0L,
)

@Serializable
internal data class ReviewedBackupPublicationSelection(
    val entries: Set<ReviewedBackupEntryId>,
    val options: BackupOptions,
    val components: List<Version>,
    val permissionGenerations: Map<CloudBackupKind, String> = emptyMap(),
) {
    @Serializable
    data class Version(
        val ref: CloudBackupComponentRef,
        val localHash: String,
        val reviewedCloudBlocks: List<String>? = null,
        val cloudReviewed: Boolean = false,
    )

    suspend fun capture(context: Context): Backup {
        val targets = Backup(
            backupManga = entries.filter { it.section == ReviewedBackupSection.MANGA }.map {
                BackupManga(source = it.scope.toLong(), url = it.key)
            },
            backupAnime = entries.filter { it.section == ReviewedBackupSection.ANIME }.map {
                BackupAnime(source = it.scope.toLong(), url = it.key)
            },
        )
        return BackupCreator(context, isAutoBackup = false).captureForReview(targets, options)
    }

    suspend fun captureVersions(
        context: Context,
        read: CloudBackupRead? = null,
        supportsExtensionStore: Boolean = LibrarySyncPlatform.cloudBackup()?.supportsExtensionStore ?: false,
    ): ReviewedBackupPublicationSelection {
        val codec = CloudBackupCodec(
            Injekt.get<ProtoBuf>(),
            supportsExtensionStore = supportsExtensionStore,
        )
        val components = codec.encodeRestored(capture(context), options, entries).map {
            Version(it.ref, it.payload.backupHash(), read?.observed?.get(it.kind to it.key), read != null)
        }
        return copy(components = components)
    }

    companion object {
        fun forRestore(
            plan: ReviewedBackupPlan,
            accepted: Set<ReviewedBackupEntryId>,
            read: CloudBackupRead?,
        ): ReviewedBackupPublicationSelection {
            val anime = plan.payload.backupAnime.filter { it.reviewId() in accepted }
            val manga = plan.payload.backupManga.filter { it.reviewId() in accepted }
            val sections = accepted.mapTo(hashSetOf()) { it.section }
            val options = BackupOptions(
                libraryEntries = anime.isNotEmpty() || manga.isNotEmpty(),
                categories = true,
                chapters = anime.any { it.episodes.isNotEmpty() } || manga.any { it.chapters.isNotEmpty() },
                history = anime.any { it.history.isNotEmpty() } || manga.any { it.history.isNotEmpty() },
                tracking = anime.any { it.tracking.isNotEmpty() } || manga.any { it.tracking.isNotEmpty() },
                appSettings = ReviewedBackupSection.APP_SETTINGS in sections,
                sourceSettings = ReviewedBackupSection.SOURCE_SETTINGS in sections,
                extensionRepoSettings = ReviewedBackupSection.ANIME_EXTENSION_REPOS in sections ||
                    ReviewedBackupSection.MANGA_EXTENSION_REPOS in sections,
                customButton = ReviewedBackupSection.CUSTOM_BUTTONS in sections,
                privateSettings = plan.identity.includePrivateSettings,
                extensions = plan.identity.includeExtensions && ReviewedBackupSection.EXTENSIONS in sections,
            )
            return ReviewedBackupPublicationSelection(
                accepted,
                options,
                emptyList(),
                read?.permissionGenerations.orEmpty(),
            )
        }
    }
}
