package aniyomi.data.sync.causal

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
import aniyomi.domain.sync.causal.ProgressCycles
import aniyomi.domain.sync.causal.SecondaryContentIdentity
import aniyomi.domain.sync.causal.SecondaryContentMutation
import aniyomi.domain.sync.causal.SecondaryContentSession
import aniyomi.domain.sync.causal.SetCompletion
import aniyomi.domain.sync.causal.Stack
import io.kotest.matchers.shouldBe
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource

class SecondaryConflictEffectsTest {
    @AfterEach
    fun detach() {
        ContentSessions.provider = null
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `durable conflicting completion candidate does not authorize completed file deletion`(
        stack: Stack,
    ) = runBlocking<Unit> {
        SyncSqliteFixture(stack).use { f ->
            val (parent, child) = f.seed()
            val repository = f.repository()
            val edition = EditionKey("collection", stack, 1, "/title")
            val item = ItemKey(edition.id, "/item")
            repository.bindEdition(edition, parent)
            repository.bindItem(item, child)
            repository.author(DeclareEdition(edition, "Title", "Fixture"))
            repository.author(DeclareItem(item, "Item"))
            ContentSessions.provider = ContentSyncProvider { _, _, _ ->
                ContentSyncTarget(repository, edition, item)
            }
            val identity = SecondaryContentIdentity(parent, 1, "/title", child, "/item")
            val view = SecondaryContentSession(stack)
            view.observe(listOf(identity))
            val root = ProgressCycles.editionRoot("collection", stack, edition.id)
            val cycle = CycleRef(root, ProgressCycles.itemRoot(root, item.id))
            repository.author(SetCompletion(edition.id, item.id, cycle, false, true))
            val batch = view.prepare(listOf(SecondaryContentMutation(identity, completion = true)))
            batch.commit() shouldBe true
            val state = repository.state()
            state.registers.getValue(FieldRef(Field.COMPLETION, edition.id, item.id, cycle = cycle))
                .candidates.size shouldBe 2
            state.blockedEditions.contains(edition.id) shouldBe true
            f.scalar("SELECT ${f.completionColumn} FROM ${f.itemTable} WHERE id=$child") shouldBe "0"
            batch.permitsEffects shouldBe false
        }
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `partial conflict preserves both durable decisions but authorizes only accepted item effects`(
        stack: Stack,
    ) = runBlocking<Unit> {
        SyncSqliteFixture(stack).use { f ->
            val first = f.seed(url = "/first")
            val second = f.seed(url = "/second")
            val repository = f.repository()
            val editions = listOf("/first", "/second").map { EditionKey("collection", stack, 1, it) }
            val items = editions.map { ItemKey(it.id, "/item") }
            listOf(first, second).forEachIndexed { index, (parent, child) ->
                repository.bindEdition(editions[index], parent)
                repository.bindItem(items[index], child)
                repository.author(DeclareEdition(editions[index], "Title", "Fixture"))
                repository.author(DeclareItem(items[index], "Item"))
            }
            ContentSessions.provider = ContentSyncProvider { _, parent, _ ->
                val index = if (parent == first.first) 0 else 1
                ContentSyncTarget(repository, editions[index], items[index])
            }
            val identities = listOf(first, second).mapIndexed { index, (parent, child) ->
                SecondaryContentIdentity(parent, 1, editions[index].url, child, "/item")
            }
            val view = SecondaryContentSession(stack)
            view.observe(identities)
            val root = ProgressCycles.editionRoot("collection", stack, editions.first().id)
            val cycle = CycleRef(root, ProgressCycles.itemRoot(root, items.first().id))
            repository.author(SetCompletion(editions.first().id, items.first().id, cycle, false, true))
            val count = repository.outbox().size
            val batch = view.prepare(identities.map { SecondaryContentMutation(it, completion = true) })
            batch.commit() shouldBe true
            repository.outbox().size shouldBe count + 2
            f.scalar("SELECT ${f.completionColumn} FROM ${f.itemTable} WHERE id=${first.second}") shouldBe "0"
            f.scalar("SELECT ${f.completionColumn} FROM ${f.itemTable} WHERE id=${second.second}") shouldBe "1"
            batch.permitsEffects shouldBe false
            batch.permitsEffects(identities.first()) shouldBe false
            batch.permitsEffects(identities.last()) shouldBe true
            batch.commit() shouldBe false
        }
    }
}
