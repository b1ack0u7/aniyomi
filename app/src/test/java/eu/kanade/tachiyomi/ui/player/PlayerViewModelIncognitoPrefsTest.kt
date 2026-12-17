package eu.kanade.tachiyomi.ui.player

import android.content.Context
import android.content.pm.ActivityInfo
import android.media.AudioManager
import android.view.inputmethod.InputMethodManager
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.viewModelScope
import eu.kanade.domain.entries.anime.interactor.SetAnimeViewerFlags
import eu.kanade.domain.ui.UiPreferences
import eu.kanade.tachiyomi.data.database.models.anime.Episode
import eu.kanade.tachiyomi.data.download.anime.AnimeDownloadManager
import eu.kanade.tachiyomi.data.download.anime.model.AnimeDownload
import eu.kanade.tachiyomi.ui.player.settings.GesturePreferences
import eu.kanade.tachiyomi.ui.player.settings.PlayerPreferences
import io.kotest.matchers.shouldBe
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import tachiyomi.core.common.preference.Preference
import tachiyomi.domain.custombuttons.interactor.GetCustomButtons
import tachiyomi.domain.download.service.DownloadPreferences
import tachiyomi.domain.entries.anime.interactor.GetAnime
import tachiyomi.domain.entries.anime.model.Anime
import tachiyomi.domain.track.anime.interactor.GetAnimeTracks
import java.io.File

class PlayerViewModelIncognitoPrefsTest {
    @BeforeEach
    fun prepare() {
        Dispatchers.setMain(StandardTestDispatcher())
    }

    @AfterEach
    fun cleanup() {
        Dispatchers.resetMain()
    }

    @Test
    fun `incognito blocks aniSkipResponse, keeps skip intro and toggles in memory, and drops episodeToDownload`() =
        runBlocking<Unit> {
            val fixture = Fixture()
            try {
                val anime = Anime.create().copy(id = 10L, source = 7L, favorite = true, viewerFlags = 0L)
                val episode = mockk<Episode>(relaxed = true) {
                    every { id } returns 99L
                    every { anime_id } returns 10L
                    every { episode_number } returns 1f
                }
                fixture.model.seedSessionForTest(anime = anime, episode = episode, incognito = true)

                fixture.model.aniSkipResponse(playerDuration = 1440) shouldBe null
                coVerify(exactly = 0) { fixture.getTracks.await(any()) }

                fixture.model.setAnimeSkipIntroLength(90L)
                fixture.model.getAnimeSkipIntroLength() shouldBe 90
                fixture.model.currentAnime.value?.skipIntroLength shouldBe 90
                fixture.model.currentAnime.value?.skipIntroDisable shouldBe false

                fixture.model.setAnimeSkipIntroLength(0L)
                fixture.model.getAnimeSkipIntroLength() shouldBe 0
                fixture.model.currentAnime.value?.skipIntroDisable shouldBe true

                fixture.model.setAutoPlay(true)
                fixture.model.autoPlayEnabled.value shouldBe true

                fixture.model.changeVideoAspect(VideoAspect.Crop)
                fixture.model.videoAspect.value shouldBe VideoAspect.Crop

                fixture.model.cycleScreenRotations()
                fixture.requestedOrientation shouldBe ActivityInfo.SCREEN_ORIENTATION_SENSOR_PORTRAIT

                val downloadField = PlayerViewModel::class.java
                    .getDeclaredField("episodeToDownload")
                    .apply { isAccessible = true }
                downloadField.set(fixture.model, mockk<AnimeDownload>())
                val onCleared = PlayerViewModel::class.java
                    .getDeclaredMethod("onCleared")
                    .apply { isAccessible = true }
                onCleared.invoke(fixture.model)

                coVerify(exactly = 0) { fixture.setAnimeViewerFlags.awaitSetSkipIntroLength(any(), any()) }
                coVerify(exactly = 0) { fixture.getAnime.await(any()) }
                verify(exactly = 0) { fixture.autoplayPref.set(any()) }
                verify(exactly = 0) { fixture.aspectPref.set(any()) }
                verify(exactly = 0) { fixture.orientationPref.set(any()) }
                verify(exactly = 0) { fixture.downloadManager.addDownloadsToStartOfQueue(any()) }
            } finally {
                fixture.model.viewModelScope.cancel()
            }
        }

    @Test
    fun `public player toggles still persist to player preferences`() {
        val fixture = Fixture()
        try {
            val anime = Anime.create().copy(id = 10L, source = 7L, favorite = true, viewerFlags = 0L)
            fixture.model.seedSessionForTest(anime = anime, incognito = false)

            fixture.model.setAutoPlay(true)
            fixture.model.changeVideoAspect(VideoAspect.Crop)
            fixture.model.cycleScreenRotations()

            verify(exactly = 1) { fixture.autoplayPref.set(true) }
            verify(exactly = 1) { fixture.aspectPref.set(VideoAspect.Crop) }
            verify(exactly = 1) { fixture.orientationPref.set(PlayerOrientation.SensorPortrait) }
        } finally {
            fixture.model.viewModelScope.cancel()
        }
    }

    private class Fixture {
        var requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
        val autoplayPref = mockk<Preference<Boolean>>(relaxed = true) {
            every { get() } returns false
        }
        val aspectPref = mockk<Preference<VideoAspect>>(relaxed = true) {
            every { get() } returns VideoAspect.Fit
        }
        val orientationPref = mockk<Preference<PlayerOrientation>>(relaxed = true) {
            every { get() } returns PlayerOrientation.SensorLandscape
        }
        val setAnimeViewerFlags = mockk<SetAnimeViewerFlags>(relaxed = true)
        val getAnime = mockk<GetAnime>(relaxed = true)
        val getTracks = mockk<GetAnimeTracks>(relaxed = true)
        val downloadManager = mockk<AnimeDownloadManager>(relaxed = true)

        private val audioManager = mockk<AudioManager> {
            every { getStreamVolume(any()) } returns 5
            every { getStreamMaxVolume(any()) } returns 15
        }
        private val activity = mockk<PlayerActivity>(relaxed = true) {
            every { cacheDir } returns File("/tmp")
            every { audioManager } returns this@Fixture.audioManager
            every { getSystemService(Context.INPUT_METHOD_SERVICE) } returns mockk<InputMethodManager>(relaxed = true)
            every { requestedOrientation } answers { this@Fixture.requestedOrientation }
            every { requestedOrientation = any() } answers { this@Fixture.requestedOrientation = firstArg() }
        }
        private val playerPreferences = mockk<PlayerPreferences> {
            every { playerSpeed() } returns mockk { every { get() } returns 1f }
            every { autoplayEnabled() } returns autoplayPref
            every { aspectState() } returns aspectPref
            every { hideControls() } returns mockk { every { get() } returns false }
            every { defaultPlayerOrientationType() } returns orientationPref
            every { enableSkipIntro() } returns mockk { every { get() } returns false }
            every { autoSkipIntro() } returns mockk { every { get() } returns false }
            every { enableNetflixStyleIntroSkip() } returns mockk { every { get() } returns false }
            every { waitingTimeIntroSkip() } returns mockk { every { get() } returns 5 }
        }
        private val gesturePreferences = mockk<GesturePreferences> {
            every { skipLengthPreference() } returns mockk { every { get() } returns 10 }
            every { playerSmoothSeek() } returns mockk { every { get() } returns false }
            every { showSeekBar() } returns mockk { every { get() } returns true }
            every { defaultIntroLength() } returns mockk { every { get() } returns 85 }
        }
        private val downloadPreferences = mockk<DownloadPreferences> {
            every { autoDownloadWhileWatching() } returns mockk { every { get() } returns 0 }
        }
        private val uiPreferences = mockk<UiPreferences> {
            every { relativeTime() } returns mockk { every { get() } returns false }
            every { dateFormat() } returns mockk { every { get() } returns "" }
        }
        private val getCustomButtons = mockk<GetCustomButtons> {
            coEvery { getAll() } returns emptyList()
        }

        val model = PlayerViewModel(
            activity = activity,
            savedState = SavedStateHandle(),
            sourceManager = mockk(relaxed = true),
            downloadManager = downloadManager,
            imageSaver = mockk(relaxed = true),
            downloadPreferences = downloadPreferences,
            trackPreferences = mockk(relaxed = true),
            trackEpisode = mockk(relaxed = true),
            getAnime = getAnime,
            getNextEpisodes = mockk(relaxed = true),
            getEpisodesByAnimeId = mockk(relaxed = true),
            getAnimeCategories = mockk(relaxed = true),
            getTracks = getTracks,
            upsertHistory = mockk(relaxed = true),
            updateEpisode = mockk(relaxed = true),
            setAnimeViewerFlags = setAnimeViewerFlags,
            playerPreferences = playerPreferences,
            gesturePreferences = gesturePreferences,
            basePreferences = mockk(relaxed = true),
            getCustomButtons = getCustomButtons,
            trackSelect = mockk(relaxed = true),
            getIncognitoState = mockk(relaxed = true),
            libraryPreferences = mockk(relaxed = true),
            uiPreferences = uiPreferences,
            mpvPropertyString = { "no" },
            mpvPropertyInt = { 100 },
            mpvSetPropertyDouble = { _, _ -> },
        )
    }
}
