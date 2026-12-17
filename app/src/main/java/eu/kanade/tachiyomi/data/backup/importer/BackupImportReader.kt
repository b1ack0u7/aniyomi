package eu.kanade.tachiyomi.data.backup.importer

import android.content.Context
import android.net.Uri
import aniyomi.domain.sync.causal.BackupImportCategory
import aniyomi.domain.sync.causal.BackupImportEdition
import aniyomi.domain.sync.causal.BackupImportItem
import aniyomi.domain.sync.causal.BackupImportSource
import aniyomi.domain.sync.causal.BackupImportTitle
import aniyomi.domain.sync.causal.Stack
import eu.kanade.tachiyomi.data.backup.BackupEntryType
import eu.kanade.tachiyomi.data.backup.BackupReader
import eu.kanade.tachiyomi.data.backup.models.Backup
import eu.kanade.tachiyomi.data.backup.models.BackupAnime
import eu.kanade.tachiyomi.data.backup.models.BackupCategory
import eu.kanade.tachiyomi.data.backup.models.BackupManga
import kotlinx.serialization.protobuf.ProtoBuf
import okio.Buffer
import okio.BufferedSource
import okio.buffer
import okio.gzip
import java.io.IOException
import java.security.MessageDigest

data class BackupImportOptions(
    val libraryEntries: Boolean = true,
    val categories: Boolean = true,
    val history: Boolean = true,
)

data class DecodedBackupImport(
    val importSourceId: String,
    val isLegacy: Boolean,
    val manga: BackupImportSource,
    val anime: BackupImportSource,
)

/** Decodes an immutable file image; it never invokes the legacy restore or changes application state. */
class BackupImportReader(private val parser: ProtoBuf = ProtoBuf) {
    fun read(
        context: Context,
        uri: Uri,
        options: BackupImportOptions = BackupImportOptions(),
    ): DecodedBackupImport {
        val bytes = context.contentResolver.openInputStream(uri)?.use { it.readBytes() }
            ?: throw IOException("Cannot open backup")
        return read(bytes, options)
    }

    fun read(bytes: ByteArray, options: BackupImportOptions = BackupImportOptions()): DecodedBackupImport {
        val image = bytes.copyOf()
        val sourceId = MessageDigest.getInstance("SHA-256").digest(image).joinToString("") {
            "%02x".format(it.toInt() and 0xff)
        }
        val summary = reader(image).use { it.readSummary() }
        val manga = mutableListOf<BackupManga>()
        val anime = mutableListOf<BackupAnime>()
        reader(image, summary.isLegacy, collectMetadata = false).use { reader ->
            while (true) {
                when (reader.nextEntry()) {
                    BackupEntryType.MANGA -> manga += reader.readMangaEntry()
                    BackupEntryType.ANIME -> anime += reader.readAnimeEntry()
                    null -> break
                }
            }
        }
        return fromBackup(
            summary.metadata.copy(backupManga = manga, backupAnime = anime),
            sourceId,
            options,
            summary.isLegacy,
        )
    }

    internal fun fromBackup(
        backup: Backup,
        sourceId: String,
        options: BackupImportOptions = BackupImportOptions(),
        legacy: Boolean = false,
    ): DecodedBackupImport {
        val manga = backup.backupManga
        val anime = backup.backupAnime
        val mangaWarnings = mutableListOf(EXCLUDED_DATA)
        val animeWarnings = mutableListOf(EXCLUDED_DATA)
        val mangaCategories = categories(backup.backupCategories, options, mangaWarnings)
        val animeCategories = categories(backup.backupAnimeCategories, options, animeWarnings)
        val parents = anime.filter { it.id != null }.groupBy { it.id }
        val mangaSourceNames = backup.backupSources.groupBy { it.sourceId }
        val animeSourceNames = backup.backupAnimeSources.groupBy { it.sourceId }
        return DecodedBackupImport(
            importSourceId = sourceId,
            isLegacy = legacy,
            manga = BackupImportSource(
                importSourceId = sourceId,
                stack = Stack.MANGA,
                titles = if (options.libraryEntries || options.history) {
                    manga.filter { options.libraryEntries || it.history.isNotEmpty() }.map { title ->
                        val memberships = memberships(title.categories, mangaCategories, title.title, mangaWarnings)
                        BackupImportTitle(
                            sourceId = title.source,
                            url = title.url,
                            name = title.title,
                            favorite = title.favorite,
                            items = mangaItems(title, options),
                            categories = memberships.first,
                            sourceName = mangaSourceNames[title.source]?.map { it.name }?.distinct()?.singleOrNull()
                                ?.takeIf { it.isNotBlank() } ?: "Source ${title.source}",
                            includeCategories = memberships.second && options.libraryEntries,
                            includeFavorite = options.libraryEntries,
                            includeSeason = false,
                        )
                    }
                } else {
                    emptyList()
                },
                categories = mangaCategories.map { it.second },
                exclusions = mangaWarnings.distinct(),
                categoriesPresent = options.categories && mangaCategories.isNotEmpty(),
                seasonsPresent = false,
            ),
            anime = BackupImportSource(
                importSourceId = sourceId,
                stack = Stack.ANIME,
                titles = if (options.libraryEntries || options.history) {
                    anime.filter { options.libraryEntries || it.history.isNotEmpty() }.map { title ->
                        val memberships = memberships(title.categories, animeCategories, title.title, animeWarnings)
                        val parent = title.parentId?.let { id ->
                            parents[id]?.map { BackupImportEdition(it.source, it.url) }?.distinct()?.singleOrNull()
                        }
                        val validParent = title.parentId == null || parent != null
                        if (!validParent) animeWarnings += "${title.title}: missing or ambiguous season parent"
                        BackupImportTitle(
                            sourceId = title.source,
                            url = title.url,
                            name = title.title,
                            favorite = title.favorite,
                            items = animeItems(title, options),
                            categories = memberships.first,
                            parent = parent,
                            seasonNumber = title.seasonNumber.takeIf { it.isFinite() && it >= 0 }?.toString(),
                            seasonOrder = title.seasonSourceOrder,
                            sourceName = animeSourceNames[title.source]?.map { it.name }?.distinct()?.singleOrNull()
                                ?.takeIf { it.isNotBlank() } ?: "Source ${title.source}",
                            includeCategories = memberships.second && options.libraryEntries,
                            includeFavorite = options.libraryEntries,
                            includeSeason = validParent && options.libraryEntries,
                        )
                    }
                } else {
                    emptyList()
                },
                categories = animeCategories.map { it.second },
                exclusions = animeWarnings.distinct(),
                categoriesPresent = options.categories && animeCategories.isNotEmpty(),
                seasonsPresent = options.libraryEntries &&
                    anime.any {
                        it.parentId != null || it.seasonNumber >= 0 || it.seasonSourceOrder != 0L
                    },
            ),
        )
    }

    private fun reader(image: ByteArray, legacy: Boolean = false, collectMetadata: Boolean = true): BackupReader {
        var source: BufferedSource = Buffer().write(image)
        try {
            if (source.request(2) && source.peek().readShort().toInt() == 0x1f8b) source = source.gzip().buffer()
            source.require(1)
            return BackupReader(source, parser, legacy, collectMetadata)
        } catch (e: Exception) {
            source.close()
            throw e
        }
    }

    private fun categories(
        categories: List<BackupCategory>,
        options: BackupImportOptions,
        warnings: MutableList<String>,
    ): List<Pair<Long, BackupImportCategory>> {
        if (!options.categories) return emptyList()
        if (categories.groupBy { it.order }.any { it.value.size > 1 }) {
            warnings += "Ambiguous category order references are excluded from membership import"
        }
        return categories.mapIndexed { index, category ->
            category.order to BackupImportCategory(index + 1L, category.name, category.order)
        }
    }

    private fun memberships(
        orders: List<Long>,
        categories: List<Pair<Long, BackupImportCategory>>,
        title: String,
        warnings: MutableList<String>,
    ): Pair<List<Long>, Boolean> {
        if (categories.isEmpty()) return emptyList<Long>() to false
        val byOrder = categories.groupBy({ it.first }, { it.second.id })
        val complete = orders.all { byOrder[it]?.size == 1 }
        if (!complete) warnings += "$title: missing or ambiguous category references; memberships are excluded"
        return orders.mapNotNull { byOrder[it]?.singleOrNull() }.distinct() to complete
    }

    private fun mangaItems(title: BackupManga, options: BackupImportOptions): List<BackupImportItem> {
        val history = if (options.history) title.history.groupBy { it.url } else emptyMap()
        val items = title.chapters.filter { options.libraryEntries || it.url in history }.map {
            BackupImportItem(
                url = it.url,
                name = it.name,
                completed = it.read,
                bookmark = it.bookmark,
                position = it.lastPageRead,
                historyUtcMs = history[it.url].orEmpty().map { entry -> entry.lastRead }.distinct(),
                includeProgress = options.libraryEntries,
                catalogAvailable = it.catalogAvailable,
            )
        }
        val known = title.chapters.mapTo(mutableSetOf()) { it.url }
        return items + history.filterKeys { it !in known }.map { (url, entries) ->
            BackupImportItem(
                url = url,
                name = entries.firstNotNullOfOrNull { it.chapter?.takeIf { child -> child.url == url }?.name } ?: url,
                completed = false,
                bookmark = false,
                position = 0,
                historyUtcMs = entries.map { it.lastRead }.distinct(),
                includeProgress = false,
                catalogAvailable = entries.firstNotNullOfOrNull { it.chapter?.catalogAvailable } ?: true,
            )
        }
    }

    private fun animeItems(title: BackupAnime, options: BackupImportOptions): List<BackupImportItem> {
        val history = if (options.history) title.history.groupBy { it.url } else emptyMap()
        val items = title.episodes.filter { options.libraryEntries || it.url in history }.map {
            BackupImportItem(
                url = it.url,
                name = it.name,
                completed = it.seen,
                bookmark = it.bookmark,
                position = it.lastSecondSeen,
                filler = it.fillermark.takeIf { options.libraryEntries },
                historyUtcMs = history[it.url].orEmpty().map { entry -> entry.lastRead }.distinct(),
                includeProgress = options.libraryEntries,
                catalogAvailable = it.catalogAvailable,
            )
        }
        val known = title.episodes.mapTo(mutableSetOf()) { it.url }
        return items + history.filterKeys { it !in known }.map { (url, entries) ->
            BackupImportItem(
                url = url,
                name = entries.firstNotNullOfOrNull { it.episode?.takeIf { child -> child.url == url }?.name } ?: url,
                completed = false,
                bookmark = false,
                position = 0,
                historyUtcMs = entries.map { it.lastRead }.distinct(),
                includeProgress = false,
                catalogAvailable = entries.firstNotNullOfOrNull { it.episode?.catalogAvailable } ?: true,
            )
        }
    }

    private companion object {
        const val EXCLUDED_DATA =
            "Settings, credentials, accounts, devices, trackers, extensions, files and durations are excluded"
    }
}
