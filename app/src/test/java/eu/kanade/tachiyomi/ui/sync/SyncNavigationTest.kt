package eu.kanade.tachiyomi.ui.sync

import aniyomi.domain.sync.causal.Stack
import eu.kanade.presentation.more.settings.screen.data.CloudBackupRestoreReviewScreen
import eu.kanade.presentation.more.settings.screen.data.RestoreBackupScreen
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.ObjectInputStream
import java.io.ObjectOutputStream

class SyncNavigationTest {
    @Test
    fun `library tabs reuse one destination while anime and manga remain independent`() {
        val manga = SyncLibraryScreen(Stack.MANGA)
        assertEquals(
            manga.syncDestinationId(),
            SyncLibraryScreen(Stack.MANGA, initialReview = true).syncDestinationId(),
        )
        assertEquals(
            manga.syncDestinationId(),
            SyncLibraryScreen(Stack.MANGA, initialProgress = true).syncDestinationId(),
        )
        assertNotEquals(manga.syncDestinationId(), SyncLibraryScreen(Stack.ANIME).syncDestinationId())
    }

    @Test
    fun `consulting incorporated titles cannot reuse a screen that authorizes a new incorporation`() {
        assertNotEquals(
            LocalIncorporationScreen(Stack.MANGA).syncDestinationId(),
            LocalIncorporationScreen(Stack.MANGA, allowIncorporation = false).syncDestinationId(),
        )
        assertNotEquals(
            LocalIncorporationScreen(Stack.MANGA).syncDestinationId(),
            LocalIncorporationScreen(Stack.ANIME).syncDestinationId(),
        )
    }

    @Test
    fun `opening the same running restore returns to its job rather than creating a second review`() {
        assertEquals(
            RestoreBackupScreen(null, jobId = "job-a").syncDestinationId(),
            RestoreBackupScreen(null, jobId = "job-a").syncDestinationId(),
        )
        assertNotEquals(
            RestoreBackupScreen(null, jobId = "job-a").syncDestinationId(),
            RestoreBackupScreen(null, jobId = "job-b").syncDestinationId(),
        )
    }

    @Test
    fun `selecting a file again requires a fresh review even when its URI has not changed`() {
        val uri = "content://controlled-fixture/backup.tachibk"
        assertNotEquals(RestoreBackupScreen(uri).syncDestinationId(), RestoreBackupScreen(uri).syncDestinationId())
        assertNotEquals(
            RestoreBackupScreen(null, cloudCopyId = "copy-a").syncDestinationId(),
            RestoreBackupScreen(null, cloudCopyId = "copy-b").syncDestinationId(),
        )
    }

    @Test
    fun `saved library navigation retains its scope and screen key`() {
        val screen = SyncLibraryScreen(Stack.ANIME, initialProgress = true)
        val bytes = ByteArrayOutputStream().also { output ->
            ObjectOutputStream(output).use { it.writeObject(screen) }
        }.toByteArray()
        val restored = ObjectInputStream(ByteArrayInputStream(bytes)).use { it.readObject() as SyncLibraryScreen }
        assertEquals(screen.key, restored.key)
        assertEquals(screen.syncDestinationId(), restored.syncDestinationId())
    }

    @Test
    fun `registered sync destinations resolve stable deduplication ids`() {
        assertEquals("sync-cloud-restore-review", CloudBackupRestoreReviewScreen().syncDestinationId())
        assertEquals("sync-migration-continuity", MigrationContinuityScreen().syncDestinationId())
        assertEquals("sync-history-clear", HistoryClearScreen().syncDestinationId())
        assertNotEquals(
            MigrationContinuityScreen().syncDestinationId(),
            HistoryClearScreen().syncDestinationId(),
        )
    }
}
