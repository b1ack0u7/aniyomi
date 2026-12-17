package eu.kanade.domain.entries.anime.interactor

import aniyomi.domain.sync.causal.ContentPrivacyBoundary
import aniyomi.domain.sync.causal.ContentSessions
import tachiyomi.core.common.util.lang.toLong
import tachiyomi.domain.entries.anime.model.Anime
import tachiyomi.domain.entries.anime.model.AnimeUpdate
import tachiyomi.domain.entries.anime.repository.AnimeRepository
import kotlin.math.pow

class SetAnimeViewerFlags(
    private val animeRepository: AnimeRepository,
) {

    suspend fun awaitSetSkipIntroLength(id: Long, flag: Long) {
        val anime = animeRepository.getAnimeById(id)
        animeRepository.updateAnime(
            AnimeUpdate(
                id = id,
                viewerFlags = anime.viewerFlags
                    .setFlag(flag, Anime.ANIME_INTRO_MASK)
                    // Disable skip intro button if length is set to 0
                    .setFlag((flag == 0L).toLong().addHexZeros(14), Anime.ANIME_INTRO_DISABLE_MASK),
            ),
        )
    }

    suspend fun awaitSetNextEpisodeAiring(
        id: Long,
        flags: Pair<Int, Long>,
        expected: Anime? = null,
        isCurrent: () -> Boolean = { true },
    ): Boolean {
        val privacyGeneration = ContentPrivacyBoundary.generation
        val providerGeneration = ContentSessions.providerGeneration
        fun current() = isCurrent() &&
            !ContentPrivacyBoundary.isChanging &&
            privacyGeneration == ContentPrivacyBoundary.generation &&
            providerGeneration == ContentSessions.providerGeneration
        if (!current() || expected?.id?.let { it != id } == true) return false
        val anime = animeRepository.getAnimeById(id)
        if (!current() || expected?.let { it.source != anime.source || it.url != anime.url } == true) return false
        val viewerFlags = anime.viewerFlags
            .setFlag(flags.first.toLong().addHexZeros(2), Anime.ANIME_AIRING_EPISODE_MASK)
            .setFlag(flags.second.addHexZeros(6), Anime.ANIME_AIRING_TIME_MASK)
        if (viewerFlags == anime.viewerFlags) return true
        if (!current()) return false
        return animeRepository.updateAnime(AnimeUpdate(id = id, viewerFlags = viewerFlags)) && current()
    }

    private fun Long.setFlag(flag: Long, mask: Long): Long {
        return this and mask.inv() or (flag and mask)
    }

    private fun Long.addHexZeros(zeros: Int): Long {
        val hex = 16.0
        return this.times(hex.pow(zeros)).toLong()
    }
}
