package aniyomi.data.sync.causal

import aniyomi.domain.sync.causal.DeclareEdition
import aniyomi.domain.sync.causal.EditionKey
import aniyomi.domain.sync.causal.SecondaryContentIdentity
import aniyomi.domain.sync.causal.Stack
import io.kotest.matchers.shouldBe
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows

class AnimeSeasonOrganizationWriterTest {
    @Test
    fun `local relationship and order are atomic and preserve presentation and personal state`() = runBlocking<Unit> {
        SyncSqliteFixture(Stack.ANIME).use { f ->
            val parent = f.title("/parent")
            val first = f.title("/first")
            val second = f.title("/second")
            f.execute("UPDATE anime SET user_season_flags=123, favorite=1")
            val writer = AnimeSeasonOrganizationWriter(requireNotNull(f.animeHandler))
            writer.write(
                listOf(
                    AnimeSeasonOrganizationWriter.Relation(first, parent, "2.50"),
                    AnimeSeasonOrganizationWriter.Relation(second, parent, "3"),
                ),
                parent,
                listOf(second, first),
                listOf(first, second).observed(),
            ) { true }
            f.scalar("SELECT parent_id FROM anime WHERE id=${first.editionId}") shouldBe parent.editionId.toString()
            f.scalar("SELECT remote_season_number FROM anime WHERE id=${first.editionId}") shouldBe "2.5"
            f.scalar("SELECT remote_season_source_order FROM anime WHERE id=${first.editionId}") shouldBe "1"
            f.scalar("SELECT SUM(user_season_flags) FROM anime") shouldBe "369"
            f.scalar("SELECT SUM(favorite) FROM anime") shouldBe "3"
            f.scalar("SELECT COUNT(*) FROM episode") shouldBe "3"
            f.assertNoSyncMetadata()
        }
    }

    @Test
    fun `local cycle stale identity and enrolled row cannot escape through fallback`() = runBlocking<Unit> {
        SyncSqliteFixture(Stack.ANIME).use { f ->
            val parent = f.title("/parent")
            val child = f.title("/child")
            val writer = AnimeSeasonOrganizationWriter(requireNotNull(f.animeHandler))
            f.execute("UPDATE anime SET parent_id=${child.editionId} WHERE id=${parent.editionId}")
            assertThrows<IllegalArgumentException> {
                writer.write(
                    listOf(AnimeSeasonOrganizationWriter.Relation(child, parent, "1")),
                    parent,
                    emptyList(),
                    listOf(child).observed(),
                ) { true }
            }
            assertThrows<IllegalArgumentException> {
                writer.write(
                    listOf(AnimeSeasonOrganizationWriter.Relation(child.copy(url = "/stale"), null, "1")),
                    parent,
                    emptyList(),
                    listOf(child).observed(),
                ) { true }
            }
            val repo = f.repository()
            val key = EditionKey("collection", Stack.ANIME, 1, "/child")
            repo.author(DeclareEdition(key, "Child", "Source"))
            repo.bindEdition(key, child.editionId)
            assertThrows<IllegalArgumentException> {
                writer.write(
                    listOf(AnimeSeasonOrganizationWriter.Relation(child, null, "1")),
                    parent,
                    emptyList(),
                    listOf(child).observed(),
                ) { true }
            }
            f.scalar("SELECT parent_id FROM anime WHERE id=${child.editionId}") shouldBe null
        }
    }

    @Test
    fun `invalid number and a late failure roll back all relationship writes`() = runBlocking<Unit> {
        SyncSqliteFixture(Stack.ANIME).use { f ->
            val parent = f.title("/parent")
            val first = f.title("/first")
            val second = f.title("/second")
            val writer = AnimeSeasonOrganizationWriter(requireNotNull(f.animeHandler))
            assertThrows<IllegalArgumentException> {
                writer.write(
                    listOf(AnimeSeasonOrganizationWriter.Relation(first, parent, "Special A")),
                    parent,
                    emptyList(),
                    listOf(first).observed(),
                ) { true }
            }
            f.execute(
                "CREATE TRIGGER season_abort BEFORE UPDATE OF parent_id ON anime " +
                    "WHEN NEW.id=${second.editionId} BEGIN SELECT RAISE(ABORT, 'second season'); END",
            )
            assertThrows<Exception> {
                writer.write(
                    listOf(first, second).map { AnimeSeasonOrganizationWriter.Relation(it, parent, "1") },
                    parent,
                    listOf(first, second),
                    listOf(first, second).observed(),
                ) { true }
            }
            f.scalar("SELECT COUNT(*) FROM anime WHERE parent_id IS NOT NULL") shouldBe "0"
            f.assertNoSyncMetadata()
        }
    }

    @Test
    fun `presentation updates only the chosen mask and aborts on expired origin`() = runBlocking<Unit> {
        SyncSqliteFixture(Stack.ANIME).use { f ->
            val identity = f.title("/title")
            val writer = AnimeSeasonOrganizationWriter(requireNotNull(f.animeHandler))
            f.execute("UPDATE anime SET user_season_flags=240")
            writer.presentation(identity, 3, 15) { true }
            f.scalar("SELECT user_season_flags FROM anime") shouldBe "243"
            assertThrows<IllegalStateException> { writer.presentation(identity, 0, 255) { false } }
            f.scalar("SELECT user_season_flags FROM anime") shouldBe "243"
            f.assertNoSyncMetadata()
        }
    }

    @Test
    fun `catalogue change is preserved and final invalidation rolls back`() = runBlocking<Unit> {
        SyncSqliteFixture(Stack.ANIME).use { f ->
            val parent = f.title("/parent")
            val child = f.title("/child")
            val writer = AnimeSeasonOrganizationWriter(requireNotNull(f.animeHandler))
            f.execute("UPDATE anime SET remote_season_number=9 WHERE id=${child.editionId}")
            assertThrows<IllegalArgumentException> {
                writer.write(
                    listOf(AnimeSeasonOrganizationWriter.Relation(child, parent, "1")),
                    parent,
                    emptyList(),
                    listOf(child).observed(),
                ) { true }
            }
            f.scalar("SELECT remote_season_number FROM anime WHERE id=${child.editionId}") shouldBe "9.0"
            f.execute("UPDATE anime SET remote_season_number=-1 WHERE id=${child.editionId}")
            var checks = 0
            assertThrows<IllegalStateException> {
                writer.write(
                    listOf(AnimeSeasonOrganizationWriter.Relation(child, parent, "1")),
                    parent,
                    emptyList(),
                    listOf(child).observed(),
                ) { ++checks < 3 }
            }
            f.scalar("SELECT parent_id FROM anime WHERE id=${child.editionId}") shouldBe null
            f.scalar("SELECT remote_season_number FROM anime WHERE id=${child.editionId}") shouldBe "-1.0"
            f.assertNoSyncMetadata()
        }
    }

    private fun List<SecondaryContentIdentity>.observed() = map {
        AnimeSeasonOrganizationWriter.Observation(it, null, -1.0, 0)
    }

    private suspend fun SyncSqliteFixture.title(url: String): SecondaryContentIdentity {
        val (id, _) = seed(url, "$url/item")
        return SecondaryContentIdentity(id, 1, url)
    }

    private suspend fun SyncSqliteFixture.assertNoSyncMetadata() {
        listOf("sync_scope", "sync_event", "sync_outbox", "sync_binding", "sync_season_projection").forEach {
            scalar("SELECT COUNT(*) FROM $it") shouldBe "0"
        }
    }
}
