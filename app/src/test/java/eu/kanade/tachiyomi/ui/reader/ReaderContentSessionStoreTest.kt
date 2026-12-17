package eu.kanade.tachiyomi.ui.reader

import androidx.lifecycle.SavedStateHandle
import aniyomi.data.sync.causal.MangaSyncRepository
import aniyomi.domain.sync.causal.Advance
import aniyomi.domain.sync.causal.ContentConflictException
import aniyomi.domain.sync.causal.ContentSession
import aniyomi.domain.sync.causal.ContentSessions
import aniyomi.domain.sync.causal.ContentSyncProvider
import aniyomi.domain.sync.causal.ContentSyncTarget
import aniyomi.domain.sync.causal.DeclareEdition
import aniyomi.domain.sync.causal.DeclareItem
import aniyomi.domain.sync.causal.EditionKey
import aniyomi.domain.sync.causal.ItemKey
import aniyomi.domain.sync.causal.Position
import aniyomi.domain.sync.causal.Stack
import aniyomi.domain.sync.causal.SyncScope
import eu.kanade.domain.sync.LocalContentWriteQueue
import eu.kanade.tachiyomi.data.backup.models.BackupChapter
import eu.kanade.tachiyomi.data.backup.models.BackupManga
import eu.kanade.tachiyomi.data.backup.restore.restorers.DuplicateBackupRestoreTest
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.shouldBe
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test

class ReaderContentSessionStoreTest {

    @AfterEach
    fun resetProvider() {
        ContentSessions.provider = null
    }

    @Test
    fun `chapter switch with timer flush and return to cached chapter never creates a continue conflict`() =
        runBlocking<Unit> {
            val scope = SyncScope("collection", "epoch", "writer")
            DuplicateBackupRestoreTest.MangaFixture().use { f ->
                f.restorer.restore(
                    BackupManga(
                        1,
                        "/manga",
                        "Manga",
                        chapters = listOf(
                            BackupChapter("/ch-100", "Chapter 100"),
                            BackupChapter("/ch-99", "Chapter 99"),
                        ),
                    ),
                    emptyList(),
                )
                val manga = f.titles.getMangaByUrlAndSourceId("/manga", 1)!!
                val chapters = f.chapters.getChapterByMangaId(manga.id).associateBy { it.url }
                val ch100 = chapters.getValue("/ch-100")
                val ch99 = chapters.getValue("/ch-99")

                val repository = MangaSyncRepository(f.handler, scope)
                val edition = EditionKey(scope.collectionId, Stack.MANGA, 1, "/manga")
                val item100 = ItemKey(edition.id, "/ch-100")
                val item99 = ItemKey(edition.id, "/ch-99")
                repository.author(DeclareEdition(edition, "Manga", "Source"))
                repository.bindEdition(edition, manga.id)
                repository.author(DeclareItem(item100, "Chapter 100"))
                repository.bindItem(item100, ch100.id)
                repository.author(DeclareItem(item99, "Chapter 99"))
                repository.bindItem(item99, ch99.id)
                ContentSessions.provider = ContentSyncProvider { _, _, itemId ->
                    val item = when (itemId) {
                        ch100.id -> item100
                        ch99.id -> item99
                        else -> return@ContentSyncProvider null
                    }
                    ContentSyncTarget(repository, edition, item)
                }

                val resumeTokens = mutableMapOf<Long, String?>()
                val queue = LocalContentWriteQueue()
                val store = ReaderContentSessionStore(
                    writes = queue,
                    openSession = { id, token ->
                        ContentSessions.open(Stack.MANGA, manga.id, id, false, resumeToken = token)
                    },
                    readResumeToken = { resumeTokens[it] },
                    writeResumeToken = { id, token -> resumeTokens[id] = token },
                )

                val gate = CompletableDeferred<Unit>()
                val ch100Started = CompletableDeferred<Unit>()

                // Open Cap 100 and start a queued checkpoint that is still in flight when Cap 99 opens.
                store.openSerialized(ch100.id)
                queue.launch {
                    val session100 = store.getOrOpen(ch100.id)
                    ch100Started.complete(Unit)
                    gate.await()
                    session100.checkpoint(
                        position = Position.Pages(0),
                        occurredAtUtcMs = 1_700_000_001_000L,
                        editionName = "Manga",
                        itemName = "Chapter 100",
                    )
                    store.propagateContinuationBasis(session100)
                }
                ch100Started.await()

                // Flush Cap 100 timer (updatePosition = false) BEFORE Cap 99 progress write, then open Cap 99.
                queue.launch {
                    val session100 = store.getOrOpen(ch100.id)
                    session100.checkpoint(
                        position = Position.Pages(0),
                        occurredAtUtcMs = 1_700_000_002_000L,
                        elapsedMs = 1_000L,
                        editionName = "Manga",
                        itemName = "Chapter 100",
                        historyActivity = false,
                        updatePosition = false,
                    )
                }
                queue.launch {
                    val session99 = store.getOrOpen(ch99.id)
                    session99.checkpoint(
                        position = Position.Pages(17),
                        completed = true,
                        occurredAtUtcMs = 1_700_000_003_000L,
                        editionName = "Manga",
                        itemName = "Chapter 99",
                    )
                    store.propagateContinuationBasis(session99)
                }
                val open99 = async { store.openSerialized(ch99.id) }
                gate.complete(Unit)
                open99.await()

                // Return to cached Cap 100 and advance again; must carry Cap 99's continuation basis.
                queue.launch {
                    val session100 = store.getOrOpen(ch100.id)
                    session100.checkpoint(
                        position = Position.Pages(2),
                        occurredAtUtcMs = 1_700_000_004_000L,
                        editionName = "Manga",
                        itemName = "Chapter 100",
                    )
                    store.propagateContinuationBasis(session100)
                }
                queue.close { store.closeAll() }.join()

                val state = repository.state()
                state.blockedEditions.shouldBeEmpty()
                val advances = repository.outbox().map { it.operation.payload }.filterIsInstance<Advance>()
                advances.size shouldBe 3
                advances.map { it.position } shouldBe listOf(
                    Position.Pages(0),
                    Position.Pages(17),
                    Position.Pages(2),
                )
            }
        }

    @Test
    fun `reopening chapter with saved resume token adopts latest continuation basis`() = runBlocking<Unit> {
        val sessionA = mockk<ContentSession>(relaxed = true)
        val sessionB = mockk<ContentSession>(relaxed = true)
        every { sessionA.isPrivate } returns false
        every { sessionB.isPrivate } returns false
        every { sessionA.resumeToken() } returns "token-a"
        every { sessionB.resumeToken() } returns "token-b"
        every { sessionA.currentContinuationBasis() } returns setOf("op-0")
        every { sessionB.currentContinuationBasis() } returns setOf("op-b-1")

        val resumeTokens = mutableMapOf<Long, String?>(1L to "stale-token-a")
        val queue = LocalContentWriteQueue()
        val store = ReaderContentSessionStore(
            writes = queue,
            openSession = { id, _ -> if (id == 1L) sessionA else sessionB },
            readResumeToken = { resumeTokens[it] },
            writeResumeToken = { id, token -> resumeTokens[id] = token },
        )

        store.openSerialized(2L)
        store.propagateContinuationBasis(sessionB)
        store.openSerialized(1L)

        verify(atLeast = 1) { sessionA.adoptContinuationBasis(setOf("op-b-1")) }
        queue.close { store.closeAll() }.join()
    }

    @Test
    fun `content conflict on serialized open propagates cleanly without breaking queue`() = runBlocking<Unit> {
        val okSession = mockk<ContentSession>(relaxed = true)
        every { okSession.isPrivate } returns false
        every { okSession.currentContinuationBasis() } returns emptySet()
        every { okSession.resumeToken() } returns null

        val queue = LocalContentWriteQueue()
        val store = ReaderContentSessionStore(
            writes = queue,
            openSession = { id, _ ->
                if (id == 1L) throw ContentConflictException()
                okSession
            },
            readResumeToken = { null },
            writeResumeToken = { _, _ -> },
        )

        val failure = runCatching { store.openSerialized(1L) }.exceptionOrNull()
        (failure is ContentConflictException) shouldBe true
        store.cached(1L) shouldBe null
        store.openSerialized(2L) shouldBe okSession

        queue.close { store.closeAll() }.join()
    }

    @Test
    fun `evictOutside bounds SavedStateHandle and sessions while preserving adjacent, in-flight, private, and basis`() =
        runBlocking<Unit> {
            val savedState = SavedStateHandle()
            val sessionState = ReaderSessionState(savedState)
            val created = mutableMapOf<Long, ContentSession>()
            val queue = LocalContentWriteQueue()
            val store = ReaderContentSessionStore(
                writes = queue,
                openSession = { id, _ ->
                    mockk<ContentSession>(relaxed = true).also { session ->
                        val privateSession = id == 99L
                        every { session.isPrivate } returns privateSession
                        every { session.resumeToken() } returns if (privateSession) null else "tok-$id"
                        every { session.currentContinuationBasis() } returns setOf("basis-$id")
                        created[id] = session
                    }
                },
                readResumeToken = sessionState::resumeToken,
                writeResumeToken = sessionState::saveResumeToken,
                clearResumeToken = sessionState::clearResumeToken,
            )

            // Open a binge of chapters plus an active private session (99) and an in-flight write on chapter 2.
            for (id in 1L..6L) {
                store.openSerialized(id)
            }
            store.openSerialized(99L)
            store.propagateContinuationBasis(created.getValue(6L))

            val writeStarted = CompletableDeferred<Unit>()
            val writeGate = CompletableDeferred<Unit>()
            val inFlightJob = store.launchWrite(chapterId = 2L) {
                writeStarted.complete(Unit)
                writeGate.await()
            }
            writeStarted.await()

            // Active window is prev=5, curr=6, next=7; chapters 1, 3, 4 are idle and must be evicted.
            store.evictOutside(setOf(5L, 6L, 7L))

            // While chapter 2 still has an in-flight write, release after verifying 2 is protected once eviction runs.
            // Enqueue a second write on 2 AFTER evictOutside to prove in-flight tracking protects 2 during eviction.
            val secondGate = CompletableDeferred<Unit>()
            val secondStarted = CompletableDeferred<Unit>()
            val postEvictWrite = store.launchWrite(chapterId = 2L) {
                secondStarted.complete(Unit)
                secondGate.await()
            }
            writeGate.complete(Unit)
            inFlightJob.join()
            secondStarted.await()

            // Chapters 1, 3, 4 evicted; adjacent (5, 6), in-flight (2), and private (99) retained.
            store.cached(1L) shouldBe null
            store.cached(3L) shouldBe null
            store.cached(4L) shouldBe null
            sessionState.resumeToken(1L) shouldBe null
            sessionState.resumeToken(3L) shouldBe null
            sessionState.resumeToken(4L) shouldBe null
            verify(exactly = 1) { created.getValue(1L).close() }
            verify(exactly = 1) { created.getValue(3L).close() }
            verify(exactly = 1) { created.getValue(4L).close() }

            store.cached(2L) shouldBe created.getValue(2L)
            sessionState.resumeToken(2L) shouldBe "tok-2"
            store.cached(5L) shouldBe created.getValue(5L)
            sessionState.resumeToken(5L) shouldBe "tok-5"
            store.cached(6L) shouldBe created.getValue(6L)
            sessionState.resumeToken(6L) shouldBe "tok-6"
            store.cached(99L) shouldBe created.getValue(99L)
            verify(exactly = 0) { created.getValue(2L).close() }
            verify(exactly = 0) { created.getValue(5L).close() }
            verify(exactly = 0) { created.getValue(6L).close() }
            verify(exactly = 0) { created.getValue(99L).close() }

            // Once chapter 2's in-flight write completes, deferred eviction cleans it up automatically.
            secondGate.complete(Unit)
            postEvictWrite.join()
            store.evictOutside(setOf(5L, 6L, 7L)).join()
            store.cached(2L) shouldBe null
            sessionState.resumeToken(2L) shouldBe null
            verify(exactly = 1) { created.getValue(2L).close() }

            // latestContinuationBasis must remain intact across evictions for a later resumed chapter.
            sessionState.saveResumeToken(8L, "stale-tok-8")
            val resumed8 = store.openSerialized(8L)
            verify(atLeast = 1) { resumed8.adoptContinuationBasis(setOf("basis-6")) }

            queue.close { store.closeAll() }.join()
        }
}
