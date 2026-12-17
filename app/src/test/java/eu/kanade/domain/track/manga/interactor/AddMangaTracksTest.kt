package eu.kanade.domain.track.manga.interactor

import aniyomi.domain.sync.causal.ContentSessions
import aniyomi.domain.sync.causal.SecondaryContentIdentity
import aniyomi.domain.sync.causal.Stack
import aniyomi.domain.sync.causal.TrackerIncomingLocal
import aniyomi.domain.sync.causal.TrackerIncomingObservation
import aniyomi.domain.sync.causal.TrackerIncomingPlan
import eu.kanade.domain.source.manga.interactor.GetMangaIncognitoState
import eu.kanade.domain.sync.TrackerIncomingInbox
import eu.kanade.tachiyomi.data.database.models.manga.MangaTrack
import eu.kanade.tachiyomi.data.track.BaseTracker
import eu.kanade.tachiyomi.data.track.EnhancedMangaTracker
import eu.kanade.tachiyomi.data.track.MangaTracker
import eu.kanade.tachiyomi.data.track.TrackerManager
import eu.kanade.tachiyomi.source.MangaSource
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
import tachiyomi.domain.entries.manga.model.Manga
import tachiyomi.domain.history.manga.interactor.GetMangaHistory
import tachiyomi.domain.items.chapter.interactor.GetChaptersByMangaId
import java.time.Instant
import java.util.TimeZone

class AddMangaTracksTest {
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
            val account = mockk<BaseTracker>(moreInterfaces = arrayOf(MangaTracker::class))
            val tracker = account as MangaTracker
            every { account.id } returns 181818
            val getItems = mockk<GetChaptersByMangaId>()
            val getHistory = mockk<GetMangaHistory>()
            val privacy = mockk<GetMangaIncognitoState>()
            every { privacy.await(null) } returns false
            val local = TrackerIncomingLocal(
                Stack.MANGA,
                "Entry",
                SecondaryContentIdentity(7, 1, "/entry", editionGeneration = 1, editionBindings = emptySet()),
                181818,
                null,
                null,
                emptyList(),
            )
            val observed = TrackerIncomingObservation.open(local) { true }
            coEvery { TrackerIncomingInbox.observe(Stack.MANGA, 7, account, any(), any()) } returns observed
            coEvery { TrackerIncomingInbox.validate(observed) } just Runs
            val preview = slot<TrackerIncomingPlan>()
            every { TrackerIncomingInbox.offer(capture(preview)) } just Runs
            fun track() = MangaTrack.create(181818).apply {
                id = 8
                manga_id = 7
                remote_id = 100
                title = "Entry"
                tracking_url = "/controlled/remote"
            }
            coEvery { tracker.bind(any(), false) } returns track().apply { started_reading_date = date }
            val addTracks = AddMangaTracks(
                insertTrack = mockk(),
                syncChapterProgressWithTrack = mockk(),
                getChaptersByMangaId = getItems,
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
        val privacy = mockk<GetMangaIncognitoState>()
        every { privacy.await(any()) } returns true
        var blocked = 0
        val addTracks = AddMangaTracks(
            insertTrack = mockk(),
            syncChapterProgressWithTrack = mockk(),
            getChaptersByMangaId = mockk(),
            trackerManager = trackerManager,
            getHistory = mockk(),
            getIncognitoState = privacy,
            sourcePreferences = mockk(),
            onImportBlocked = { blocked++ },
        )

        addTracks.bindEnhancedTrackers(
            manga = Manga.create().copy(id = 7, source = 1, url = "/entry"),
            source = mockk<MangaSource>(),
            isCurrent = { false },
        )

        blocked shouldBe 0
    }

    @Test
    fun `bindEnhancedTrackers reports blocked when matching enhanced tracker exists in incognito`() = runTest {
        val source = mockk<MangaSource>()
        val enhanced = mockk<BaseTracker>(moreInterfaces = arrayOf(EnhancedMangaTracker::class))
        every { enhanced.id } returns 181818
        every { (enhanced as EnhancedMangaTracker).accept(source) } returns true
        val trackerManager = mockk<TrackerManager>()
        every { trackerManager.loggedInTrackers() } returns listOf(enhanced)
        val privacy = mockk<GetMangaIncognitoState>()
        every { privacy.await(1L) } returns true
        var blocked = 0
        val addTracks = AddMangaTracks(
            insertTrack = mockk(),
            syncChapterProgressWithTrack = mockk(),
            getChaptersByMangaId = mockk(),
            trackerManager = trackerManager,
            getHistory = mockk(),
            getIncognitoState = privacy,
            sourcePreferences = mockk(),
            onImportBlocked = { blocked++ },
        )

        addTracks.bindEnhancedTrackers(
            manga = Manga.create().copy(id = 7, source = 1L, url = "/entry"),
            source = source,
        )

        blocked shouldBe 1
    }
}
