package eu.kanade.presentation.more.settings.screen.data

import eu.kanade.tachiyomi.data.backup.models.Backup
import eu.kanade.tachiyomi.data.backup.models.BackupAnime
import eu.kanade.tachiyomi.data.backup.models.BackupManga
import eu.kanade.tachiyomi.data.backup.restore.ReviewedBackupContents
import eu.kanade.tachiyomi.data.backup.restore.ReviewedBackupIdentity
import eu.kanade.tachiyomi.data.backup.restore.ReviewedBackupPlan
import eu.kanade.tachiyomi.data.backup.restore.ReviewedBackupSection
import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test

class BackupOutsideLibraryVisibilityTest {

    @Test
    fun `shouldHoistOutsideLibraryOption hoists toggle only when backup has non-library entries`() {
        shouldHoistOutsideLibraryOption(null) shouldBe false
        shouldHoistOutsideLibraryOption(ReviewedBackupContents(manga = 5, outsideLibrary = 0)) shouldBe false
        shouldHoistOutsideLibraryOption(ReviewedBackupContents(manga = 5, outsideLibrary = 1)) shouldBe true
        shouldHoistOutsideLibraryOption(ReviewedBackupContents(manga = 10, anime = 4, outsideLibrary = 104)) shouldBe
            true
    }

    @Test
    fun `excludedOutsideLibraryCount reports excluded count on quick confirm when outside entries are filtered`() {
        val backup = Backup(
            backupManga = listOf(
                BackupManga(source = 1L, url = "/m1", title = "Fav Manga", favorite = true),
                BackupManga(source = 1L, url = "/m2", title = "History Manga", favorite = false),
                BackupManga(source = 1L, url = "/m3", title = "Browse Manga", favorite = false),
            ),
            backupAnime = listOf(
                BackupAnime(source = 2L, url = "/a1", title = "Fav Anime", favorite = true),
                BackupAnime(source = 2L, url = "/a2", title = "History Anime", favorite = false),
            ),
        )
        val sourceContents = ReviewedBackupContents.from(backup)
        sourceContents.outsideLibrary shouldBe 3

        val filteredPlan = plan(includeOutsideLibrary = false)
        val unfilteredPlan = plan(includeOutsideLibrary = true)

        excludedOutsideLibraryCount(
            filteredPlan,
            sourceContents,
            ReviewedBackupSection.entries.toSet(),
        ) shouldBe 3
        excludedOutsideLibraryCount(
            filteredPlan,
            sourceContents,
            setOf(ReviewedBackupSection.MANGA),
        ) shouldBe 3
        excludedOutsideLibraryCount(
            filteredPlan,
            sourceContents,
            setOf(ReviewedBackupSection.ANIME),
        ) shouldBe 3
        excludedOutsideLibraryCount(
            filteredPlan,
            sourceContents,
            setOf(ReviewedBackupSection.APP_SETTINGS),
        ) shouldBe 0
        excludedOutsideLibraryCount(
            unfilteredPlan,
            sourceContents,
            ReviewedBackupSection.entries.toSet(),
        ) shouldBe 0
        excludedOutsideLibraryCount(
            filteredPlan,
            null,
            ReviewedBackupSection.entries.toSet(),
        ) shouldBe 0
    }

    private fun plan(includeOutsideLibrary: Boolean) = ReviewedBackupPlan(
        isLegacy = false,
        entries = emptyList(),
        retainedChoices = emptyMap(),
        payload = Backup(),
        observations = emptyMap(),
        identity = ReviewedBackupIdentity(
            fileHash = "a".repeat(64),
            includePrivateSettings = false,
            includeExtensions = false,
            sections = null,
        ),
        completed = emptySet(),
        providerGeneration = 0L,
        privacyGeneration = 0L,
        includeOutsideLibrary = includeOutsideLibrary,
    )
}
