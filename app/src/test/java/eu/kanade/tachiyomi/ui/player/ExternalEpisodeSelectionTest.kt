package eu.kanade.tachiyomi.ui.player

import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test
import tachiyomi.domain.items.episode.model.Episode

class ExternalEpisodeSelectionTest {
    private val before = Episode.create().copy(id = 8, animeId = 7, url = "/episode")

    @Test
    fun `postcommit progress and marks do not change the playback episode identity`() {
        val committed = before.copy(
            seen = true,
            bookmark = true,
            fillermark = true,
            lastSecondSeen = 89000,
            totalSeconds = 90000,
        )
        currentExternalEpisodeIndex(listOf(before.copy(id = 9, url = "/other"), committed), before) shouldBe 1
    }

    @Test
    fun `a reused row id cannot select another episode URL`() {
        currentExternalEpisodeIndex(listOf(before.copy(url = "/replacement")), before) shouldBe -1
    }

    @Test
    fun `the same child id and URL under another parent cannot inherit the cleanup command`() {
        currentExternalEpisodeIndex(listOf(before.copy(animeId = 9)), before) shouldBe -1
    }
}
