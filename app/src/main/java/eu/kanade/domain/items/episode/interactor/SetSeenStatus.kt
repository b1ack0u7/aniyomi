package eu.kanade.domain.items.episode.interactor

import aniyomi.data.sync.causal.AnimeSecondaryContentWriter
import aniyomi.domain.sync.causal.ContentPrivacyBoundary
import aniyomi.domain.sync.causal.ContentSession
import aniyomi.domain.sync.causal.ContentSessions
import aniyomi.domain.sync.causal.Field
import aniyomi.domain.sync.causal.SecondaryContentBatch
import aniyomi.domain.sync.causal.SecondaryContentIdentity
import aniyomi.domain.sync.causal.SecondaryContentWriter
import eu.kanade.domain.download.anime.interactor.DeleteEpisodeDownload
import eu.kanade.domain.source.anime.interactor.GetAnimeIncognitoState
import logcat.LogPriority
import tachiyomi.core.common.util.lang.withNonCancellableContext
import tachiyomi.core.common.util.system.logcat
import tachiyomi.domain.download.service.DownloadPreferences
import tachiyomi.domain.entries.anime.model.Anime
import tachiyomi.domain.entries.anime.repository.AnimeRepository
import tachiyomi.domain.items.episode.model.Episode
import tachiyomi.domain.items.episode.model.EpisodeUpdate
import tachiyomi.domain.items.episode.repository.EpisodeRepository
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.get

class SetSeenStatus(
    private val downloadPreferences: DownloadPreferences,
    private val deleteDownload: DeleteEpisodeDownload,
    private val animeRepository: AnimeRepository,
    private val episodeRepository: EpisodeRepository,
    getIncognitoState: GetAnimeIncognitoState = Injekt.get(),
    private val secondaryWriter: () -> SecondaryContentWriter = { AnimeSecondaryContentWriter(Injekt.get()) },
) {

    private val getIncognitoState: (Long?) -> Boolean = getIncognitoState::await

    private val mapper = { episode: Episode, read: Boolean ->
        EpisodeUpdate(
            seen = read,
            lastSecondSeen = if (!read) 0 else null,
            id = episode.id,
        )
    }

    suspend fun await(
        seen: Boolean,
        vararg episodes: Episode,
        privateSession: Boolean? = null,
        decision: SecondaryContentBatch? = null,
        publicSession: ContentSession? = null,
    ): Result = awaitCaptured(
        seen,
        episodes,
        privateSession,
        decision,
        publicSession,
        Invocation(),
    )

    private data class Invocation(
        val privacyGeneration: Long = ContentPrivacyBoundary.generation,
        val providerGeneration: Long = ContentSessions.providerGeneration,
    )

    private suspend fun awaitCaptured(
        seen: Boolean,
        episodes: Array<out Episode>,
        privateSession: Boolean?,
        decision: SecondaryContentBatch?,
        publicSession: ContentSession?,
        invocation: Invocation,
    ): Result = withNonCancellableContext {
        val privacyGeneration = invocation.privacyGeneration
        val providerGeneration = invocation.providerGeneration
        val episodesToUpdate = episodes.distinctBy { it.id }.filter {
            if (seen) !it.seen else it.seen || it.lastSecondSeen > 0
        }
        if (episodesToUpdate.isEmpty()) return@withNonCancellableContext Result.NoEpisodes
        try {
            if (decision == null) {
                val private = privateSession == true ||
                    episodesToUpdate.any {
                        val parent = animeRepository.getAnimeById(it.animeId)
                        getIncognitoState(parent.source)
                    }
                if (private) return@withNonCancellableContext Result.Success
                require(publicSession?.permitsLegacyWrites ?: (ContentSessions.provider == null)) {
                    "A secondary sync decision must be captured by its view"
                }
                check(
                    privacyGeneration == ContentPrivacyBoundary.generation &&
                        !ContentPrivacyBoundary.isChanging &&
                        providerGeneration == ContentSessions.providerGeneration,
                ) { "Uncaptured completion context changed" }
                episodeRepository.updateAllEpisodes(episodesToUpdate.map { mapper(it, seen) })
            } else {
                require(decision.identities.map { it.itemId }.toSet() == episodesToUpdate.map { it.id }.toSet())
                require(
                    decision.mutations.all {
                        it.completion == seen &&
                            it.bookmark == null &&
                            it.filler == null &&
                            it.favorite == null &&
                            it.memberships == null
                    },
                )
                episodesToUpdate.forEach { item ->
                    val identity = decision.identities.single { it.itemId == item.id }
                    val parent = animeRepository.getAnimeById(item.animeId)
                    val current = requireNotNull(episodeRepository.getEpisodeById(item.id))
                    require(
                        identity.editionId == parent.id &&
                            identity.sourceId == parent.source &&
                            identity.url == parent.url &&
                            identity.itemUrl == current.url &&
                            current.animeId == parent.id,
                    ) { "Secondary identity changed" }
                }
                if (!decision.commit {
                        secondaryWriter().write(decision.mutations) { decision.isCurrentContext }
                    }
                ) {
                    return@withNonCancellableContext Result.Success
                }
            }
            deleteCompletedPublic(
                seen,
                episodesToUpdate.filter { item ->
                    decision == null ||
                        decision.permitsEffects(
                            decision.identities.single { it.itemId == item.id },
                        )
                },
                permitsEffects = {
                    decision?.isCurrentContext ?: publicSession?.permitsLegacyWrites ?: (
                        privacyGeneration == ContentPrivacyBoundary.generation &&
                            !ContentPrivacyBoundary.isChanging &&
                            ContentSessions.provider == null &&
                            providerGeneration == ContentSessions.providerGeneration
                        )
                },
                expected = decision?.identities.orEmpty(),
            )
            Result.Success
        } catch (e: Exception) {
            logcat(LogPriority.ERROR, e)
            Result.InternalError(e)
        }
    }

    suspend fun onCommitted(seen: Boolean, session: ContentSession, vararg episodes: Episode) =
        withNonCancellableContext {
            if (session.permitsEffects(Field.COMPLETION, seen)) {
                deleteCompletedPublic(
                    seen,
                    episodes.filterNot {
                        it.seen
                    },
                    { session.permitsEffects(Field.COMPLETION, seen) },
                )
            }
        }

    private suspend fun deleteCompletedPublic(
        seen: Boolean,
        episodes: List<Episode>,
        permitsEffects: () -> Boolean = { true },
        expected: List<SecondaryContentIdentity> = emptyList(),
    ) {
        if (episodes.isEmpty() || !seen || !permitsEffects()) return
        if (!downloadPreferences.removeAfterMarkedAsRead().get()) return
        episodes.groupBy { it.animeId }.forEach { (parentId, items) ->
            val parent = animeRepository.getAnimeById(parentId)
            if (!permitsEffects()) return
            if (expected.filter { it.editionId == parentId }.any {
                    it.sourceId != parent.source || it.url != parent.url
                }
            ) {
                return
            }
            val currentItems = items.mapNotNull { item ->
                val current = episodeRepository.getEpisodeById(item.id)
                if (!permitsEffects()) return
                current?.takeIf {
                    it.id == item.id && it.animeId == parentId && it.url == item.url && it.seen
                }
            }
            if (!permitsEffects()) return
            if (currentItems.isNotEmpty()) {
                deleteDownload.awaitAll(parent, *currentItems.toTypedArray())
            }
        }
    }

    suspend fun await(animeId: Long, seen: Boolean): Result {
        val invocation = Invocation()
        return withNonCancellableContext {
            val children = episodeRepository.getEpisodeByAnimeId(animeId).toTypedArray()
            awaitCaptured(seen, children, null, null, null, invocation)
        }
    }

    suspend fun await(anime: Anime, seen: Boolean) =
        await(anime.id, seen)

    sealed interface Result {
        data object Success : Result
        data object NoEpisodes : Result
        data class InternalError(val error: Throwable) : Result
    }
}
