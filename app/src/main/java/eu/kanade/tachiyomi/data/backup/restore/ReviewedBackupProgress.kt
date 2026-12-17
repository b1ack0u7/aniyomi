package eu.kanade.tachiyomi.data.backup.restore

import aniyomi.domain.sync.causal.Stack
import kotlinx.serialization.Serializable

@Serializable
sealed interface ReviewedBackupProgress {
    @Serializable
    data object Applying : ReviewedBackupProgress

    @Serializable
    data class Section(
        val section: ReviewedBackupSection,
        val processed: Int,
        val total: Int,
        val currentTitle: ReviewedBackupEntryId? = null,
    ) : ReviewedBackupProgress

    @Serializable
    data class Libraries(val anime: Library, val manga: Library) : ReviewedBackupProgress

    @Serializable
    data class Library(val section: Section? = null, val complete: Boolean = false)

    @Serializable
    data object Finalizing : ReviewedBackupProgress
}

internal class ReviewedBackupProgressReporter(
    decisions: Map<ReviewedBackupEntryId, ReviewedBackupChoice>,
    private val onProgress: (ReviewedBackupProgress) -> Unit,
) {
    private val totals = decisions.asSequence()
        .filter { (id, choice) ->
            choice == ReviewedBackupChoice.USE_BACKUP ||
                choice == ReviewedBackupChoice.KEEP_DEVICE &&
                id.section.isTitleSection
        }
        .groupingBy { it.key.section }
        .eachCount()
    private val counted = mutableSetOf<ReviewedBackupEntryId>()
    private val processed = mutableMapOf<ReviewedBackupSection, Int>()
    private var libraries: ReviewedBackupProgress.Libraries? = null

    fun startLibraries() {
        val active = ReviewedBackupProgress.Libraries(
            ReviewedBackupProgress.Library(),
            ReviewedBackupProgress.Library(),
        )
        libraries = active
        onProgress(active)
    }

    fun finishLibrary(stack: Stack) {
        updateLibrary(stack) { it.copy(complete = true) }
    }

    fun startSettings() {
        libraries = null
    }

    fun start(id: ReviewedBackupEntryId) {
        report(id.section, id.takeIf { it.section.isTitleSection })
    }

    fun finish(ids: Set<ReviewedBackupEntryId>) {
        val section = ids.first().section
        processed[section] = processed.getOrDefault(section, 0) + ids.count { counted.add(it) }
        report(section)
    }

    private fun report(section: ReviewedBackupSection, currentTitle: ReviewedBackupEntryId? = null) {
        val progress = ReviewedBackupProgress.Section(
            section,
            processed.getOrDefault(section, 0),
            totals.getValue(section),
            currentTitle,
        )
        if (libraries == null) {
            onProgress(progress)
        } else {
            val stack = when (section) {
                ReviewedBackupSection.ANIME, ReviewedBackupSection.ANIME_CATEGORIES -> Stack.ANIME
                ReviewedBackupSection.MANGA, ReviewedBackupSection.MANGA_CATEGORIES -> Stack.MANGA
                else -> error("Expected a library section")
            }
            updateLibrary(stack) { it.copy(section = progress) }
        }
    }

    private fun updateLibrary(
        stack: Stack,
        update: (ReviewedBackupProgress.Library) -> ReviewedBackupProgress.Library,
    ) {
        val current = checkNotNull(libraries)
        val next = when (stack) {
            Stack.ANIME -> current.copy(anime = update(current.anime))
            Stack.MANGA -> current.copy(manga = update(current.manga))
        }
        libraries = next
        onProgress(next)
    }
}

private val ReviewedBackupSection.isTitleSection: Boolean
    get() = this == ReviewedBackupSection.ANIME || this == ReviewedBackupSection.MANGA
