package aniyomi.data.sync.causal

import aniyomi.domain.sync.causal.ContentSessions
import aniyomi.domain.sync.causal.ContentSyncProvider
import aniyomi.domain.sync.causal.ContentSyncTarget
import aniyomi.domain.sync.causal.DeclareEdition
import aniyomi.domain.sync.causal.DeclareItem
import aniyomi.domain.sync.causal.EditionKey
import aniyomi.domain.sync.causal.Field
import aniyomi.domain.sync.causal.ItemKey
import aniyomi.domain.sync.causal.SetFavorite
import aniyomi.domain.sync.causal.Stack
import aniyomi.domain.sync.causal.SyncPersistence
import aniyomi.domain.sync.causal.SyncState
import io.kotest.matchers.shouldBe
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource

class PrimaryProjectionEffectsTest {
    @AfterEach
    fun detach() {
        ContentSessions.provider = null
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `primary projection lookup cannot retain effect permission after provider ABA inside await`(
        stack: Stack,
    ) = runBlocking<Unit> {
        SyncSqliteFixture(stack).use { f ->
            val bound = bind(f)
            var disrupt = false
            var disrupted = false
            val wrapper = object : SyncPersistence by bound.repository {
                override suspend fun reviewedBackupStates(editions: Set<EditionKey>): Map<String, SyncState> {
                    val states = bound.repository.reviewedBackupStates(editions)
                    if (disrupt) {
                        disrupt = false
                        disrupted = true
                        val old = ContentSessions.provider
                        ContentSessions.provider = null
                        ContentSessions.provider = old
                    }
                    return states
                }
            }
            ContentSessions.provider = ContentSyncProvider { _, _, _ ->
                ContentSyncTarget(wrapper, bound.edition, bound.item)
            }
            val session = ContentSessions.open(stack, bound.parent, bound.child, private = false)
            disrupt = true
            session.completion(true) shouldBe true
            disrupted shouldBe true
            f.scalar("SELECT ${f.completionColumn} FROM ${f.itemTable} WHERE id=${bound.child}") shouldBe "1"
            session.permitsEffects shouldBe false
            session.permitsEffects(Field.COMPLETION, true) shouldBe false
            session.permitsLegacyWrites shouldBe false
        }
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `primary accepted completion retains its effects while earlier favorite remains conflicting`(
        stack: Stack,
    ) = runBlocking<Unit> {
        SyncSqliteFixture(stack).use { f ->
            val bound = bind(f)
            ContentSessions.provider = ContentSyncProvider { _, _, _ ->
                ContentSyncTarget(bound.repository, bound.edition, bound.item)
            }
            val session = ContentSessions.open(stack, bound.parent, bound.child, private = false)
            bound.repository.author(SetFavorite(bound.edition.id, false))
            session.favorite(true) shouldBe true
            session.permitsEffects(Field.FAVORITE, true) shouldBe false
            val count = bound.repository.outbox().size
            session.completion(true) shouldBe true
            bound.repository.outbox().size shouldBe count + 1
            f.scalar("SELECT favorite FROM ${f.titleTable} WHERE id=${bound.parent}") shouldBe "0"
            f.scalar("SELECT ${f.completionColumn} FROM ${f.itemTable} WHERE id=${bound.child}") shouldBe "1"
            bound.repository.state().blockedEditions.contains(bound.edition.id) shouldBe true
            session.permitsEffects(Field.COMPLETION, true) shouldBe true
            session.permitsEffects(Field.COMPLETION, false) shouldBe false
            session.permitsEffects(Field.FAVORITE, true) shouldBe false
        }
    }

    private suspend fun bind(f: SyncSqliteFixture): Bound {
        val (parent, child) = f.seed()
        val repository = f.repository()
        val edition = EditionKey("collection", f.stack, 1, "/title")
        val item = ItemKey(edition.id, "/item")
        repository.bindEdition(edition, parent)
        repository.bindItem(item, child)
        repository.author(DeclareEdition(edition, "Title", "Fixture"))
        repository.author(DeclareItem(item, "Item"))
        return Bound(repository, edition, item, parent, child)
    }

    private data class Bound(
        val repository: SyncPersistence,
        val edition: EditionKey,
        val item: ItemKey,
        val parent: Long,
        val child: Long,
    )
}
