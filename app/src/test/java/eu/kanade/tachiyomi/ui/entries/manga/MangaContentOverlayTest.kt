package eu.kanade.tachiyomi.ui.entries.manga

import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test
import tachiyomi.domain.entries.manga.model.Manga
import tachiyomi.domain.items.chapter.model.Chapter

class MangaContentOverlayTest {
    @Test
    fun `private marks preserve public background progress and metadata on unrelated fields`() {
        val original = Chapter.create().copy(id = 12, lastPageRead = 7, name = "original")
        val overlay = MangaContentOverlay()
        overlay.bookmark(12, true)
        val received = original.copy(read = true, lastPageRead = 19, name = "received")

        overlay.apply(received) shouldBe received.copy(bookmark = true)
        original.bookmark shouldBe false
        MangaContentOverlay().apply(received) shouldBe received
    }

    @Test
    fun `manual unread is temporary and does not roll back a different public chapter`() {
        val overlay = MangaContentOverlay()
        overlay.completion(12, false)
        val public = Chapter.create().copy(id = 12, read = true, bookmark = true, lastPageRead = 50)
        overlay.apply(public) shouldBe public.copy(read = false, lastPageRead = 0)
        val other = public.copy(id = 13, lastPageRead = 80)
        overlay.apply(other) shouldBe other
        public.read shouldBe true
        MangaContentOverlay().apply(public) shouldBe public
    }

    @Test
    fun `durable favorite and title metadata updates preserve active private chapter overlay`() {
        val public = Manga.create().copy(id = 42, source = 7, url = "/title", favorite = false, title = "public")
        val chapter = Chapter.create().copy(id = 12, mangaId = 42, url = "/ch1", lastPageRead = 7)
        val overlay = MangaContentOverlay()
        overlay.apply(public) shouldBe public
        overlay.apply(chapter) shouldBe chapter
        overlay.bookmark(12, true)
        val received = public.copy(favorite = true, title = "updated", lastUpdate = 987)

        overlay.apply(received) shouldBe received
        overlay.isClosed shouldBe false
        overlay.apply(chapter) shouldBe chapter.copy(bookmark = true)
    }

    @Test
    fun `leaving private shows current public state and ignores late callbacks`() {
        val overlay = MangaContentOverlay()
        overlay.completion(12, false)
        overlay.bookmark(12, true)
        overlay.close()
        overlay.bookmark(12, true)
        overlay.completion(12, false)
        val publicManga = Manga.create().copy(id = 42, favorite = true, title = "received during private")
        val publicChapter = Chapter.create().copy(id = 12, read = true, lastPageRead = 99)

        overlay.apply(publicManga) shouldBe publicManga
        overlay.apply(publicChapter) shouldBe publicChapter
    }

    @Test
    fun `catalog replacement permanently closes every private field and rejects late old id callbacks`() {
        val overlay = MangaContentOverlay()
        val originalTitle = Manga.create().copy(id = 31, source = 1, url = "/original")
        val originalItem = Chapter.create().copy(id = 12, mangaId = 31, url = "/item")
        val sibling = originalItem.copy(id = 13, url = "/sibling")
        overlay.apply(originalTitle)
        overlay.apply(originalItem)
        overlay.apply(sibling)
        overlay.bookmark(12, true)
        overlay.completion(13, false)
        val replacement = originalItem.copy(url = "/replacement", read = true, lastPageRead = 77)

        overlay.apply(replacement) shouldBe replacement
        overlay.isClosed shouldBe true
        overlay.bookmark(12, true)
        overlay.completion(13, false)
        overlay.apply(originalTitle) shouldBe originalTitle
        overlay.apply(originalItem) shouldBe originalItem
        overlay.apply(sibling.copy(read = true)) shouldBe sibling.copy(read = true)
    }

    @Test
    fun `new catalog ids and metadata updates preserve the active overlay`() {
        val overlay = MangaContentOverlay()
        val original = Chapter.create().copy(id = 12, mangaId = 31, url = "/item")
        overlay.apply(original)
        overlay.bookmark(12, true)
        val sibling = original.copy(id = 13, url = "/sibling")

        overlay.apply(sibling) shouldBe sibling
        overlay.apply(original.copy(name = "Refreshed", lastPageRead = 55)) shouldBe
            original.copy(name = "Refreshed", lastPageRead = 55, bookmark = true)
        overlay.isClosed shouldBe false
    }
}
