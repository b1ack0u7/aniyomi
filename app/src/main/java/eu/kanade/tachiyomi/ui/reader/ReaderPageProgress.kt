package eu.kanade.tachiyomi.ui.reader

import eu.kanade.tachiyomi.source.model.Page

/** A queued write must not read page-loader state after the viewer has released it. */
internal data class ReaderPageProgress(val index: Int, val failed: Boolean, val completed: Boolean) {
    companion object {
        fun capture(page: Page, lastIndex: Int) = ReaderPageProgress(
            page.index,
            page.status == Page.State.ERROR,
            page.index == lastIndex,
        )
    }
}
