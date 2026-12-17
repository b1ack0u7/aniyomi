package eu.kanade.domain.items

import tachiyomi.domain.items.chapter.model.Chapter
import tachiyomi.domain.items.episode.model.Episode

internal suspend fun currentCompletedChapter(
    expected: Chapter,
    isCurrent: () -> Boolean,
    read: suspend (Long) -> Chapter?,
): Chapter? {
    if (!isCurrent()) return null
    val current = read(expected.id) ?: return null
    return current.takeIf {
        isCurrent() &&
            it.id == expected.id &&
            it.mangaId == expected.mangaId &&
            it.url == expected.url &&
            it.read
    }
}

internal suspend fun currentCompletedEpisode(
    expected: Episode,
    isCurrent: () -> Boolean,
    read: suspend (Long) -> Episode?,
): Episode? {
    if (!isCurrent()) return null
    val current = read(expected.id) ?: return null
    return current.takeIf {
        isCurrent() &&
            it.id == expected.id &&
            it.animeId == expected.animeId &&
            it.url == expected.url &&
            it.seen
    }
}
