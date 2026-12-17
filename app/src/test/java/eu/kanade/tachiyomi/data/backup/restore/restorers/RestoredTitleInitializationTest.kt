package eu.kanade.tachiyomi.data.backup.restore.restorers

import aniyomi.domain.sync.causal.Stack
import eu.kanade.tachiyomi.data.backup.models.BackupAnime
import eu.kanade.tachiyomi.data.backup.models.BackupManga
import io.kotest.matchers.shouldBe
import io.mockk.coVerify
import io.mockk.slot
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource
import tachiyomi.domain.entries.anime.model.Anime
import tachiyomi.domain.entries.manga.model.Manga

class RestoredTitleInitializationTest {
    @ParameterizedTest
    @CsvSource("MANGA, true", "MANGA, false", "ANIME, true", "ANIME, false")
    fun `new title persists the same initialization state returned to restore details`(
        stack: Stack,
        hasDescription: Boolean,
    ) = runBlocking<Unit> {
        val description = "Restored public description".takeIf { hasDescription }
        if (stack == Stack.MANGA) {
            DuplicateBackupRestoreTest.MangaFixture().use { fixture ->
                fixture.restorer.restore(
                    BackupManga(1, "/restored", "Restored title", description = description),
                    emptyList(),
                )
                val persisted = requireNotNull(fixture.titles.getMangaByUrlAndSourceId("/restored", 1))
                persisted.initialized shouldBe hasDescription
                persisted.description shouldBe description
                fixture.handler.awaitOne { mangaQueries.getMangaById(persisted.id) }.state_initialized
                    .shouldBe(hasDescription)
                val returned = slot<Manga>()
                coVerify(exactly = 1) {
                    fixture.updateManga.awaitUpdateFetchInterval(capture(returned), any(), any(), null)
                }
                returned.captured.id shouldBe persisted.id
                returned.captured.initialized shouldBe persisted.initialized
                returned.captured.description shouldBe persisted.description
            }
        } else {
            DuplicateBackupRestoreTest.AnimeFixture().use { fixture ->
                val restoredId = fixture.restorer.restore(
                    BackupAnime(1, "/restored", "Restored title", description = description),
                    emptyList(),
                    parentId = null,
                )
                val persisted = requireNotNull(fixture.titles.getAnimeByUrlAndSourceId("/restored", 1))
                persisted.id shouldBe restoredId
                persisted.initialized shouldBe hasDescription
                persisted.description shouldBe description
                fixture.handler.awaitOne { animeQueries.getAnimeById(persisted.id) }.state_initialized
                    .shouldBe(hasDescription)
                val returned = slot<Anime>()
                coVerify(exactly = 1) {
                    fixture.updateAnime.awaitUpdateFetchInterval(capture(returned), any(), any(), null)
                }
                returned.captured.id shouldBe persisted.id
                returned.captured.initialized shouldBe persisted.initialized
                returned.captured.description shouldBe persisted.description
            }
        }
    }
}
