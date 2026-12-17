package eu.kanade.tachiyomi.ui.reader.model

import eu.kanade.tachiyomi.ui.reader.loader.PageLoader
import io.kotest.matchers.shouldBe
import logcat.LogPriority
import logcat.LogcatLogger
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import tachiyomi.domain.items.chapter.model.Chapter

class ReaderChapterPrivacyTest {
    @AfterEach
    fun clearLogger() {
        LogcatLogger.uninstall()
    }

    @Test
    fun `releasing the last viewer reference recycles without logging private chapter content`() {
        val logs = captureLogs()
        val chapter = ReaderChapter(Chapter.create().copy(name = "PRIVATE-RECYCLE-CANARY"))
        val loader = loader()
        chapter.pageLoader = loader
        chapter.state = ReaderChapter.State.Loaded(emptyList())
        chapter.ref()
        chapter.unref()

        loader.isRecycled shouldBe true
        chapter.pageLoader shouldBe null
        chapter.state shouldBe ReaderChapter.State.Wait
        logs shouldBe emptyList()
    }

    @Test
    fun `shared references keep resources until the final release without emitting activity logs`() {
        val logs = captureLogs()
        val chapter = ReaderChapter(Chapter.create().copy(name = "PRIVATE-SHARED-CANARY"))
        val loader = loader()
        chapter.pageLoader = loader
        chapter.ref()
        chapter.ref()
        chapter.unref()
        loader.isRecycled shouldBe false
        chapter.pageLoader shouldBe loader
        chapter.unref()

        loader.isRecycled shouldBe true
        logs shouldBe emptyList()
    }

    private fun captureLogs(): MutableList<String> {
        val logs = mutableListOf<String>()
        LogcatLogger.uninstall()
        LogcatLogger.install(object : LogcatLogger {
            override fun log(priority: LogPriority, tag: String, message: String) {
                logs.add(message)
            }
        })
        return logs
    }

    private fun loader() = object : PageLoader() {
        override var isLocal = true
        override suspend fun getPages(): List<ReaderPage> = emptyList()
    }
}
