package eu.kanade.tachiyomi.data.backup.restore

import eu.kanade.tachiyomi.data.backup.models.Backup
import eu.kanade.tachiyomi.data.backup.models.BackupAnime
import eu.kanade.tachiyomi.data.backup.models.BackupManga
import eu.kanade.tachiyomi.data.backup.models.isPortableBackupPreference
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.Serializable

internal class ReviewedBackupPublicationPending : IllegalStateException()

internal class RestoreWorkUnavailableException : IllegalStateException()

internal suspend fun <T : Any> awaitRestoreWork(
    timeoutMillis: Long = 10_000,
    read: suspend () -> T,
): T = withTimeoutOrNull(timeoutMillis) { read() } ?: throw RestoreWorkUnavailableException()

internal suspend fun <T : Any> observeRestoreWork(
    states: Flow<T?>,
    isFinished: (T) -> Boolean,
    onUpdate: (T) -> Unit,
): T {
    val initial = awaitRestoreWork { states.filterNotNull().first() }
    onUpdate(initial)
    if (isFinished(initial)) return initial
    return states.map { it ?: throw RestoreWorkUnavailableException() }
        .onEach { onUpdate(it) }
        .first { isFinished(it) }
}

internal enum class ReviewedBackupFailureReason {
    PUBLICATION_PENDING,
    INTERRUPTED,
    ;

    companion object {
        fun fromName(value: String?): ReviewedBackupFailureReason? = entries.firstOrNull { it.name == value }
    }
}

@Serializable
data class ReviewedBackupContents(
    val manga: Int = 0,
    val anime: Int = 0,
    val chapters: Int = 0,
    val episodes: Int = 0,
    val mangaCategories: Int = 0,
    val animeCategories: Int = 0,
    val outsideLibrary: Int = 0,
    val settings: Int = 0,
    val extensions: Int = 0,
) {
    companion object {
        fun from(
            backup: Backup,
            included: Set<ReviewedBackupSection> = ReviewedBackupSection.entries.toSet(),
        ): ReviewedBackupContents {
            val manga = backup.backupManga.takeIf { ReviewedBackupSection.MANGA in included }.orEmpty()
            val anime = backup.backupAnime.takeIf { ReviewedBackupSection.ANIME in included }.orEmpty()
            return ReviewedBackupContents(
                manga = manga.size,
                anime = anime.size,
                chapters = manga.sumOf { it.chapters.size },
                episodes = anime.sumOf { it.episodes.size },
                mangaCategories =
                backup.backupCategories.size.takeIf { ReviewedBackupSection.MANGA_CATEGORIES in included } ?: 0,
                animeCategories =
                backup.backupAnimeCategories.size.takeIf {
                    ReviewedBackupSection.ANIME_CATEGORIES in included
                } ?: 0,
                outsideLibrary = manga.count { !it.favorite } + anime.count { !it.favorite },
                settings =
                (
                    backup.backupPreferences.count { isPortableBackupPreference(it.key) }
                        .takeIf { ReviewedBackupSection.APP_SETTINGS in included } ?: 0
                    ) +
                    (
                        backup.backupSourcePreferences.sumOf { it.prefs.size }.takeIf {
                            ReviewedBackupSection.SOURCE_SETTINGS in
                                included
                        }
                            ?: 0
                        ),
                extensions = backup.backupExtensions.size.takeIf { ReviewedBackupSection.EXTENSIONS in included } ?: 0,
            )
        }
    }
}

data class ReviewedBackupTitleFacts(
    val items: Int,
    val completed: Int,
    val favorite: Boolean,
    val history: Int,
    val tracking: Int,
    val categories: Int,
) {
    companion object {
        fun from(manga: BackupManga) = ReviewedBackupTitleFacts(
            manga.chapters.size,
            manga.chapters.count { it.read },
            manga.favorite,
            manga.history.size,
            manga.tracking.size,
            manga.categories.size,
        )

        fun from(anime: BackupAnime) = ReviewedBackupTitleFacts(
            anime.episodes.size,
            anime.episodes.count { it.seen },
            anime.favorite,
            anime.history.size,
            anime.tracking.size,
            anime.categories.size,
        )
    }
}

data class ReviewedBackupComparison(val device: ReviewedBackupTitleFacts?, val file: ReviewedBackupTitleFacts)

internal fun reviewedTitleComparisons(
    local: Backup,
    incoming: Backup,
): Map<ReviewedBackupEntryId, ReviewedBackupComparison> = buildMap {
    val manga = local.backupManga.associateBy { it.reviewId() }
    val anime = local.backupAnime.associateBy { it.reviewId() }
    incoming.backupManga.forEach { title ->
        put(
            title.reviewId(),
            ReviewedBackupComparison(
                manga[title.reviewId()]?.let(ReviewedBackupTitleFacts::from),
                ReviewedBackupTitleFacts.from(title),
            ),
        )
    }
    incoming.backupAnime.forEach { title ->
        put(
            title.reviewId(),
            ReviewedBackupComparison(
                anime[title.reviewId()]?.let(ReviewedBackupTitleFacts::from),
                ReviewedBackupTitleFacts.from(title),
            ),
        )
    }
}

internal fun reviewedRestoreChoices(
    entries: List<ReviewedBackupEntry>,
    included: Set<ReviewedBackupSection>,
    choices: Map<ReviewedBackupEntryId, ReviewedBackupChoice>,
): Map<ReviewedBackupEntryId, ReviewedBackupChoice> = choices + entries
    .filter { it.section !in included }
    .associate { it.id to ReviewedBackupChoice.SKIP }
