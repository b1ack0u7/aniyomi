package aniyomi.data.sync.causal

import aniyomi.domain.sync.causal.DeclareEdition
import aniyomi.domain.sync.causal.DeclareItem
import aniyomi.domain.sync.causal.EditionKey
import aniyomi.domain.sync.causal.LocalIncorporationStatus
import aniyomi.domain.sync.causal.PersistencePoint
import aniyomi.domain.sync.causal.SecondaryContentIdentity
import aniyomi.domain.sync.causal.SetBookmark
import aniyomi.domain.sync.causal.SetFavorite
import aniyomi.domain.sync.causal.SimulatedReplica
import aniyomi.domain.sync.causal.Stack
import aniyomi.domain.sync.causal.SyncPersistence
import aniyomi.domain.sync.causal.SyncScope
import io.kotest.matchers.shouldBe
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource

class CatalogAdmissionTest {
    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `pristine content requires initial review and declares the exact source without importing defaults`(
        stack: Stack,
    ) = runBlocking<Unit> {
        SyncSqliteFixture(stack).use { fixture ->
            val repository = fixture.repository()
            val (title, item) = fixture.seed(url = "/same", itemUrl = "/child")
            val (other) = fixture.seed(url = "/same", itemUrl = "/child", source = 2L)
            val identity = SecondaryContentIdentity(title, 1L, "/same", item, "/child")
            runCatching { repository.previewCatalogAdmission(identity) { true } }.isFailure shouldBe true
            repository.approveEmptyLibrary()
            runCatching {
                repository.previewCatalogAdmission(identity.copy(sourceId = 2L)) { true }
            }.isFailure shouldBe true
            val preview = repository.previewCatalogAdmission(identity) { true }
            repository.outbox() shouldBe emptyList()
            repository.bindCatalog(preview) { true }
            val payloads = repository.outbox().map { it.operation.payload }
            val edition = payloads.first() as DeclareEdition
            val declared = payloads.last() as DeclareItem
            payloads.size shouldBe 2
            edition.key.sourceId shouldBe 1L
            edition.key.url shouldBe "/same"
            declared.key.editionId shouldBe edition.key.id
            fixture.scalar(
                "SELECT COUNT(*) FROM sync_binding WHERE entity_kind='edition' AND local_id=$other",
            ) shouldBe "0"
            fixture.scalar("SELECT favorite FROM ${fixture.titleTable} WHERE id=$title") shouldBe "0"
            repository.author(SetBookmark(edition.key.id, declared.key.id, true))
            fixture.scalar("SELECT user_bookmark FROM ${fixture.itemTable} WHERE id=$item") shouldBe "1"
        }
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `stale local intent and a failed second declaration cannot partially bind`(stack: Stack) = runBlocking<Unit> {
        SyncSqliteFixture(stack).use { fixture ->
            var writes = 0
            val repository = fixture.repository { point ->
                if (point == PersistencePoint.OUTBOX && ++writes == 2) error("stop before completing the catalog")
            }
            repository.approveEmptyLibrary()
            val (title, item) = fixture.seed()
            val identity = SecondaryContentIdentity(title, 1L, "/title", item, "/item")
            val original = repository.previewCatalogAdmission(identity) { true }
            fixture.execute("UPDATE ${fixture.titleTable} SET favorite=1 WHERE id=$title")
            runCatching { repository.bindCatalog(original) { true } }.isFailure shouldBe true
            fixture.scalar("SELECT favorite FROM ${fixture.titleTable} WHERE id=$title") shouldBe "1"
            fixture.execute("UPDATE ${fixture.titleTable} SET favorite=0 WHERE id=$title")
            val retry = repository.previewCatalogAdmission(identity) { true }
            runCatching { repository.bindCatalog(retry) { true } }.isFailure shouldBe true
            writes shouldBe 2
            repository.outbox() shouldBe emptyList()
            fixture.scalar("SELECT COUNT(*) FROM sync_binding") shouldBe "0"
            fixture.scalar("SELECT COUNT(*) FROM sync_event") shouldBe "0"
            val normal = fixture.repository()
            normal.bindCatalog(normal.previewCatalogAdmission(identity) { true }) { true }
            normal.outbox().size shouldBe 2
        }
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `a pristine child can link to its existing favorite parent`(stack: Stack) = runBlocking<Unit> {
        SyncSqliteFixture(stack).use { fixture ->
            val repository = fixture.repository()
            repository.approveEmptyLibrary()
            val (title, item) = fixture.seed()
            val edition = SecondaryContentIdentity(title, 1L, "/title")
            repository.bindCatalog(repository.previewCatalogAdmission(edition) { true }) { true }
            val declaration = repository.outbox().single().operation.payload as DeclareEdition
            repository.author(SetFavorite(declaration.key.id, true))
            val child = edition.copy(itemId = item, itemUrl = "/item")
            repository.bindCatalog(repository.previewCatalogAdmission(child) { true }) { true }
            repository.outbox().map { it.operation.payload::class } shouldBe
                listOf(DeclareEdition::class, SetFavorite::class, DeclareItem::class)
            fixture.scalar("SELECT favorite FROM ${fixture.titleTable} WHERE id=$title") shouldBe "1"
        }
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `preview reports knownInCloud false for new title and true for edition already in cloud`(
        stack: Stack,
    ) = runBlocking<Unit> {
        SyncSqliteFixture(stack).use { fixture ->
            val repository = fixture.repository()
            repository.approveEmptyLibrary()
            val (newTitle, _) = fixture.seed(url = "/brand-new", itemUrl = "/new-item")
            val (cloudTitle, _) = fixture.seed(url = "/in-cloud", itemUrl = "/cloud-item")

            val newPreview = repository.previewCatalogAdmission(
                SecondaryContentIdentity(newTitle, 1L, "/brand-new"),
            ) { true }
            newPreview.knownInCloud shouldBe false

            val remote = SimulatedReplica(SCOPE.collectionId, stack, SCOPE.dataEpoch, "peer")
            val cloudEdition = EditionKey(SCOPE.collectionId, stack, 1L, "/in-cloud")
            repository.receive(remote.author(DeclareEdition(cloudEdition, "Cloud Title", "Source")).bytes())

            val cloudPreview = repository.previewCatalogAdmission(
                SecondaryContentIdentity(cloudTitle, 1L, "/in-cloud"),
            ) { true }
            cloudPreview.knownInCloud shouldBe true
        }
    }

    private fun SyncSqliteFixture.repository(failpoint: (PersistencePoint) -> Unit = {}): SyncPersistence =
        when (stack) {
            Stack.MANGA -> MangaSyncRepository(requireNotNull(mangaHandler), SCOPE, failpoint)
            Stack.ANIME -> AnimeSyncRepository(requireNotNull(animeHandler), SCOPE, failpoint)
        }

    private suspend fun SyncPersistence.approveEmptyLibrary() {
        val job = startLocalIncorporation(previewLocalIncorporation { true }) { true }
        job.status shouldBe LocalIncorporationStatus.COMPLETE
    }

    private companion object {
        val SCOPE = SyncScope("collection", "epoch", "writer")
    }
}
