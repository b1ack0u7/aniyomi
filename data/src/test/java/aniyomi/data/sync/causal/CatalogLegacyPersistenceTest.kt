package aniyomi.data.sync.causal

import aniyomi.domain.sync.causal.Stack
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.shouldBe
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource
import tachiyomi.data.items.chapter.ChapterRepositoryImpl
import tachiyomi.data.items.episode.EpisodeRepositoryImpl
import tachiyomi.domain.items.chapter.model.Chapter
import tachiyomi.domain.items.episode.model.Episode

class CatalogLegacyPersistenceTest {

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `catalog retirement retains durable operations while inherited personal writes remain guarded`(
        stack: Stack,
    ) = runBlocking<Unit> {
        ControlledPrivacyAuthority().use { authority ->
            SyncSqliteFixture(stack).use { fixture ->
                val durable = fixture.controlledRepository(authority)
                val keys = fixture.prepare(durable)
                durable.author(keys.activity("catalog-history"), operationId = "catalog-history-command")
                durable.author(keys.advance(51), operationId = "catalog-progress-command")
                val eventRows = fixture.rows(
                    "SELECT operation_id, original_hash FROM sync_event ORDER BY operation_id",
                    2,
                )
                val outboxRows = fixture.scalar("SELECT COUNT(*) FROM sync_outbox")
                val editionId = requireNotNull(fixture.scalar("SELECT id FROM ${fixture.titleTable}")).toLong()
                val itemId = requireNotNull(fixture.scalar("SELECT id FROM ${fixture.itemTable}")).toLong()

                if (stack == Stack.MANGA) {
                    val legacy = ChapterRepositoryImpl(requireNotNull(fixture.mangaHandler))
                    val incoming = Chapter.create().copy(mangaId = editionId, url = "/new", name = "New")
                    legacy.isLegacyCatalogProtected(editionId) shouldBe true
                    legacy.syncChapters(listOf(incoming), emptyList(), listOf(itemId)).single().url shouldBe "/new"
                    shouldThrow<IllegalStateException> {
                        legacy.syncChapters(listOf(incoming.copy(read = true)), emptyList(), emptyList())
                    }
                } else {
                    val legacy = EpisodeRepositoryImpl(requireNotNull(fixture.animeHandler))
                    val incoming = Episode.create().copy(animeId = editionId, url = "/new", name = "New")
                    legacy.isLegacyCatalogProtected(editionId) shouldBe true
                    legacy.syncEpisodes(listOf(incoming), emptyList(), listOf(itemId)).single().url shouldBe "/new"
                    shouldThrow<IllegalStateException> {
                        legacy.syncEpisodes(listOf(incoming.copy(seen = true)), emptyList(), emptyList())
                    }
                }

                fixture.scalar("SELECT COUNT(*) FROM ${fixture.itemTable}") shouldBe "1"
                fixture.scalar("SELECT COUNT(*) FROM ${fixture.historyTable}") shouldBe "0"
                fixture.scalar("SELECT local_id FROM sync_binding WHERE entity_kind='item'") shouldBe null
                fixture.scalar("SELECT COUNT(*) FROM catalog_personal_state") shouldBe "0"
                fixture.scalar("SELECT COUNT(*) FROM sync_outbox") shouldBe outboxRows
                fixture.rows("SELECT operation_id, original_hash FROM sync_event ORDER BY operation_id", 2) shouldBe
                    eventRows
            }
        }
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `catalogue replacement retains legacy behavior on titles with no durable bindings`(
        stack: Stack,
    ) = runBlocking<Unit> {
        SyncSqliteFixture(stack).use { fixture ->
            val (editionId, itemId) = fixture.seed()
            if (stack == Stack.MANGA) {
                val legacy = ChapterRepositoryImpl(requireNotNull(fixture.mangaHandler))
                legacy.isLegacyCatalogProtected(editionId) shouldBe false
                val replacement = Chapter.create().copy(
                    mangaId = editionId,
                    url = "/replacement",
                    name = "New",
                    read = true,
                )
                legacy.syncChapters(listOf(replacement), emptyList(), listOf(itemId)).single().read shouldBe true
            } else {
                val legacy = EpisodeRepositoryImpl(requireNotNull(fixture.animeHandler))
                legacy.isLegacyCatalogProtected(editionId) shouldBe false
                val replacement = Episode.create().copy(
                    animeId = editionId,
                    url = "/replacement",
                    name = "New",
                    seen = true,
                )
                legacy.syncEpisodes(listOf(replacement), emptyList(), listOf(itemId)).single().seen shouldBe true
            }
            fixture.rows("SELECT remote_url, ${fixture.completionColumn} FROM ${fixture.itemTable}", 2) shouldBe
                listOf(listOf("/replacement", "1"))
            fixture.scalar("SELECT COUNT(*) FROM sync_outbox") shouldBe "0"
        }
    }
}
