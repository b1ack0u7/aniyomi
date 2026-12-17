package eu.kanade.tachiyomi.data.backup.restore.restorers

import aniyomi.domain.sync.causal.ItemKey
import eu.kanade.tachiyomi.data.backup.models.BackupAnime
import eu.kanade.tachiyomi.data.backup.models.BackupAnimeHistory
import eu.kanade.tachiyomi.data.backup.models.BackupChapter
import eu.kanade.tachiyomi.data.backup.models.BackupEpisode
import eu.kanade.tachiyomi.data.backup.models.BackupHistory
import eu.kanade.tachiyomi.data.backup.models.BackupManga
import eu.kanade.tachiyomi.data.backup.restore.ReviewedBackupChoice
import eu.kanade.tachiyomi.data.backup.restore.restorers.DuplicateBackupRestoreTest.AnimeFixture
import eu.kanade.tachiyomi.data.backup.restore.restorers.DuplicateBackupRestoreTest.MangaFixture
import io.kotest.matchers.shouldBe
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import java.util.Date

class IncognitoRestorePreserveProgressTest {

    @ParameterizedTest
    @ValueSource(longs = [0L, 42L])
    fun `manga preserveExistingProgressOnly freezes existing progress and omits incoming progress and history`(
        sourceId: Long,
    ) = runBlocking<Unit> {
        MangaFixture().use { fixture ->
            val initial = BackupManga(
                source = sourceId,
                url = "/manga",
                title = "Manga",
                favorite = false,
                chapters = listOf(
                    BackupChapter("/c1", "Ch 1", read = true, bookmark = true, lastPageRead = 17),
                ),
                history = listOf(BackupHistory("/c1", lastRead = 1000L, readDuration = 50L)),
            )
            fixture.restorer.restore(initial, emptyList())

            val incoming = BackupManga(
                source = sourceId,
                url = "/manga",
                title = "Manga Updated",
                favorite = true,
                chapters = listOf(
                    BackupChapter("/c1", "Ch 1 Renamed", read = false, bookmark = false, lastPageRead = 99),
                    BackupChapter("/c2", "Ch 2", read = true, bookmark = true, lastPageRead = 25),
                    BackupChapter("/c3", "Detached", read = true, catalogAvailable = false),
                ),
                history = listOf(
                    BackupHistory("/c1", lastRead = 9000L, readDuration = 200L),
                    BackupHistory("/c2", lastRead = 8000L, readDuration = 100L),
                ),
            )
            fixture.restorer.restoreReviewed(
                backupManga = incoming,
                backupCategories = emptyList(),
                choice = ReviewedBackupChoice.USE_BACKUP,
                guard = {},
                revalidate = { _, _ -> },
                onWarning = {},
                syncWrite = null,
                preserveExistingProgressOnly = true,
            )

            val savedManga = fixture.titles.getMangaByUrlAndSourceId("/manga", sourceId)!!
            savedManga.favorite shouldBe true
            savedManga.title shouldBe "Manga Updated"

            val savedChapters = fixture.chapters.getChapterByMangaId(savedManga.id).associateBy { it.url }
            savedChapters.keys shouldBe setOf("/c1", "/c2")
            savedChapters.getValue("/c1").let { ch ->
                ch.name shouldBe "Ch 1 Renamed"
                ch.read shouldBe true
                ch.bookmark shouldBe true
                ch.lastPageRead shouldBe 17L
            }
            savedChapters.getValue("/c2").let { ch ->
                ch.read shouldBe false
                ch.bookmark shouldBe false
                ch.lastPageRead shouldBe 0L
            }

            val history = fixture.db.historyQueries.getHistoryByMangaId(savedManga.id).executeAsList()
            history.size shouldBe 1
            history.single().last_read shouldBe Date(1000L)
            history.single().time_read shouldBe 50L
            fixture.db.catalogPersonalStateQueries.get(
                "",
                "",
                sourceId,
                ItemKey("fingerprint", "/manga").urlHash,
                ItemKey("fingerprint", "/c3").urlHash,
            ).executeAsOneOrNull() shouldBe null
        }
    }

    @ParameterizedTest
    @ValueSource(longs = [0L, 42L])
    fun `anime preserveExistingProgressOnly freezes existing progress and omits incoming progress and history`(
        sourceId: Long,
    ) = runBlocking<Unit> {
        AnimeFixture().use { fixture ->
            val initial = BackupAnime(
                source = sourceId,
                url = "/anime",
                title = "Anime",
                favorite = false,
                episodes = listOf(
                    BackupEpisode(
                        "/e1",
                        "Ep 1",
                        seen = true,
                        bookmark = true,
                        fillermark = true,
                        lastSecondSeen = 17_000L,
                        totalSeconds = 120_000L,
                    ),
                ),
                history = listOf(BackupAnimeHistory("/e1", lastRead = 1000L)),
            )
            fixture.restorer.restore(initial, emptyList(), null)

            val incoming = BackupAnime(
                source = sourceId,
                url = "/anime",
                title = "Anime Updated",
                favorite = true,
                episodes = listOf(
                    BackupEpisode(
                        "/e1",
                        "Ep 1 Renamed",
                        seen = false,
                        bookmark = false,
                        fillermark = false,
                        lastSecondSeen = 99_000L,
                        totalSeconds = 200_000L,
                    ),
                    BackupEpisode(
                        "/e2",
                        "Ep 2",
                        seen = true,
                        bookmark = true,
                        fillermark = true,
                        lastSecondSeen = 25_000L,
                        totalSeconds = 180_000L,
                    ),
                    BackupEpisode("/e3", "Detached", seen = true, catalogAvailable = false),
                ),
                history = listOf(
                    BackupAnimeHistory("/e1", lastRead = 9000L),
                    BackupAnimeHistory("/e2", lastRead = 8000L),
                ),
            )
            fixture.restorer.restoreReviewed(
                backupAnime = incoming,
                backupCategories = emptyList(),
                parentId = null,
                choice = ReviewedBackupChoice.USE_BACKUP,
                guard = {},
                revalidate = { _, _ -> },
                onWarning = {},
                syncWrite = null,
                preserveExistingProgressOnly = true,
            )

            val savedAnime = fixture.titles.getAnimeByUrlAndSourceId("/anime", sourceId)!!
            savedAnime.favorite shouldBe true
            savedAnime.title shouldBe "Anime Updated"

            val savedEpisodes = fixture.episodes.getEpisodeByAnimeId(savedAnime.id).associateBy { it.url }
            savedEpisodes.keys shouldBe setOf("/e1", "/e2")
            savedEpisodes.getValue("/e1").let { ep ->
                ep.name shouldBe "Ep 1 Renamed"
                ep.seen shouldBe true
                ep.bookmark shouldBe true
                ep.fillermark shouldBe true
                ep.lastSecondSeen shouldBe 17_000L
                ep.totalSeconds shouldBe 120_000L
            }
            savedEpisodes.getValue("/e2").let { ep ->
                ep.seen shouldBe false
                ep.bookmark shouldBe false
                ep.fillermark shouldBe false
                ep.lastSecondSeen shouldBe 0L
                ep.totalSeconds shouldBe 0L
            }

            val history = fixture.db.anime_historyQueries.getHistoryByAnimeId(savedAnime.id).executeAsList()
            history.size shouldBe 1
            history.single().last_seen shouldBe Date(1000L)
            fixture.db.catalogPersonalStateQueries.get(
                "",
                "",
                sourceId,
                ItemKey("fingerprint", "/anime").urlHash,
                ItemKey("fingerprint", "/e3").urlHash,
            ).executeAsOneOrNull() shouldBe null
        }
    }
}
