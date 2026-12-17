package aniyomi.data.sync.causal

import aniyomi.domain.sync.causal.CycleRef
import aniyomi.domain.sync.causal.DeclareEdition
import aniyomi.domain.sync.causal.DeclareItem
import aniyomi.domain.sync.causal.EditionKey
import aniyomi.domain.sync.causal.ItemKey
import aniyomi.domain.sync.causal.Operation
import aniyomi.domain.sync.causal.ProgressCycles
import aniyomi.domain.sync.causal.SetBookmark
import aniyomi.domain.sync.causal.SetCompletion
import aniyomi.domain.sync.causal.SetFavorite
import aniyomi.domain.sync.causal.SimulatedReplica
import aniyomi.domain.sync.causal.Stack
import aniyomi.domain.sync.causal.StoredOperation
import io.kotest.matchers.shouldBe
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource
import tachiyomi.data.items.chapter.ChapterRepositoryImpl
import tachiyomi.data.items.episode.EpisodeRepositoryImpl
import tachiyomi.domain.items.chapter.model.Chapter
import tachiyomi.domain.items.episode.model.Episode

class TrailingSlashUrlCompatibilityTest {
    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `materializeRemote aligns and binds unbound trailing-slash twin while preferring exact match`(
        stack: Stack,
    ) = runBlocking<Unit> {
        SyncSqliteFixture(stack).use { fixture ->
            val edition = EditionKey("collection", stack, 1L, "/kimi/")
            val remoteTwin = ItemKey(edition.id, "/kimi/2/")
            val remoteExact = ItemKey(edition.id, "/kimi/1")
            val remoteExactSlash = ItemKey(edition.id, "/kimi/1/")
            val cycle = ProgressCycles.editionRoot("collection", stack, edition.id)

            val repository = fixture.repository()
            val (titleId, localExactId) = fixture.seed(url = edition.url, itemUrl = "/kimi/1", source = 1L)
            val localTwinId = fixture.addChild(titleId, "/kimi/2", "Ep 2")

            val initial = listOf(
                remoteOp(stack, 1L, "op-ed", DeclareEdition(edition, "Kimi", "Source"), emptyMap()),
                remoteOp(stack, 2L, "op-fav", SetFavorite(edition.id, true), mapOf("remote" to 1L)),
            )
            initial.forEach { repository.receive(it.bytes()) }
            while (!repository.prepareReviewedBackupProjection(128) {}) Unit
            val preview = repository.previewLocalIncorporation { true }
            var job = repository.startLocalIncorporation(preview) { true }
            while (job.status.name == "RUNNING") {
                job = repository.resumeLocalIncorporation(job.jobId, 32) { true }
            }

            val incoming = listOf(
                remoteOp(stack, 3L, "op-d-1", DeclareItem(remoteExact, "Ep 1"), mapOf("remote" to 2L)),
                remoteOp(stack, 4L, "op-b-1", SetBookmark(edition.id, remoteExact.id, true), mapOf("remote" to 3L)),
                remoteOp(stack, 5L, "op-d-1s", DeclareItem(remoteExactSlash, "Ep 1 slash"), mapOf("remote" to 4L)),
                remoteOp(
                    stack,
                    6L,
                    "op-c-1s",
                    SetCompletion(
                        edition.id,
                        remoteExactSlash.id,
                        CycleRef(cycle, ProgressCycles.itemRoot(cycle, remoteExactSlash.id)),
                        true,
                        true,
                    ),
                    mapOf("remote" to 5L),
                ),
                remoteOp(stack, 7L, "op-d-2s", DeclareItem(remoteTwin, "Ep 2"), mapOf("remote" to 6L)),
                remoteOp(stack, 8L, "op-b-2s", SetBookmark(edition.id, remoteTwin.id, true), mapOf("remote" to 7L)),
            )
            incoming.forEach { repository.receive(it.bytes()) }
            while (!repository.prepareReviewedBackupProjection(128) {}) Unit

            val materialized = repository.materializeRemoteLibrary(32) { true }
            materialized.complete shouldBe true

            // Exact match /kimi/1 keeps its URL and receives its bookmark; /kimi/1/ does not overwrite it.
            fixture.scalar("SELECT remote_url FROM ${fixture.itemTable} WHERE id = $localExactId") shouldBe "/kimi/1"
            fixture.scalar("SELECT user_bookmark FROM ${fixture.itemTable} WHERE id = $localExactId") shouldBe "1"
            fixture.scalar(
                "SELECT ${fixture.completionColumn} FROM ${fixture.itemTable} WHERE id = $localExactId",
            ) shouldBe "0"
            fixture.scalar(
                "SELECT stable_id FROM sync_binding WHERE entity_kind = 'item' AND local_id = $localExactId",
            ) shouldBe remoteExact.id

            // Trailing-slash twin /kimi/2 aligns to /kimi/2/, binds remoteTwin, and projects its bookmark.
            fixture.scalar("SELECT remote_url FROM ${fixture.itemTable} WHERE id = $localTwinId") shouldBe "/kimi/2/"
            fixture.scalar("SELECT user_bookmark FROM ${fixture.itemTable} WHERE id = $localTwinId") shouldBe "1"
            fixture.scalar(
                "SELECT stable_id FROM sync_binding WHERE entity_kind = 'item' AND local_id = $localTwinId",
            ) shouldBe remoteTwin.id
        }
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `reattachSparseCatalogItems heals detached trailing-slash binding when source drops slash`(
        stack: Stack,
    ) = runBlocking<Unit> {
        SyncSqliteFixture(stack).use { fixture ->
            val (titleId, originalId) = fixture.seed(url = "/kimi/", itemUrl = "/kimi/3/", source = 1L)
            val repository = fixture.repository()
            val edition = EditionKey(repository.scope.collectionId, stack, 1L, "/kimi/")
            val item = ItemKey(edition.id, "/kimi/3/")
            repository.author(DeclareEdition(edition, "Kimi", "Source"))
            repository.bindEdition(edition, titleId)
            repository.author(DeclareItem(item, "Ep 3"))
            repository.bindItem(item, originalId)
            val cycle = repository.state().itemCycles.getValue(item.id)
            repository.author(SetCompletion(edition.id, item.id, cycle, true, true))
            while (!repository.prepareReviewedBackupProjection(128) {}) Unit

            // Simulate refresh that detached /kimi/3/ and inserted /kimi/3 without trailing slash.
            if (stack == Stack.MANGA) {
                ChapterRepositoryImpl(requireNotNull(fixture.mangaHandler)).syncChapters(
                    listOf(Chapter.create().copy(mangaId = titleId, url = "/kimi/3", name = "Ep 3")),
                    emptyList(),
                    listOf(originalId),
                )
            } else {
                EpisodeRepositoryImpl(requireNotNull(fixture.animeHandler)).syncEpisodes(
                    listOf(Episode.create().copy(animeId = titleId, url = "/kimi/3", name = "Ep 3")),
                    emptyList(),
                    listOf(originalId),
                )
            }

            fixture.scalar("SELECT remote_url FROM ${fixture.itemTable}") shouldBe "/kimi/3/"
            fixture.scalar("SELECT ${fixture.completionColumn} FROM ${fixture.itemTable}") shouldBe "1"
            fixture.scalar(
                "SELECT count(*) FROM sync_binding WHERE entity_kind = 'item' " +
                    "AND stable_id = '${item.id}' AND local_id IS NOT NULL",
            ) shouldBe "1"
        }
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `reconcileCatalogProjection aligns unbound trailing-slash child and projects remote state`(
        stack: Stack,
    ) = runBlocking<Unit> {
        SyncSqliteFixture(stack).use { fixture ->
            val repository = fixture.repository()
            val (titleId, placeholderId) = fixture.seed(url = "/kimi/", itemUrl = "/kimi/4", source = 1L)
            val edition = EditionKey(repository.scope.collectionId, stack, 1L, "/kimi/")
            repository.bindEdition(edition, titleId)
            repository.author(DeclareEdition(edition, "Kimi", "Source"))
            val remote = SimulatedReplica("collection", stack, "epoch", "other")
            repository.outbox().forEach(remote::receive)

            val remoteItem = ItemKey(edition.id, "/kimi/4/")
            repository.receive(remote.author(DeclareItem(remoteItem, "Ep 4")).bytes())
            val cycle = repository.state().itemCycles.getValue(remoteItem.id)
            repository.receive(remote.author(SetCompletion(edition.id, remoteItem.id, cycle, true, true)).bytes())
            while (!repository.prepareReviewedBackupProjection(128) {}) Unit

            repository.reconcileCatalogProjection(setOf(titleId)) { true }

            fixture.scalar("SELECT remote_url FROM ${fixture.itemTable} WHERE id = $placeholderId") shouldBe "/kimi/4/"
            fixture.scalar(
                "SELECT ${fixture.completionColumn} FROM ${fixture.itemTable} WHERE id = $placeholderId",
            ) shouldBe "1"
            fixture.scalar(
                "SELECT stable_id FROM sync_binding WHERE entity_kind = 'item' AND local_id = $placeholderId",
            ) shouldBe remoteItem.id
        }
    }

    private fun remoteOp(
        stack: Stack,
        seq: Long,
        id: String,
        payload: aniyomi.domain.sync.causal.Payload,
        context: Map<String, Long>,
    ): StoredOperation = StoredOperation.create(
        Operation("collection", stack, "epoch", "remote", seq, id, payload, context),
    )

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
}
