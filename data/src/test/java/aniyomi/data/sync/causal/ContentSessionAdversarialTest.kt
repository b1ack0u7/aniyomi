package aniyomi.data.sync.causal

import aniyomi.domain.sync.causal.Advance
import aniyomi.domain.sync.causal.ContentSessions
import aniyomi.domain.sync.causal.ContentSyncProvider
import aniyomi.domain.sync.causal.ContentSyncTarget
import aniyomi.domain.sync.causal.DeclareEdition
import aniyomi.domain.sync.causal.DeclareItem
import aniyomi.domain.sync.causal.EditionKey
import aniyomi.domain.sync.causal.Field
import aniyomi.domain.sync.causal.FieldRef
import aniyomi.domain.sync.causal.ItemKey
import aniyomi.domain.sync.causal.Position
import aniyomi.domain.sync.causal.SetCompletion
import aniyomi.domain.sync.causal.SimulatedReplica
import aniyomi.domain.sync.causal.Stack
import aniyomi.domain.sync.causal.SyncScope
import io.kotest.matchers.shouldBe
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource

class ContentSessionAdversarialTest {
    @AfterEach
    fun detachProvider() {
        ContentSessions.provider = null
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `unknown remote manual unmark stays conflicting after automatic completion and token recovery`(
        stack: Stack,
    ) = runBlocking<Unit> {
        SyncSqliteFixture(stack).use { f ->
            val (titleId, itemId) = f.seed()
            val repo = f.repository()
            val edition = EditionKey("collection", stack, 1, "/title")
            val item = ItemKey(edition.id, "/item")
            repo.bindEdition(edition, titleId)
            repo.bindItem(item, itemId)
            repo.author(DeclareEdition(edition, "Title", "Source"))
            repo.author(DeclareItem(item, "Item"))
            ContentSessions.provider = ContentSyncProvider { _, _, _ -> ContentSyncTarget(repo, edition, item) }
            val session = ContentSessions.open(stack, titleId, itemId, false)
            val staleToken = session.resumeToken()
            session.checkpoint(position(stack, 9), true)
            val firstProgress = repo.outbox().first { it.operation.payload is Advance }
            val cycle = (firstProgress.operation.payload as Advance).cycle
            val remote = SimulatedReplica("collection", stack, "epoch", "tablet")
            repo.outbox().take(2).forEach(remote::receive)
            val manual = remote.author(SetCompletion(edition.id, item.id, cycle, false, true))
            repo.receive(manual.bytes())
            val recovered = ContentSessions.open(stack, titleId, itemId, false, staleToken)
            recovered.checkpoint(position(stack, 10), true)
            val field = FieldRef(Field.COMPLETION, edition.id, item.id, cycle = cycle)
            val state = repo.state()
            state.registers.getValue(field).value shouldBe null
            (edition.id in state.blockedEditions) shouldBe true
            val completion = repo.outbox().last { it.operation.payload is SetCompletion }.operation
            (manual.operation.operationId in completion.basis) shouldBe false
            f.scalar("SELECT ${f.completionColumn} FROM ${f.itemTable}") shouldBe "1"
        }
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `failure in completion after progress projection leaves no partial personal state`(
        stack: Stack,
    ) = runBlocking<Unit> {
        SyncSqliteFixture(stack).use { f ->
            val (titleId, itemId) = f.seed()
            val repo = f.repository()
            val edition = EditionKey("collection", stack, 1, "/title")
            val item = ItemKey(edition.id, "/item")
            repo.bindEdition(edition, titleId)
            repo.bindItem(item, itemId)
            repo.author(DeclareEdition(edition, "Title", "Source"))
            repo.author(DeclareItem(item, "Item"))
            ContentSessions.provider = ContentSyncProvider { _, _, _ -> ContentSyncTarget(repo, edition, item) }
            val session = ContentSessions.open(stack, titleId, itemId, false)
            val original = repo.outbox()
            val originalCheckpoint = repo.checkpoints()
            f.execute(
                "CREATE TRIGGER reject_complete BEFORE UPDATE OF ${f.completionColumn} ON ${f.itemTable} " +
                    "WHEN NEW.${f.completionColumn}=1 BEGIN SELECT RAISE(ABORT, 'adversarial complete'); END",
            )
            assertThrows<Exception> { session.checkpoint(position(stack, 19), true, 1700000000999, 17) }
            repo.outbox() shouldBe original
            repo.checkpoints() shouldBe originalCheckpoint
            f.scalar("SELECT ${f.progressColumn} FROM ${f.itemTable}") shouldBe "0"
            f.scalar("SELECT ${f.completionColumn} FROM ${f.itemTable}") shouldBe "0"
            f.scalar("SELECT COUNT(*) FROM ${f.historyTable}") shouldBe "0"
            f.scalar("SELECT COUNT(*) FROM sync_event") shouldBe "2"
        }
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `public resume token cannot cross an explicitly enrolled replacement scope`(
        stack: Stack,
    ) = runBlocking<Unit> {
        SyncSqliteFixture(stack).use { original ->
            SyncSqliteFixture(stack).use { replacement ->
                val edition = EditionKey("collection", stack, 1, "/title")
                val item = ItemKey(edition.id, "/item")
                val (oldTitle, oldItem) = original.seed()
                val oldRepository = original.repository()
                oldRepository.bindEdition(edition, oldTitle)
                oldRepository.bindItem(item, oldItem)
                oldRepository.author(DeclareEdition(edition, "Title", "Source"))
                oldRepository.author(DeclareItem(item, "Item"))
                ContentSessions.provider = ContentSyncProvider { _, _, _ ->
                    ContentSyncTarget(oldRepository, edition, item)
                }
                val token = ContentSessions.open(stack, oldTitle, oldItem, false).resumeToken()
                val (newTitle, newItem) = replacement.seed()
                val newRepository = replacement.repository(SyncScope("collection", "replacement-epoch", "replacement"))
                newRepository.bindEdition(edition, newTitle)
                newRepository.bindItem(item, newItem)
                newRepository.author(DeclareEdition(edition, "Title", "Source"))
                newRepository.author(DeclareItem(item, "Item"))
                ContentSessions.provider = ContentSyncProvider { _, _, _ ->
                    ContentSyncTarget(newRepository, edition, item)
                }
                val before = newRepository.outbox()
                assertThrows<IllegalArgumentException> {
                    ContentSessions.open(stack, newTitle, newItem, false, token)
                        .checkpoint(position(stack, 88), true, 1700000000888)
                }
                newRepository.outbox() shouldBe before
                replacement.scalar("SELECT ${replacement.progressColumn} FROM ${replacement.itemTable}") shouldBe "0"
                replacement.scalar("SELECT COUNT(*) FROM ${replacement.historyTable}") shouldBe "0"
            }
        }
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `public external launch without scope remains legacy after provider becomes available`(
        stack: Stack,
    ) = runBlocking<Unit> {
        SyncSqliteFixture(stack).use { f ->
            val (titleId, itemId) = f.seed()
            val launchSession = ContentSessions.open(stack, titleId, itemId, false)
            launchSession.hasScope shouldBe false
            launchSession.resumeToken() shouldBe null
            ContentSessions.provider = ContentSyncProvider { _, _, _ -> error("must not upgrade a legacy launch") }
            val returned = ContentSessions.open(stack, titleId, itemId, false, allowProvider = false)
            returned.hasScope shouldBe false
            returned.checkpoint(position(stack, 45), true, 1700000000456) shouldBe false
            returned.permitsEffects shouldBe true
            f.scalar("SELECT COUNT(*) FROM sync_scope") shouldBe "0"
            f.scalar("SELECT COUNT(*) FROM sync_event") shouldBe "0"
            f.scalar("SELECT COUNT(*) FROM sync_outbox") shouldBe "0"
            f.scalar("SELECT ${f.progressColumn} FROM ${f.itemTable}") shouldBe "0"
        }
    }

    private fun position(stack: Stack, value: Long): Position =
        if (stack == Stack.MANGA) Position.Pages(value) else Position.Milliseconds(value, 1000)
}
