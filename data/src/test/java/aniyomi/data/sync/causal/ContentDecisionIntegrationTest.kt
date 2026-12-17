package aniyomi.data.sync.causal

import aniyomi.domain.sync.causal.ContentDecision
import aniyomi.domain.sync.causal.ContentSessions
import aniyomi.domain.sync.causal.ContentSyncProvider
import aniyomi.domain.sync.causal.ContentSyncTarget
import aniyomi.domain.sync.causal.CycleRef
import aniyomi.domain.sync.causal.DeclareEdition
import aniyomi.domain.sync.causal.DeclareItem
import aniyomi.domain.sync.causal.EditionKey
import aniyomi.domain.sync.causal.Field
import aniyomi.domain.sync.causal.FieldRef
import aniyomi.domain.sync.causal.ItemKey
import aniyomi.domain.sync.causal.Operation
import aniyomi.domain.sync.causal.PersistencePoint
import aniyomi.domain.sync.causal.SelectContinue
import aniyomi.domain.sync.causal.SetFavorite
import aniyomi.domain.sync.causal.Stack
import aniyomi.domain.sync.causal.StoredOperation
import aniyomi.domain.sync.causal.Value
import io.kotest.matchers.shouldBe
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource

class ContentDecisionIntegrationTest {
    @AfterEach
    fun detach() {
        ContentSessions.provider = null
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `choice preserves unseen later candidate`(stack: Stack) = runBlocking<Unit> {
        SyncSqliteFixture(stack).use { f ->
            val (parent, child) = f.seed()
            val repo = f.repository()
            val edition = EditionKey("collection", stack, 1, "/title")
            val item = ItemKey(edition.id, "/item")
            repo.bindEdition(edition, parent)
            repo.bindItem(item, child)
            repo.author(DeclareEdition(edition, "title", "source"))
            repo.author(DeclareItem(item, "item"))
            fun remote(device: String, value: Boolean) = StoredOperation.create(
                Operation(
                    "collection", stack, "epoch", device, 1, device, SetFavorite(edition.id, value),
                    mapOf("phone" to 2L), emptySet(),
                ),
            )
            repo.receive(remote("first", true).bytes())
            repo.receive(remote("second", false).bytes())
            ContentSessions.provider = ContentSyncProvider { _, _, _ -> ContentSyncTarget(repo, edition) }
            val decision = ContentDecision.open(stack, parent, null, false)
            repo.receive(remote("late", false).bytes())
            val state = decision.resolve(FieldRef(Field.FAVORITE, edition.id), Value.BooleanValue(true))
            val register = state.registers.getValue(FieldRef(Field.FAVORITE, edition.id))
            register.candidates.map { it.value }.toSet() shouldBe
                setOf(Value.BooleanValue(true), Value.BooleanValue(false))
            (register.conflictId != null) shouldBe true
        }
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `reset commits cycle and expired context writes nothing`(stack: Stack) = runBlocking<Unit> {
        SyncSqliteFixture(stack).use { f ->
            val (parent, child) = f.seed()
            val repo = f.repository()
            val edition = EditionKey("collection", stack, 1, "/title")
            val item = ItemKey(edition.id, "/item")
            repo.bindEdition(edition, parent)
            repo.bindItem(item, child)
            repo.author(DeclareEdition(edition, "title", "source"))
            repo.author(DeclareItem(item, "item"))
            val provider =
                ContentSyncProvider { _, _, id -> ContentSyncTarget(repo, edition, item.takeIf { id != -1L }) }
            ContentSessions.provider = provider
            val stale = ContentDecision.open(stack, parent, child, false)
            val before = repo.outbox().size
            ContentSessions.provider = null
            ContentSessions.provider = provider
            assertThrows<IllegalStateException> { stale.reset() }
            repo.outbox().size shouldBe before
            val decision = ContentDecision.open(stack, parent, child, false)
            val prior = decision.preview.state.itemCycles.getValue(item.id)
            val state = decision.reset()
            (state.itemCycles.getValue(item.id) != prior) shouldBe true
            repo.outbox().size shouldBe before + 1
        }
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `failed reset rolls back event sequence projection and outbox`(stack: Stack) = runBlocking<Unit> {
        SyncSqliteFixture(stack).use { f ->
            var fail = false
            val (parent, child) = f.seed()
            val repo = f.repository(failpoint = { if (fail && it == PersistencePoint.OUTBOX) error("abort") })
            val edition = EditionKey("collection", stack, 1, "/title")
            val item = ItemKey(edition.id, "/item")
            repo.bindEdition(edition, parent)
            repo.bindItem(item, child)
            repo.author(DeclareEdition(edition, "title", "source"))
            repo.author(DeclareItem(item, "item"))
            ContentSessions.provider = ContentSyncProvider { _, _, _ -> ContentSyncTarget(repo, edition, item) }
            val decision = ContentDecision.open(stack, parent, child, false)
            val beforeState = repo.state()
            val beforeOutbox = repo.outbox()
            val beforeCheckpoints = repo.checkpoints()
            fail = true
            assertThrows<IllegalStateException> { decision.reset() }
            fail = false
            repo.state() shouldBe beforeState
            repo.outbox() shouldBe beforeOutbox
            repo.checkpoints() shouldBe beforeCheckpoints
        }
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `local change or invalidated screen prevents an old dialog from writing`(stack: Stack) = runBlocking<Unit> {
        SyncSqliteFixture(stack).use { f ->
            val (parent, child) = f.seed()
            val repo = f.repository()
            val edition = EditionKey("collection", stack, 1, "/title")
            val item = ItemKey(edition.id, "/item")
            repo.bindEdition(edition, parent)
            repo.bindItem(item, child)
            repo.author(DeclareEdition(edition, "title", "source"))
            repo.author(DeclareItem(item, "item"))
            ContentSessions.provider = ContentSyncProvider { _, _, _ -> ContentSyncTarget(repo, edition, item) }
            val stale = ContentDecision.open(stack, parent, child, false)
            repo.author(SetFavorite(edition.id, true))
            val before = repo.outbox()
            assertThrows<IllegalArgumentException> { stale.reset() }
            repo.outbox() shouldBe before

            var current = true
            val expired = ContentDecision.open(stack, parent, child, false, isCurrent = { current })
            current = false
            assertThrows<IllegalStateException> { expired.reset() }
            repo.outbox() shouldBe before
            assertThrows<IllegalArgumentException> { ContentDecision.open(stack, parent, child, true) }
            repo.outbox() shouldBe before
        }
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `continue choice checks all child bindings and exposes local names`(stack: Stack) = runBlocking<Unit> {
        SyncSqliteFixture(stack).use { f ->
            val (parent, child) = f.seed()
            val (_, secondChild) = f.seed("/other", "/item2")
            val parentColumn = if (stack == Stack.MANGA) "manga_id" else "anime_id"
            f.execute("UPDATE ${f.itemTable} SET $parentColumn = $parent WHERE id = $secondChild")
            val repo = f.repository()
            val edition = EditionKey("collection", stack, 1, "/title")
            val first = ItemKey(edition.id, "/item")
            val second = ItemKey(edition.id, "/item2")
            repo.bindEdition(edition, parent)
            repo.bindItem(first, child)
            repo.bindItem(second, secondChild)
            repo.author(DeclareEdition(edition, "title", "source"))
            repo.author(DeclareItem(first, "First"))
            repo.author(DeclareItem(second, "Second"))
            val state = repo.state()
            fun remote(device: String, item: ItemKey) = StoredOperation.create(
                Operation(
                    "collection", stack, "epoch", device, 1, device,
                    SelectContinue(edition.id, item.id, state.itemCycles.getValue(item.id)),
                    mapOf("phone" to 3L), emptySet(),
                ),
            )
            repo.receive(remote("a", first).bytes())
            repo.receive(remote("b", second).bytes())
            ContentSessions.provider = ContentSyncProvider { _, _, _ -> ContentSyncTarget(repo, edition) }
            val decision = ContentDecision.open(stack, parent, null, false)
            decision.preview.continuationItems.getValue(first.id).single().name shouldBe "First"
            decision.preview.continuationItems.getValue(second.id).single().localId shouldBe secondChild
            val cycle = state.editionCycles.getValue(edition.id)
            val field = FieldRef(Field.CONTINUE, edition.id, cycle = CycleRef(cycle, "continue"))
            val result = decision.resolve(field, Value.NullableIdValue(first.id))
            result.registers.getValue(field).value shouldBe Value.NullableIdValue(first.id)
        }
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `continue preview rejects a reused unchosen child id`(stack: Stack) = runBlocking<Unit> {
        SyncSqliteFixture(stack).use { f ->
            val (parent, child) = f.seed()
            val (_, secondChild) = f.seed("/other", "/item2")
            val parentColumn = if (stack == Stack.MANGA) "manga_id" else "anime_id"
            f.execute("UPDATE ${f.itemTable} SET $parentColumn = $parent WHERE id = $secondChild")
            val repo = f.repository()
            val edition = EditionKey("collection", stack, 1, "/title")
            val first = ItemKey(edition.id, "/item")
            val second = ItemKey(edition.id, "/item2")
            repo.bindEdition(edition, parent)
            repo.bindItem(first, child)
            repo.bindItem(second, secondChild)
            repo.author(DeclareEdition(edition, "title", "source"))
            repo.author(DeclareItem(first, "First"))
            repo.author(DeclareItem(second, "Second"))
            val state = repo.state()
            listOf(first, second).forEachIndexed { index, item ->
                val remote = StoredOperation.create(
                    Operation(
                        "collection", stack, "epoch", "remote$index", 1, "remote$index",
                        SelectContinue(edition.id, item.id, state.itemCycles.getValue(item.id)),
                        mapOf("phone" to 3L), emptySet(),
                    ),
                )
                repo.receive(remote.bytes())
            }
            ContentSessions.provider = ContentSyncProvider { _, _, _ -> ContentSyncTarget(repo, edition) }
            val decision = ContentDecision.open(stack, parent, null, false)
            val field =
                FieldRef(
                    Field.CONTINUE,
                    edition.id,
                    cycle = CycleRef(state.editionCycles.getValue(edition.id), "continue"),
                )
            val before = repo.outbox()
            f.execute("UPDATE ${f.itemTable} SET remote_url = '/reused' WHERE id = $secondChild")
            assertThrows<IllegalArgumentException> { decision.resolve(field, Value.NullableIdValue(first.id)) }
            repo.outbox() shouldBe before
        }
    }
}
