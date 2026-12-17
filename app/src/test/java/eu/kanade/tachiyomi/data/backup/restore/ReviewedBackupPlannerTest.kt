package eu.kanade.tachiyomi.data.backup.restore

import eu.kanade.tachiyomi.data.backup.models.Backup
import eu.kanade.tachiyomi.data.backup.models.BackupAnime
import eu.kanade.tachiyomi.data.backup.models.BackupCategory
import eu.kanade.tachiyomi.data.backup.models.BackupChapter
import eu.kanade.tachiyomi.data.backup.models.BackupExtension
import eu.kanade.tachiyomi.data.backup.models.BackupHistory
import eu.kanade.tachiyomi.data.backup.models.BackupManga
import eu.kanade.tachiyomi.data.backup.models.BackupPreference
import eu.kanade.tachiyomi.data.backup.models.BackupSourcePreferences
import eu.kanade.tachiyomi.data.backup.models.StringPreferenceValue
import eu.kanade.tachiyomi.data.backup.models.StringSetPreferenceValue
import io.kotest.matchers.shouldBe
import kotlinx.serialization.protobuf.ProtoBuf
import org.junit.jupiter.api.Test

class ReviewedBackupPlannerTest {
    private val planner = ReviewedBackupPlanner(ProtoBuf)

    @Test
    fun `the same URL is independent by stack and source including Local`() {
        val local = Backup(
            backupManga = listOf(
                BackupManga(source = 1, url = "same", title = "Existing"),
                BackupManga(source = 2, url = "device-only"),
            ),
        )
        val incoming = Backup(
            backupManga = listOf(
                BackupManga(source = 1, url = "same", title = "Changed"),
                BackupManga(source = 0, url = "same", title = "Local title"),
            ),
            backupAnime = listOf(BackupAnime(source = 1, url = "same", title = "Anime")),
        )

        val (entries, observations) = planner.review(local, incoming)

        entries.map { it.label to it.kind } shouldBe listOf(
            "Changed" to ReviewedBackupKind.CONFLICT,
            "Local title" to ReviewedBackupKind.ADDITION,
            "Anime" to ReviewedBackupKind.ADDITION,
        )
        observations.size shouldBe 3
    }

    @Test
    fun `category orders and anime parent IDs are remapped independently`() {
        val local = Backup(
            backupManga = listOf(BackupManga(1, "manga", categories = listOf(1))),
            backupCategories = listOf(BackupCategory("Reading", order = 1, id = 17)),
            backupAnime = listOf(
                BackupAnime(1, "parent", id = 78),
                BackupAnime(1, "child", parentId = 78, categories = listOf(1)),
            ),
            backupAnimeCategories = listOf(BackupCategory("Watching", order = 1, id = 33)),
        )
        val incoming = local.copy(
            backupManga = listOf(local.backupManga.single().copy(categories = listOf(8))),
            backupCategories = listOf(BackupCategory("Reading", order = 8, id = 19)),
            backupAnime = listOf(
                local.backupAnime[0].copy(id = 100),
                local.backupAnime[1].copy(parentId = 100, categories = listOf(7)),
            ),
            backupAnimeCategories = listOf(BackupCategory("Watching", order = 7, id = 36)),
        )

        planner.review(local, incoming).first shouldBe emptyList()
    }

    @Test
    fun `notes duration and category visibility produce independent observations`() {
        val chapter = BackupChapter("chapter", "Chapter", lastModifiedAt = 5, version = 3)
        val manga = BackupManga(
            1,
            "manga",
            chapters = listOf(chapter),
            history = listOf(BackupHistory("chapter", 3, readDuration = 10)),
        )
        val local = Backup(
            backupManga = listOf(manga),
            backupCategories = listOf(BackupCategory("Reading", hidden = false)),
        )
        val incoming = local.copy(
            backupManga = listOf(
                manga.copy(
                    chapters = listOf(chapter.copy(lastModifiedAt = 40, version = 11)),
                    history = listOf(BackupHistory("chapter", 3, readDuration = 20)),
                ),
            ),
            backupCategories = listOf(BackupCategory("Reading", hidden = true)),
        )

        planner.review(local, incoming).first.map { it.section } shouldBe listOf(
            ReviewedBackupSection.MANGA,
            ReviewedBackupSection.MANGA_CATEGORIES,
        )
        val updated = planner.review(local.copy(backupManga = incoming.backupManga), incoming)
        updated.first.map { it.section } shouldBe listOf(ReviewedBackupSection.MANGA_CATEGORIES)
    }

    @Test
    fun `source preferences are scoped and APKs compare byte content`() {
        val app = BackupPreference("filter", StringSetPreferenceValue(linkedSetOf("a", "b")))
        val source = BackupPreference("filter", StringPreferenceValue("first"))
        val local = Backup(
            backupPreferences = listOf(app),
            backupSourcePreferences = listOf(BackupSourcePreferences("source_1", listOf(source))),
            backupExtensions = listOf(BackupExtension("org.example.extension", byteArrayOf(1))),
        )
        val incoming = Backup(
            backupPreferences = listOf(app.copy(value = StringSetPreferenceValue(linkedSetOf("b", "a")))),
            backupSourcePreferences = listOf(BackupSourcePreferences("source_2", listOf(source))),
            backupExtensions = listOf(BackupExtension("org.example.extension", byteArrayOf(2))),
        )

        planner.review(local, incoming).first.map { it.section to it.kind } shouldBe listOf(
            ReviewedBackupSection.SOURCE_SETTINGS to ReviewedBackupKind.ADDITION,
            ReviewedBackupSection.EXTENSIONS to ReviewedBackupKind.CONFLICT,
        )
    }
}
