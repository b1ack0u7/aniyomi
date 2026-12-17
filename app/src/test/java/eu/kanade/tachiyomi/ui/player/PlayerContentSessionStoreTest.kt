package eu.kanade.tachiyomi.ui.player

import androidx.lifecycle.SavedStateHandle
import aniyomi.data.sync.causal.AnimeSyncRepository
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
import eu.kanade.tachiyomi.data.backup.models.BackupAnime
import eu.kanade.tachiyomi.data.backup.models.BackupEpisode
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

class PlayerContentSessionStoreTest {

    @AfterEach
    fun resetProvider() {
        ContentSessions.provider = null
    }

    @Test
    fun `episode switch serialized after flush and returning to cached episode never creates a continue conflict`() =
        runBlocking<Unit> {
            val scope = SyncScope("collection", "epoch", "writer")
            DuplicateBackupRestoreTest.AnimeFixture().use { f ->
                f.restorer.restore(
                    BackupAnime(
                        1,
                        "/anime",
                        "Anime",
                        episodes = listOf(
                            BackupEpisode("/ep-1", "Episode 1"),
                            BackupEpisode("/ep-2", "Episode 2"),
                        ),
                    ),
                    emptyList(),
                    parentId = null,
                )
                val anime = f.titles.getAnimeByUrlAndSourceId("/anime", 1)!!
                val episodes = f.episodes.getEpisodeByAnimeId(anime.id).associateBy { it.url }
                val ep1 = episodes.getValue("/ep-1")
                val ep2 = episodes.getValue("/ep-2")

                val repository = AnimeSyncRepository(f.handler, scope)
                val edition = EditionKey(scope.collectionId, Stack.ANIME, 1, "/anime")
                val item1 = ItemKey(edition.id, "/ep-1")
                val item2 = ItemKey(edition.id, "/ep-2")
                repository.author(DeclareEdition(edition, "Anime", "Source"))
                repository.bindEdition(edition, anime.id)
                repository.author(DeclareItem(item1, "Episode 1"))
                repository.bindItem(item1, ep1.id)
                repository.author(DeclareItem(item2, "Episode 2"))
                repository.bindItem(item2, ep2.id)
                ContentSessions.provider = ContentSyncProvider { _, _, itemId ->
                    val item = when (itemId) {
                        ep1.id -> item1
                        ep2.id -> item2
                        else -> return@ContentSyncProvider null
                    }
                    ContentSyncTarget(repository, edition, item)
                }

                val resumeTokens = mutableMapOf<Long, String?>()
                val queue = LocalContentWriteQueue()
                val store = PlayerContentSessionStore(
                    writes = queue,
                    openSession = { id, token ->
                        ContentSessions.open(Stack.ANIME, anime.id, id, false, resumeToken = token)
                    },
                    readResumeToken = { resumeTokens[it] },
                    writeResumeToken = { id, token -> resumeTokens[id] = token },
                )

                val flushGate = CompletableDeferred<Unit>()
                val flushStarted = CompletableDeferred<Unit>()

                // Open Ep 1 and enqueue its flushWatchingProgress write before loadEpisode opens Ep 2.
                val session1 = store.openSerialized(ep1.id)
                queue.launch {
                    flushStarted.complete(Unit)
                    flushGate.await()
                    session1.checkpoint(
                        position = Position.Milliseconds(120_000L, 1_440_000L),
                        occurredAtUtcMs = 1_700_000_001_000L,
                    )
                    store.propagateContinuationBasis(session1)
                    store.save(ep1.id, session1)
                }
                flushStarted.await()

                // Open Ep 2 serialized on the same queue so it waits for Ep 1's flush to commit.
                val openEp2 = async { store.openSerialized(ep2.id) }
                flushGate.complete(Unit)
                val session2 = openEp2.await()

                queue.launch {
                    session2.checkpoint(
                        position = Position.Milliseconds(60_000L, 1_440_000L),
                        occurredAtUtcMs = 1_700_000_002_000L,
                    )
                    store.propagateContinuationBasis(session2)
                    store.save(ep2.id, session2)
                }

                // Switch back to cached Ep 1 and advance further; must carry Ep 2's continuation basis.
                val reopened1 = store.openSerialized(ep1.id)
                queue.launch {
                    reopened1.checkpoint(
                        position = Position.Milliseconds(180_000L, 1_440_000L),
                        occurredAtUtcMs = 1_700_000_003_000L,
                    )
                    store.propagateContinuationBasis(reopened1)
                    store.save(ep1.id, reopened1)
                }
                queue.close { store.closeAll() }.join()

                val state = repository.state()
                state.blockedEditions.shouldBeEmpty()
                val advances = repository.outbox().map { it.operation.payload }.filterIsInstance<Advance>()
                advances.size shouldBe 3
                advances.map { it.position } shouldBe listOf(
                    Position.Milliseconds(120_000L, 1_440_000L),
                    Position.Milliseconds(60_000L, 1_440_000L),
                    Position.Milliseconds(180_000L, 1_440_000L),
                )
            }
        }

    @Test
    fun `reopening episode with saved resume token adopts latest continuation basis`() = runBlocking<Unit> {
        val sessionA = mockk<ContentSession>(relaxed = true)
        val sessionB = mockk<ContentSession>(relaxed = true)
        every { sessionA.isPrivate } returns false
        every { sessionB.isPrivate } returns false
        every { sessionA.resumeToken() } returns "token-ep-1"
        every { sessionB.resumeToken() } returns "token-ep-2"
        every { sessionA.currentContinuationBasis() } returns setOf("op-0")
        every { sessionB.currentContinuationBasis() } returns setOf("op-ep-2")

        val resumeTokens = mutableMapOf<Long, String?>(1L to "stale-token-ep-1")
        val queue = LocalContentWriteQueue()
        val store = PlayerContentSessionStore(
            writes = queue,
            openSession = { id, _ -> if (id == 1L) sessionA else sessionB },
            readResumeToken = { resumeTokens[it] },
            writeResumeToken = { id, token -> resumeTokens[id] = token },
        )

        store.openSerialized(2L)
        store.propagateContinuationBasis(sessionB)
        store.openSerialized(1L)

        verify(atLeast = 1) { sessionA.adoptContinuationBasis(setOf("op-ep-2")) }
        queue.close { store.closeAll() }.join()
    }

    @Test
    fun `content conflict on serialized episode open propagates cleanly without breaking queue`() = runBlocking<Unit> {
        val okSession = mockk<ContentSession>(relaxed = true)
        every { okSession.isPrivate } returns false
        every { okSession.currentContinuationBasis() } returns emptySet()
        every { okSession.resumeToken() } returns null

        val queue = LocalContentWriteQueue()
        val store = PlayerContentSessionStore(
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
            val created = mutableMapOf<Long, ContentSession>()
            val queue = LocalContentWriteQueue()
            val store = PlayerContentSessionStore(
                writes = queue,
                openSession = { id, _ ->
                    mockk<ContentSession>(relaxed = true).also { session ->
                        val privateSession = id == 99L
                        every { session.isPrivate } returns privateSession
                        every { session.resumeToken() } returns if (privateSession) null else "ep-tok-$id"
                        every { session.currentContinuationBasis() } returns setOf("ep-basis-$id")
                        created[id] = session
                    }
                },
                readResumeToken = { id -> savedState["content_session_$id"] },
                writeResumeToken = { id, token -> token?.let { savedState["content_session_$id"] = it } },
                clearResumeToken = { id -> savedState.remove<String>("content_session_$id") },
            )

            for (id in 1L..6L) {
                store.openSerialized(id)
            }
            store.openSerialized(99L)
            store.propagateContinuationBasis(created.getValue(6L))

            val writeStarted = CompletableDeferred<Unit>()
            val writeGate = CompletableDeferred<Unit>()
            val inFlightJob = store.launchWrite(episodeId = 2L) {
                writeStarted.complete(Unit)
                writeGate.await()
            }
            writeStarted.await()

            store.evictOutside(setOf(5L, 6L, 7L))

            val secondGate = CompletableDeferred<Unit>()
            val secondStarted = CompletableDeferred<Unit>()
            val postEvictWrite = store.launchWrite(episodeId = 2L) {
                secondStarted.complete(Unit)
                secondGate.await()
            }
            writeGate.complete(Unit)
            inFlightJob.join()
            secondStarted.await()

            store.cached(1L) shouldBe null
            store.cached(3L) shouldBe null
            store.cached(4L) shouldBe null
            savedState.get<String>("content_session_1") shouldBe null
            savedState.get<String>("content_session_3") shouldBe null
            savedState.get<String>("content_session_4") shouldBe null
            verify(exactly = 1) { created.getValue(1L).close() }
            verify(exactly = 1) { created.getValue(3L).close() }
            verify(exactly = 1) { created.getValue(4L).close() }

            store.cached(2L) shouldBe created.getValue(2L)
            savedState.get<String>("content_session_2") shouldBe "ep-tok-2"
            store.cached(5L) shouldBe created.getValue(5L)
            savedState.get<String>("content_session_5") shouldBe "ep-tok-5"
            store.cached(6L) shouldBe created.getValue(6L)
            savedState.get<String>("content_session_6") shouldBe "ep-tok-6"
            store.cached(99L) shouldBe created.getValue(99L)
            verify(exactly = 0) { created.getValue(2L).close() }
            verify(exactly = 0) { created.getValue(5L).close() }
            verify(exactly = 0) { created.getValue(6L).close() }
            verify(exactly = 0) { created.getValue(99L).close() }

            secondGate.complete(Unit)
            postEvictWrite.join()
            store.evictOutside(setOf(5L, 6L, 7L)).join()
            store.cached(2L) shouldBe null
            savedState.get<String>("content_session_2") shouldBe null
            verify(exactly = 1) { created.getValue(2L).close() }

            savedState["content_session_8"] = "stale-ep-tok-8"
            val resumed8 = store.openSerialized(8L)
            verify(atLeast = 1) { resumed8.adoptContinuationBasis(setOf("ep-basis-6")) }

            queue.close { store.closeAll() }.join()
        }
}
