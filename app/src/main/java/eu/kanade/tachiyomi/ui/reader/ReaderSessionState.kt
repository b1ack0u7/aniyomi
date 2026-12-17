package eu.kanade.tachiyomi.ui.reader

import androidx.lifecycle.SavedStateHandle

internal class ReaderSessionState(private val state: SavedStateHandle) {
    val privateOrigin: Boolean?
        get() = state["reader_session_private"]

    fun privateLaunch() {
        state["reader_session_private"] = true
        rememberOrigin(true)
    }

    fun rememberOrigin(private: Boolean): Boolean {
        val origin = privateOrigin ?: private
        state["reader_session_private"] = origin
        if (origin) {
            state.remove<Long>("chapter_id")
            state.remove<Int>("page_index")
            state.keys().filter { it.startsWith("reader_content_resume_") }.forEach { state.remove<String>(it) }
        }
        return origin
    }

    fun saveChapter(id: Long) {
        if (privateOrigin != true) state["chapter_id"] = id
    }

    fun savePage(index: Int) {
        if (privateOrigin != true) state["page_index"] = index
    }

    fun resumeToken(chapterId: Long): String? =
        if (privateOrigin == true) null else state["reader_content_resume_$chapterId"]

    fun saveResumeToken(chapterId: Long, token: String?) {
        if (privateOrigin != true && token != null) state["reader_content_resume_$chapterId"] = token
    }

    fun clearResumeToken(chapterId: Long) {
        state.remove<String>("reader_content_resume_$chapterId")
    }
}
