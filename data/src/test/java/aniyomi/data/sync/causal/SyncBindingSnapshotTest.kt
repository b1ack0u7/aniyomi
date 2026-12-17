package aniyomi.data.sync.causal

import aniyomi.domain.sync.causal.EditionKey
import aniyomi.domain.sync.causal.ItemKey
import aniyomi.domain.sync.causal.Stack
import io.kotest.matchers.shouldBe
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource
import tachiyomi.data.items.chapter.ChapterRepositoryImpl
import tachiyomi.data.items.episode.EpisodeRepositoryImpl
import tachiyomi.domain.items.chapter.model.Chapter
import tachiyomi.domain.items.episode.model.Episode

class SyncBindingSnapshotTest {
    @Test
    fun `toString matches pre-f11 Sync_binding data class format for non-null and null fields`() {
        val full = SyncBindingSnapshot(
            collectionId = "col-1",
            dataEpoch = "ep-1",
            entityKind = "item",
            stableId = "stable-1",
            localId = 42L,
            sourceId = 7L,
            parentStableId = "parent-1",
            urlFingerprint = "abc123",
        )
        full.toString() shouldBe
            "Sync_binding(collection_id=col-1, data_epoch=ep-1, entity_kind=item, stable_id=stable-1, " +
            "local_id=42, source_id=7, parent_stable_id=parent-1, url_fingerprint=abc123)"

        val sparse = SyncBindingSnapshot(
            collectionId = "col-2",
            dataEpoch = "ep-2",
            entityKind = "edition",
            stableId = "stable-2",
            localId = null,
            sourceId = null,
            parentStableId = null,
            urlFingerprint = "def456",
        )
        sparse.toString() shouldBe
            "Sync_binding(collection_id=col-2, data_epoch=ep-2, entity_kind=edition, stable_id=stable-2, " +
            "local_id=null, source_id=null, parent_stable_id=null, url_fingerprint=def456)"
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `binding queries produce identical strings and childSetProofRows preserves unbound children`(
        stack: Stack,
    ) = runBlocking<Unit> {
        SyncSqliteFixture(stack).use { fixture ->
            val (parentId, boundChildId) = fixture.seed("/title", "/bound")
            val unboundChildId = when (stack) {
                Stack.MANGA -> ChapterRepositoryImpl(requireNotNull(fixture.mangaHandler)).addAllChapters(
                    listOf(Chapter.create().copy(mangaId = parentId, url = "/unbound", name = "Unbound")),
                ).single().id
                Stack.ANIME -> EpisodeRepositoryImpl(requireNotNull(fixture.animeHandler)).addAllEpisodes(
                    listOf(Episode.create().copy(animeId = parentId, url = "/unbound", name = "Unbound")),
                ).single().id
            }
            val edition = EditionKey("collection", stack, 1L, "/title")
            val item = ItemKey(edition.id, "/bound")
            val repository = fixture.repository()
            repository.bindEdition(edition, parentId)
            repository.bindItem(item, boundChildId)

            val (fromLocal, fromRowBindings, proofByItem) = when (stack) {
                Stack.MANGA -> requireNotNull(fixture.mangaHandler).await(inTransaction = true) {
                    val local = syncQueries.getBindingSnapshotsForLocal("item", boundChildId)
                        .map { it.toString() }.toSet()
                    val row = syncSecondaryQueries.rowBindingSnapshots("item", listOf(boundChildId, unboundChildId))
                        .filter { it.localId == boundChildId }.map { it.toString() }.toSet()
                    val proof = syncSecondaryQueries.childSetProofRows(listOf(parentId)).executeAsList()
                        .groupBy { it.item_id }.mapValues { (_, rows) ->
                            rows.mapNotNull { r ->
                                r.binding_collection?.let { c ->
                                    SyncBindingSnapshot(
                                        collectionId = c,
                                        dataEpoch = requireNotNull(r.binding_epoch),
                                        entityKind = "item",
                                        stableId = requireNotNull(r.binding_id),
                                        localId = r.item_id,
                                        sourceId = r.binding_source,
                                        parentStableId = r.binding_parent,
                                        urlFingerprint = requireNotNull(r.binding_url),
                                    ).toString()
                                }
                            }.toSet()
                        }
                    Triple(local, row, proof)
                }
                Stack.ANIME -> requireNotNull(fixture.animeHandler).await(inTransaction = true) {
                    val local = syncQueries.getBindingSnapshotsForLocal("item", boundChildId)
                        .map { it.toString() }.toSet()
                    val row = syncSecondaryQueries.rowBindingSnapshots("item", listOf(boundChildId, unboundChildId))
                        .filter { it.localId == boundChildId }.map { it.toString() }.toSet()
                    val proof = syncSecondaryQueries.childSetProofRows(listOf(parentId)).executeAsList()
                        .groupBy { it.item_id }.mapValues { (_, rows) ->
                            rows.mapNotNull { r ->
                                r.binding_collection?.let { c ->
                                    SyncBindingSnapshot(
                                        collectionId = c,
                                        dataEpoch = requireNotNull(r.binding_epoch),
                                        entityKind = "item",
                                        stableId = requireNotNull(r.binding_id),
                                        localId = r.item_id,
                                        sourceId = r.binding_source,
                                        parentStableId = r.binding_parent,
                                        urlFingerprint = requireNotNull(r.binding_url),
                                    ).toString()
                                }
                            }.toSet()
                        }
                    Triple(local, row, proof)
                }
            }

            fromLocal.size shouldBe 1
            fromRowBindings shouldBe fromLocal
            proofByItem.keys shouldBe setOf(boundChildId, unboundChildId)
            proofByItem.getValue(boundChildId) shouldBe fromLocal
            proofByItem.getValue(unboundChildId) shouldBe emptySet()
        }
    }
}
