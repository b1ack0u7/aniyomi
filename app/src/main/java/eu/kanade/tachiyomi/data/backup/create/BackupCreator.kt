package eu.kanade.tachiyomi.data.backup.create

import android.content.Context
import android.net.Uri
import com.hippo.unifile.UniFile
import eu.kanade.tachiyomi.BuildConfig
import eu.kanade.tachiyomi.data.backup.BackupFileValidator
import eu.kanade.tachiyomi.data.backup.BackupWriter
import eu.kanade.tachiyomi.data.backup.create.creators.AnimeBackupCreator
import eu.kanade.tachiyomi.data.backup.create.creators.AnimeCategoriesBackupCreator
import eu.kanade.tachiyomi.data.backup.create.creators.AnimeExtensionStoreBackupCreator
import eu.kanade.tachiyomi.data.backup.create.creators.AnimeSourcesBackupCreator
import eu.kanade.tachiyomi.data.backup.create.creators.CustomButtonBackupCreator
import eu.kanade.tachiyomi.data.backup.create.creators.ExtensionsBackupCreator
import eu.kanade.tachiyomi.data.backup.create.creators.MangaBackupCreator
import eu.kanade.tachiyomi.data.backup.create.creators.MangaCategoriesBackupCreator
import eu.kanade.tachiyomi.data.backup.create.creators.MangaExtensionStoreBackupCreator
import eu.kanade.tachiyomi.data.backup.create.creators.MangaSourcesBackupCreator
import eu.kanade.tachiyomi.data.backup.create.creators.PreferenceBackupCreator
import eu.kanade.tachiyomi.data.backup.models.Backup
import eu.kanade.tachiyomi.data.backup.models.BackupAnime
import eu.kanade.tachiyomi.data.backup.models.BackupCategoryLayout
import eu.kanade.tachiyomi.data.backup.models.BackupCustomButtons
import eu.kanade.tachiyomi.data.backup.models.BackupExtension
import eu.kanade.tachiyomi.data.backup.models.BackupExtensionStore
import eu.kanade.tachiyomi.data.backup.models.BackupManga
import eu.kanade.tachiyomi.data.backup.models.BackupPreference
import eu.kanade.tachiyomi.data.backup.models.BackupSourcePreferences
import kotlinx.serialization.protobuf.ProtoBuf
import logcat.LogPriority
import okio.BufferedSink
import okio.buffer
import okio.gzip
import okio.sink
import tachiyomi.core.common.i18n.stringResource
import tachiyomi.core.common.util.system.logcat
import tachiyomi.domain.backup.service.BackupPreferences
import tachiyomi.domain.entries.anime.model.Anime
import tachiyomi.domain.entries.manga.model.Manga
import tachiyomi.domain.items.chapter.model.Chapter
import tachiyomi.domain.items.episode.model.Episode
import tachiyomi.i18n.MR
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.get
import java.io.FileOutputStream
import java.text.SimpleDateFormat
import java.time.Instant
import java.util.Date
import java.util.Locale

class BackupCreator(
    private val context: Context,
    private val isAutoBackup: Boolean,

    private val parser: ProtoBuf = Injekt.get(),
    private val backupPreferences: BackupPreferences = Injekt.get(),

    private val animeCategoriesBackupCreator: AnimeCategoriesBackupCreator = AnimeCategoriesBackupCreator(),
    private val mangaCategoriesBackupCreator: MangaCategoriesBackupCreator = MangaCategoriesBackupCreator(),
    private val animeBackupCreator: AnimeBackupCreator = AnimeBackupCreator(),
    private val mangaBackupCreator: MangaBackupCreator = MangaBackupCreator(),
    private val preferenceBackupCreator: PreferenceBackupCreator = PreferenceBackupCreator(),
    private val animeExtensionStoreBackupCreator: AnimeExtensionStoreBackupCreator = AnimeExtensionStoreBackupCreator(),
    private val mangaExtensionStoreBackupCreator: MangaExtensionStoreBackupCreator = MangaExtensionStoreBackupCreator(),
    private val customButtonBackupCreator: CustomButtonBackupCreator = CustomButtonBackupCreator(),
    private val animeSourcesBackupCreator: AnimeSourcesBackupCreator = AnimeSourcesBackupCreator(),
    private val mangaSourcesBackupCreator: MangaSourcesBackupCreator = MangaSourcesBackupCreator(),
    private val extensionsBackupCreator: ExtensionsBackupCreator = ExtensionsBackupCreator(context),
    private val backupFileValidator: BackupFileValidator = BackupFileValidator(context),
) {

    suspend fun backup(uri: Uri, options: BackupOptions): String {
        var file: UniFile? = null
        try {
            file = if (isAutoBackup) {
                // Get dir of file and create
                val dir = UniFile.fromUri(context, uri)
                // Delete older backups
                dir?.listFiles { _, filename -> FILENAME_REGEX.matches(filename) }
                    .orEmpty()
                    .sortedByDescending { it.name }
                    .drop(MAX_AUTO_BACKUPS - 1)
                    .forEach { it.delete() }
                // Create new file to place backup
                dir?.createFile(getFilename())
            } else {
                UniFile.fromUri(context, uri)
            }

            if (file == null || !file.isFile) {
                throw IllegalStateException(context.stringResource(MR.strings.create_backup_file_error))
            }

            file.openOutputStream()
                .also {
                    // Force overwrite old file
                    (it as? FileOutputStream)?.channel?.truncate(0)
                }
                .sink().gzip().buffer().use { sink ->
                    if (!writeBackup(sink, options)) {
                        throw IllegalStateException(context.stringResource(MR.strings.empty_backup_error))
                    }
                }
            val fileUri = file.uri

            // Make sure it's a valid backup file
            backupFileValidator.validate(fileUri)

            if (isAutoBackup) {
                backupPreferences.lastAutoBackupTimestamp().set(Instant.now().toEpochMilli())
            }

            return fileUri.toString()
        } catch (e: Exception) {
            logcat(LogPriority.ERROR, e)
            file?.delete()
            throw e
        }
    }

    suspend fun writeBackup(sink: BufferedSink, options: BackupOptions): Boolean {
        val writer = BackupWriter(sink, parser)
        val (animeCategories, mangaCategories) = categoryLayouts(options)
        val animeSourceIds = mutableSetOf<Long>()
        val mangaSourceIds = mutableSetOf<Long>()
        animeBackupCreator(options).collect {
            writer.writeAnimeEntry(it.copy(categories = animeCategories.orders(it.categories)))
            animeSourceIds.add(it.source)
        }
        mangaBackupCreator(options).collect {
            writer.writeEntry(it.copy(categories = mangaCategories.orders(it.categories)))
            mangaSourceIds.add(it.source)
        }
        writer.writeMetadata(captureMetadata(options, animeSourceIds, mangaSourceIds, animeCategories, mangaCategories))
        return !writer.isEmpty
    }

    internal suspend fun captureForCloud(options: BackupOptions): Backup {
        val (animeCategories, mangaCategories) = categoryLayouts(options)
        val anime = mutableListOf<BackupAnime>()
        val manga = mutableListOf<BackupManga>()
        animeBackupCreator(options).collect { anime += it.copy(categories = animeCategories.orders(it.categories)) }
        mangaBackupCreator(options).collect { manga += it.copy(categories = mangaCategories.orders(it.categories)) }
        return captureMetadata(
            options,
            anime.map { it.source }.toSet(),
            manga.map { it.source }.toSet(),
            animeCategories,
            mangaCategories,
        ).copy(backupAnime = anime, backupManga = manga)
    }

    internal suspend fun captureForReview(incoming: Backup, options: BackupOptions): Backup {
        val (animeCategories, mangaCategories) = categoryLayouts(options)
        return captureMetadata(
            options = options,
            animeSourceIds = emptySet(),
            mangaSourceIds = emptySet(),
            animeCategories = animeCategories,
            mangaCategories = mangaCategories,
            reviewExtensionPackages = incoming.backupExtensions.map { it.pkgName },
        ).copy(
            backupAnime = animeBackupCreator.captureMatches(incoming.backupAnime, options).map {
                it.copy(categories = animeCategories.orders(it.categories))
            },
            backupManga = mangaBackupCreator.captureMatches(incoming.backupManga, options).map {
                it.copy(categories = mangaCategories.orders(it.categories))
            },
        )
    }

    internal suspend fun captureForReview(entry: Anime?, children: List<Episode>, categories: Boolean): BackupAnime? =
        entry?.let { animeBackupCreator.captureCurrent(it, children, categories) }

    internal suspend fun captureForReview(entry: Manga?, children: List<Chapter>, categories: Boolean): BackupManga? =
        entry?.let { mangaBackupCreator.captureCurrent(it, children, categories) }

    private suspend fun captureMetadata(
        options: BackupOptions,
        animeSourceIds: Set<Long>,
        mangaSourceIds: Set<Long>,
        animeCategories: BackupCategoryLayout,
        mangaCategories: BackupCategoryLayout,
        reviewExtensionPackages: Collection<String>? = null,
    ) = Backup(
        backupCategories = mangaCategories.categories,
        backupSources = mangaSourcesBackupCreator(mangaSourceIds),
        backupPreferences = backupAppPreferences(options),
        backupSourcePreferences = backupSourcePreferences(options),
        backupMangaExtensionRepo = backupMangaExtensionRepos(options),
        isLegacy = false,
        backupAnimeCategories = animeCategories.categories,
        backupAnimeSources = animeSourcesBackupCreator(animeSourceIds),
        backupExtensions = backupExtensions(options, reviewExtensionPackages),
        backupAnimeExtensionRepo = backupAnimeExtensionRepos(options),
        backupCustomButton = backupCustomButtons(options),
    )

    private suspend fun categoryLayouts(options: BackupOptions) =
        BackupCategoryLayout(if (options.categories) animeCategoriesBackupCreator() else emptyList()) to
            BackupCategoryLayout(if (options.categories) mangaCategoriesBackupCreator() else emptyList())

    private fun backupAppPreferences(options: BackupOptions): List<BackupPreference> {
        if (!options.appSettings) return emptyList()

        return preferenceBackupCreator.createApp(includePrivatePreferences = options.privateSettings)
    }

    private suspend fun backupAnimeExtensionRepos(options: BackupOptions): List<BackupExtensionStore> {
        if (!options.extensionRepoSettings) return emptyList()

        return animeExtensionStoreBackupCreator()
    }

    private suspend fun backupMangaExtensionRepos(options: BackupOptions): List<BackupExtensionStore> {
        if (!options.extensionRepoSettings) return emptyList()

        return mangaExtensionStoreBackupCreator()
    }

    private suspend fun backupCustomButtons(options: BackupOptions): List<BackupCustomButtons> {
        if (!options.customButton) return emptyList()

        return customButtonBackupCreator()
    }

    private suspend fun backupSourcePreferences(options: BackupOptions): List<BackupSourcePreferences> {
        if (!options.sourceSettings) return emptyList()

        return preferenceBackupCreator.createSource(includePrivatePreferences = options.privateSettings)
    }

    private suspend fun backupExtensions(
        options: BackupOptions,
        reviewExtensionPackages: Collection<String>? = null,
    ): List<BackupExtension> {
        if (!options.extensions) return emptyList()
        if (reviewExtensionPackages != null) {
            return extensionsBackupCreator.captureForReview(reviewExtensionPackages)
        }
        return extensionsBackupCreator()
    }

    companion object {
        private const val MAX_AUTO_BACKUPS: Int = 4
        private val FILENAME_REGEX = """${BuildConfig.APPLICATION_ID}_\d{4}-\d{2}-\d{2}_\d{2}-\d{2}.tachibk""".toRegex()

        fun getFilename(): String {
            val date = SimpleDateFormat("yyyy-MM-dd_HH-mm", Locale.ENGLISH).format(Date())
            return "${BuildConfig.APPLICATION_ID}_$date.tachibk"
        }
    }
}
