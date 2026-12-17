package eu.kanade.tachiyomi.ui.entries.manga

import eu.kanade.domain.sync.PrivateProgressSession
import tachiyomi.domain.entries.manga.model.Manga
import tachiyomi.domain.items.chapter.model.Chapter

/** Only per-chapter progress and marks explicitly changed in this private screen override the public snapshot. */
internal class MangaContentOverlay(
    private val progress: () -> PrivateProgressSession? = { null },
) {
    private data class Marks(val read: Boolean? = null, val bookmark: Boolean? = null)

    private data class TitleIdentity(val source: Long, val url: String)
    private data class ItemIdentity(val parentId: Long, val url: String)

    private val titleIdentities = mutableMapOf<Long, TitleIdentity>()
    private val itemIdentities = mutableMapOf<Long, ItemIdentity>()
    private val marks = mutableMapOf<Long, Marks>()
    private var closed = false
    val isClosed: Boolean
        @Synchronized get() = closed

    @Synchronized
    fun close() {
        progress()?.close()
        marks.clear()
        titleIdentities.clear()
        itemIdentities.clear()
        closed = true
    }

    @Synchronized
    fun completion(chapterId: Long, value: Boolean) {
        progress()?.let {
            it.completion(chapterId, value)
            return
        }
        if (closed) return
        marks[chapterId] = (marks[chapterId] ?: Marks()).copy(read = value)
    }

    @Synchronized
    fun bookmark(chapterId: Long, value: Boolean) {
        if (closed) return
        marks[chapterId] = (marks[chapterId] ?: Marks()).copy(bookmark = value)
    }

    @Synchronized
    fun clearCompletion(itemId: Long?) {
        marks.keys.filter { itemId == null || it == itemId }.forEach {
            marks[it] = requireNotNull(marks[it]).copy(read = null)
        }
    }

    @Synchronized
    fun apply(manga: Manga): Manga {
        if (closed) return manga
        val session = progress()
        if (session != null && !session.observeTitle(manga.id, manga.source, manga.url)) {
            if (session.isClosed) close()
            return manga
        }
        val identity = TitleIdentity(manga.source, manga.url)
        val previous = titleIdentities.put(manga.id, identity)
        if (previous != null && previous != identity) {
            close()
            return manga
        }
        return manga
    }

    @Synchronized
    fun apply(chapter: Chapter): Chapter {
        if (closed) return chapter
        val identity = ItemIdentity(chapter.mangaId, chapter.url)
        val previous = itemIdentities.put(chapter.id, identity)
        if (previous != null && previous != identity) {
            close()
            return chapter
        }
        val mark = marks[chapter.id] ?: Marks()
        val result = chapter.copy(
            read = mark.read ?: chapter.read,
            bookmark = mark.bookmark ?: chapter.bookmark,
            lastPageRead = if (mark.read == false) 0 else chapter.lastPageRead,
        )
        val session = progress() ?: return result
        val state = session.project(
            PrivateProgressSession.Item(chapter.id, chapter.mangaId, chapter.url),
            result.lastPageRead,
            result.read,
        )
        return result.copy(lastPageRead = state.position, read = state.completed)
    }
}
