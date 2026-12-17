package aniyomi.data.sync.causal

import aniyomi.domain.sync.causal.AliasEdition
import aniyomi.domain.sync.causal.AliasItem
import aniyomi.domain.sync.causal.ClearHistory
import aniyomi.domain.sync.causal.CreateCategory
import aniyomi.domain.sync.causal.DeclareEdition
import aniyomi.domain.sync.causal.DeclareItem
import aniyomi.domain.sync.causal.EditionKey
import aniyomi.domain.sync.causal.HistoryScope
import aniyomi.domain.sync.causal.ItemKey
import aniyomi.domain.sync.causal.PersistencePoint
import aniyomi.domain.sync.causal.SetMembership
import aniyomi.domain.sync.causal.SetMemberships
import aniyomi.domain.sync.causal.Stack
import aniyomi.domain.sync.causal.StoredOperation
import aniyomi.domain.sync.causal.SyncDeliveryCut
import aniyomi.domain.sync.causal.SyncDeliveryPersistence
import aniyomi.domain.sync.causal.SyncPublicationProgress
import aniyomi.domain.sync.causal.SyncPublicationTitleProgress
import aniyomi.domain.sync.causal.SyncScope
import io.kotest.matchers.shouldBe
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource

class SyncProgressSummaryTest {
    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `rolled back nested title summary cannot be reused after different writes reuse its revision`(stack: Stack) =
        runBlocking<Unit> {
            SyncSqliteFixture(stack).use { fixture ->
                val repository = fixture.repository()
                repository.activateDelivery(emptyCut()) { true }
                val first = EditionKey(SCOPE.collectionId, stack, 1, "/first")
                val rolledBack = EditionKey(SCOPE.collectionId, stack, 1, "/rolled-back")
                repository.author(DeclareEdition(first, "First", "Source"))
                repository.indexTitles()
                repository.publicationTitleProgress { true } shouldBe SyncPublicationTitleProgress(1, 0)
                var discardedRevision = ""
                suspend fun provisionalSummary() {
                    repository.author(DeclareEdition(rolledBack, "Rolled back", "Source"))
                    repository.indexTitles()
                    discardedRevision = when (stack) {
                        Stack.MANGA -> requireNotNull(fixture.mangaHandler).await {
                            syncIncorporationQueries.invalidationRevision(SCOPE.collectionId, SCOPE.dataEpoch)
                                .executeAsOne().sync_revision.toString()
                        }
                        Stack.ANIME -> requireNotNull(fixture.animeHandler).await {
                            syncIncorporationQueries.invalidationRevision(SCOPE.collectionId, SCOPE.dataEpoch)
                                .executeAsOne().sync_revision.toString()
                        }
                    }
                    repository.publicationTitleProgress { true } shouldBe SyncPublicationTitleProgress(2, 0)
                    error("Abort outer transaction")
                }
                runCatching {
                    when (stack) {
                        Stack.MANGA -> requireNotNull(fixture.mangaHandler).await(inTransaction = true) {
                            provisionalSummary()
                        }
                        Stack.ANIME -> requireNotNull(fixture.animeHandler).await(inTransaction = true) {
                            provisionalSummary()
                        }
                    }
                }.isFailure shouldBe true
                repository.author(DeclareItem(ItemKey(first.id, "/different-child"), "Different child"))
                repository.indexTitles()
                fixture.scalar("SELECT revision FROM sync_incorporation_revision") shouldBe discardedRevision
                repository.publicationTitleProgress { true } shouldBe SyncPublicationTitleProgress(1, 0)
                fixture.scalar("PRAGMA integrity_check") shouldBe "ok"
            }
        }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `titles wait for their last child confirmation and roll back with receipts`(stack: Stack) = runBlocking<Unit> {
        SyncSqliteFixture(stack).use { fixture ->
            var failAck = false
            val repository = fixture.repository {
                if (failAck && it == PersistencePoint.ACK) error("Interrupted receipt")
            }
            repository.publicationTitleProgress { true } shouldBe null
            repository.activateDelivery(emptyCut()) { true }
            val first = EditionKey(SCOPE.collectionId, stack, 1, "/first")
            val second = EditionKey(SCOPE.collectionId, stack, 1, "/second")
            val firstOperations = listOf(repository.author(DeclareEdition(first, "First", "Source"))) +
                (1..20).map { repository.author(DeclareItem(ItemKey(first.id, "/child-$it"), "Child")) }
            val secondOperations = listOf(
                repository.author(DeclareEdition(second, "Second", "Source")),
                repository.author(DeclareItem(ItemKey(second.id, "/only-child"), "Child")),
            )
            repository.publicationTitleProgress { true } shouldBe null
            repository.indexTitles()
            repository.publicationTitleProgress { true } shouldBe SyncPublicationTitleProgress(2, 0)
            repository.confirm(firstOperations.dropLast(1))
            repository.publicationTitleProgress { true } shouldBe SyncPublicationTitleProgress(2, 0)
            failAck = true
            runCatching { repository.confirm(listOf(firstOperations.last())) }.isFailure shouldBe true
            repository.publicationTitleProgress { true } shouldBe SyncPublicationTitleProgress(2, 0)
            failAck = false
            repository.confirm(listOf(firstOperations.last()))
            repository.publicationTitleProgress { true } shouldBe SyncPublicationTitleProgress(2, 1)
            repository.confirm(listOf(firstOperations.last()))
            repository.publicationTitleProgress { true } shouldBe SyncPublicationTitleProgress(2, 1)
            repository.confirm(secondOperations.take(1))
            repository.publicationTitleProgress { true } shouldBe SyncPublicationTitleProgress(2, 1)
            repository.confirm(secondOperations.drop(1))
            repository.publicationTitleProgress { true } shouldBe SyncPublicationTitleProgress(2, 2)
            runCatching { repository.publicationTitleProgress { false } }.isFailure shouldBe true
            fixture.scalar("PRAGMA integrity_check") shouldBe "ok"
            fixture.scalar("PRAGMA foreign_key_check") shouldBe null
        }
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `memberships and aliases postpone their titles without counting categories as titles`(stack: Stack) =
        runBlocking<Unit> {
            SyncSqliteFixture(stack).use { fixture ->
                val repository = fixture.repository()
                repository.activateDelivery(emptyCut()) { true }
                val first = EditionKey(SCOPE.collectionId, stack, 1, "/first")
                val second = EditionKey(SCOPE.collectionId, stack, 1, "/second")
                val firstItem = ItemKey(first.id, "/item")
                val renamedItem = ItemKey(first.id, "/renamed-item")
                val secondItem = ItemKey(second.id, "/item")
                val initial = listOf(
                    repository.author(DeclareEdition(first, "First", "Source")),
                    repository.author(DeclareItem(firstItem, "First child")),
                    repository.author(DeclareItem(renamedItem, "Renamed child")),
                    repository.author(DeclareEdition(second, "Second", "Source")),
                    repository.author(DeclareItem(secondItem, "Second child")),
                    repository.author(CreateCategory("category", "Category")),
                )
                repository.indexTitles()
                repository.confirm(initial)
                repository.publicationTitleProgress { true } shouldBe SyncPublicationTitleProgress(2, 2)
                val member = repository.author(SetMembership(first.id, "category", true))
                repository.publicationTitleProgress { true } shouldBe SyncPublicationTitleProgress(2, 1)
                repository.confirm(listOf(member))
                val memberships = repository.author(SetMemberships(second.id, emptySet()))
                repository.publicationTitleProgress { true } shouldBe SyncPublicationTitleProgress(2, 1)
                repository.confirm(listOf(memberships))
                val editionAlias = repository.author(AliasEdition(first, second, "verified-title-alias"))
                repository.publicationTitleProgress { true } shouldBe SyncPublicationTitleProgress(2, 0)
                repository.confirm(listOf(editionAlias))
                repository.publicationTitleProgress { true } shouldBe SyncPublicationTitleProgress(2, 2)
                val itemAlias = repository.author(AliasItem(firstItem, renamedItem, "verified-item-alias"))
                repository.publicationTitleProgress { true } shouldBe SyncPublicationTitleProgress(2, 1)
                repository.confirm(listOf(itemAlias))
                repository.publicationTitleProgress { true } shouldBe SyncPublicationTitleProgress(2, 2)
                fixture.scalar("PRAGMA integrity_check") shouldBe "ok"
                fixture.scalar("PRAGMA foreign_key_check") shouldBe null
            }
        }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `a held history operation stays outside the confirmed title prefix`(stack: Stack) = runBlocking<Unit> {
        ControlledPrivacyAuthority().use { authority ->
            SyncSqliteFixture(stack).use { fixture ->
                val repository = fixture.controlledRepository(
                    authority,
                    device = SCOPE.deviceId,
                ) as SyncDeliveryPersistence
                repository.activateDelivery(emptyCut()) { true }
                val keys = fixture.prepare(repository)
                repository.indexTitles()
                repository.confirm(repository.outbox())
                repository.publicationTitleProgress { true } shouldBe SyncPublicationTitleProgress(1, 1)
                repository.author(keys.activity("private-history"), operationId = "held-history")
                val barrier = repository.author(ClearHistory(HistoryScope()), operationId = "global-clear")
                repository.privacyHeld().single().operationId shouldBe "held-history"
                repository.confirm(listOf(barrier))
                repository.publicationProgress { true } shouldBe SyncPublicationProgress(0, 3)
                repository.publicationTitleProgress { true } shouldBe SyncPublicationTitleProgress(1, 0)
                fixture.scalar("SELECT COUNT(*) FROM sync_outbox WHERE suppressed = 1") shouldBe "1"
                fixture.scalar("PRAGMA integrity_check") shouldBe "ok"
                fixture.scalar("PRAGMA foreign_key_check") shouldBe null
            }
        }
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `title progress excludes other writers and waits for a global history clear`(stack: Stack) = runBlocking<Unit> {
        SyncSqliteFixture(stack).use { fixture ->
            val repository = fixture.repository()
            repository.activateDelivery(emptyCut()) { true }
            val first = repository.author(DeclareEdition(EditionKey(SCOPE.collectionId, stack, 1, "/mine"), "Mine", ""))
            val other = fixture.repository(SCOPE.copy(deviceId = "other-writer"))
            other.activateDelivery(emptyCut()) { true }
            other.author(DeclareEdition(EditionKey(SCOPE.collectionId, stack, 1, "/foreign"), "Foreign", ""))
            repository.indexTitles()
            repository.confirm(listOf(first))
            repository.publicationTitleProgress { true } shouldBe SyncPublicationTitleProgress(1, 1)
            other.publicationTitleProgress { true } shouldBe SyncPublicationTitleProgress(1, 0)
            val clear = repository.author(ClearHistory(HistoryScope()))
            repository.publicationTitleProgress { true } shouldBe SyncPublicationTitleProgress(1, 0)
            repository.confirm(listOf(clear))
            repository.publicationTitleProgress { true } shouldBe SyncPublicationTitleProgress(1, 1)
        }
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `publication totals only include durable receipts of the selected writer`(stack: Stack) = runBlocking<Unit> {
        SyncSqliteFixture(stack).use { fixture ->
            var failAck = false
            val repository = fixture.repository {
                if (failAck &&
                    it == PersistencePoint.ACK
                ) {
                    error("Interrupted receipt")
                }
            }
            repository.publicationProgress { true } shouldBe null
            repository.activateDelivery(emptyCut()) { true }
            val key = EditionKey(SCOPE.collectionId, stack, 1, "/progress")
            val declaration = repository.author(DeclareEdition(key, "Title", "Source"))
            repository.publicationProgress { true } shouldBe SyncPublicationProgress(1, 0)
            failAck = true
            runCatching { repository.confirmPublications(listOf(declaration to byteArrayOf(1))) { true } }
                .isFailure shouldBe true
            repository.publicationProgress { true } shouldBe SyncPublicationProgress(1, 0)
            failAck = false
            repository.confirmPublications(listOf(declaration to byteArrayOf(1))) { true }
            repository.publicationProgress { true } shouldBe SyncPublicationProgress(0, 1)
            repository.confirmPublications(listOf(declaration to byteArrayOf(1))) { true }
            repository.publicationProgress { true } shouldBe SyncPublicationProgress(0, 1)
            fixture.repository(scope = SCOPE.copy(deviceId = "other-writer"))
                .publicationProgress { true } shouldBe null
            runCatching { repository.publicationProgress { false } }.isFailure shouldBe true
        }
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `local summary matches incorporation predicate and excludes browse stubs and local source`(stack: Stack) =
        runBlocking<Unit> {
            SyncSqliteFixture(stack).use { fixture ->
                val (favoriteTitle) = fixture.seed(url = "/favorite", itemUrl = "/fav-item")
                val (_, readItem) = fixture.seed(url = "/non-favorite-read", itemUrl = "/read-item")
                fixture.seed(url = "/browse-stub", itemUrl = "/stub-item")
                val (localTitle) = fixture.seed(url = "/local-zero", itemUrl = "/local-item", source = 0)
                fixture.execute(
                    "UPDATE ${fixture.titleTable} SET favorite = 1 WHERE id IN ($favoriteTitle, $localTitle)",
                )
                fixture.execute("UPDATE ${fixture.itemTable} SET ${fixture.completionColumn} = 1 WHERE id = $readItem")
                fixture.seedCategory(1, "User category")
                val counts = if (stack == Stack.MANGA) {
                    requireNotNull(fixture.mangaHandler).await {
                        syncProgressQueries.localSummary { titles, favorites, items, categories ->
                            listOf(titles, favorites, items, categories)
                        }.executeAsOne()
                    }
                } else {
                    requireNotNull(fixture.animeHandler).await {
                        syncProgressQueries.localSummary { titles, favorites, items, categories ->
                            listOf(titles, favorites, items, categories)
                        }.executeAsOne()
                    }
                }
                counts shouldBe listOf(2L, 1L, 2L, 1L)
            }
        }

    private fun SyncSqliteFixture.repository(
        scope: SyncScope = SCOPE,
        failpoint: (PersistencePoint) -> Unit = {},
    ): SyncDeliveryPersistence = if (stack == Stack.MANGA) {
        MangaSyncRepository(requireNotNull(mangaHandler), scope, failpoint, controlAccountId = "account")
    } else {
        AnimeSyncRepository(requireNotNull(animeHandler), scope, failpoint, controlAccountId = "account")
    }

    private fun emptyCut() = SyncDeliveryCut("snapshot", "a".repeat(64), 0, 0, emptyList(), emptyList(), emptyList())

    private suspend fun SyncDeliveryPersistence.indexTitles() {
        while (!prepareReviewedBackupProjection(128) {}) Unit
    }

    private suspend fun SyncDeliveryPersistence.confirm(operations: List<StoredOperation>) =
        confirmPublications(operations.map { it to byteArrayOf(1) }) { true }

    private companion object {
        val SCOPE = SyncScope("collection", "epoch", "writer")
    }
}
