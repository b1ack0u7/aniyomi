package eu.kanade.domain.track

import aniyomi.domain.sync.causal.ContentSessions
import aniyomi.domain.sync.causal.ContentSyncProvider
import eu.kanade.domain.source.anime.interactor.GetAnimeIncognitoState
import eu.kanade.domain.source.manga.interactor.GetMangaIncognitoState
import eu.kanade.domain.source.service.SourcePreferences
import eu.kanade.domain.track.anime.interactor.AddAnimeTracks
import eu.kanade.domain.track.anime.interactor.RefreshAnimeTracks
import eu.kanade.domain.track.anime.interactor.SyncEpisodeProgressWithTrack
import eu.kanade.domain.track.manga.interactor.AddMangaTracks
import eu.kanade.domain.track.manga.interactor.RefreshMangaTracks
import eu.kanade.domain.track.manga.interactor.SyncChapterProgressWithTrack
import eu.kanade.tachiyomi.data.track.AnimeTracker
import eu.kanade.tachiyomi.data.track.MangaTracker
import eu.kanade.tachiyomi.data.track.TrackerManager
import io.kotest.matchers.collections.shouldHaveSize
import io.mockk.confirmVerified
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import tachiyomi.domain.items.chapter.interactor.GetChaptersByMangaId
import tachiyomi.domain.items.chapter.interactor.UpdateChapter
import tachiyomi.domain.items.episode.interactor.GetEpisodesByAnimeId
import tachiyomi.domain.items.episode.interactor.UpdateEpisode
import tachiyomi.domain.track.anime.interactor.GetAnimeTracks
import tachiyomi.domain.track.anime.interactor.InsertAnimeTrack
import tachiyomi.domain.track.manga.interactor.GetMangaTracks
import tachiyomi.domain.track.manga.interactor.InsertMangaTrack

class SecondaryTrackerImportGateTest {
    private val mangaPrivacy = mockk<GetMangaIncognitoState>()
    private val animePrivacy = mockk<GetAnimeIncognitoState>()
    private val sourcePreferences = mockk<SourcePreferences>()
    private val trackerManager = mockk<TrackerManager>()
    private val mangaTracker = mockk<MangaTracker>()
    private val animeTracker = mockk<AnimeTracker>()
    private val chapters = mockk<GetChaptersByMangaId>()
    private val episodes = mockk<GetEpisodesByAnimeId>()
    private val mangaInsert = mockk<InsertMangaTrack>()
    private val animeInsert = mockk<InsertAnimeTrack>()
    private val mangaUpdate = mockk<UpdateChapter>()
    private val animeUpdate = mockk<UpdateEpisode>()
    private val mangaTracks = mockk<GetMangaTracks>()
    private val animeTracks = mockk<GetAnimeTracks>()

    @AfterEach
    fun resetProvider() {
        ContentSessions.provider = null
    }

    private fun privacy(private: Boolean) {
        every { mangaPrivacy.await(null) } returns private
        every { animePrivacy.await(null) } returns private
        if (!private) {
            every { sourcePreferences.incognitoMangaExtensions().get() } returns emptySet()
            every { sourcePreferences.incognitoAnimeExtensions().get() } returns emptySet()
        }
    }

    private fun verifyNoEffects() {
        confirmVerified(
            trackerManager, mangaTracker, animeTracker, chapters, episodes, mangaInsert, animeInsert,
            mangaUpdate, animeUpdate, mangaTracks, animeTracks,
        )
    }

    private fun mangaSync() = SyncChapterProgressWithTrack(
        mangaUpdate,
        mangaInsert,
        chapters,
        mangaPrivacy,
        sourcePreferences,
        {},
    )

    private fun animeSync() = SyncEpisodeProgressWithTrack(
        animeUpdate,
        animeInsert,
        episodes,
        animePrivacy,
        sourcePreferences,
        {},
    )

    @Test
    fun `private manga tracker import does not query progress or invoke tracker`() = runBlocking<Unit> {
        privacy(true)
        mangaSync().await(7, mockk(), mangaTracker)
        verifyNoEffects()
    }

    @Test
    fun `private anime tracker import does not query progress or invoke tracker`() = runBlocking<Unit> {
        privacy(true)
        animeSync().await(7, mockk(), animeTracker)
        verifyNoEffects()
    }

    @Test
    fun `raw manga response without observation rejects provider before progress reads`() = runBlocking<Unit> {
        privacy(false)
        ContentSessions.provider = ContentSyncProvider { _, _, _ -> null }
        mangaSync().await(7, mockk(), mangaTracker)
        verifyNoEffects()
    }

    @Test
    fun `raw anime response without observation rejects provider before progress reads`() = runBlocking<Unit> {
        privacy(false)
        ContentSessions.provider = ContentSyncProvider { _, _, _ -> null }
        animeSync().await(7, mockk(), animeTracker)
        verifyNoEffects()
    }

    @Test
    fun `private manga association is gated before bind HTTP and before progress reads`() = runBlocking<Unit> {
        privacy(true)
        AddMangaTracks(
            mangaInsert,
            mangaSync(),
            chapters,
            trackerManager,
            mockk(),
            mangaPrivacy,
            sourcePreferences,
            {},
        ).bind(mangaTracker, mockk(), 7)
        verifyNoEffects()
    }

    @Test
    fun `private anime association is gated before bind HTTP and before progress reads`() = runBlocking<Unit> {
        privacy(true)
        AddAnimeTracks(
            animeInsert,
            animeSync(),
            episodes,
            trackerManager,
            mockk(),
            animePrivacy,
            sourcePreferences,
            {},
        ).bind(animeTracker, mockk(), 7)
        verifyNoEffects()
    }

    @Test
    fun `unobserved manga response cannot import when another source is configured private`() = runBlocking<Unit> {
        privacy(false)
        every { sourcePreferences.incognitoMangaExtensions().get() } returns setOf("unrelated.private.fixture")
        mangaSync().await(7, mockk(), mangaTracker)
        verifyNoEffects()
    }

    @Test
    fun `unobserved anime response cannot import when another source is configured private`() = runBlocking<Unit> {
        privacy(false)
        every { sourcePreferences.incognitoAnimeExtensions().get() } returns setOf("unrelated.private.fixture")
        animeSync().await(7, mockk(), animeTracker)
        verifyNoEffects()
    }

    @Test
    fun `private manga refresh reports unavailable before HTTP or local writes`() = runBlocking<Unit> {
        privacy(true)
        RefreshMangaTracks(
            mangaTracks,
            trackerManager,
            mangaInsert,
            mangaSync(),
            mangaPrivacy,
            sourcePreferences,
            {},
        ).await(7) shouldHaveSize 1
        verifyNoEffects()
    }

    @Test
    fun `private anime refresh reports unavailable before HTTP or local writes`() = runBlocking<Unit> {
        privacy(true)
        RefreshAnimeTracks(
            animeTracks,
            trackerManager,
            animeInsert,
            animeSync(),
            animePrivacy,
            sourcePreferences,
            {},
        ).await(7) shouldHaveSize 1
        verifyNoEffects()
    }

    @Test
    fun `public legacy manga raw response also requires pre request observation`() = runBlocking<Unit> {
        privacy(false)
        mangaSync().await(7, mockk(), mangaTracker)
        verifyNoEffects()
    }

    @Test
    fun `public legacy anime raw response also requires pre request observation`() = runBlocking<Unit> {
        privacy(false)
        animeSync().await(7, mockk(), animeTracker)
        verifyNoEffects()
    }
}
