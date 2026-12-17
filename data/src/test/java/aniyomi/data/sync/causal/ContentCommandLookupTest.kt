package aniyomi.data.sync.causal

import aniyomi.domain.sync.causal.DeclareEdition
import aniyomi.domain.sync.causal.DeclareItem
import aniyomi.domain.sync.causal.EditionKey
import aniyomi.domain.sync.causal.ItemKey
import aniyomi.domain.sync.causal.SetBookmark
import aniyomi.domain.sync.causal.Stack
import aniyomi.domain.sync.causal.SyncCommand
import aniyomi.domain.sync.causal.SyncScope
import io.kotest.matchers.shouldBe
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource

class ContentCommandLookupTest {
    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `session recovery uses literal prefix local writer and sequence order`(stack: Stack) = runBlocking<Unit> {
        SyncSqliteFixture(stack).use { fixture ->
            val repository = fixture.repository()
            val edition = EditionKey("collection", stack, 1, "/title")
            val prefix = "session_:literal"
            val first = repository.author(DeclareEdition(edition, "Title", "Source"), operationId = "$prefix:z")
            repository.author(DeclareEdition(edition, "Title", "Source"), operationId = "${prefix}x:other")
            repository.author(DeclareEdition(edition, "Title", "Source"), operationId = "sessionX:literal:other")
            val second = repository.author(DeclareEdition(edition, "Title", "Source"), operationId = "$prefix:a")
            val peer = fixture.repository(SyncScope("collection", "epoch", "peer"))
            peer.author(DeclareEdition(edition, "Title", "Source"), operationId = "$prefix:peer")
            val otherEpoch = fixture.repository(SyncScope("collection", "other-epoch", "phone"))
            otherEpoch.author(DeclareEdition(edition, "Title", "Source"), operationId = "$prefix:other-epoch")
            val otherCollection = fixture.repository(SyncScope("other-collection", "epoch", "phone"))
            otherCollection.author(
                DeclareEdition(EditionKey("other-collection", stack, 1, "/title"), "Title", "Source"),
                operationId = "$prefix:other-collection",
            )

            repository.sessionOperations(prefix) shouldBe listOf(first, second)
            repository.sessionOperations("missing") shouldBe emptyList()
        }
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `indexed command retries preserve bytes reject changed commands and reject partial batches`(
        stack: Stack,
    ) = runBlocking<Unit> {
        SyncSqliteFixture(stack).use { fixture ->
            val (parent, child) = fixture.seed()
            val repository = fixture.repository()
            val edition = EditionKey("collection", stack, 1, "/title")
            val item = ItemKey(edition.id, "/item")
            repository.bindEdition(edition, parent)
            repository.bindItem(item, child)
            repository.author(DeclareEdition(edition, "Title", "Source"))
            repository.author(DeclareItem(item, "Item"))
            val command = SyncCommand(SetBookmark(edition.id, item.id, true), emptySet(), "session:bookmark")
            val committed = repository.authorBatch(listOf(command))
            val before = repository.outbox()

            repository.authorBatch(listOf(command)) shouldBe committed
            assertThrows<IllegalArgumentException> {
                repository.authorBatch(listOf(command.copy(payload = SetBookmark(edition.id, item.id, false))))
            }
            assertThrows<IllegalArgumentException> {
                repository.authorBatch(listOf(command.copy(basis = setOf("unseen"))))
            }
            assertThrows<IllegalArgumentException> {
                repository.authorBatch(listOf(command, command.copy(operationId = "session:new")))
            }
            repository.outbox() shouldBe before
            fixture.scalar("SELECT user_bookmark FROM ${fixture.itemTable} WHERE id = $child") shouldBe "1"
            repository.checkpoints() shouldBe mapOf("phone" to 3L)
        }
    }
}
