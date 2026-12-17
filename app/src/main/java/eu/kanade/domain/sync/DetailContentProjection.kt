package eu.kanade.domain.sync

import aniyomi.domain.sync.causal.ObservedContentValues
import aniyomi.domain.sync.causal.Position
import tachiyomi.domain.items.chapter.model.Chapter
import tachiyomi.domain.items.episode.model.Episode

fun ObservedContentValues?.projectChapter(chapter: Chapter): Chapter = this?.let {
    chapter.copy(
        read = completion ?: chapter.read,
        bookmark = bookmark ?: chapter.bookmark,
        lastPageRead = (position as? Position.Pages)?.pageIndex ?: chapter.lastPageRead,
    )
} ?: chapter

fun ObservedContentValues?.projectEpisode(episode: Episode): Episode = this?.let {
    episode.copy(
        seen = completion ?: episode.seen,
        bookmark = bookmark ?: episode.bookmark,
        fillermark = filler ?: episode.fillermark,
        lastSecondSeen = (position as? Position.Milliseconds)?.positionMs ?: episode.lastSecondSeen,
    )
} ?: episode
