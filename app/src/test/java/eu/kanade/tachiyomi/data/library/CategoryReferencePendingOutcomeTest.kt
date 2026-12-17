package eu.kanade.tachiyomi.data.library

import android.content.Context
import eu.kanade.tachiyomi.data.library.anime.toAnimeMessage
import eu.kanade.tachiyomi.data.library.manga.toMangaMessage
import io.kotest.matchers.shouldBe
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkStatic
import io.mockk.unmockkStatic
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import tachiyomi.core.common.i18n.stringResource
import tachiyomi.i18n.aniyomi.AYMR

class CategoryReferencePendingOutcomeTest {
    @Test
    fun `a pending local reference outcome never updates the successful run timestamp`() = runBlocking<Unit> {
        var success = 0
        val run = LibraryUpdateRun({}, { success++ })

        run.execute { LibraryUpdateSummary(0, 0, referenceReviewRequired = true) }

        success shouldBe 0
    }

    @Test
    fun `bridge denial before any queue operation does not initialize the download starter`() = runBlocking<Unit> {
        var success = 0
        var starts = 0
        val run = LibraryUpdateRun({ starts++ }, { success++ })

        assertThrows<CategoryReferencesPending> { run.execute { throw CategoryReferencesPending() } }

        starts shouldBe 0
        success shouldBe 0
    }

    @Test
    fun `a legitimately empty run remains successful`() = runBlocking<Unit> {
        var success = 0
        LibraryUpdateRun({}, { success++ }).execute { LibraryUpdateSummary(0, 0) }

        success shouldBe 1
    }

    @Test
    fun `both library messages distinguish pending review from no new items`() {
        val context = mockk<Context>()
        mockkStatic("tachiyomi.core.common.i18n.LocalizeKt")
        try {
            every { context.stringResource(AYMR.strings.sync_reference_update_pending) } returns "Review local settings"
            val pending = LibraryUpdateSummary(0, 0, referenceReviewRequired = true)

            pending.toMangaMessage(context) shouldBe "Review local settings"
            pending.toAnimeMessage(context) shouldBe "Review local settings"
        } finally {
            unmockkStatic("tachiyomi.core.common.i18n.LocalizeKt")
        }
    }
}
