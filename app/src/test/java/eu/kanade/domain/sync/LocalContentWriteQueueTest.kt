package eu.kanade.domain.sync

import aniyomi.data.sync.causal.AnimeSyncRepository
import aniyomi.data.sync.causal.MangaSyncRepository
import aniyomi.domain.sync.causal.Advance
import aniyomi.domain.sync.causal.ContentSessions
import aniyomi.domain.sync.causal.ContentSyncProvider
import aniyomi.domain.sync.causal.ContentSyncTarget
import aniyomi.domain.sync.causal.DeclareEdition
import aniyomi.domain.sync.causal.DeclareItem
import aniyomi.domain.sync.causal.EditionKey
import aniyomi.domain.sync.causal.ItemKey
import aniyomi.domain.sync.causal.Position
import aniyomi.domain.sync.causal.RecordActivity
import aniyomi.domain.sync.causal.Reposition
import aniyomi.domain.sync.causal.SetBookmark
import aniyomi.domain.sync.causal.SetCompletion
import aniyomi.domain.sync.causal.Stack
import aniyomi.domain.sync.causal.SyncCommand
import aniyomi.domain.sync.causal.SyncPersistence
import aniyomi.domain.sync.causal.SyncScope
import eu.kanade.tachiyomi.data.backup.models.BackupAnime
import eu.kanade.tachiyomi.data.backup.models.BackupChapter
import eu.kanade.tachiyomi.data.backup.models.BackupEpisode
import eu.kanade.tachiyomi.data.backup.models.BackupManga
import eu.kanade.tachiyomi.data.backup.restore.restorers.DuplicateBackupRestoreTest
import eu.kanade.tachiyomi.source.model.Page
import eu.kanade.tachiyomi.ui.reader.ReaderPageProgress
import eu.kanade.tachiyomi.ui.reader.model.ReaderChapter
import eu.kanade.tachiyomi.ui.reader.model.ReaderPage
import io.kotest.matchers.shouldBe
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Job
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import kotlin.coroutines.CoroutineContext

class LocalContentWriteQueueTest {
    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `closing before IO dispatch preserves accepted writes and their order before releasing sessions`(stack: Stack) =
        runBlocking<Unit> {
            val scope = SyncScope("collection", "epoch", "writer")
            if (stack == Stack.MANGA) {
                DuplicateBackupRestoreTest.MangaFixture().use { f ->
                    f.restorer.restore(
                        BackupManga(
                            1,
                            "/title",
                            "Title",
                            chapters = listOf(BackupChapter("/child", "Child")),
                        ),
                        emptyList(),
                    )
                    val title = f.titles.getMangaByUrlAndSourceId("/title", 1)!!
                    val child = f.chapters.getChapterByMangaId(title.id).single()
                    verifyQueue(MangaSyncRepository(f.handler, scope), stack, title.id, child.id) {
                        val current = f.chapters.getChapterById(child.id)!!
                        current.read shouldBe true
                        current.bookmark shouldBe false
                    }
                }
            } else {
                DuplicateBackupRestoreTest.AnimeFixture().use { f ->
                    f.restorer.restore(
                        BackupAnime(
                            1,
                            "/title",
                            "Title",
                            episodes = listOf(BackupEpisode("/child", "Child")),
                        ),
                        emptyList(),
                        parentId = null,
                    )
                    val title = f.titles.getAnimeByUrlAndSourceId("/title", 1)!!
                    val child = f.episodes.getEpisodeByAnimeId(title.id).single()
                    verifyQueue(AnimeSyncRepository(f.handler, scope), stack, title.id, child.id) {
                        val current = f.episodes.getEpisodeById(child.id)!!
                        current.seen shouldBe true
                        current.bookmark shouldBe false
                    }
                }
            }
        }

    private suspend fun verifyQueue(
        repository: SyncPersistence,
        stack: Stack,
        parentId: Long,
        itemId: Long,
        verifyNative: suspend () -> Unit,
    ) {
        val edition = EditionKey(repository.scope.collectionId, stack, 1, "/title")
        val item = ItemKey(edition.id, "/child")
        repository.author(DeclareEdition(edition, "Title", "Source"))
        repository.bindEdition(edition, parentId)
        repository.author(DeclareItem(item, "Child"))
        repository.bindItem(item, itemId)
        val cycle = repository.state().itemCycles.getValue(item.id)
        val before = repository.outbox().size
        val dispatcher = HeldDispatcher()
        val queue = LocalContentWriteQueue(dispatcher)
        val reader = ReaderChapter(tachiyomi.domain.items.chapter.model.Chapter.create())
        reader.ref()
        val pages = List(3) { index ->
            ReaderPage(index).apply {
                chapter = reader
                status = Page.State.READY
            }
        }
        reader.state = ReaderChapter.State.Loaded(pages)
        val progress = ReaderPageProgress.capture(pages.last(), reader.pages!!.lastIndex)
        val commands = listOf(
            SyncCommand(SetCompletion(edition.id, item.id, cycle, true, true), emptySet(), "last-read"),
            SyncCommand(SetBookmark(edition.id, item.id, true), emptySet(), "bookmark-on"),
            SyncCommand(SetBookmark(edition.id, item.id, false), setOf("bookmark-on"), "bookmark-off"),
        )
        commands.forEach { command ->
            queue.launch {
                val payload = command.payload
                val captured = if (payload is SetCompletion) {
                    command.copy(payload = payload.copy(value = progress.completed && !progress.failed))
                } else {
                    command
                }
                repository.authorBatch(listOf(captured))
            }
        }
        var released = false
        val closing = queue.close {
            repository.outbox().size shouldBe before + 3
            verifyNative()
            released = true
        }
        reader.unref()
        pages.last().status = Page.State.ERROR
        reader.pages shouldBe null
        released shouldBe false
        repository.outbox().size shouldBe before
        queue.launch { error("A closed viewer cannot submit another write") }.isCancelled shouldBe true
        dispatcher.finish(closing)
        released shouldBe true
        repository.outbox().takeLast(3).map { it.operation.operationId } shouldBe commands.map { it.operationId }
    }

    @Test
    fun `coalesces adjacent pending writes with matching key without dropping barriers or reordering items`() =
        runBlocking<Unit> {
            val dispatcher = HeldDispatcher()
            val queue = LocalContentWriteQueue(dispatcher)
            val executed = mutableListOf<String>()
            val firstStarted = CompletableDeferred<Unit>()
            val releaseFirst = CompletableDeferred<Unit>()

            // Occupy the queue with a slow in-flight write while subsequent writes accumulate.
            queue.launch(coalesceKey = "ep-1") {
                executed += "ep-1:inflight"
                firstStarted.complete(Unit)
                releaseFirst.await()
            }
            dispatcher.pumpUntil { firstStarted.isCompleted }

            val superseded = queue.launch(coalesceKey = "ep-1") { executed += "ep-1:tick-2" }
            val latestBeforeBarrier = queue.launch(coalesceKey = "ep-1") { executed += "ep-1:tick-3" }
            queue.launch(coalesceKey = null) { executed += "ep-1:deliberate-rewind" }
            queue.launch(coalesceKey = "ep-1") { executed += "ep-1:after-rewind-1" }
            queue.launch(coalesceKey = "ep-1") { executed += "ep-1:after-rewind-2" }
            queue.launch(coalesceKey = "ep-2") { executed += "ep-2:tick-1" }
            queue.launch(coalesceKey = "ep-2") { executed += "ep-2:tick-2" }
            queue.launch(coalesceKey = null) { executed += "ep-2:completion" }
            val closing = queue.close { executed += "close" }

            superseded.isCompleted shouldBe false
            releaseFirst.complete(Unit)
            dispatcher.finish(closing)

            superseded.isCompleted shouldBe true
            latestBeforeBarrier.isCompleted shouldBe true
            executed shouldBe listOf(
                "ep-1:inflight",
                "ep-1:tick-3",
                "ep-1:deliberate-rewind",
                "ep-1:after-rewind-2",
                "ep-2:tick-2",
                "ep-2:completion",
                "close",
            )
        }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `coalesced advances preserve deliberate rewind branch and capture-time timestamps`(stack: Stack) =
        runBlocking<Unit> {
            val scope = SyncScope("collection", "epoch", "writer")
            val previousProvider = ContentSessions.provider
            try {
                if (stack == Stack.ANIME) {
                    DuplicateBackupRestoreTest.AnimeFixture().use { f ->
                        f.restorer.restore(
                            BackupAnime(1, "/title", "Title", episodes = listOf(BackupEpisode("/child", "Child"))),
                            emptyList(),
                            parentId = null,
                        )
                        val title = f.titles.getAnimeByUrlAndSourceId("/title", 1)!!
                        val child = f.episodes.getEpisodeByAnimeId(title.id).single()
                        verifyCoalescedRewindAndTimestamps(
                            AnimeSyncRepository(f.handler, scope),
                            stack,
                            title.id,
                            child.id,
                        )
                    }
                } else {
                    DuplicateBackupRestoreTest.MangaFixture().use { f ->
                        f.restorer.restore(
                            BackupManga(1, "/title", "Title", chapters = listOf(BackupChapter("/child", "Child"))),
                            emptyList(),
                        )
                        val title = f.titles.getMangaByUrlAndSourceId("/title", 1)!!
                        val child = f.chapters.getChapterByMangaId(title.id).single()
                        verifyCoalescedRewindAndTimestamps(
                            MangaSyncRepository(f.handler, scope),
                            stack,
                            title.id,
                            child.id,
                        )
                    }
                }
            } finally {
                ContentSessions.provider = previousProvider
            }
        }

    private suspend fun verifyCoalescedRewindAndTimestamps(
        repository: SyncPersistence,
        stack: Stack,
        parentId: Long,
        itemId: Long,
    ) {
        val edition = EditionKey(repository.scope.collectionId, stack, 1, "/title")
        val item = ItemKey(edition.id, "/child")
        repository.author(DeclareEdition(edition, "Title", "Source"))
        repository.bindEdition(edition, parentId)
        repository.author(DeclareItem(item, "Child"))
        repository.bindItem(item, itemId)
        ContentSessions.provider = object : ContentSyncProvider {
            override suspend fun target(stack: Stack, editionId: Long, itemId: Long) =
                ContentSyncTarget(repository, edition, item)
        }

        val session = ContentSessions.open(stack, parentId, itemId, false)
        val dispatcher = HeldDispatcher()
        val queue = LocalContentWriteQueue(dispatcher)
        fun position(step: Long): Position = if (stack == Stack.ANIME) {
            Position.Milliseconds(step * 1_000L, 1_440_000L)
        } else {
            Position.Pages(step)
        }

        val rewindAt = 1_700_000_060_000L
        val finalAdvanceAt = 1_700_000_070_000L
        queue.launch(coalesceKey = null) {
            session.checkpoint(position(60), occurredAtUtcMs = rewindAt, deliberate = true)
        }
        for (step in 61L..70L) {
            val capturedAt = 1_700_000_000_000L + step * 1_000L
            queue.launch(coalesceKey = itemId) {
                session.checkpoint(position(step), occurredAtUtcMs = capturedAt, deliberate = false)
            }
        }
        val closing = queue.close { session.close() }
        dispatcher.finish(closing)

        val payloads = repository.outbox().map { it.operation.payload }
        val repositions = payloads.filterIsInstance<Reposition>()
        val advances = payloads.filterIsInstance<Advance>()
        val activities = payloads.filterIsInstance<RecordActivity>()

        repositions.size shouldBe 1
        advances.size shouldBe 1
        repositions.single().position shouldBe position(60)
        advances.single().position shouldBe position(70)
        // PRO-08: subsequent coalesced advance stays on the deliberate rewind branch.
        advances.single().branchId shouldBe repositions.single().branchId
        activities.map { it.occurredAtUtcMs } shouldBe listOf(rewindAt, finalAdvanceAt)
    }

    private class HeldDispatcher : CoroutineDispatcher() {
        private val tasks = LinkedBlockingQueue<Runnable>()
        override fun dispatch(context: CoroutineContext, block: Runnable) {
            tasks.add(block)
        }
        fun pumpUntil(predicate: () -> Boolean) {
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10)
            while (!predicate()) {
                check(System.nanoTime() < deadline) { "Timed out waiting for dispatcher condition" }
                tasks.poll(100, TimeUnit.MILLISECONDS)?.run()
            }
        }
        fun finish(job: Job) {
            pumpUntil { job.isCompleted }
        }
    }
}
