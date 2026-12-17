package eu.kanade.tachiyomi.ui.reader

import androidx.lifecycle.SavedStateHandle
import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test

class ReaderSessionStateTest {
    @Test
    fun `explicit RAM handoff replaces a restored public origin and clears its content keys`() {
        val handle = SavedStateHandle(
            mapOf(
                "reader_session_private" to false,
                "chapter_id" to 71L,
                "page_index" to 29,
                "reader_content_resume_71" to "old-public",
            ),
        )
        val state = ReaderSessionState(handle)
        state.privateLaunch()
        state.saveChapter(99)
        state.savePage(44)
        state.saveResumeToken(99, "private-canary")

        state.privateOrigin shouldBe true
        handle.keys() shouldBe setOf("reader_session_private")
    }

    @Test
    fun `private recreation retains only origin and never page chapter or resume content`() {
        val handle = SavedStateHandle(mapOf("chapter_id" to 71L, "page_index" to 29))
        val state = ReaderSessionState(handle)
        state.rememberOrigin(true) shouldBe true
        state.saveChapter(99)
        state.savePage(44)
        state.saveResumeToken(99, "private-content-canary")

        handle.keys() shouldBe setOf("reader_session_private")
        ReaderSessionState(handle).rememberOrigin(false) shouldBe true
        ReaderSessionState(handle).resumeToken(99) shouldBe null
    }

    @Test
    fun `public recreation retains resume identity and ignores later global private toggle`() {
        val handle = SavedStateHandle()
        val state = ReaderSessionState(handle)
        state.rememberOrigin(false) shouldBe false
        state.saveChapter(71)
        state.savePage(29)
        state.saveResumeToken(71, "same-activity-basis-branch")
        val recreated = ReaderSessionState(handle)

        recreated.rememberOrigin(true) shouldBe false
        recreated.resumeToken(71) shouldBe "same-activity-basis-branch"
        handle.get<Long>("chapter_id") shouldBe 71L
        handle.get<Int>("page_index") shouldBe 29
    }

    @Test
    fun `entering private removes stale public resume tokens before content can be saved`() {
        val handle = SavedStateHandle(mapOf("reader_content_resume_71" to "old-public", "chapter_id" to 71L))
        val state = ReaderSessionState(handle)
        state.rememberOrigin(true)

        handle.keys() shouldBe setOf("reader_session_private")
        state.resumeToken(71) shouldBe null
    }
}
