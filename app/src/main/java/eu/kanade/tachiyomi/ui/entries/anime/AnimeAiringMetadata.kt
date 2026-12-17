package eu.kanade.tachiyomi.ui.entries.anime

import eu.kanade.domain.sync.SecondaryRouteGate
import eu.kanade.tachiyomi.ui.entries.anime.track.AnimeTrackItem
import tachiyomi.domain.entries.anime.model.Anime

internal class AnimeAiringMetadata(
    private val gate: SecondaryRouteGate,
    private val isPrivate: () -> Boolean,
    private val read: suspend (Long) -> Anime?,
    private val load: suspend (Anime, List<AnimeTrackItem>, Boolean) -> Pair<Int, Long>,
    private val write: suspend (Anime, Pair<Int, Long>, () -> Boolean) -> Boolean,
) {
    suspend fun update(anime: Anime, tracks: List<AnimeTrackItem>, manual: Boolean): Pair<Int, Long>? {
        gate.observeIdentity(anime.id, anime.source, anime.url)
        if (!gate.allow(isPrivate())) return null
        val airing = load(anime, tracks, manual)
        if (!gate.allow(isPrivate())) return null
        val current = read(anime.id)
        if (current == null || current.source != anime.source || current.url != anime.url) {
            gate.close()
            return null
        }
        if (!gate.allow(isPrivate())) return null
        // A no-op legacy UPDATE still advances timestamps included in backups.
        if (airing != (current.nextEpisodeToAir to current.nextEpisodeAiringAt) &&
            !write(current, airing) { gate.allow(isPrivate()) }
        ) {
            gate.close()
            return null
        }
        return airing.takeIf { gate.allow(isPrivate()) }
    }
}
