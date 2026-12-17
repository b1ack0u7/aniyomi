package aniyomi.data.sync.causal

import aniyomi.domain.sync.causal.CycleRef
import aniyomi.domain.sync.causal.DeclareEdition
import aniyomi.domain.sync.causal.DeclareItem
import aniyomi.domain.sync.causal.EditionKey
import aniyomi.domain.sync.causal.ItemKey
import aniyomi.domain.sync.causal.Operation
import aniyomi.domain.sync.causal.ProgressCycles
import aniyomi.domain.sync.causal.SetCompletion
import aniyomi.domain.sync.causal.SetFavorite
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

class BoundEditionRemoteItemAttachTest {
    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `remote personal state on bound edition attaches existing local item only`(
        stack: Stack,
    ) = runBlocking<Unit> {
        SyncSqliteFixture(stack).use { fixture ->
            val edition = EditionKey("collection", stack, 1L, "/title/bound")
            val existingItem = ItemKey(edition.id, "/item/existing")
            val untouchedItem = ItemKey(edition.id, "/item/untouched")
            val missingItem = ItemKey(edition.id, "/item/missing")
            val cycle = ProgressCycles.editionRoot("collection", stack, edition.id)

            val repository = fixture.repository()
            val (titleId, existingId) = fixture.seed(url = edition.url, itemUrl = existingItem.url, source = 1L)
            val untouchedId = if (stack == Stack.MANGA) {
                ChapterRepositoryImpl(requireNotNull(fixture.mangaHandler)).addAllChapters(
                    listOf(Chapter.create().copy(mangaId = titleId, url = untouchedItem.url, name = "Untouched Item")),
                ).single().id
            } else {
                EpisodeRepositoryImpl(requireNotNull(fixture.animeHandler)).addAllEpisodes(
                    listOf(Episode.create().copy(animeId = titleId, url = untouchedItem.url, name = "Untouched Item")),
                ).single().id
            }

            val initial = listOf(
                StoredOperation.create(
                    Operation(
                        "collection",
                        stack,
                        "epoch",
                        "remote",
                        1L,
                        "op-ed",
                        DeclareEdition(edition, "Bound Title", "Source"),
                        emptyMap(),
                    ),
                ),
                StoredOperation.create(
                    Operation(
                        "collection",
                        stack,
                        "epoch",
                        "remote",
                        2L,
                        "op-fav",
                        SetFavorite(edition.id, true),
                        mapOf("remote" to 1L),
                    ),
                ),
            )
            initial.forEach { repository.receive(it.bytes()) }
            while (!repository.prepareReviewedBackupProjection(128) {}) Unit
            val preview = repository.previewLocalIncorporation { true }
            val job = repository.startLocalIncorporation(preview) { true }
            var current = job
            while (current.status.name == "RUNNING") {
                current = repository.resumeLocalIncorporation(current.jobId, 32) { true }
            }
            repository.outbox() shouldBe emptyList()

            val incoming = listOf(
                StoredOperation.create(
                    Operation(
                        "collection",
                        stack,
                        "epoch",
                        "remote",
                        3L,
                        "op-decl-existing",
                        DeclareItem(existingItem, "Existing Item"),
                        mapOf("remote" to 2L),
                    ),
                ),
                StoredOperation.create(
                    Operation(
                        "collection",
                        stack,
                        "epoch",
                        "remote",
                        4L,
                        "op-comp-existing",
                        SetCompletion(
                            edition.id,
                            existingItem.id,
                            CycleRef(cycle, ProgressCycles.itemRoot(cycle, existingItem.id)),
                            true,
                            true,
                        ),
                        mapOf("remote" to 3L),
                    ),
                ),
                StoredOperation.create(
                    Operation(
                        "collection",
                        stack,
                        "epoch",
                        "remote",
                        5L,
                        "op-decl-untouched",
                        DeclareItem(untouchedItem, "Untouched Item"),
                        mapOf("remote" to 4L),
                    ),
                ),
                StoredOperation.create(
                    Operation(
                        "collection",
                        stack,
                        "epoch",
                        "remote",
                        6L,
                        "op-decl-missing",
                        DeclareItem(missingItem, "Missing Item"),
                        mapOf("remote" to 5L),
                    ),
                ),
                StoredOperation.create(
                    Operation(
                        "collection",
                        stack,
                        "epoch",
                        "remote",
                        7L,
                        "op-comp-missing",
                        SetCompletion(
                            edition.id,
                            missingItem.id,
                            CycleRef(cycle, ProgressCycles.itemRoot(cycle, missingItem.id)),
                            true,
                            true,
                        ),
                        mapOf("remote" to 6L),
                    ),
                ),
            )
            incoming.forEach { repository.receive(it.bytes()) }
            while (!repository.prepareReviewedBackupProjection(128) {}) Unit

            val materialized = repository.materializeRemoteLibrary(32) { true }
            materialized.complete shouldBe true
            materialized.applied shouldBe 1
            materialized.editionsCreated shouldBe 0

            val completedCol = if (stack == Stack.MANGA) "user_read" else "user_seen"
            fixture.scalar("SELECT $completedCol FROM ${fixture.itemTable} WHERE id = $existingId") shouldBe "1"
            fixture.scalar(
                "SELECT count(*) FROM sync_binding WHERE entity_kind = 'item' AND stable_id = '${existingItem.id}' AND local_id = $existingId",
            ) shouldBe "1"
            fixture.scalar(
                "SELECT count(*) FROM sync_binding WHERE entity_kind = 'item' AND local_id = $untouchedId",
            ) shouldBe "0"
            fixture.scalar(
                "SELECT count(*) FROM ${fixture.itemTable} WHERE remote_url = '${missingItem.url}'",
            ) shouldBe "0"
            repository.outbox() shouldBe emptyList()
        }
    }
}
