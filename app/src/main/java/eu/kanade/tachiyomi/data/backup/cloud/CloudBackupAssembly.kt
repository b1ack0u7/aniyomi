package eu.kanade.tachiyomi.data.backup.cloud

import eu.kanade.tachiyomi.data.backup.models.Backup
import eu.kanade.tachiyomi.data.backup.models.BackupAnime
import eu.kanade.tachiyomi.data.backup.models.BackupAnimeHistory
import eu.kanade.tachiyomi.data.backup.models.BackupAnimeSource
import eu.kanade.tachiyomi.data.backup.models.BackupAnimeTracking
import eu.kanade.tachiyomi.data.backup.models.BackupCategory
import eu.kanade.tachiyomi.data.backup.models.BackupCategoryLayout
import eu.kanade.tachiyomi.data.backup.models.BackupChapter
import eu.kanade.tachiyomi.data.backup.models.BackupCustomButtons
import eu.kanade.tachiyomi.data.backup.models.BackupEpisode
import eu.kanade.tachiyomi.data.backup.models.BackupExtension
import eu.kanade.tachiyomi.data.backup.models.BackupExtensionStore
import eu.kanade.tachiyomi.data.backup.models.BackupHistory
import eu.kanade.tachiyomi.data.backup.models.BackupManga
import eu.kanade.tachiyomi.data.backup.models.BackupPreference
import eu.kanade.tachiyomi.data.backup.models.BackupSource
import eu.kanade.tachiyomi.data.backup.models.BackupSourcePreferences
import eu.kanade.tachiyomi.data.backup.models.BackupTracking

internal class CloudBackupAssembly {
    private class Manga {
        var entry: BackupManga? = null
        val chapters = mutableListOf<BackupChapter>()
        val history = mutableListOf<BackupHistory>()
        val tracks = mutableListOf<BackupTracking>()
    }

    private class Anime {
        var entry: BackupAnime? = null
        var season: BackupAnime? = null
        val episodes = mutableListOf<BackupEpisode>()
        val history = mutableListOf<BackupAnimeHistory>()
        val tracks = mutableListOf<BackupAnimeTracking>()
    }

    private val manga = linkedMapOf<Pair<Long, String>, Manga>()
    private val anime = linkedMapOf<Pair<Long, String>, Anime>()
    private val mangaCategories = mutableListOf<BackupCategory>()
    private val animeCategories = mutableListOf<BackupCategory>()
    private val mangaSources = mutableListOf<BackupSource>()
    private val animeSources = mutableListOf<BackupAnimeSource>()
    private val preferences = mutableListOf<BackupPreference>()
    private val sourcePreferences = mutableListOf<BackupSourcePreferences>()
    private val mangaStores = mutableListOf<BackupExtensionStore>()
    private val animeStores = mutableListOf<BackupExtensionStore>()
    private val buttons = mutableListOf<BackupCustomButtons>()
    private val extensions = mutableListOf<BackupExtension>()

    fun add(kind: CloudBackupKind, section: Backup) {
        section.backupManga.singleOrNull()?.let { part ->
            val target = manga.getOrPut(part.source to part.url, ::Manga)
            when (kind) {
                CloudBackupKind.MANGA_ENTRY -> target.entry = part
                CloudBackupKind.MANGA_ITEM -> target.chapters += part.chapters.single()
                CloudBackupKind.MANGA_TRACKING -> target.tracks += part.tracking.single()
                CloudBackupKind.MANGA_ACTIVITY -> target.history += part.history.single()
                else -> error("Invalid manga backup section")
            }
        }
        section.backupAnime.singleOrNull()?.let { part ->
            val target = anime.getOrPut(part.source to part.url, ::Anime)
            when (kind) {
                CloudBackupKind.ANIME_ENTRY -> target.entry = part
                CloudBackupKind.ANIME_ITEM -> target.episodes += part.episodes.single()
                CloudBackupKind.ANIME_TRACKING -> target.tracks += part.tracking.single()
                CloudBackupKind.ANIME_ACTIVITY -> target.history += part.history.single()
                CloudBackupKind.ANIME_SEASON -> target.season = part
                else -> error("Invalid anime backup section")
            }
        }
        mangaCategories += section.backupCategories
        animeCategories += section.backupAnimeCategories
        mangaSources += section.backupSources
        animeSources += section.backupAnimeSources
        preferences += section.backupPreferences
        sourcePreferences += section.backupSourcePreferences
        mangaStores += section.backupMangaExtensionRepo
        animeStores += section.backupAnimeExtensionRepo
        buttons += section.backupCustomButton
        extensions += section.backupExtensions
    }

    fun backup(): Backup {
        val mangaLayout = BackupCategoryLayout(mangaCategories)
        val animeLayout = BackupCategoryLayout(animeCategories)
        return Backup(
            isLegacy = false,
            backupManga = manga.values.mapNotNull { title ->
                title.entry?.copy(
                    chapters = title.chapters.sortedWith(compareBy(BackupChapter::sourceOrder, BackupChapter::url)),
                    categories = mangaLayout.orders(title.entry!!.categories),
                    tracking = title.tracks.sortedBy { it.syncId },
                    history = title.history.sortedBy { it.url },
                )
            },
            backupAnime = anime.values.mapNotNull { title ->
                val entry = title.entry ?: return@mapNotNull null
                val season = title.season
                entry.copy(
                    episodes = title.episodes.sortedWith(compareBy(BackupEpisode::sourceOrder, BackupEpisode::url)),
                    categories = animeLayout.orders(entry.categories),
                    tracking = title.tracks.sortedBy { it.syncId },
                    history = title.history.sortedBy { it.url },
                    id = season?.id,
                    parentId = season?.parentId,
                    seasonFlags = season?.seasonFlags ?: entry.seasonFlags,
                    seasonNumber = season?.seasonNumber ?: entry.seasonNumber,
                    seasonSourceOrder = season?.seasonSourceOrder ?: entry.seasonSourceOrder,
                    fetchType = season?.fetchType ?: entry.fetchType,
                )
            },
            backupCategories = mangaLayout.categories,
            backupAnimeCategories = animeLayout.categories,
            backupSources = mangaSources.sortedBy { it.sourceId },
            backupAnimeSources = animeSources.sortedBy { it.sourceId },
            backupPreferences = preferences.sortedBy { it.key }.also { values ->
                require(values.distinctBy { it.key }.size == values.size)
            },
            backupSourcePreferences = sourcePreferences.groupBy { it.sourceKey }.map { (source, groups) ->
                val values = groups.flatMap { it.prefs }.sortedBy { it.key }
                require(values.distinctBy { it.key }.size == values.size)
                BackupSourcePreferences(source, values)
            },
            backupMangaExtensionRepo = mangaStores.sortedBy { it.indexUrl },
            backupAnimeExtensionRepo = animeStores.sortedBy { it.indexUrl },
            backupCustomButton = buttons.sortedBy { it.sortIndex },
            backupExtensions = extensions.sortedBy { it.pkgName },
        )
    }
}
