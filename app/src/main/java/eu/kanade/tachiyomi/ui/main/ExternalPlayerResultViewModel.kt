package eu.kanade.tachiyomi.ui.main

import android.content.Intent
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.launch

class ExternalPlayerResultViewModel(private val savedState: SavedStateHandle) : ViewModel() {

    private val results = savedState.getStateFlow<ArrayList<Intent>>(RESULTS, arrayListOf())
    private var processing: Job? = null

    init {
        savedState.remove<Boolean>(LAUNCH_RESERVED)
    }

    @Synchronized
    fun beginLaunch(): Boolean {
        if (savedState.contains(LAUNCH_PRIVATE) ||
            savedState.get<Boolean>(LAUNCH_RESERVED) == true ||
            results.value.isNotEmpty()
        ) {
            return false
        }
        savedState[LAUNCH_RESERVED] = true
        return true
    }

    @Synchronized
    fun cancelLaunch() {
        savedState.remove<Boolean>(LAUNCH_RESERVED)
        savedState.remove<Boolean>(LAUNCH_PRIVATE)
        savedState.remove<Long>(LAUNCH_ANIME)
        savedState.remove<Long>(LAUNCH_EPISODE)
        savedState.remove<String>(LAUNCH_TOKEN)
        savedState.remove<String>(LAUNCH_BASIS)
    }

    @Synchronized
    fun registerLaunch(
        animeId: Long,
        episodeId: Long,
        privateSession: Boolean,
        resumeToken: String? = null,
        playbackBasis: String? = null,
    ): Boolean {
        if (savedState.contains(LAUNCH_PRIVATE) || results.value.isNotEmpty()) return false
        savedState[LAUNCH_PRIVATE] = privateSession
        savedState.remove<Boolean>(LAUNCH_RESERVED)
        if (privateSession) {
            savedState.remove<Long>(LAUNCH_ANIME)
            savedState.remove<Long>(LAUNCH_EPISODE)
            savedState.remove<String>(LAUNCH_TOKEN)
            savedState.remove<String>(LAUNCH_BASIS)
        } else {
            savedState[LAUNCH_ANIME] = animeId
            savedState[LAUNCH_EPISODE] = episodeId
            savedState[LAUNCH_TOKEN] = resumeToken
            savedState[LAUNCH_BASIS] = playbackBasis
        }
        return true
    }

    @Synchronized
    fun enqueueLaunched(data: Intent?) {
        val publicLaunch = savedState.get<Boolean>(LAUNCH_PRIVATE) == false
        val animeId = savedState.get<Long>(LAUNCH_ANIME)
        val episodeId = savedState.get<Long>(LAUNCH_EPISODE)
        val token = savedState.get<String>(LAUNCH_TOKEN)
        val playbackBasis = savedState.get<String>(LAUNCH_BASIS)
        cancelLaunch()
        if (publicLaunch && animeId != null && episodeId != null) {
            enqueue(animeId, episodeId, data, resumeToken = token, playbackBasis = playbackBasis)
        }
    }

    fun enqueue(
        animeId: Long,
        episodeId: Long,
        data: Intent?,
        legacyIds: Boolean = false,
        resumeToken: String? = null,
        occurredAtUtcMs: Long = System.currentTimeMillis(),
        playbackBasis: String? = null,
    ) {
        if (data == null || animeId <= 0 || episodeId <= 0) return
        savedState[ANIME_IDS] = (savedState.get<LongArray>(ANIME_IDS) ?: longArrayOf()) + animeId
        savedState[EPISODE_IDS] = (savedState.get<LongArray>(EPISODE_IDS) ?: longArrayOf()) + episodeId
        savedState[LEGACY_IDS] = (savedState.get<BooleanArray>(LEGACY_IDS) ?: booleanArrayOf()) + legacyIds
        savedState[TOKENS] =
            (savedState.get<ArrayList<String>>(TOKENS) ?: arrayListOf()).apply { add(resumeToken.orEmpty()) }
        savedState[BASES] =
            (savedState.get<ArrayList<String>>(BASES) ?: arrayListOf()).apply { add(playbackBasis.orEmpty()) }
        savedState[TIMES] = (savedState.get<LongArray>(TIMES) ?: longArrayOf()) + occurredAtUtcMs
        savedState[RESULTS] = ArrayList(results.value + data)
    }

    fun start(
        awaitReady: suspend () -> Unit,
        initialize: suspend (Long, Long, Boolean) -> Boolean,
        consume: suspend (Intent) -> Unit,
    ) = startWithSession(awaitReady, initialize, { _, _, _ -> }, consume)

    fun startWithSession(
        awaitReady: suspend () -> Unit,
        initialize: suspend (Long, Long, Boolean) -> Boolean,
        prepare: (String?, Long, String?) -> Unit,
        consume: suspend (Intent) -> Unit,
    ) {
        if (processing?.isActive == true) return
        processing = viewModelScope.launch {
            results.filter { it.isNotEmpty() }.collect { pending ->
                val data = pending.first()
                val animeId = savedState.get<LongArray>(ANIME_IDS)?.firstOrNull()
                val episodeId = savedState.get<LongArray>(EPISODE_IDS)?.firstOrNull()
                val legacyIds = savedState.get<BooleanArray>(LEGACY_IDS)?.firstOrNull() ?: false
                val token = savedState.get<ArrayList<String>>(TOKENS)?.firstOrNull()?.takeIf { it.isNotEmpty() }
                val timestamp = savedState.get<LongArray>(TIMES)?.firstOrNull() ?: 0L
                awaitReady()
                val playbackBasis = savedState.get<ArrayList<String>>(BASES)?.firstOrNull()?.takeIf { it.isNotEmpty() }
                prepare(token, timestamp, playbackBasis)
                if (animeId != null && episodeId != null && initialize(animeId, episodeId, legacyIds)) {
                    consume(data)
                }
                savedState[ANIME_IDS] = (savedState.get<LongArray>(ANIME_IDS) ?: longArrayOf()).drop(1).toLongArray()
                savedState[EPISODE_IDS] =
                    (savedState.get<LongArray>(EPISODE_IDS) ?: longArrayOf()).drop(1).toLongArray()
                savedState[LEGACY_IDS] =
                    (savedState.get<BooleanArray>(LEGACY_IDS) ?: booleanArrayOf()).drop(1).toBooleanArray()
                savedState[TOKENS] = ArrayList((savedState.get<ArrayList<String>>(TOKENS) ?: arrayListOf()).drop(1))
                savedState[TIMES] = (savedState.get<LongArray>(TIMES) ?: longArrayOf()).drop(1).toLongArray()
                savedState[BASES] = ArrayList((savedState.get<ArrayList<String>>(BASES) ?: arrayListOf()).drop(1))
                savedState[RESULTS] = ArrayList(results.value.drop(1))
            }
        }
    }

    private companion object {
        const val LAUNCH_RESERVED = "external_player_launch_reserved"
        const val LAUNCH_BASIS = "external_player_launch_basis"
        const val BASES = "external_player_result_bases"
        const val LAUNCH_TOKEN = "external_player_launch_token"
        const val TOKENS = "external_player_result_tokens"
        const val TIMES = "external_player_result_times"
        const val LAUNCH_PRIVATE = "external_player_launch_private"
        const val LAUNCH_ANIME = "external_player_launch_anime"
        const val LAUNCH_EPISODE = "external_player_launch_episode"
        const val RESULTS = "external_player_results"
        const val ANIME_IDS = "external_player_result_anime_ids"
        const val EPISODE_IDS = "external_player_result_episode_ids"
        const val LEGACY_IDS = "external_player_result_legacy_ids"
    }
}
