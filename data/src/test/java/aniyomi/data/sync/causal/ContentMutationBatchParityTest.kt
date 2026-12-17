package aniyomi.data.sync.causal

import aniyomi.domain.sync.causal.Advance
import aniyomi.domain.sync.causal.ClearHistory
import aniyomi.domain.sync.causal.DeclareEdition
import aniyomi.domain.sync.causal.DeclareItem
import aniyomi.domain.sync.causal.EditionKey
import aniyomi.domain.sync.causal.HistoryScope
import aniyomi.domain.sync.causal.ItemKey
import aniyomi.domain.sync.causal.LocalContentMetadata
import aniyomi.domain.sync.causal.Position
import aniyomi.domain.sync.causal.ProgressCycles
import aniyomi.domain.sync.causal.RecordActivity
import aniyomi.domain.sync.causal.SetCompletion
import aniyomi.domain.sync.causal.Stack
import aniyomi.domain.sync.causal.SyncCommand
import aniyomi.domain.sync.causal.SyncReducer
import io.kotest.matchers.shouldBe
import io.mockk.every
import io.mockk.mockkObject
import io.mockk.unmockkObject
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource

class ContentMutationBatchParityTest {
    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `a history checkpoint matches sequential wire projection and privacy with one reduction`(stack: Stack) =
        runBlocking<Unit> {
            for (withBarrier in listOf(false, true)) {
                SyncSqliteFixture(stack).use { batched ->
                    SyncSqliteFixture(stack).use { sequential ->
                        val firstIds = batched.seed()
                        val secondIds = sequential.seed()
                        val first = batched.repository()
                        val second = sequential.repository()
                        val edition = EditionKey(first.scope.collectionId, stack, 1, "/title")
                        val item = ItemKey(edition.id, "/item")
                        for ((repository, ids) in listOf(first to firstIds, second to secondIds)) {
                            repository.author(DeclareEdition(edition, "Title", "Source"), operationId = "edition")
                            repository.bindEdition(edition, ids.first)
                            repository.author(DeclareItem(item, "Item"), operationId = "item")
                            repository.bindItem(item, ids.second)
                            if (withBarrier) repository.author(ClearHistory(HistoryScope()), operationId = "clear")
                            while (!repository.prepareReviewedBackupProjection(128) {}) { }
                        }
                        val state = first.state()
                        val cycle = state.itemCycles.getValue(item.id)
                        val position = if (stack == Stack.MANGA) Position.Pages(7) else Position.Milliseconds(7)
                        val commands = listOf(
                            SyncCommand(
                                Advance(
                                    edition.id,
                                    item.id,
                                    cycle,
                                    position,
                                    ProgressCycles.forwardBranch(cycle),
                                ),
                                emptySet(),
                                "progress",
                            ),
                            SyncCommand(
                                SetCompletion(edition.id, item.id, cycle, true, false),
                                emptySet(),
                                "completion",
                            ),
                            SyncCommand(
                                RecordActivity(
                                    "activity",
                                    item,
                                    cycle,
                                    123456,
                                    0,
                                    state.history.barriers.keys,
                                    "Title",
                                    "Item",
                                ),
                                emptySet(),
                                "history",
                            ),
                        )
                        val metadata = LocalContentMetadata(item, 12, if (stack == Stack.ANIME) 100 else null)
                        var reductions = 0
                        mockkObject(SyncReducer)
                        try {
                            every { SyncReducer.reduce(any(), any()) } answers {
                                reductions++
                                callOriginal()
                            }
                            first.authorBatch(commands, metadata)
                            (reductions <= 1) shouldBe true
                        } finally {
                            unmockkObject(SyncReducer)
                        }
                        commands.forEachIndexed { index, command ->
                            second.authorBatch(listOf(command), metadata.takeIf { index == commands.lastIndex })
                        }
                        first.outbox() shouldBe second.outbox()
                        first.state() shouldBe second.state()
                        first.state() shouldBe SyncReducer.reduce(first.outbox().map { it.operation })
                        batched.scalar("SELECT ${batched.progressColumn} FROM ${batched.itemTable}") shouldBe "7"
                        batched.scalar("SELECT ${batched.completionColumn} FROM ${batched.itemTable}") shouldBe "1"
                        batched.rows(
                            "SELECT * FROM ${batched.historyTable}",
                            if (stack ==
                                Stack.MANGA
                            ) {
                                4
                            } else {
                                3
                            },
                        ) shouldBe
                            sequential.rows(
                                "SELECT * FROM ${sequential.historyTable}",
                                if (stack ==
                                    Stack.MANGA
                                ) {
                                    4
                                } else {
                                    3
                                },
                            )
                    }
                }
            }
        }
}
