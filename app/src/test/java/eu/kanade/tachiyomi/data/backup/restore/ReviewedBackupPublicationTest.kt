package eu.kanade.tachiyomi.data.backup.restore

import aniyomi.domain.sync.causal.Stack
import eu.kanade.domain.sync.LibrarySyncRestoreCut
import eu.kanade.tachiyomi.data.backup.cloud.CloudBackupComponentRef
import eu.kanade.tachiyomi.data.backup.cloud.CloudBackupKind
import eu.kanade.tachiyomi.data.backup.create.BackupOptions
import io.kotest.matchers.shouldBe
import kotlinx.serialization.json.Json
import org.junit.jupiter.api.Test

class ReviewedBackupPublicationTest {
    @Test
    fun `an earlier journal remains readable without a background publication`() {
        val json = """
            {"identity":{"fileHash":"legacy","includePrivateSettings":false,"includeExtensions":false},
             "decisions":{},"completed":["title"],"publication":{"title":"fingerprint"}}
        """.trimIndent()

        val checkpoint = Json.decodeFromString<ReviewedBackupCheckpoint>(json)
        checkpoint.completed shouldBe setOf("title")
        checkpoint.publication shouldBe mapOf("title" to "fingerprint")
        checkpoint.backgroundPublication shouldBe null
    }

    @Test
    fun `the journal preserves writers, reviewed selection and absent cloud components across restart`() {
        val ref = CloudBackupComponentRef(CloudBackupKind.PRIVATE_SETTINGS, "component")
        val entry = ReviewedBackupSection.SOURCE_SETTINGS.id("setting", "source_1")
        val cut = LibrarySyncRestoreCut(
            "account",
            "collection",
            mapOf(
                Stack.MANGA to LibrarySyncRestoreCut.WriterCut("epoch-manga", "writer-manga", 31),
                Stack.ANIME to LibrarySyncRestoreCut.WriterCut("epoch-anime", "writer-anime", 28),
            ),
        )
        val selection = ReviewedBackupPublicationSelection(
            setOf(entry),
            BackupOptions(privateSettings = true),
            listOf(ReviewedBackupPublicationSelection.Version(ref, "local-hash", cloudReviewed = true)),
            mapOf(CloudBackupKind.PRIVATE_SETTINGS to "7"),
        )
        val checkpoint = ReviewedBackupCheckpoint(
            ReviewedBackupIdentity("file", true, false),
            emptyMap(),
            setOf(entry.checkpointKey()),
            backgroundPublication = ReviewedBackupPublication(cut, selection, setOf(ref)),
        )

        Json.decodeFromString<ReviewedBackupCheckpoint>(Json.encodeToString(checkpoint)) shouldBe checkpoint
    }
}
