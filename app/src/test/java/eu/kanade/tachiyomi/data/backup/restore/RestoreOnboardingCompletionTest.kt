package eu.kanade.tachiyomi.data.backup.restore

import eu.kanade.tachiyomi.data.backup.models.Backup
import eu.kanade.tachiyomi.data.backup.models.BackupManga
import eu.kanade.tachiyomi.data.backup.restore.restorers.ExtensionRestoreOutcome
import eu.kanade.tachiyomi.data.backup.restore.restorers.ExtensionRestoreState
import io.kotest.matchers.shouldBe
import kotlinx.serialization.json.Json
import org.junit.jupiter.api.Test

class RestoreOnboardingCompletionTest {
    private val manga = ReviewedBackupSection.MANGA.id("/manga", "1")
    private val anime = ReviewedBackupSection.ANIME.id("/anime", "2")
    private val extension = ReviewedBackupSection.EXTENSIONS.id("fixture.extension")
    private val settings = ReviewedBackupSection.APP_SETTINGS.id("appearance")
    private val json = Json { allowStructuredMapKeys = true }

    @Test
    fun `restored libraries finish onboarding despite separate extension incidents`() {
        localRestoreCompleted(setOf(manga, anime), setOf(extension)) shouldBe true
    }

    @Test
    fun `a failed library or another pending local section prevents completion`() {
        localRestoreCompleted(setOf(manga), setOf(anime)) shouldBe false
        localRestoreCompleted(setOf(manga), setOf(settings)) shouldBe false
    }

    @Test
    fun `cancel before applying or an extensions only restore does not finish onboarding`() {
        localRestoreCompleted(emptySet(), emptySet()) shouldBe false
        localRestoreCompleted(setOf(extension), emptySet()) shouldBe false
        localRestoreCompleted(setOf(settings), emptySet()) shouldBe false
    }

    @Test
    fun `successful settings or confirmed extensions retain their existing onboarding completion`() {
        ReviewedBackupResult.Applied(1, 0, accepted = setOf(settings)).canFinishOnboarding shouldBe true
        ReviewedBackupResult.Applied(
            1,
            0,
            extensions = mapOf("fixture.extension" to ExtensionRestoreOutcome(ExtensionRestoreState.INSTALLED)),
        ).canFinishOnboarding shouldBe true
    }

    @Test
    fun `cancel only and a failure before applying the library cannot finish onboarding`() {
        ReviewedBackupResult.Applied(
            0,
            0,
            skipped = 1,
            extensions = mapOf("fixture.extension" to ExtensionRestoreOutcome(ExtensionRestoreState.CANCELLED)),
        ).canFinishOnboarding shouldBe false
        ReviewedBackupResult.Applied(0, 1, incidents = setOf(manga)).canFinishOnboarding shouldBe false
        ReviewedBackupResult.Applied(1, 1, accepted = setOf(settings), incidents = setOf(manga))
            .canFinishOnboarding shouldBe false
    }

    @Test
    fun `an explicit library completion can finish despite failed extensions`() {
        ReviewedBackupResult.Applied(239, 25, localRestoreComplete = true).canFinishOnboarding shouldBe true
        ReviewedBackupResult.Applied(239, 25).canFinishOnboarding shouldBe false
    }

    @Test
    fun `an identical reviewed backup completes onboarding without applying new data`() {
        ReviewedBackupResult.Applied(0, 0, skipped = 0).canFinishOnboarding shouldBe true
        ReviewedBackupResult.Applied(0, 0).canFinishOnboarding shouldBe false
    }

    @Test
    fun `a requested installation alone cannot be mistaken for an identical completed restore`() {
        ReviewedBackupResult.Applied(
            0,
            0,
            skipped = 0,
            extensions = mapOf(
                "fixture.extension" to ExtensionRestoreOutcome(ExtensionRestoreState.INSTALLATION_REQUESTED),
            ),
        ).canFinishOnboarding shouldBe false
        ReviewedBackupResult.Applied(
            0,
            0,
            skipped = 1,
            extensions = mapOf("fixture.extension" to ExtensionRestoreOutcome(ExtensionRestoreState.CANCELLED)),
        ).canFinishOnboarding shouldBe false
    }

    @Test
    fun `an older journal can prove completed library entries without the new marker`() {
        val checkpoint = ReviewedBackupCheckpoint(
            ReviewedBackupIdentity("file", false, true),
            emptyMap(),
            setOf(manga.checkpointKey()),
        )
        val oldJson = json.encodeToString(checkpoint)
        oldJson.contains("localRestoreComplete") shouldBe false
        val decoded = json.decodeFromString<ReviewedBackupCheckpoint>(oldJson)
        decoded.localRestoreComplete shouldBe false
        decoded.hasCompletedLibraryEntries(
            Backup(backupManga = listOf(BackupManga(source = 1, url = "/manga"))),
        ) shouldBe
            true
        decoded.copy(completed = setOf(settings.checkpointKey())).hasCompletedLibraryEntries(
            Backup(backupManga = listOf(BackupManga(source = 1, url = "/manga"))),
        ) shouldBe false
        decoded.copy(preserved = decoded.completed).hasCompletedLibraryEntries(
            Backup(backupManga = listOf(BackupManga(source = 1, url = "/manga"))),
        ) shouldBe false
    }

    @Test
    fun `result serialization preserves extension truth and the explicit completion marker`() {
        val result = ReviewedBackupResult.Applied(
            1,
            1,
            accepted = setOf(manga),
            incidents = setOf(extension),
            localRestoreComplete = true,
            extensions = mapOf("fixture.extension" to ExtensionRestoreOutcome(ExtensionRestoreState.CANCELLED)),
        )
        json.decodeFromString<ReviewedBackupResult.Applied>(json.encodeToString(result)) shouldBe result
        val oldResult = json.decodeFromString<ReviewedBackupResult.Applied>("{\"applied\":239,\"failed\":25}")
        oldResult.localRestoreComplete shouldBe false
        oldResult.extensions shouldBe emptyMap()
    }
}
