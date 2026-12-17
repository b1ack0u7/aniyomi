package aniyomi.data.sync.causal

import aniyomi.domain.sync.causal.Advance
import aniyomi.domain.sync.causal.ClearHistory
import aniyomi.domain.sync.causal.DeclareEdition
import aniyomi.domain.sync.causal.DeclareItem
import aniyomi.domain.sync.causal.EditionKey
import aniyomi.domain.sync.causal.HistoryScope
import aniyomi.domain.sync.causal.ItemKey
import aniyomi.domain.sync.causal.Position
import aniyomi.domain.sync.causal.ProgressCycles
import aniyomi.domain.sync.causal.RecordActivity
import aniyomi.domain.sync.causal.Stack
import io.kotest.matchers.shouldBe
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource
import tachiyomi.data.items.chapter.ChapterRepositoryImpl
import tachiyomi.data.items.episode.EpisodeRepositoryImpl
import tachiyomi.domain.items.chapter.model.Chapter
import tachiyomi.domain.items.episode.model.Episode

class SparseReattachAfterHistoryClearTest {
    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `returning sparse item reattaches progress synchronously after ClearHistory without reviving history`(
        stack: Stack,
    ) = runBlocking<Unit> {
        SyncSqliteFixture(stack).use { fixture ->
            val (title, child) = fixture.seed(url = "/title", itemUrl = "/item")
            val repository = fixture.repository()
            val edition = EditionKey(repository.scope.collectionId, stack, 1, "/title")
            val item = ItemKey(edition.id, "/item")
            repository.author(DeclareEdition(edition, "Title", "Source"))
            repository.bindEdition(edition, title)
            repository.author(DeclareItem(item, "Item"))
            repository.bindItem(item, child)
            val cycle = repository.state().itemCycles.getValue(item.id)
            val pos = if (stack == Stack.MANGA) Position.Pages(3) else Position.Milliseconds(3000)
            repository.author(Advance(edition.id, item.id, cycle, pos, ProgressCycles.forwardBranch(cycle)))
            repository.author(
                RecordActivity(
                    activityId = "act-1",
                    item = item,
                    cycle = cycle,
                    occurredAtUtcMs = 1_700_000_000_000L,
                    checkpoint = 0L,
                    observedBarriers = emptySet(),
                    editionName = "Title",
                    itemName = "Item",
                ),
            )
            while (!repository.prepareReviewedBackupProjection(128) {}) {}

            // Withdraw item from catalog
            if (stack == Stack.MANGA) {
                ChapterRepositoryImpl(requireNotNull(fixture.mangaHandler)).syncChapters(
                    listOf(Chapter.create().copy(mangaId = title, url = "/other", name = "Other")),
                    emptyList(),
                    listOf(child),
                )
            } else {
                EpisodeRepositoryImpl(requireNotNull(fixture.animeHandler)).syncEpisodes(
                    listOf(Episode.create().copy(animeId = title, url = "/other", name = "Other")),
                    emptyList(),
                    listOf(child),
                )
            }
            fixture.scalar("SELECT COUNT(*) FROM ${fixture.itemTable} WHERE remote_url='/item'") shouldBe "0"

            // Clear history while item is absent (marks global-fallback / requiresGlobalReplay)
            repository.author(ClearHistory(HistoryScope()))
            val outboxBeforeReturn = fixture.scalar("SELECT COUNT(*) FROM sync_outbox")

            // Re-offer the same item identity: must reattach synchronously inside syncChapters/syncEpisodes
            if (stack == Stack.MANGA) {
                ChapterRepositoryImpl(requireNotNull(fixture.mangaHandler)).syncChapters(
                    listOf(Chapter.create().copy(mangaId = title, url = "/item", name = "Item")),
                    emptyList(),
                    emptyList(),
                )
            } else {
                EpisodeRepositoryImpl(requireNotNull(fixture.animeHandler)).syncEpisodes(
                    listOf(Episode.create().copy(animeId = title, url = "/item", name = "Item")),
                    emptyList(),
                    emptyList(),
                )
            }

            val expectedProgress = if (stack == Stack.MANGA) "3" else "3000"
            fixture.scalar(
                "SELECT ${fixture.progressColumn} FROM ${fixture.itemTable} WHERE remote_url='/item'",
            ) shouldBe expectedProgress
            fixture.scalar("SELECT COUNT(*) FROM ${fixture.historyTable}") shouldBe "0"
            fixture.scalar("SELECT COUNT(*) FROM sync_binding WHERE entity_kind='item' AND stable_id='${item.id}'")
                .shouldBe("1")
            fixture.scalar("SELECT COUNT(*) FROM sync_outbox") shouldBe outboxBeforeReturn
        }
    }
}
