package eu.kanade.tachiyomi.data.backup.restore

import aniyomi.domain.sync.causal.Stack
import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test

class ReviewedBackupProgressTest {
    @Test
    fun `both library sections keep their own progress until settings start`() {
        val anime = ReviewedBackupSection.ANIME.id("anime")
        val manga = ReviewedBackupSection.MANGA.id("manga")
        val settings = ReviewedBackupSection.APP_SETTINGS.id("settings")
        val events = mutableListOf<ReviewedBackupProgress>()
        val reporter = ReviewedBackupProgressReporter(
            listOf(anime, manga, settings).associateWith { ReviewedBackupChoice.USE_BACKUP },
            events::add,
        )

        reporter.startLibraries()
        reporter.start(anime)
        reporter.start(manga)
        reporter.finish(setOf(anime))
        reporter.finishLibrary(Stack.ANIME)
        events.last() shouldBe ReviewedBackupProgress.Libraries(
            anime = ReviewedBackupProgress.Library(
                ReviewedBackupProgress.Section(anime.section, 1, 1),
                complete = true,
            ),
            manga = ReviewedBackupProgress.Library(ReviewedBackupProgress.Section(manga.section, 0, 1, manga)),
        )
        reporter.finish(setOf(manga))
        reporter.finishLibrary(Stack.MANGA)
        reporter.startSettings()
        reporter.start(settings)
        events.last() shouldBe ReviewedBackupProgress.Section(settings.section, 0, 1)
    }

    @Test
    fun `titles kept on device are work but skipped titles are not`() {
        val anime = ReviewedBackupSection.ANIME
        val useBackup = anime.id("use")
        val keepDevice = anime.id("keep")
        val skip = anime.id("skip")
        val events = mutableListOf<ReviewedBackupProgress>()
        val reporter = ReviewedBackupProgressReporter(
            mapOf(
                useBackup to ReviewedBackupChoice.USE_BACKUP,
                keepDevice to ReviewedBackupChoice.KEEP_DEVICE,
                skip to ReviewedBackupChoice.SKIP,
            ),
            events::add,
        )

        reporter.start(useBackup)
        reporter.finish(setOf(useBackup))
        reporter.start(keepDevice)
        reporter.finish(setOf(keepDevice))

        events shouldBe listOf(
            ReviewedBackupProgress.Section(anime, 0, 2, useBackup),
            ReviewedBackupProgress.Section(anime, 1, 2),
            ReviewedBackupProgress.Section(anime, 1, 2, keepDevice),
            ReviewedBackupProgress.Section(anime, 2, 2),
        )
    }

    @Test
    fun `batched work counts each entry once and uses independent section totals`() {
        val categories = ReviewedBackupSection.MANGA_CATEGORIES
        val manga = ReviewedBackupSection.MANGA
        val first = categories.id("First")
        val second = categories.id("Second")
        val unchanged = categories.id("Keep")
        val title = manga.id("Title")
        val events = mutableListOf<ReviewedBackupProgress>()
        val reporter = ReviewedBackupProgressReporter(
            mapOf(
                first to ReviewedBackupChoice.USE_BACKUP,
                second to ReviewedBackupChoice.USE_BACKUP,
                unchanged to ReviewedBackupChoice.KEEP_DEVICE,
                title to ReviewedBackupChoice.USE_BACKUP,
            ),
            events::add,
        )

        reporter.start(first)
        reporter.finish(setOf(first, second))
        reporter.finish(setOf(first))
        reporter.start(title)

        events shouldBe listOf(
            ReviewedBackupProgress.Section(categories, 0, 2),
            ReviewedBackupProgress.Section(categories, 2, 2),
            ReviewedBackupProgress.Section(categories, 2, 2),
            ReviewedBackupProgress.Section(manga, 0, 1, title),
        )
    }
}
