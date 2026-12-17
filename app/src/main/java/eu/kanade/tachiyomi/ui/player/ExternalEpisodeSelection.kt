package eu.kanade.tachiyomi.ui.player

import tachiyomi.domain.items.episode.model.Episode

internal fun currentExternalEpisodeIndex(episodes: List<Episode>, expected: Episode): Int = episodes.indexOfFirst {
    it.id == expected.id && it.animeId == expected.animeId && it.url == expected.url
}
