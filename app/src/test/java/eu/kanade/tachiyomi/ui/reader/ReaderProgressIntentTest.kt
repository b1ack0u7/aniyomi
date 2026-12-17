package eu.kanade.tachiyomi.ui.reader

import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test

class ReaderProgressIntentTest {
    @Test
    fun `first visible page is not an implicit reposition against a public database position`() {
        val intent = ReaderProgressIntent(null)
        intent.select(71, 2) shouldBe ReaderProgressIntent.Selection(deliberate = false, restored = false)
        intent.select(71, 3).deliberate shouldBe false
    }

    @Test
    fun `backward navigation after a visible page is deliberate and next advance is automatic`() {
        val intent = ReaderProgressIntent(null)
        intent.select(71, 14)
        intent.select(71, 5).deliberate shouldBe true
        intent.select(71, 6).deliberate shouldBe false
    }

    @Test
    fun `forward slider seek is deliberate exactly once`() {
        val intent = ReaderProgressIntent(null)
        intent.select(71, 2)
        intent.seek(71, 19)
        intent.select(71, 19).deliberate shouldBe true
        intent.select(71, 19).deliberate shouldBe false
    }

    @Test
    fun `restored public page is recognized without manufacturing a new command`() {
        val intent = ReaderProgressIntent(71L to 9)
        intent.select(71, 9) shouldBe
            ReaderProgressIntent.Selection(deliberate = false, restored = true, historyActivity = false)
        intent.select(71, 9) shouldBe
            ReaderProgressIntent.Selection(deliberate = false, restored = false, historyActivity = false)
        intent.select(71, 10) shouldBe ReaderProgressIntent.Selection(deliberate = false, restored = false)
    }

    @Test
    fun `intermediate pages before a requested forward seek remain automatic until target arrives`() {
        val intent = ReaderProgressIntent(null)
        intent.select(71, 2)
        intent.seek(71, 19)
        intent.select(71, 10) shouldBe ReaderProgressIntent.Selection(deliberate = false, restored = false)
        intent.select(71, 19) shouldBe ReaderProgressIntent.Selection(deliberate = true, restored = false)
        intent.select(71, 20) shouldBe ReaderProgressIntent.Selection(deliberate = false, restored = false)
    }

    @Test
    fun `duplicate render callback is not new historical activity but explicit seek is`() {
        val intent = ReaderProgressIntent(null)
        intent.select(71, 9).historyActivity shouldBe true
        intent.select(71, 9).historyActivity shouldBe false
        intent.seek(71, 9)
        intent.select(71, 9).historyActivity shouldBe true
        intent.select(71, 10).historyActivity shouldBe true
    }

    @Test
    fun `chapter transition never compares positions of different chapters`() {
        val intent = ReaderProgressIntent(null)
        intent.select(71, 50)
        intent.select(72, 0).deliberate shouldBe false
        intent.select(72, 3).deliberate shouldBe false
        intent.select(71, 51).deliberate shouldBe false
    }

    @Test
    fun `private opening discards any restoration marker`() {
        val intent = ReaderProgressIntent(71L to 9)
        intent.discardRestoredPage()
        intent.select(71, 9).restored shouldBe false
    }
}
