package aniyomi.data.sync.causal

import aniyomi.domain.sync.causal.BackupImportItem
import aniyomi.domain.sync.causal.BackupImportSource
import aniyomi.domain.sync.causal.BackupImportTitle
import aniyomi.domain.sync.causal.CreateCategory
import aniyomi.domain.sync.causal.EditionKey
import aniyomi.domain.sync.causal.Field
import aniyomi.domain.sync.causal.ItemKey
import aniyomi.domain.sync.causal.LocalIncorporationStatus
import aniyomi.domain.sync.causal.OrganizationContextPersistence
import aniyomi.domain.sync.causal.PersistencePoint
import aniyomi.domain.sync.causal.SetBookmark
import aniyomi.domain.sync.causal.SetFavorite
import aniyomi.domain.sync.causal.SetMemberships
import aniyomi.domain.sync.causal.Stack
import aniyomi.domain.sync.causal.SyncReducer
import aniyomi.domain.sync.causal.Value
import io.kotest.matchers.shouldBe
import io.mockk.every
import io.mockk.mockkObject
import io.mockk.unmockkObject
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource
import tachiyomi.data.items.chapter.ChapterRepositoryImpl
import tachiyomi.data.items.episode.EpisodeRepositoryImpl
import tachiyomi.domain.items.chapter.model.Chapter
import tachiyomi.domain.items.episode.model.Episode

class SyncCoreEngineCacheAndContinuationTest {
    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `repository state cache avoids redundant replays after write and invalidates on writes and rollbacks`(
        stack: Stack,
    ) = runBlocking<Unit> {
        SyncSqliteFixture(stack).use { fixture ->
            var failOnOutbox = false
            val repository = fixture.repository(failpoint = {
                if (failOnOutbox && it == PersistencePoint.OUTBOX) error("Simulated rollback")
            })
            val keys = fixture.prepare(repository)
            val titleId = requireNotNull(fixture.scalar("SELECT id FROM ${fixture.titleTable}")).toLong()
            val itemId = requireNotNull(fixture.scalar("SELECT id FROM ${fixture.itemTable}")).toLong()
            // RecordActivity puts this edition on the non-indexed fallback path (just like real opened titles).
            repository.author(keys.activity("opened-once"))
            while (!repository.prepareReviewedBackupProjection(128) {}) Unit

            repository.author(SetBookmark(keys.edition.id, keys.item.id, true))
            val expectedAfterBookmark = repository.state()

            var fullReplays = 0
            mockkObject(SyncReducer)
            try {
                every { SyncReducer.reduce(any(), any()) } answers {
                    fullReplays++
                    callOriginal()
                }
                every { SyncReducer.reduceForOpening(any(), any(), any()) } answers {
                    fullReplays++
                    callOriginal()
                }
                repository.state() shouldBe expectedAfterBookmark
                repository.reviewedBackupStates(setOf(keys.edition)).getValue(keys.edition.id) shouldBe
                    expectedAfterBookmark
                (repository as OrganizationContextPersistence).captureOrganizationContext { true }.state shouldBe
                    expectedAfterBookmark
                repository.captureContentSessions(titleId, listOf(-1L, itemId)) { true }?.state shouldBe
                    expectedAfterBookmark
                repository.captureContinuation(titleId) { true }?.state shouldBe expectedAfterBookmark
                fullReplays shouldBe 0
            } finally {
                unmockkObject(SyncReducer)
            }

            // A rolled-back write must not pollute the state cache.
            failOnOutbox = true
            runCatching { repository.author(SetFavorite(keys.edition.id, true)) }.isFailure shouldBe true
            failOnOutbox = false
            repository.state() shouldBe expectedAfterBookmark
            fixture.scalar("SELECT favorite FROM ${fixture.titleTable} WHERE id = $titleId") shouldBe "0"

            // A committed write invalidates the old revision and projects cleanly via scoped local rebuild.
            repository.author(CreateCategory("cat-reading", "Reading"))
            repository.author(SetMemberships(keys.edition.id, setOf("cat-reading")))
            repository.author(SetFavorite(keys.edition.id, true))
            val afterFavorite = repository.state()
            (afterFavorite == expectedAfterBookmark) shouldBe false
            fixture.scalar("SELECT favorite FROM ${fixture.titleTable} WHERE id = $titleId") shouldBe "1"
            fixture.scalar("SELECT user_bookmark FROM ${fixture.itemTable} WHERE id = $itemId") shouldBe "1"
            fixture.scalar(
                "SELECT count(*) FROM ${fixture.membershipTable} WHERE ${fixture.titleTable}_id = $titleId",
            ) shouldBe "1"
        }
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `local incorporation selects one continuation candidate without creating conflicts`(stack: Stack) =
        runBlocking<Unit> {
            // Tier 1: most-recent history timestamp wins even when multiple items have position > 0.
            SyncSqliteFixture(stack).use { fixture ->
                val (title, first) = fixture.seed(url = "/hist-title", itemUrl = "/ch-1")
                val second = fixture.addChild(title, "/ch-2", "Ch 2")
                val third = fixture.addChild(title, "/ch-3", "Ch 3")
                fixture.execute(
                    "UPDATE ${fixture.itemTable} SET ${fixture.progressColumn} = 10, ${fixture.completionColumn} = 1",
                )
                fixture.setHistory(first, 1_000L)
                fixture.setHistory(second, 5_000L)
                fixture.setHistory(third, 2_000L)

                val repo = fixture.repository()
                val preview = repo.previewLocalIncorporation { true }
                var job = repo.startLocalIncorporation(preview) { true }
                while (job.status == LocalIncorporationStatus.RUNNING) {
                    job = repo.resumeLocalIncorporation(job.jobId, 32) { true }
                }
                job.status shouldBe LocalIncorporationStatus.COMPLETE

                val state = repo.state()
                val edition = EditionKey("collection", stack, 1L, "/hist-title")
                state.blockedEditions shouldBe emptySet()
                val continuation = state.registers.filterKeys { it.kind == Field.CONTINUE }.values.single()
                continuation.conflictId shouldBe null
                continuation.candidates.size shouldBe 1
                continuation.value shouldBe Value.NullableIdValue(ItemKey(edition.id, "/ch-2").id)
            }

            // Tier 2: without history timestamps, latest incomplete item with position > 0 wins.
            SyncSqliteFixture(stack).use { fixture ->
                val (title, first) = fixture.seed(url = "/incomp-title", itemUrl = "/ch-1")
                val second = fixture.addChild(title, "/ch-2", "Ch 2")
                val third = fixture.addChild(title, "/ch-3", "Ch 3")
                fixture.execute(
                    "UPDATE ${fixture.itemTable} SET ${fixture.progressColumn} = 10, ${fixture.completionColumn} = 1 " +
                        "WHERE id IN ($first, $third)",
                )
                fixture.execute(
                    "UPDATE ${fixture.itemTable} SET ${fixture.progressColumn} = 4, ${fixture.completionColumn} = 0 " +
                        "WHERE id = $second",
                )

                val repo = fixture.repository()
                val preview = repo.previewLocalIncorporation { true }
                var job = repo.startLocalIncorporation(preview) { true }
                while (job.status == LocalIncorporationStatus.RUNNING) {
                    job = repo.resumeLocalIncorporation(job.jobId, 32) { true }
                }
                job.status shouldBe LocalIncorporationStatus.COMPLETE

                val state = repo.state()
                val edition = EditionKey("collection", stack, 1L, "/incomp-title")
                state.blockedEditions shouldBe emptySet()
                val continuation = state.registers.filterKeys { it.kind == Field.CONTINUE }.values.single()
                continuation.conflictId shouldBe null
                continuation.candidates.size shouldBe 1
                continuation.value shouldBe Value.NullableIdValue(ItemKey(edition.id, "/ch-2").id)
            }

            // Tier 3: when all positioned items are completed and have no history, latest positioned item wins.
            SyncSqliteFixture(stack).use { fixture ->
                val (title, _) = fixture.seed(url = "/done-title", itemUrl = "/ch-1")
                fixture.addChild(title, "/ch-2", "Ch 2")
                fixture.addChild(title, "/ch-3", "Ch 3")
                fixture.execute(
                    "UPDATE ${fixture.itemTable} SET ${fixture.progressColumn} = 12, ${fixture.completionColumn} = 1",
                )

                val repo = fixture.repository()
                val preview = repo.previewLocalIncorporation { true }
                var job = repo.startLocalIncorporation(preview) { true }
                while (job.status == LocalIncorporationStatus.RUNNING) {
                    job = repo.resumeLocalIncorporation(job.jobId, 32) { true }
                }
                job.status shouldBe LocalIncorporationStatus.COMPLETE

                val state = repo.state()
                val edition = EditionKey("collection", stack, 1L, "/done-title")
                state.blockedEditions shouldBe emptySet()
                val continuation = state.registers.filterKeys { it.kind == Field.CONTINUE }.values.single()
                continuation.conflictId shouldBe null
                continuation.candidates.size shouldBe 1
                continuation.value shouldBe Value.NullableIdValue(ItemKey(edition.id, "/ch-3").id)
            }
        }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `backup import selects a single continuation candidate with zero continue conflicts`(stack: Stack) =
        runBlocking<Unit> {
            SyncSqliteFixture(stack).use { fixture ->
                val repo = fixture.repository()
                val initPreview = repo.previewLocalIncorporation { true }
                var initJob = repo.startLocalIncorporation(initPreview) { true }
                while (initJob.status == LocalIncorporationStatus.RUNNING) {
                    initJob = repo.resumeLocalIncorporation(initJob.jobId, 32) { true }
                }
                val edition = EditionKey("collection", stack, 1L, "/backup-title")
                val source = BackupImportSource(
                    importSourceId = "b".repeat(64),
                    stack = stack,
                    titles = listOf(
                        BackupImportTitle(
                            sourceId = 1L,
                            url = edition.url,
                            name = "Backup Title",
                            favorite = true,
                            items = listOf(
                                BackupImportItem(
                                    url = "/ep-1",
                                    name = "Ep 1",
                                    completed = true,
                                    bookmark = false,
                                    position = 10L,
                                    historyUtcMs = listOf(1_000L),
                                ),
                                BackupImportItem(
                                    url = "/ep-2",
                                    name = "Ep 2",
                                    completed = true,
                                    bookmark = false,
                                    position = 15L,
                                    historyUtcMs = listOf(9_000L),
                                ),
                                BackupImportItem(
                                    url = "/ep-3",
                                    name = "Ep 3",
                                    completed = false,
                                    bookmark = false,
                                    position = 4L,
                                    historyUtcMs = listOf(3_000L),
                                ),
                            ),
                            categories = emptyList(),
                        ),
                    ),
                    categories = emptyList(),
                )
                val preview = repo.previewBackupImport(source) { true }
                var job = repo.startBackupImport(preview) { true }
                while (job.status == LocalIncorporationStatus.RUNNING) {
                    job = repo.resumeBackupImport(job.jobId, 32) { true }
                }
                job.status shouldBe LocalIncorporationStatus.COMPLETE

                val state = repo.state()
                state.blockedEditions shouldBe emptySet()
                val continuation = state.registers.filterKeys { it.kind == Field.CONTINUE }.values.single()
                continuation.conflictId shouldBe null
                continuation.candidates.size shouldBe 1
                continuation.value shouldBe Value.NullableIdValue(ItemKey(edition.id, "/ep-2").id)
            }
        }

    private suspend fun SyncSqliteFixture.addChild(titleId: Long, url: String, name: String): Long =
        if (stack == Stack.MANGA) {
            ChapterRepositoryImpl(requireNotNull(mangaHandler)).addAllChapters(
                listOf(Chapter.create().copy(mangaId = titleId, url = url, name = name)),
            ).single().id
        } else {
            EpisodeRepositoryImpl(requireNotNull(animeHandler)).addAllEpisodes(
                listOf(Episode.create().copy(animeId = titleId, url = url, name = name)),
            ).single().id
        }

    private suspend fun SyncSqliteFixture.setHistory(itemId: Long, timestamp: Long) {
        if (stack == Stack.MANGA) {
            execute("INSERT INTO history(chapter_id, last_read, time_read) VALUES($itemId, $timestamp, 0)")
        } else {
            execute("INSERT INTO anime_history(episode_id, last_seen) VALUES($itemId, $timestamp)")
        }
    }
}
