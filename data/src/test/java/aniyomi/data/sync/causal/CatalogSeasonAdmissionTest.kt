package aniyomi.data.sync.causal

import aniyomi.domain.sync.causal.DeclareEdition
import aniyomi.domain.sync.causal.EditionKey
import aniyomi.domain.sync.causal.LocalIncorporationStatus
import aniyomi.domain.sync.causal.SecondaryContentIdentity
import aniyomi.domain.sync.causal.SetFavorite
import aniyomi.domain.sync.causal.SetSeasonParent
import aniyomi.domain.sync.causal.SimulatedReplica
import aniyomi.domain.sync.causal.Stack
import aniyomi.domain.sync.causal.SyncPersistence
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.shouldBe
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Test

class CatalogSeasonAdmissionTest {
    private suspend fun SyncPersistence.completeEmptyIncorporation() {
        val job = startLocalIncorporation(previewLocalIncorporation { true }) { true }
        job.status shouldBe LocalIncorporationStatus.COMPLETE
    }

    @Test
    fun `unmanaged catalog season child is eligible for admission while personal state stays blocked`() =
        runBlocking<Unit> {
            SyncSqliteFixture(Stack.ANIME).use { fixture ->
                val repository = fixture.repository()
                repository.completeEmptyIncorporation()
                val (rootId, _) = fixture.seed(url = "/root", itemUrl = "/root-ep")
                val (childId, _) = fixture.seed(url = "/season-x", itemUrl = "/x-ep")
                fixture.execute(
                    "UPDATE anime SET favorite=0, parent_id=$rootId, user_viewer=256, user_season_flags=92274688 " +
                        "WHERE id=$childId",
                )
                fixture.execute("UPDATE anime SET favorite=0 WHERE id=$rootId")

                val handler = requireNotNull(fixture.animeHandler)
                val admitted = handler.await {
                    catalogAdmissionRows(
                        repository.scope,
                        SecondaryContentIdentity(childId, 1L, "/season-x", -1L, null),
                    )
                }
                admitted.edition.key.url shouldBe "/season-x"

                // Real personal state (favorite=1) must still be rejected
                fixture.execute("UPDATE anime SET favorite=1 WHERE id=$childId")
                shouldThrow<IllegalArgumentException> {
                    handler.await {
                        catalogAdmissionRows(
                            repository.scope,
                            SecondaryContentIdentity(childId, 1L, "/season-x", -1L, null),
                        )
                    }
                }.message shouldBe "Title has personal state to review"
            }
        }

    @Test
    fun `peer with discovered catalog seasons binds remote favorite and SetSeasonParent without duplicating titles`() =
        runBlocking<Unit> {
            SyncSqliteFixture(Stack.ANIME).use { fixture ->
                val repository = fixture.repository()
                repository.completeEmptyIncorporation()
                val (rootId, _) = fixture.seed(url = "/root", itemUrl = "/root-ep")
                val (xId, _) = fixture.seed(url = "/season-x", itemUrl = "/x-ep")
                val (yId, _) = fixture.seed(url = "/season-y", itemUrl = "/y-ep")
                fixture.execute("UPDATE anime SET favorite=0, parent_id=$rootId WHERE id IN ($xId, $yId)")
                fixture.execute("UPDATE anime SET favorite=0 WHERE id=$rootId")

                val remote = SimulatedReplica(
                    repository.scope.collectionId,
                    Stack.ANIME,
                    repository.scope.dataEpoch,
                    "peer-p",
                )
                val edR = EditionKey(repository.scope.collectionId, Stack.ANIME, 1L, "/root")
                val edX = EditionKey(repository.scope.collectionId, Stack.ANIME, 1L, "/season-x")
                val edY = EditionKey(repository.scope.collectionId, Stack.ANIME, 1L, "/season-y")
                listOf(
                    remote.author(DeclareEdition(edR, "Root", "Source")),
                    remote.author(SetFavorite(edR.id, true)),
                    remote.author(DeclareEdition(edX, "Season X", "Source")),
                    remote.author(SetFavorite(edX.id, true)),
                    remote.author(DeclareEdition(edY, "Season Y", "Source")),
                    remote.author(SetFavorite(edY.id, true)),
                    remote.author(SetSeasonParent(edX.id, edY.id, "1")),
                ).forEach { repository.receive(it.bytes()) }

                // Existing local catalog rows trigger review-free catalog admission via bindCatalog (no duplicates)
                val mat = repository.materializeRemoteLibrary(32) { true }
                mat.requiresReview shouldBe true

                for ((localId, url) in listOf(rootId to "/root", xId to "/season-x", yId to "/season-y")) {
                    val preview = repository.previewCatalogAdmission(
                        SecondaryContentIdentity(localId, 1L, url, -1L, null),
                    ) { true }
                    repository.bindCatalog(preview) { true }
                }

                fixture.scalar("SELECT COUNT(*) FROM anime WHERE remote_url='/season-x'") shouldBe "1"
                fixture.scalar("SELECT favorite FROM anime WHERE id=$xId") shouldBe "1"
                fixture.scalar("SELECT parent_id FROM anime WHERE id=$xId") shouldBe yId.toString()
                fixture.scalar("SELECT remote_season_number FROM anime WHERE id=$xId") shouldBe "1.0"
            }
        }
}
