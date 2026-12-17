package eu.kanade.domain.sync

import tachiyomi.domain.items.chapter.model.Chapter
import tachiyomi.domain.items.episode.model.Episode

fun PrivateProgressSession.projectChapter(chapter: Chapter): Chapter {
    val progress = project(
        PrivateProgressSession.Item(chapter.id, chapter.mangaId, chapter.url),
        chapter.lastPageRead,
        chapter.read,
    )
    return chapter.copy(
        lastPageRead = progress.position,
        read = progress.completed,
        bookmark = marks(chapter.id)?.bookmark ?: chapter.bookmark,
    )
}

fun PrivateProgressSession.projectEpisode(episode: Episode): Episode {
    val progress = project(
        PrivateProgressSession.Item(episode.id, episode.animeId, episode.url),
        episode.lastSecondSeen,
        episode.seen,
    )
    return episode.copy(
        lastSecondSeen = progress.position,
        seen = progress.completed,
        bookmark = marks(episode.id)?.bookmark ?: episode.bookmark,
        fillermark = marks(episode.id)?.filler ?: episode.fillermark,
    )
}
