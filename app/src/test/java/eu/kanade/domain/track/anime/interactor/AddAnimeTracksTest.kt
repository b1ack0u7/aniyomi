package eu.kanade.domain.track.anime.interactor

import aniyomi.domain.sync.causal.ContentSessions
import aniyomi.domain.sync.causal.SecondaryContentIdentity
import aniyomi.domain.sync.causal.Stack
import aniyomi.domain.sync.causal.TrackerIncomingLocal
import aniyomi.domain.sync.causal.TrackerIncomingObservation
import aniyomi.domain.sync.causal.TrackerIncomingPlan
import eu.kanade.domain.source.anime.interactor.GetAnimeIncognitoState
import eu.kanade.domain.sync.TrackerIncomingInbox
import eu.kanade.tachiyomi.animesource.AnimeSource
import eu.kanade.tachiyomi.data.database.models.anime.AnimeTrack
import eu.kanade.tachiyomi.data.track.AnimeTracker
import eu.kanade.tachiyomi.data.track.BaseTracker
import eu.kanade.tachiyomi.data.track.EnhancedAnimeTracker
import eu.kanade.tachiyomi.data.track.TrackerManager
import io.kotest.matchers.shouldBe
import io.mockk.Runs
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.just
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.slot
import io.mockk.unmockkObject
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource
import tachiyomi.domain.entries.anime.model.Anime
import tachiyomi.domain.history.anime.interactor.GetAnimeHistory
import tachiyomi.domain.items.episode.interactor.GetEpisodesByAnimeId
import java.time.Instant
import java.util.TimeZone

class AddAnimeTracksTest {
    @ParameterizedTest
    @CsvSource(
        "Pacific/Kiritimati, 2026-10-20T10:05:00Z",
        "America/Los_Angeles, 2026-10-21T06:55:00Z",
        "UTC, 2026-10-21T00:05:00Z",
    )
    fun `received original date stays UTC in preview without inferring or sending a local history date`(
        zone: String,
        timestamp: String,
    ) = runTest {
        val originalZone = TimeZone.getDefault()
        val originalProvider = ContentSessions.provider
        mockkObject(TrackerIncomingInbox)
        try {
            ContentSessions.provider = null
            TimeZone.setDefault(TimeZone.getTimeZone(zone))
            val date = Instant.parse(timestamp).toEpochMilli()
            val account = mockk<BaseTracker>(moreInterfaces = arrayOf(AnimeTracker::class))
            val tracker = account as AnimeTracker
            every { account.id } returns 181818
            val getItems = mockk<GetEpisodesByAnimeId>()
            val getHistory = mockk<GetAnimeHistory>()
            val privacy = mockk<GetAnimeIncognitoState>()
            every { privacy.await(null) } returns false
            val local = TrackerIncomingLocal(
                Stack.ANIME,
                "Entry",
                SecondaryContentIdentity(7, 1, "/entry", editionGeneration = 1, editionBindings = emptySet()),
                181818,
                null,
                null,
                emptyList(),
            )
            val observed = TrackerIncomingObservation.open(local) { true }
            coEvery { TrackerIncomingInbox.observe(Stack.ANIME, 7, account, any(), any()) } returns observed
            coEvery { TrackerIncomingInbox.validate(observed) } just Runs
            val preview = slot<TrackerIncomingPlan>()
            every { TrackerIncomingInbox.offer(capture(preview)) } just Runs
            fun track() = AnimeTrack.create(181818).apply {
                id = 8
                anime_id = 7
                remote_id = 100
                title = "Entry"
                tracking_url = "/controlled/remote"
            }
            coEvery { tracker.bind(any(), false) } returns track().apply { started_watching_date = date }
            val addTracks = AddAnimeTracks(
                insertTrack = mockk(),
                syncChapterProgressWithTrack = mockk(),
                getEpisodesByAnimeId = getItems,
                trackerManager = mockk(),
                getHistory = getHistory,
                getIncognitoState = privacy,
                sourcePreferences = mockk(),
                onImportBlocked = {},
            )
            addTracks.bind(tracker, track(), 7)
            preview.captured.remote.startDate shouldBe date
            coVerify(exactly = 0) { getHistory.await(any()) }
            coVerify(exactly = 0) { getItems.await(any()) }
            coVerify(exactly = 0) { tracker.setRemoteStartDate(any(), any()) }
            coVerify(exactly = 0) { tracker.update(any(), any()) }
        } finally {
            unmockkObject(TrackerIncomingInbox)
            ContentSessions.provider = originalProvider
            TimeZone.setDefault(originalZone)
        }
    }

    @Test
    fun `bindEnhancedTrackers skips blocked toast when no logged in enhanced tracker accepts source`() = runTest {
        val trackerManager = mockk<TrackerManager>()
        every { trackerManager.loggedInTrackers() } returns emptyList()
        val privacy = mockk<GetAnimeIncognitoState>()
        every { privacy.await(any()) } returns true
        var blocked = 0
        val addTracks = AddAnimeTracks(
            insertTrack = mockk(),
            syncChapterProgressWithTrack = mockk(),
            getEpisodesByAnimeId = mockk(),
            trackerManager = trackerManager,
            getHistory = mockk(),
            getIncognitoState = privacy,
            sourcePreferences = mockk(),
            onImportBlocked = { blocked++ },
        )

        addTracks.bindEnhancedTrackers(
            anime = Anime.create().copy(id = 7, source = 1, url = "/entry"),
            source = mockk<AnimeSource>(),
            isCurrent = { false },
        )

        blocked shouldBe 0
    }

    @Test
    fun `bindEnhancedTrackers reports blocked when matching enhanced tracker exists in incognito`() = runTest {
        val source = mockk<AnimeSource>()
        val enhanced = mockk<BaseTracker>(moreInterfaces = arrayOf(EnhancedAnimeTracker::class))
        every { enhanced.id } returns 181818
        every { (enhanced as EnhancedAnimeTracker).accept(source) } returns true
        val trackerManager = mockk<TrackerManager>()
        every { trackerManager.loggedInTrackers() } returns listOf(enhanced)
        val privacy = mockk<GetAnimeIncognitoState>()
        every { privacy.await(1L) } returns true
        var blocked = 0
        val addTracks = AddAnimeTracks(
            insertTrack = mockk(),
            syncChapterProgressWithTrack = mockk(),
            getEpisodesByAnimeId = mockk(),
            trackerManager = trackerManager,
            getHistory = mockk(),
            getIncognitoState = privacy,
            sourcePreferences = mockk(),
            onImportBlocked = { blocked++ },
        )

        addTracks.bindEnhancedTrackers(
            anime = Anime.create().copy(id = 7, source = 1L, url = "/entry"),
            source = source,
        )

        blocked shouldBe 1
    }
}
