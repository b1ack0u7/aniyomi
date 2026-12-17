package eu.kanade.domain.sync

import aniyomi.data.sync.causal.LibrarySyncBinding
import aniyomi.data.sync.causal.LibrarySyncBindings
import aniyomi.domain.sync.causal.CatalogContentTarget
import aniyomi.domain.sync.causal.ContentSessions
import aniyomi.domain.sync.causal.ContentSyncTarget
import aniyomi.domain.sync.causal.DeclareEdition
import aniyomi.domain.sync.causal.DeclareItem
import aniyomi.domain.sync.causal.EditionKey
import aniyomi.domain.sync.causal.ItemKey
import aniyomi.domain.sync.causal.SecondaryContentIdentity
import aniyomi.domain.sync.causal.SimulatedReplica
import aniyomi.domain.sync.causal.Stack
import aniyomi.domain.sync.causal.SyncPersistence
import aniyomi.domain.sync.causal.SyncScope
import io.kotest.matchers.shouldBe
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource

class LibrarySyncProviderExtensionTest {
    @Test
    fun `connecting the other stack keeps an active reader session in its original scope`() = runBlocking<Unit> {
        val scope = SyncScope("collection", "epoch", "phone")
        val edition = EditionKey(scope.collectionId, Stack.MANGA, 1, "/title")
        val item = ItemKey(edition.id, "/item")
        val replica = SimulatedReplica("collection", Stack.MANGA, "epoch", "phone")
        replica.author(DeclareEdition(edition, "Title", "Source"))
        replica.author(DeclareItem(item, "Child"))
        val manga = mockk<SyncPersistence>()
        val anime = mockk<SyncPersistence>()
        every { manga.scope } returns scope
        every { anime.scope } returns scope
        coEvery { manga.reviewedBackupStates(any()) } returns mapOf(edition.id to replica.state)
        val bindings = mockk<LibrarySyncBindings>()
        coEvery { bindings.find(Stack.MANGA, scope, 1, 2) } returns LibrarySyncBinding(edition, item)
        val provider = LibrarySyncProvider("owner", bindings, mapOf(Stack.MANGA to manga)) { true }
        ContentSessions.provider = provider
        try {
            val session = ContentSessions.open(Stack.MANGA, 1, 2, false)
            val generation = ContentSessions.providerGeneration
            provider.extend("owner", mapOf(Stack.MANGA to manga, Stack.ANIME to anime)) shouldBe true
            ContentSessions.providerGeneration shouldBe generation
            session.isCurrentContext shouldBe true
            provider.extend("another-owner", mapOf(Stack.MANGA to manga)) shouldBe false
            provider.extend("owner", mapOf(Stack.MANGA to anime)) shouldBe false
            session.isCurrentContext shouldBe true
            session.close()
        } finally {
            ContentSessions.provider = null
        }
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `targets batches unbound catalog lookups grouped by edition instead of N+1 calls`(stack: Stack) =
        runBlocking<Unit> {
            val scope = SyncScope("collection", "epoch", "phone")
            val editionA = EditionKey(scope.collectionId, stack, 1, "/title-a")
            val editionB = EditionKey(scope.collectionId, stack, 1, "/title-b")
            val itemA1 = ItemKey(editionA.id, "/a1")
            val itemA2 = ItemKey(editionA.id, "/a2")
            val itemB1 = ItemKey(editionB.id, "/b1")
            val idBound = SecondaryContentIdentity(1L, 1L, "/title-a", 10L, "/a1")
            val idUnboundA1 = SecondaryContentIdentity(1L, 1L, "/title-a", 11L, "/a2")
            val idUnboundA2 = SecondaryContentIdentity(1L, 1L, "/title-a", 12L, "/missing")
            val idUnboundB1 = SecondaryContentIdentity(2L, 1L, "/title-b", 20L, "/b1")
            val identities = listOf(idBound, idUnboundA1, idUnboundA2, idUnboundB1)

            val repo = mockk<SyncPersistence>()
            every { repo.scope } returns scope
            coEvery { repo.catalogContentTargets(1L, listOf(11L, 12L), any()) } returns mapOf(
                11L to CatalogContentTarget(editionA, itemA2, idUnboundA1),
            )
            coEvery { repo.catalogContentTargets(2L, listOf(20L), any()) } returns mapOf(
                20L to CatalogContentTarget(editionB, itemB1, idUnboundB1),
            )
            val bindings = mockk<LibrarySyncBindings>()
            coEvery { bindings.findAll(stack, scope, identities) } returns listOf(
                LibrarySyncBinding(editionA, itemA1),
                null,
                null,
                null,
            )

            val provider = LibrarySyncProvider("owner", bindings, mapOf(stack to repo)) { true }
            val resolved = provider.targets(stack, identities) { true }

            resolved shouldBe listOf(
                ContentSyncTarget(repo, editionA, itemA1),
                ContentSyncTarget(repo, editionA, itemA2, idUnboundA1),
                null,
                ContentSyncTarget(repo, editionB, itemB1, idUnboundB1),
            )
            coVerify(exactly = 1) { repo.catalogContentTargets(1L, listOf(11L, 12L), any()) }
            coVerify(exactly = 1) { repo.catalogContentTargets(2L, listOf(20L), any()) }
            coVerify(exactly = 0) { repo.catalogContentTarget(any(), any(), any()) }
        }
}
