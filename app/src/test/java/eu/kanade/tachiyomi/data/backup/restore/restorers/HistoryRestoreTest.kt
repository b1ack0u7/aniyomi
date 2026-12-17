package eu.kanade.tachiyomi.data.backup.restore.restorers

import aniyomi.domain.sync.causal.ContentSessions
import aniyomi.domain.sync.causal.Stack
import eu.kanade.tachiyomi.data.backup.models.BackupAnime
import eu.kanade.tachiyomi.data.backup.models.BackupAnimeHistory
import eu.kanade.tachiyomi.data.backup.models.BackupChapter
import eu.kanade.tachiyomi.data.backup.models.BackupEpisode
import eu.kanade.tachiyomi.data.backup.models.BackupHistory
import eu.kanade.tachiyomi.data.backup.models.BackupManga
import eu.kanade.tachiyomi.data.backup.restore.restorers.DuplicateBackupRestoreTest.AnimeFixture
import eu.kanade.tachiyomi.data.backup.restore.restorers.DuplicateBackupRestoreTest.MangaFixture
import io.kotest.matchers.shouldBe
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource

class HistoryRestoreTest {
    @AfterEach
    fun detach() {
        ContentSessions.provider = null
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `scope footprint alone blocks real legacy restore before any metadata or historical write`(stack: Stack) =
        runBlocking<Unit> {
            ContentSessions.provider = null
            val collection = "detached-collection"
            val epoch = "detached-epoch"
            if (stack == Stack.MANGA) {
                MangaFixture().use { fixture ->
                    val backup = BackupManga(
                        1,
                        "/legacy-parent",
                        title = "Original title",
                        chapters = listOf(BackupChapter("/legacy-child", "Original child", lastPageRead = 4)),
                        history = listOf(BackupHistory("/legacy-child", 12345, 0)),
                    )
                    fixture.restorer.restore(backup, emptyList())
                    val before = requireNotNull(fixture.titles.getMangaByUrlAndSourceId(backup.url, backup.source))
                    val children = fixture.chapters.getChapterByMangaId(before.id)
                    val history = fixture.db.historyQueries.getHistoryByMangaId(before.id).executeAsList()
                    fixture.db.syncQueries.insertScope(collection, epoch, "detached-device")
                    fixture.db.syncQueries.getBindings(collection, epoch).executeAsList() shouldBe emptyList()
                    fixture.db.syncQueries.getEvents(collection, epoch).executeAsList() shouldBe emptyList()
                    runCatching { fixture.restorer.requireLegacyState() }.isFailure shouldBe true
                    runCatching {
                        fixture.restorer.restore(
                            backup.copy(
                                title = "MUST-NOT-REPLACE-TITLE",
                                chapters = listOf(
                                    BackupChapter("/legacy-child", "Changed child", read = true, lastPageRead = 99),
                                ),
                                history = listOf(BackupHistory("/legacy-child", 99999, 0)),
                            ),
                            emptyList(),
                        )
                    }.isFailure shouldBe true
                    fixture.titles.getMangaByUrlAndSourceId(backup.url, backup.source) shouldBe before
                    fixture.chapters.getChapterByMangaId(before.id) shouldBe children
                    fixture.db.historyQueries.getHistoryByMangaId(before.id).executeAsList() shouldBe history
                    runCatching {
                        fixture.restorer.restore(backup.copy(url = "/new-forbidden-parent"), emptyList())
                    }.isFailure shouldBe true
                    fixture.titles.getMangaByUrlAndSourceId("/new-forbidden-parent", 1) shouldBe null
                }
            } else {
                AnimeFixture().use { fixture ->
                    val backup = BackupAnime(
                        1,
                        "/legacy-parent",
                        title = "Original title",
                        episodes = listOf(BackupEpisode("/legacy-child", "Original child", lastSecondSeen = 4)),
                        history = listOf(BackupAnimeHistory("/legacy-child", 12345)),
                    )
                    fixture.restorer.restore(backup, emptyList(), null)
                    val before = requireNotNull(fixture.titles.getAnimeByUrlAndSourceId(backup.url, backup.source))
                    val children = fixture.episodes.getEpisodeByAnimeId(before.id)
                    val history = fixture.db.anime_historyQueries.getHistoryByAnimeId(before.id).executeAsList()
                    fixture.db.syncQueries.insertScope(collection, epoch, "detached-device")
                    fixture.db.syncQueries.getBindings(collection, epoch).executeAsList() shouldBe emptyList()
                    fixture.db.syncQueries.getEvents(collection, epoch).executeAsList() shouldBe emptyList()
                    runCatching { fixture.restorer.requireLegacyState() }.isFailure shouldBe true
                    runCatching {
                        fixture.restorer.restore(
                            backup.copy(
                                title = "MUST-NOT-REPLACE-TITLE",
                                episodes = listOf(
                                    BackupEpisode("/legacy-child", "Changed child", seen = true, lastSecondSeen = 99),
                                ),
                                history = listOf(BackupAnimeHistory("/legacy-child", 99999)),
                            ),
                            emptyList(),
                            null,
                        )
                    }.isFailure shouldBe true
                    fixture.titles.getAnimeByUrlAndSourceId(backup.url, backup.source) shouldBe before
                    fixture.episodes.getEpisodeByAnimeId(before.id) shouldBe children
                    fixture.db.anime_historyQueries.getHistoryByAnimeId(before.id).executeAsList() shouldBe history
                    runCatching {
                        fixture.restorer.restore(backup.copy(url = "/new-forbidden-parent"), emptyList(), null)
                    }.isFailure shouldBe true
                    fixture.titles.getAnimeByUrlAndSourceId("/new-forbidden-parent", 1) shouldBe null
                }
            }
        }
}
