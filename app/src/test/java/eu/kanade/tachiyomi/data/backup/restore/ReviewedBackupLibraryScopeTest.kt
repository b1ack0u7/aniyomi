package eu.kanade.tachiyomi.data.backup.restore

import eu.kanade.tachiyomi.data.backup.models.Backup
import eu.kanade.tachiyomi.data.backup.models.BackupAnime
import eu.kanade.tachiyomi.data.backup.models.BackupCategory
import eu.kanade.tachiyomi.data.backup.models.BackupManga
import eu.kanade.tachiyomi.data.backup.models.BackupPreference
import eu.kanade.tachiyomi.data.backup.models.StringPreferenceValue
import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test

class ReviewedBackupLibraryScopeTest {
    @Test
    fun `library only keeps favorites and backup settings for both media types`() {
        val manga = BackupManga(source = 1, url = "/saved-manga", title = "Saved manga")
        val anime = BackupAnime(source = 1, url = "/saved-anime", title = "Saved anime")
        val backup = Backup(
            backupManga = listOf(manga, BackupManga(source = 1, url = "/history-manga", favorite = false)),
            backupAnime = listOf(anime, BackupAnime(source = 1, url = "/history-anime", favorite = false)),
            backupCategories = listOf(BackupCategory("Reading")),
            backupAnimeCategories = listOf(BackupCategory("Watching")),
            backupPreferences = listOf(BackupPreference("theme", StringPreferenceValue("dark"))),
        )

        val (selected, excludedParents) = backup.libraryEntriesOnly()

        selected shouldBe backup.copy(backupManga = listOf(manga), backupAnime = listOf(anime))
        excludedParents shouldBe emptySet()
    }

    @Test
    fun `favorite anime keeps enough metadata to preserve its local link when its parent is excluded`() {
        val parent = BackupAnime(source = 1, id = 1, url = "/parent", favorite = false)
        val excluded = BackupAnime(source = 1, id = 2, url = "/elsewhere", favorite = false)
        val season = BackupAnime(source = 1, id = 3, url = "/season", parentId = parent.id)
        val unresolved = BackupAnime(source = 1, id = 4, url = "/missing-parent", parentId = 5)
        val backup = Backup(backupAnime = listOf(parent, excluded, season, unresolved))

        val (selected, excludedParents) = backup.libraryEntriesOnly()

        selected.backupAnime shouldBe listOf(season, unresolved)
        excludedParents shouldBe setOf(1L)
    }
}
