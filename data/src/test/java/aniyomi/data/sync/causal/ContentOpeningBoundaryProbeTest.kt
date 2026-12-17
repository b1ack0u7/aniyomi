package aniyomi.data.sync.causal

import aniyomi.domain.sync.causal.ContentConflictException
import aniyomi.domain.sync.causal.ContentSessions
import aniyomi.domain.sync.causal.ContentSyncProvider
import aniyomi.domain.sync.causal.ContentSyncTarget
import aniyomi.domain.sync.causal.DeclareEdition
import aniyomi.domain.sync.causal.DeclareItem
import aniyomi.domain.sync.causal.EditionKey
import aniyomi.domain.sync.causal.ItemKey
import aniyomi.domain.sync.causal.Position
import aniyomi.domain.sync.causal.SetFavorite
import aniyomi.domain.sync.causal.SimulatedReplica
import aniyomi.domain.sync.causal.Stack
import io.kotest.matchers.shouldBe
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource

class ContentOpeningBoundaryProbeTest {
    @AfterEach
    fun detach() {
        ContentSessions.provider = null
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `a scoped provider without a target cannot authorize legacy opening`(stack: Stack) = runBlocking<Unit> {
        SyncSqliteFixture(stack).use { fixture ->
            val (title, item) = fixture.seed()
            val repository = fixture.repository()
            ContentSessions.provider = object : ContentSyncProvider {
                override suspend fun target(stack: Stack, editionId: Long, itemId: Long): ContentSyncTarget? = null
                override suspend fun organizationTarget(stack: Stack) = repository
            }
            assertThrows<ContentConflictException> { ContentSessions.open(stack, title, item, false) }
            fixture.scalar("SELECT COUNT(*) FROM sync_event") shouldBe "0"
            fixture.scalar("SELECT COUNT(*) FROM sync_outbox") shouldBe "0"
        }
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `a new opening rejects conflict while a restored session keeps its original context`(
        stack: Stack,
    ) = runBlocking<Unit> {
        SyncSqliteFixture(stack).use { fixture ->
            val (title, itemId) = fixture.seed()
            val repository = fixture.repository()
            val edition = EditionKey("collection", stack, 1, "/title")
            val item = ItemKey(edition.id, "/item")
            repository.bindEdition(edition, title)
            repository.bindItem(item, itemId)
            val peers = listOf("first", "second").map { SimulatedReplica("collection", stack, "epoch", it) }
            val declaration = repository.author(DeclareEdition(edition, "Title", "Source"))
            val child = repository.author(DeclareItem(item, "Item"))
            peers.forEach {
                it.receive(declaration)
                it.receive(child)
            }
            ContentSessions.provider = ContentSyncProvider { _, _, _ -> ContentSyncTarget(repository, edition, item) }
            val original = ContentSessions.open(stack, title, itemId, false)
            val token = requireNotNull(original.resumeToken())
            repository.receive(peers[0].author(SetFavorite(edition.id, true)).bytes())
            repository.receive(peers[1].author(SetFavorite(edition.id, false)).bytes())
            (edition.id in repository.state().blockedEditions) shouldBe true
            val before = repository.outbox()
            assertThrows<ContentConflictException> { ContentSessions.open(stack, title, itemId, false) }
            repository.outbox() shouldBe before
            val restored = ContentSessions.open(stack, title, itemId, false, token)
            repository.outbox() shouldBe before
            val position = if (stack == Stack.MANGA) Position.Pages(4) else Position.Milliseconds(4000)
            restored.checkpoint(position) shouldBe true
            val advance = repository.outbox().drop(before.size).first().operation
            advance.basis shouldBe emptySet()
            (edition.id in repository.state().blockedEditions) shouldBe true
        }
    }
}
