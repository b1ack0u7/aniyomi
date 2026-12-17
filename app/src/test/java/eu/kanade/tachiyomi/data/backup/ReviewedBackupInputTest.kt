package eu.kanade.tachiyomi.data.backup

import android.content.Context
import eu.kanade.tachiyomi.data.backup.models.Backup
import eu.kanade.tachiyomi.data.backup.models.BackupExtension
import eu.kanade.tachiyomi.data.backup.models.BackupExtensionStore
import eu.kanade.tachiyomi.data.backup.models.BackupManga
import io.kotest.matchers.shouldBe
import io.mockk.mockk
import kotlinx.serialization.protobuf.ProtoBuf
import okio.Buffer
import okio.Sink
import okio.buffer
import okio.gzip
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import java.io.IOException

class ReviewedBackupInputTest {

    @Test
    fun `file input accepts the exact limit and rejects one more byte`() {
        Buffer().writeUtf8("ab").limitBackupBytes(2).buffer().use { it.readUtf8() } shouldBe "ab"
        assertThrows<IOException> {
            Buffer().writeUtf8("abc").limitBackupBytes(2).buffer().use { it.readUtf8() }
        }
    }

    @Test
    fun `decoded limit also applies to a small gzip file`() {
        val bytes = ProtoBuf.encodeToByteArray(
            Backup.serializer(),
            Backup(backupManga = listOf(BackupManga(1, "url", description = "a".repeat(1000)))),
        )
        val compressed = Buffer()
        val sink: Sink = compressed
        sink.gzip().buffer().use { it.write(bytes) }
        val source = compressed.readByteArray()
        val decoder = BackupDecoder(mockk<Context>(), ProtoBuf)
        decoder.openReader(source.inputStream(), false, true, bytes.size.toLong())
            .use { it.readSummary().mangaCount } shouldBe 1

        assertThrows<IOException> {
            decoder.openReader(source.inputStream(), false, true, bytes.size.toLong() - 1)
                .use { it.readSummary() }
        }
    }

    @Test
    fun `skipping current APK fields preserves the other metadata`() {
        val store = BackupExtensionStore(
            indexUrl = "https://extensions.test/index.pb",
            name = "Repo",
            badgeLabel = null,
            contactWebsite = "https://repo.test",
            signingKey = "fixture",
            isLegacy = false,
        )
        val bytes = ProtoBuf.encodeToByteArray(
            Backup.serializer(),
            Backup(
                isLegacy = false,
                backupExtensions = listOf(BackupExtension("fixture.extension", ByteArray(1024 * 1024))),
                backupMangaExtensionRepo = listOf(store),
            ),
        )
        val decoder = BackupDecoder(mockk<Context>(), ProtoBuf)
        decoder.openReader(bytes.inputStream(), false, true, collectExtensions = false).use { reader ->
            val summary = reader.readSummary()
            summary.isLegacy shouldBe false
            summary.metadata.backupExtensions shouldBe emptyList()
            summary.metadata.backupMangaExtensionRepo.single().indexUrl shouldBe store.indexUrl
        }
    }
}
