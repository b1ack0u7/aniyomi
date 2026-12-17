package eu.kanade.tachiyomi.ui.entries.anime

import eu.kanade.domain.sync.PrivateProgressSession
import tachiyomi.domain.entries.anime.model.Anime
import tachiyomi.domain.items.episode.model.Episode

/** Only per-episode progress and marks explicitly changed in this private screen override the public snapshot. */
internal class AnimeContentOverlay(
    private val progress: () -> PrivateProgressSession? = { null },
) {
    private data class Marks(val seen: Boolean? = null, val bookmark: Boolean? = null, val filler: Boolean? = null)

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
    fun completion(episodeId: Long, value: Boolean) {
        progress()?.let {
            it.completion(episodeId, value)
            return
        }
        if (!closed) marks[episodeId] = (marks[episodeId] ?: Marks()).copy(seen = value)
    }

    @Synchronized
    fun bookmark(episodeId: Long, value: Boolean) {
        if (!closed) marks[episodeId] = (marks[episodeId] ?: Marks()).copy(bookmark = value)
    }

    @Synchronized
    fun filler(episodeId: Long, value: Boolean) {
        if (!closed) marks[episodeId] = (marks[episodeId] ?: Marks()).copy(filler = value)
    }

    @Synchronized
    fun clearCompletion(itemId: Long?) {
        marks.keys.filter { itemId == null || it == itemId }.forEach {
            marks[it] = requireNotNull(marks[it]).copy(seen = null)
        }
    }

    @Synchronized
    fun apply(anime: Anime): Anime {
        if (closed) return anime
        val session = progress()
        if (session != null && !session.observeTitle(anime.id, anime.source, anime.url)) {
            if (session.isClosed) close()
            return anime
        }
        val identity = TitleIdentity(anime.source, anime.url)
        val previous = titleIdentities.put(anime.id, identity)
        if (previous != null && previous != identity) {
            close()
            return anime
        }
        return anime
    }

    @Synchronized
    fun apply(episode: Episode): Episode {
        if (closed) return episode
        val identity = ItemIdentity(episode.animeId, episode.url)
        val previous = itemIdentities.put(episode.id, identity)
        if (previous != null && previous != identity) {
            close()
            return episode
        }
        val mark = marks[episode.id] ?: Marks()
        val result = episode.copy(
            seen = mark.seen ?: episode.seen,
            bookmark = mark.bookmark ?: episode.bookmark,
            fillermark = mark.filler ?: episode.fillermark,
            lastSecondSeen = if (mark.seen == false) 0 else episode.lastSecondSeen,
        )
        val session = progress() ?: return result
        val state = session.project(
            PrivateProgressSession.Item(episode.id, episode.animeId, episode.url),
            result.lastSecondSeen,
            result.seen,
        )
        return result.copy(lastSecondSeen = state.position, seen = state.completed)
    }
}
