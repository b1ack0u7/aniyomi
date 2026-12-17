package eu.kanade.tachiyomi.data.backup.restore

import android.content.Context
import android.net.Uri
import aniyomi.domain.sync.causal.ContentSessions
import aniyomi.domain.sync.causal.ContentSyncProvider
import eu.kanade.domain.sync.LocalCategoryReferences
import eu.kanade.tachiyomi.data.backup.BackupDecoder
import io.kotest.matchers.shouldBe
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test

class BackupIncorporationEntryTest {
    @AfterEach
    fun resetProvider() {
        ContentSessions.provider = null
    }

    @Test
    fun `installed sync rejects actual restore entry before opening backup or creating a staging file`() = runTest {
        val f = Fixture()
        ContentSessions.provider = ContentSyncProvider { _, _, _ -> null }

        runCatching { f.restorer.restore(f.uri, RestoreOptions()) }.isFailure shouldBe true

        verify(exactly = 0) { f.decoder.decodeMetadata(any()) }
        verify(exactly = 0) { f.context.cacheDir }
    }

    @Test
    fun `installing sync while metadata decodes rejects before importer staging or application`() = runTest {
        val f = Fixture()
        every { f.decoder.decodeMetadata(f.uri) } answers {
            ContentSessions.provider = ContentSyncProvider { _, _, _ -> null }
            mockk()
        }

        runCatching { f.restorer.restore(f.uri, RestoreOptions()) }.isFailure shouldBe true

        verify(exactly = 1) { f.decoder.decodeMetadata(f.uri) }
        verify(exactly = 0) { f.context.cacheDir }
    }

    private class Fixture {
        val context = mockk<Context>()
        val decoder = mockk<BackupDecoder>()
        val uri = mockk<Uri>()
        val restorer = BackupRestorer(
            context = context,
            notifier = mockk(),
            isSync = false,
            animeCategoriesRestorer = mockk(),
            mangaCategoriesRestorer = mockk(),
            preferenceRestorer = mockk(),
            animeExtensionStoreRestorer = mockk(),
            mangaExtensionStoreRestorer = mockk(),
            customButtonRestorer = mockk(),
            animeRestorer = mockk(relaxed = true),
            mangaRestorer = mockk(relaxed = true),
            extensionsRestorer = mockk(),
            backupDecoder = decoder,
            parser = mockk(),
            referenceInspector = { LocalCategoryReferences.InspectionStatus.VALID },
        )
    }
}
