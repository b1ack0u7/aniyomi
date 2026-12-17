package eu.kanade.domain.items

import aniyomi.domain.sync.causal.Stack
import io.kotest.matchers.shouldBe
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource
import tachiyomi.domain.items.chapter.model.Chapter
import tachiyomi.domain.items.episode.model.Episode

class CompletedDownloadSnapshotTest {
    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `postcommit download receives current public bookmark and metadata instead of the open view snapshot`(
        stack: Stack,
    ) = runTest {
        val f = Fixture(stack)
        f.load() shouldBe f.current()
        f.reads shouldBe 1
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `a public unmark before dispatch suppresses the completed download command`(stack: Stack) = runTest {
        val f = Fixture(stack)
        f.chapter = f.chapter.copy(read = false)
        f.episode = f.episode.copy(seen = false)
        f.load() shouldBe null
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `a reused child row or URL under another parent cannot inherit a download command`(stack: Stack) = runTest {
        val f = Fixture(stack)
        val chapter = f.chapter
        val episode = f.episode
        f.chapter = chapter.copy(id = 9)
        f.episode = episode.copy(id = 9)
        f.load() shouldBe null
        f.chapter = chapter.copy(mangaId = 9)
        f.episode = episode.copy(animeId = 9)
        f.load() shouldBe null
        f.chapter = chapter.copy(url = "/replacement")
        f.episode = episode.copy(url = "/replacement")
        f.load() shouldBe null
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `context invalidated during the repository read cannot hand off a completed download`(stack: Stack) = runTest {
        val f = Fixture(stack)
        f.onRead = { f.valid = false }
        f.load() shouldBe null
        f.reads shouldBe 1
        f.load() shouldBe null
        f.reads shouldBe 1
    }

    private class Fixture(private val stack: Stack) {
        private val oldChapter = Chapter.create().copy(id = 8, mangaId = 7, url = "/item", read = true)
        private val oldEpisode = Episode.create().copy(id = 8, animeId = 7, url = "/item", seen = true)
        var chapter = oldChapter.copy(bookmark = true, lastPageRead = 70, name = "Current")
        var episode = oldEpisode.copy(bookmark = true, lastSecondSeen = 70000, name = "Current")
        var valid = true
        var reads = 0
        var onRead: () -> Unit = {}

        fun current(): Any = if (stack == Stack.MANGA) chapter else episode

        suspend fun load(): Any? = when (stack) {
            Stack.MANGA -> currentCompletedChapter(oldChapter, { valid }) {
                it shouldBe oldChapter.id
                reads++
                onRead()
                chapter
            }
            Stack.ANIME -> currentCompletedEpisode(oldEpisode, { valid }) {
                it shouldBe oldEpisode.id
                reads++
                onRead()
                episode
            }
        }
    }
}
