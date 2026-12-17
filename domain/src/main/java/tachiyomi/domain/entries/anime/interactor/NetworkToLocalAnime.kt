package tachiyomi.domain.entries.anime.interactor

import tachiyomi.domain.entries.anime.model.Anime
import tachiyomi.domain.entries.anime.repository.AnimeRepository
import tachiyomi.domain.source.anime.service.AnimeSourceManager

class NetworkToLocalAnime(
    private val animeRepository: AnimeRepository,
    private val sourceManager: AnimeSourceManager,
) {

    suspend fun await(anime: Anime): Anime = awaitInternal(anime, null)

    suspend fun await(anime: Anime, isCurrent: () -> Boolean): Anime = awaitInternal(anime, isCurrent)

    private suspend fun awaitInternal(anime: Anime, isCurrent: (() -> Boolean)?): Anime {
        check(isCurrent?.invoke() != false) { "Season catalog context expired" }
        val existing = getAnime(anime.url, anime.source)
        check(isCurrent?.invoke() != false) { "Season catalog context expired" }
        val localAnime = existing ?: run {
            val id = requireNotNull(
                if (isCurrent == null) insertAnime(anime) else animeRepository.insertAnime(anime, isCurrent),
            )
            animeRepository.getAnimeById(id)
        }
        check(isCurrent?.invoke() != false) { "Season catalog context expired" }
        return if (localAnime.favorite && (localAnime.title.isNotBlank() || anime.title.isBlank())) {
            localAnime
        } else {
            localAnime.copy(title = anime.title)
        }
    }

    private suspend fun getAnime(url: String, sourceId: Long): Anime? {
        return animeRepository.getAnimeByUrlAndSourceId(url, sourceId)
    }

    private suspend fun insertAnime(anime: Anime): Long? {
        return animeRepository.insertAnime(anime)
    }
}
