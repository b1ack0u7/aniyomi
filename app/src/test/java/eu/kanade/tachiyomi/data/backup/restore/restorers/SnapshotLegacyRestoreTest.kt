package eu.kanade.tachiyomi.data.backup.restore.restorers

import aniyomi.data.sync.causal.AnimeSyncRepository
import aniyomi.data.sync.causal.MangaSyncRepository
import aniyomi.domain.sync.causal.BackupIncorporationGate
import aniyomi.domain.sync.causal.ClearHistory
import aniyomi.domain.sync.causal.ContentSessions
import aniyomi.domain.sync.causal.HistoryScope
import aniyomi.domain.sync.causal.SnapshotAdmission
import aniyomi.domain.sync.causal.SnapshotAdmissionVerifier
import aniyomi.domain.sync.causal.SnapshotPhase
import aniyomi.domain.sync.causal.Stack
import aniyomi.domain.sync.causal.SyncPersistence
import aniyomi.domain.sync.causal.SyncScope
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

class SnapshotLegacyRestoreTest {
    @AfterEach
    fun detach() {
        ContentSessions.provider = null
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `staged protocol alone blocks legacy content restore with provider detached before any write`(stack: Stack) =
        runBlocking<Unit> {
            ContentSessions.provider = null
            val sourceScope = SyncScope("snapshot-collection", "epoch", "source")
            val targetScope = sourceScope.copy(deviceId = "target")
            val verifier = SnapshotAdmissionVerifier { _, _, _ -> true }
            if (stack == Stack.MANGA) {
                MangaFixture().use { source ->
                    MangaFixture().use { target ->
                        val backup = BackupManga(
                            1,
                            "/legacy-title",
                            title = "Original title",
                            chapters = listOf(BackupChapter("/legacy-child", "Original child", lastPageRead = 4)),
                            history = listOf(BackupHistory("/legacy-child", 12345, 0)),
                        )
                        target.restorer.requireLegacyState()
                        target.restorer.restore(backup, emptyList())
                        val before = requireNotNull(target.titles.getMangaByUrlAndSourceId(backup.url, backup.source))
                        val children = target.chapters.getChapterByMangaId(before.id)
                        val history = target.db.historyQueries.getHistoryByMangaId(before.id).executeAsList()
                        val repository = MangaSyncRepository(
                            target.handler,
                            targetScope,
                            snapshotAdmissionVerifier = verifier,
                        )
                        stage(MangaSyncRepository(source.handler, sourceScope), repository)
                        target.db.syncQueries.getEvents(targetScope.collectionId, targetScope.dataEpoch)
                            .executeAsList() shouldBe emptyList()
                        target.db.syncQueries.getBindings(targetScope.collectionId, targetScope.dataEpoch)
                            .executeAsList() shouldBe emptyList()
                        target.db.syncQueries.getScope(targetScope.collectionId, targetScope.dataEpoch, "target")
                            .executeAsOneOrNull() shouldBe null
                        BackupIncorporationGate().requireLegacy()
                        runCatching { target.restorer.requireLegacyState() }.isFailure shouldBe true
                        runCatching {
                            target.restorer.restore(
                                backup.copy(
                                    title = "Forbidden replacement",
                                    history = listOf(BackupHistory("/legacy-child", 99999, 0)),
                                ),
                                emptyList(),
                            )
                        }.isFailure shouldBe true
                        runCatching {
                            target.restorer.restore(backup.copy(url = "/forbidden-new-title"), emptyList())
                        }.isFailure shouldBe true
                        target.titles.getMangaByUrlAndSourceId(backup.url, backup.source) shouldBe before
                        target.chapters.getChapterByMangaId(before.id) shouldBe children
                        target.db.historyQueries.getHistoryByMangaId(before.id).executeAsList() shouldBe history
                        target.titles.getMangaByUrlAndSourceId("/forbidden-new-title", 1) shouldBe null
                    }
                }
            } else {
                AnimeFixture().use { source ->
                    AnimeFixture().use { target ->
                        val backup = BackupAnime(
                            1,
                            "/legacy-title",
                            title = "Original title",
                            episodes = listOf(BackupEpisode("/legacy-child", "Original child", lastSecondSeen = 4)),
                            history = listOf(BackupAnimeHistory("/legacy-child", 12345)),
                        )
                        target.restorer.requireLegacyState()
                        target.restorer.restore(backup, emptyList(), null)
                        val before = requireNotNull(target.titles.getAnimeByUrlAndSourceId(backup.url, backup.source))
                        val children = target.episodes.getEpisodeByAnimeId(before.id)
                        val history = target.db.anime_historyQueries.getHistoryByAnimeId(before.id).executeAsList()
                        val repository = AnimeSyncRepository(
                            target.handler,
                            targetScope,
                            snapshotAdmissionVerifier = verifier,
                        )
                        stage(AnimeSyncRepository(source.handler, sourceScope), repository)
                        target.db.syncQueries.getEvents(targetScope.collectionId, targetScope.dataEpoch)
                            .executeAsList() shouldBe emptyList()
                        target.db.syncQueries.getBindings(targetScope.collectionId, targetScope.dataEpoch)
                            .executeAsList() shouldBe emptyList()
                        target.db.syncQueries.getScope(targetScope.collectionId, targetScope.dataEpoch, "target")
                            .executeAsOneOrNull() shouldBe null
                        BackupIncorporationGate().requireLegacy()
                        runCatching { target.restorer.requireLegacyState() }.isFailure shouldBe true
                        runCatching {
                            target.restorer.restore(
                                backup.copy(
                                    title = "Forbidden replacement",
                                    history = listOf(BackupAnimeHistory("/legacy-child", 99999)),
                                ),
                                emptyList(),
                                null,
                            )
                        }.isFailure shouldBe true
                        runCatching {
                            target.restorer.restore(backup.copy(url = "/forbidden-new-title"), emptyList(), null)
                        }.isFailure shouldBe true
                        target.titles.getAnimeByUrlAndSourceId(backup.url, backup.source) shouldBe before
                        target.episodes.getEpisodeByAnimeId(before.id) shouldBe children
                        target.db.anime_historyQueries.getHistoryByAnimeId(before.id).executeAsList() shouldBe history
                        target.titles.getAnimeByUrlAndSourceId("/forbidden-new-title", 1) shouldBe null
                    }
                }
            }
        }

    private suspend fun stage(source: SyncPersistence, target: SyncPersistence) {
        source.author(ClearHistory(HistoryScope()), operationId = "admitted-staged-barrier")
        val job = source.prepareSnapshot { true }
        repeat(16) {
            if (source.snapshots().single().phase != SnapshotPhase.VERIFIED) {
                source.resumeSnapshot(job.snapshotId) { true }
            }
        }
        val imported = target.importSnapshot(
            source.exportSnapshot(job.snapshotId) { true },
            SnapshotAdmission("fixture-authority", "controlled-admission"),
        ) { true }
        imported.phase shouldBe SnapshotPhase.VERIFIED
        target.state().appliedOperationIds shouldBe emptySet()
        target.checkpoints() shouldBe emptyMap()
        target.outbox() shouldBe emptyList()
    }
}
