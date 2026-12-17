package eu.kanade.tachiyomi.ui.reader

internal class ReaderProgressIntent(private var restoredPage: Pair<Long, Int>?) {
    data class Selection(val deliberate: Boolean, val restored: Boolean, val historyActivity: Boolean = true)

    private val selectedPages = mutableMapOf<Long, Int>()
    private var requestedPage: Pair<Long, Int>? = null

    @Synchronized
    fun seek(chapterId: Long, index: Int) {
        requestedPage = chapterId to index
    }

    @Synchronized
    fun select(chapterId: Long, index: Int): Selection {
        val previous = selectedPages.put(chapterId, index)
        val selected = chapterId to index
        val deliberate = requestedPage == selected || previous?.let { index < it } == true
        if (requestedPage == selected) requestedPage = null
        val restored = restoredPage == selected
        restoredPage = null
        return Selection(deliberate, restored, !restored && (previous != index || deliberate))
    }

    @Synchronized
    fun discardRestoredPage() {
        restoredPage = null
    }
}
