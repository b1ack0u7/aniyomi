package aniyomi.data.sync.causal

import aniyomi.domain.sync.causal.DeclareEdition
import aniyomi.domain.sync.causal.DeclareItem
import aniyomi.domain.sync.causal.EditionKey
import aniyomi.domain.sync.causal.ItemKey
import aniyomi.domain.sync.causal.Stack
import io.kotest.matchers.shouldBe
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource

class ReviewedProjectionPartialIndexMigrationTest {
    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `backfill only rewrites changed index metadata including transitions to and from null`(stack: Stack) =
        runBlocking<Unit> {
            SyncSqliteFixture(stack).use { fixture ->
                val repository = fixture.repository()
                val edition = EditionKey("collection", stack, 1, "/title")
                val item = ItemKey(edition.id, "/item")
                repository.author(DeclareEdition(edition, "Title", "Source"), operationId = "title")
                repository.author(DeclareItem(item, "Item"), operationId = "item")
                fixture.execute("CREATE TABLE index_updates (operation_id TEXT)")
                fixture.execute(
                    "CREATE TRIGGER count_index_updates AFTER UPDATE ON sync_review_projection_event " +
                        "BEGIN INSERT INTO index_updates VALUES (new.operation_id); END",
                )
                repository.prepareReviewedBackupProjection(128) {} shouldBe true
                fixture.scalar("SELECT count(*) FROM index_updates") shouldBe "0"
                fixture.execute("UPDATE sync_review_projection_event SET item_id='stale' WHERE operation_id='title'")
                fixture.execute(
                    "UPDATE sync_review_projection_event SET item_id=NULL, event_status='pending' WHERE operation_id='item'",
                )
                fixture.execute("DELETE FROM index_updates")
                fixture.execute("DELETE FROM sync_review_projection_migration")
                repository.prepareReviewedBackupProjection(128) {} shouldBe true
                fixture.scalar("SELECT count(*) FROM index_updates") shouldBe "2"
                fixture.scalar("SELECT item_id FROM sync_review_projection_event WHERE operation_id='title'") shouldBe
                    null
                fixture.scalar("SELECT item_id FROM sync_review_projection_event WHERE operation_id='item'") shouldBe
                    item.id
                fixture.scalar(
                    "SELECT event_status FROM sync_review_projection_event WHERE operation_id='item'",
                ) shouldBe
                    "applied"
            }
        }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `sparse projection indexes support events and indexed identity lookups`(stack: Stack) =
        runBlocking<Unit> {
            SyncSqliteFixture(stack).use { fixture ->
                val repository = fixture.repository()
                val edition = EditionKey("collection", stack, 1, "/title")
                repository.author(DeclareEdition(edition, "Title", "Source"))
                repository.author(DeclareItem(ItemKey(edition.id, "/item"), "Item"))
                val before = repository.outbox()
                val events = fixture.rows(
                    "SELECT operation_id, original_hash, hex(projection_bytes), status FROM sync_event ORDER BY rowid",
                    4,
                )
                val columns = mapOf(
                    "item" to "item_id",
                    "related" to "related_edition_id",
                    "import" to "import_source_id",
                    "activity" to "activity_id",
                )
                for ((suffix, column) in columns) {
                    val name = "sync_review_projection_$suffix"
                    val sql = requireNotNull(fixture.scalar("SELECT sql FROM sqlite_master WHERE name='$name'"))
                    sql.contains("WHERE $column IS NOT NULL") shouldBe true
                    val expectedRows = if (suffix == "item") "1" else "0"
                    fixture.scalar(
                        "SELECT count(*) FROM sync_review_projection_event INDEXED BY $name " +
                            "WHERE $column IS NOT NULL",
                    ) shouldBe expectedRows
                    val query = "SELECT operation_id FROM sync_review_projection_event INDEXED BY $name " +
                        "WHERE scope_rowid=(SELECT id FROM sync_scope_key " +
                        "WHERE collection_id='collection' AND data_epoch='epoch') AND $column='missing'"
                    fixture.rows(query, 1) shouldBe emptyList()
                }
                fixture.rows(
                    "SELECT operation_id, original_hash, hex(projection_bytes), status FROM sync_event ORDER BY rowid",
                    4,
                ) shouldBe events
                repository.outbox() shouldBe before
                fixture.scalar("PRAGMA integrity_check") shouldBe "ok"
                fixture.scalar("PRAGMA foreign_key_check") shouldBe null
            }
        }
}
