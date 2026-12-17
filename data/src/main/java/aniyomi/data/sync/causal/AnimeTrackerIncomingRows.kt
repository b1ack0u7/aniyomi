package aniyomi.data.sync.causal

import aniyomi.domain.sync.causal.SecondaryContentIdentity
import aniyomi.domain.sync.causal.Stack
import aniyomi.domain.sync.causal.TrackerIncomingChild
import aniyomi.domain.sync.causal.TrackerIncomingCommit
import aniyomi.domain.sync.causal.TrackerIncomingLocal
import aniyomi.domain.sync.causal.TrackerIncomingTrack
import tachiyomi.mi.data.AnimeDatabase

fun AnimeDatabase.observeAnimeTrackerIncoming(
    parentId: Long,
    trackerId: Long,
    isAllowed: (Long) -> Boolean = { true },
): TrackerIncomingLocal {
    val parent = requireNotNull(animeQueries.getAnimeById(parentId).executeAsOneOrNull())
    check(isAllowed(parent.source_id)) { "Tracker source is private or expired" }
    val identity = SecondaryContentIdentity(
        parent.id,
        parent.source_id,
        parent.remote_url,
        editionGeneration = requireNotNull(
            syncIncorporationQueries.generation("edition", parent.id).executeAsOneOrNull(),
        ),
        editionBindings = syncQueries.getBindingSnapshotsForLocal("edition", parent.id)
            .map { it.toString() }.toSet(),
    )
    val children = episodeQueries.getEpisodesByAnimeId(parentId).executeAsList()
        .sortedBy { it.id }.map { row ->
            TrackerIncomingChild(
                identity.copy(
                    itemId = row.id,
                    itemUrl = row.remote_url,
                    itemGeneration = requireNotNull(
                        syncIncorporationQueries.generation("item", row.id).executeAsOneOrNull(),
                    ),
                    itemBindings = syncQueries.getBindingSnapshotsForLocal("item", row.id)
                        .map { it.toString() }.toSet(),
                ),
                row.remote_name,
                row.remote_episode_number,
                row.user_seen,
                row.user_last_second_seen,
                row.version,
            )
        }
    val tracks = anime_trackQueries.getTracksByAnimeId(parentId).executeAsList().filter {
        it.sync_id == trackerId
    }
    require(tracks.size <= 1) { "Ambiguous tracker association" }
    val row = tracks.singleOrNull()
    val track = row?.let {
        TrackerIncomingTrack(
            it.id, it.anime_id, it.sync_id, it.remote_id, it.library_id, it.title,
            it.last_episode_seen, it.total_episodes, it.status, it.score, it.remote_url,
            it.start_date, it.finish_date, it.private_,
        )
    }
    val generation = row?.let {
        requireNotNull(syncIncorporationQueries.generation("track", it.id).executeAsOneOrNull())
    }
    return TrackerIncomingLocal(Stack.ANIME, parent.remote_title, identity, trackerId, track, generation, children)
}

fun AnimeDatabase.validateAnimeTrackerIncoming(request: TrackerIncomingCommit) {
    require(request.local.stack == Stack.ANIME)
    require(observeAnimeTrackerIncoming(request.local.parent.editionId, request.local.trackerId) == request.local) {
        "Tracker association, lifetime or local progress changed; review again"
    }
    validateSecondaryPhysicalObservation(listOf(request.local.parent) + request.local.children.map { it.identity })
    require(
        request.remote.parentId == request.local.parent.editionId &&
            request.remote.trackerId == request.local.trackerId,
    )
    request.local.track?.let {
        require(it.identity.acceptsLibraryResolution(request.remote.identity)) { "Tracker response identity changed" }
    }
    val differences = request.local.children.filter {
        it.number.isFinite() && it.number >= 0 && it.completed != (it.number <= request.remote.progress)
    }.associate { it.identity.itemId to (it.number <= request.remote.progress) }
    require(request.remote.progress.isFinite() && request.remote.progress >= 0)
    require(request.choices.all { (id, value) -> differences[id] == value })
}

fun AnimeDatabase.applyAnimeTrackerIncomingAssociation(request: TrackerIncomingCommit) {
    if (request.local.track == request.remote) return
    val track = request.remote
    anime_trackQueries.insert(
        animeId = track.parentId,
        syncId = track.trackerId,
        remoteId = track.remoteId,
        libraryId = track.libraryId,
        title = track.title,
        lastEpisodeSeen = track.progress,
        totalEpisodes = track.total,
        status = track.status,
        score = track.score,
        remoteUrl = track.remoteUrl,
        startDate = track.startDate,
        finishDate = track.finishDate,
        private = track.private,
    )
}
