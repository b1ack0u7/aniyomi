package aniyomi.data.sync.causal

import aniyomi.domain.sync.causal.CreateCategory
import aniyomi.domain.sync.causal.DeclareEdition
import aniyomi.domain.sync.causal.EditionKey
import aniyomi.domain.sync.causal.SetMemberships
import aniyomi.domain.sync.causal.Stack
import app.cash.sqldelight.db.QueryResult
import io.kotest.matchers.shouldBe
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import tachiyomi.data.Database
import tachiyomi.data.migration.LibrarySchemaMigrationTest.Fixture
import tachiyomi.data.migration.MangaLibraryMigration
import tachiyomi.mi.data.AnimeDatabase
import java.nio.file.Files
import java.util.UUID

class SyncSchemaMigrationTest {
    @ParameterizedTest
    @ValueSource(strings = ["manga", "anime"])
    fun `legacy organization materializes through production handlers after file migration and reopen`(stack: String) =
        runBlocking<Unit> {
            val directory = Files.createTempDirectory("sync-organization-migrated")
            try {
                Fixture(stack).use { legacy ->
                    legacy.title(10, favorite = true, url = "/legacy-title")
                    legacy.item(20, 10, read = true, bookmark = true, progress = 31)
                    legacy.history(30, 20, 123456, 78)
                    legacy.seed(
                        "categories",
                        mapOf("_id" to 4, "name" to "Local", "sort" to 0, "flags" to 77, "hidden" to 1),
                    )
                    legacy.seed(
                        legacy.oldMembership,
                        mapOf("_id" to 4, legacy.titleForeignKey to 10, "category_id" to 4),
                    )
                    legacy.migrate()
                    val escaped = directory.resolve("$stack.db").toString().replace("'", "''")
                    legacy.execute("VACUUM INTO '$escaped'")
                }
                val kind = Stack.valueOf(stack.uppercase())
                val original = SyncSqliteFixture(kind, directory, create = false)
                val repo = original.repository()
                val key = EditionKey("collection", kind, 3, "/legacy-title")
                repo.bindEdition(key, 10)
                repo.author(DeclareEdition(key, "Legacy", "Source"))
                val category = UUID.randomUUID().toString()
                repo.bindCategory(category, 4)
                val create = repo.author(CreateCategory(category, "Shared name"))
                repo.author(SetMemberships(key.id, emptySet()), setOf(create.operation.operationId))
                original.scalar("SELECT name || ':' || flags || ':' || hidden FROM category WHERE id = 4") shouldBe
                    "Shared name:77:1"
                original.scalar("SELECT count(*) FROM ${original.membershipTable}") shouldBe "0"
                original.scalar(
                    "SELECT ${original.progressColumn} FROM ${original.itemTable} WHERE id = 20",
                ) shouldBe "31"
                original.scalar("SELECT count(*) FROM ${original.historyTable}") shouldBe "1"
                val expected = repo.state()
                val outgoing = repo.outbox()
                original.closeConnection()
                SyncSqliteFixture(kind, directory, create = false).use { reopened ->
                    reopened.repository().state() shouldBe expected
                    reopened.repository().outbox() shouldBe outgoing
                    reopened.repository().categoryBindings()[category] shouldBe 4L
                    reopened.scalar("SELECT categories FROM ${reopened.libraryView} WHERE id = 10") shouldBe "0"
                    reopened.scalar("PRAGMA integrity_check") shouldBe "ok"
                    reopened.scalar("PRAGMA foreign_key_check") shouldBe null
                }
            } finally {
                directory.toFile().deleteRecursively()
            }
        }

    @ParameterizedTest
    @ValueSource(strings = ["manga", "anime"])
    fun `generated migration preserves legacy titles progress history and presentation`(stack: String) {
        Fixture(stack).use { f ->
            f.title(10, favorite = true, url = "/legacy-title", version = 7)
            f.item(20, 10, read = true, bookmark = true, progress = 31)
            f.history(30, 20, 123456, 78)
            f.seed("categories", mapOf("_id" to 4, "name" to "Hidden local", "sort" to 0, "flags" to 77, "hidden" to 1))
            f.seed(f.oldMembership, mapOf("_id" to 4, f.titleForeignKey to 10, "category_id" to 4))
            f.migrate()
            f.scalar("SELECT remote_url FROM ${f.newTitle} WHERE id = 10") shouldBe "/legacy-title"
            f.scalar("SELECT favorite FROM ${f.newTitle} WHERE id = 10") shouldBe "1"
            f.scalar("SELECT ${if (f.anime) "user_seen" else "user_read"} FROM ${f.newItem} WHERE id = 20") shouldBe "1"
            f.scalar(
                "SELECT ${if (f.anime) "user_last_second_seen" else "user_last_page_read"} " +
                    "FROM ${f.newItem} WHERE id = 20",
            ) shouldBe
                "31"
            f.scalar("SELECT user_bookmark FROM ${f.newItem} WHERE id = 20") shouldBe "1"
            f.scalar("SELECT count(*) FROM ${f.newHistory}") shouldBe "1"
            f.scalar("SELECT name || ':' || flags || ':' || hidden FROM category WHERE id = 4") shouldBe
                "Hidden local:77:1"
            f.scalar("SELECT count(*) FROM sync_scope") shouldBe "0"
            f.scalar("SELECT count(*) FROM sync_event") shouldBe "0"
            f.scalar("SELECT count(*) FROM sync_outbox") shouldBe "0"
            f.scalar("SELECT count(*) FROM sync_checkpoint") shouldBe "0"
            f.scalar("SELECT count(*) FROM sync_binding") shouldBe "0"
            f.scalar("SELECT count(*) FROM sync_control") shouldBe "0"
            f.assertIntegrity()
        }
    }

    @ParameterizedTest
    @ValueSource(strings = ["manga", "anime"])
    fun `sync migrations create equivalent schema without changing existing data`(stack: String) {
        Fixture(stack).use { migrated ->
            migrated.title(1, favorite = true, url = "/preserved")
            migrated.item(1, 1, progress = 9)
            val previousVersion = if (migrated.anime) 138L else 36L
            migrated.execute("BEGIN")
            try {
                if (migrated.anime) {
                    AnimeDatabase.Schema.migrate(
                        migrated.driver,
                        migrated.oldVersion,
                        previousVersion,
                        MangaLibraryMigration.mergeMemos,
                    )
                } else {
                    Database.Schema.migrate(
                        migrated.driver,
                        migrated.oldVersion,
                        previousVersion,
                        MangaLibraryMigration.mergeMemos,
                    )
                }
                migrated.execute("COMMIT")
            } catch (error: Throwable) {
                migrated.execute("ROLLBACK")
                throw error
            }
            migrated.scalar("SELECT count(*) FROM sqlite_master WHERE type='table' AND name LIKE 'sync_%'") shouldBe "0"
            val before = migrated.scalar("SELECT remote_url || ':' || favorite FROM ${migrated.newTitle}")
            migrated.execute("BEGIN")
            try {
                if (migrated.anime) {
                    AnimeDatabase.Schema.migrate(migrated.driver, previousVersion, AnimeDatabase.Schema.version)
                } else {
                    Database.Schema.migrate(migrated.driver, previousVersion, Database.Schema.version)
                }
                migrated.execute("COMMIT")
            } catch (error: Throwable) {
                migrated.execute("ROLLBACK")
                throw error
            }
            migrated.scalar("SELECT remote_url || ':' || favorite FROM ${migrated.newTitle}") shouldBe before
            val names = migrated.driver.executeQuery(
                null,
                "SELECT name FROM sqlite_master WHERE type='table' AND name LIKE 'sync_%' ORDER BY name",
                { cursor ->
                    val result = mutableListOf<String>()
                    while (cursor.next().value) result += requireNotNull(cursor.getString(0))
                    QueryResult.Value(result)
                },
                0,
            ).value
            val expected = listOf(
                "sync_backup_import_job",
                "sync_backup_import_manifest",
                "sync_backup_import_observation",
                "sync_backup_import_projection",
                "sync_binding",
                "sync_category_archive",
                "sync_category_binding",
                "sync_category_member_archive",
                "sync_category_local_identity",
                "sync_category_reference_boundary",
                "sync_checkpoint",
                "sync_control",
                "sync_delivery_archive",
                "sync_delivery_cursor",
                "sync_delivery_reentry",
                "sync_delivery_inbox",
                "sync_delivery_owner",
                "sync_delivery_provenance",
                "sync_delivery_receipt",
                "sync_delivery_snapshot_witness",
                "sync_delivery_volume",
                "sync_event",
                "sync_outbox",
                "sync_review_projection_event",
                "sync_review_projection_migration",
                "sync_review_projection_state",
                "sync_scope",
                "sync_scope_key",
                "sync_secondary_revision",
                "sync_snapshot_job",
                "sync_snapshot_chunk",
                "sync_incorporation_clock",
                "sync_incorporation_revision",
                "sync_incorporation_plan_clock",
                "sync_incorporation_row",
                "sync_incorporation_job",
                "sync_incorporation_receipt",
                "sync_migration_receipt",
                "sync_migration_link",
                "sync_migration_link_item",
                "sync_migration_position_review",
                "sync_migration_personal_intent",
                "sync_migration_transport",
                "sync_migration_cursor",
                "sync_tracker_incoming_receipt",
                "sync_writer_key",
            ) + if (migrated.anime) listOf("sync_season_projection") else emptyList()
            names shouldBe expected.sorted()
            migrated.scalar("SELECT count(*) FROM sync_review_projection_event") shouldBe "0"
            migrated.scalar("SELECT count(*) FROM sync_review_projection_migration") shouldBe "0"
            migrated.scalar("SELECT count(*) FROM sync_review_projection_state") shouldBe "0"
            migrated.scalar("SELECT count(*) FROM sync_migration_receipt") shouldBe "0"
            migrated.scalar("SELECT count(*) FROM sync_tracker_incoming_receipt") shouldBe "0"
            migrated.assertIntegrity()
        }
    }

    @ParameterizedTest
    @ValueSource(strings = ["manga", "anime"])
    fun `sync migration initializes snapshots with immutable manifests and chunks`(stack: String) {
        Fixture(stack).use { f ->
            f.migrate()
            f.execute("INSERT INTO sync_scope_key(collection_id, data_epoch) VALUES ('c', 'e')")
            f.execute("INSERT INTO sync_writer_key(writer_id) VALUES ('phone')")
            f.execute("INSERT INTO sync_scope VALUES ('c', 'e', 'phone', 3)")
            f.execute(
                "INSERT INTO sync_event VALUES (" +
                    "(SELECT id FROM sync_scope_key WHERE collection_id='c' AND data_epoch='e'), " +
                    "'op', (SELECT id FROM sync_writer_key WHERE writer_id='phone'), 1, 'hash', X'0001ff', 'pending')",
            )
            f.execute(
                "INSERT INTO sync_outbox VALUES (" +
                    "(SELECT id FROM sync_scope_key WHERE collection_id='c' AND data_epoch='e'), " +
                    "'op', (SELECT id FROM sync_writer_key WHERE writer_id='phone'), 1, 'hash', X'ff0200', 0)",
            )
            f.execute("INSERT INTO sync_checkpoint VALUES ('c', 'e', 'peer', 7)")
            f.execute(
                "INSERT INTO sync_binding VALUES (" +
                    "(SELECT id FROM sync_scope_key WHERE collection_id='c' AND data_epoch='e'), " +
                    "'item', 'i', NULL, NULL, 'p', 'fingerprint')",
            )
            f.scalar("SELECT next_sequence FROM sync_scope") shouldBe "3"
            f.scalar("SELECT contiguous_sequence FROM sync_checkpoint") shouldBe "7"
            f.scalar("SELECT parent_stable_id || ':' || url_fingerprint FROM sync_binding") shouldBe "p:fingerprint"
            f.scalar("SELECT count(*) FROM sync_snapshot_job") shouldBe "0"
            f.scalar("SELECT count(*) FROM sync_snapshot_chunk") shouldBe "0"
            f.execute(
                "INSERT INTO sync_snapshot_job(collection_id,data_epoch,snapshot_id,owner_device,manifest," +
                    "source,phase,imported,expires_at) VALUES ('c','e','s','phone',X'01',X'02','CAPTURED',0,1000)",
            )
            f.execute("INSERT INTO sync_snapshot_chunk VALUES ('c','e','s',0,X'03')")
            runCatching { f.execute("UPDATE sync_snapshot_chunk SET bytes=X'04'") }.isFailure shouldBe true
            runCatching { f.execute("UPDATE sync_snapshot_job SET manifest=X'04'") }.isFailure shouldBe true
            f.scalar("SELECT hex(manifest) FROM sync_snapshot_job") shouldBe "01"
            f.scalar("SELECT hex(bytes) FROM sync_snapshot_chunk") shouldBe "03"
            f.assertIntegrity()
        }
    }

    @ParameterizedTest
    @ValueSource(strings = ["manga", "anime"])
    fun `sync migration initializes control journal alongside receipts checkpoints and bindings`(stack: String) {
        Fixture(stack).use { f ->
            f.migrate()
            f.execute("INSERT INTO sync_scope_key(collection_id, data_epoch) VALUES ('c', 'e')")
            f.execute("INSERT INTO sync_writer_key(writer_id) VALUES ('phone')")
            f.execute("INSERT INTO sync_scope VALUES ('c', 'e', 'phone', 3)")
            f.execute(
                "INSERT INTO sync_event VALUES (" +
                    "(SELECT id FROM sync_scope_key WHERE collection_id='c' AND data_epoch='e'), " +
                    "'op', (SELECT id FROM sync_writer_key WHERE writer_id='phone'), 1, 'hash', X'0001ff', 'applied')",
            )
            f.execute(
                "INSERT INTO sync_outbox VALUES (" +
                    "(SELECT id FROM sync_scope_key WHERE collection_id='c' AND data_epoch='e'), " +
                    "'op', (SELECT id FROM sync_writer_key WHERE writer_id='phone'), 1, 'hash', X'', 1)",
            )
            f.execute("INSERT INTO sync_checkpoint VALUES ('c', 'e', 'phone', 1)")
            f.execute(
                "INSERT INTO sync_binding VALUES (" +
                    "(SELECT id FROM sync_scope_key WHERE collection_id='c' AND data_epoch='e'), " +
                    "'item', 'i', NULL, NULL, 'p', 'fingerprint')",
            )
            f.scalar("SELECT hex(projection_bytes) || ':' || original_hash FROM sync_event") shouldBe "0001FF:hash"
            f.scalar("SELECT hex(original_bytes) || ':' || suppressed FROM sync_outbox") shouldBe ":1"
            f.scalar("SELECT next_sequence FROM sync_scope") shouldBe "3"
            f.scalar("SELECT contiguous_sequence FROM sync_checkpoint") shouldBe "1"
            f.scalar("SELECT parent_stable_id || ':' || url_fingerprint FROM sync_binding") shouldBe "p:fingerprint"
            f.scalar("SELECT count(*) FROM sync_control") shouldBe "0"
            f.assertIntegrity()
        }
    }

    @ParameterizedTest
    @ValueSource(strings = ["manga", "anime"])
    fun `consolidated sync migration seeds backfills and enforces normalized foreign keys and triggers`(
        stack: String,
    ) = runBlocking<Unit> {
        val directory = Files.createTempDirectory("sync-consolidated-migration")
        try {
            Fixture(stack).use { f ->
                f.title(10, favorite = true, url = "/title-a")
                f.item(20, 10, read = true, bookmark = true, progress = 12)
                f.seed("categories", mapOf("_id" to 4, "name" to "Local", "sort" to 0, "flags" to 0, "hidden" to 0))
                f.track(30, 10, 100, 1.0)
                val previousVersion = if (f.anime) 138L else 36L
                val targetVersion = if (f.anime) AnimeDatabase.Schema.version else Database.Schema.version
                targetVersion shouldBe previousVersion + 4L
                f.execute("BEGIN")
                try {
                    if (f.anime) {
                        AnimeDatabase.Schema.migrate(
                            f.driver,
                            f.oldVersion,
                            previousVersion,
                            MangaLibraryMigration.mergeMemos,
                        )
                    } else {
                        Database.Schema.migrate(
                            f.driver,
                            f.oldVersion,
                            previousVersion,
                            MangaLibraryMigration.mergeMemos,
                        )
                    }
                    f.execute("COMMIT")
                } catch (error: Throwable) {
                    f.execute("ROLLBACK")
                    throw error
                }

                f.execute("PRAGMA foreign_keys = ON")
                f.execute("BEGIN EXCLUSIVE")
                try {
                    if (f.anime) {
                        AnimeDatabase.Schema.migrate(f.driver, previousVersion, targetVersion)
                    } else {
                        Database.Schema.migrate(f.driver, previousVersion, targetVersion)
                    }
                    f.execute("COMMIT")
                } catch (error: Throwable) {
                    f.execute("ROLLBACK")
                    throw error
                }

                f.scalar("PRAGMA integrity_check") shouldBe "ok"
                f.scalar("PRAGMA foreign_key_check") shouldBe null
                f.scalar("SELECT revision FROM sync_incorporation_clock WHERE singleton = 1") shouldBe "0"
                f.scalar("SELECT revision FROM sync_incorporation_plan_clock WHERE singleton = 1") shouldBe "0"
                f.scalar("SELECT revision FROM sync_secondary_revision WHERE parent_id = 10") shouldBe "0"
                f.scalar(
                    "SELECT group_concat(entity_kind || ':' || local_id || ':' || generation, '|') FROM " +
                        "(SELECT entity_kind, local_id, generation FROM sync_incorporation_row " +
                        "ORDER BY entity_kind, local_id)",
                ) shouldBe "category:0:0|category:4:0|edition:10:0|item:20:0|track:30:0"
                f.scalar("SELECT group_concat(local_id, ',') FROM sync_category_local_identity") shouldBe "4"
                runCatching { f.execute("DELETE FROM category WHERE id = 0") }.isFailure shouldBe true

                f.execute(
                    "INSERT INTO sync_scope_key(collection_id, data_epoch) VALUES " +
                        "('col-a', 'ep-1'), ('col-b', 'ep-2'), ('col-bind-only', 'ep-bind')",
                )
                f.execute("INSERT INTO sync_writer_key(writer_id) VALUES ('phone'), ('tablet')")
                f.execute(
                    "INSERT INTO sync_event(rowid, scope_rowid, operation_id, writer_rowid, sequence, " +
                        "original_hash, projection_bytes, status) VALUES " +
                        "(1, (SELECT id FROM sync_scope_key WHERE collection_id = 'col-a' AND data_epoch = 'ep-1'), " +
                        "'op-1', (SELECT id FROM sync_writer_key WHERE writer_id = 'phone'), 1, 'h1', X'0102', " +
                        "'pending')," +
                        "(5, (SELECT id FROM sync_scope_key WHERE collection_id = 'col-a' AND data_epoch = 'ep-1'), " +
                        "'op-2', (SELECT id FROM sync_writer_key WHERE writer_id = 'tablet'), 1, 'h2', X'0304', " +
                        "'applied')," +
                        "(9999, " +
                        "(SELECT id FROM sync_scope_key WHERE collection_id = 'col-b' AND data_epoch = 'ep-2'), " +
                        "'op-3', (SELECT id FROM sync_writer_key WHERE writer_id = 'phone'), 2, 'h3', X'0506', " +
                        "'applied')",
                )
                f.execute(
                    "INSERT INTO sync_outbox(scope_rowid, operation_id, writer_rowid, sequence, " +
                        "original_hash, original_bytes, suppressed) VALUES " +
                        "((SELECT id FROM sync_scope_key WHERE collection_id = 'col-a' AND data_epoch = 'ep-1'), " +
                        "'op-1', (SELECT id FROM sync_writer_key WHERE writer_id = 'phone'), 1, 'h1', X'0102', 0)," +
                        "((SELECT id FROM sync_scope_key WHERE collection_id = 'col-b' AND data_epoch = 'ep-2'), " +
                        "'op-3', (SELECT id FROM sync_writer_key WHERE writer_id = 'phone'), 2, 'h3', X'', 1)",
                )
                f.execute(
                    "INSERT INTO sync_review_projection_event(scope_rowid, operation_id, edition_id, " +
                        "item_id, related_edition_id, projection_kind, event_status, import_source_id, decision_id, " +
                        "activity_id, category_id) VALUES " +
                        "((SELECT id FROM sync_scope_key WHERE collection_id = 'col-a' AND data_epoch = 'ep-1'), " +
                        "'op-1', 'ed-1', 'it-1', NULL, 'primary', 'pending', NULL, NULL, NULL, NULL)," +
                        "((SELECT id FROM sync_scope_key WHERE collection_id = 'col-a' AND data_epoch = 'ep-1'), " +
                        "'op-2', 'ed-1', NULL, NULL, 'other', 'applied', 'imp-1', 'dec-1', 'act-1', 'cat-1')",
                )
                f.execute(
                    "INSERT INTO sync_binding(scope_rowid, entity_kind, stable_id, local_id, " +
                        "source_id, parent_stable_id, url_fingerprint) VALUES " +
                        "((SELECT id FROM sync_scope_key WHERE collection_id = 'col-a' AND data_epoch = 'ep-1'), " +
                        "'edition', 'ed-1', 10, 3, NULL, 'fp-ed')," +
                        "((SELECT id FROM sync_scope_key " +
                        "WHERE collection_id = 'col-bind-only' AND data_epoch = 'ep-bind'), " +
                        "'item', 'it-1', 20, NULL, 'ed-1', 'fp-it')",
                )

                runCatching { f.execute("DELETE FROM sync_scope_key") }.isFailure shouldBe true
                runCatching { f.execute("DELETE FROM sync_writer_key") }.isFailure shouldBe true
                runCatching { f.execute("DELETE FROM sync_event WHERE operation_id = 'op-1'") }.isFailure shouldBe true
                runCatching {
                    f.execute(
                        "UPDATE sync_event SET scope_rowid = (SELECT max(id) FROM sync_scope_key) " +
                            "WHERE operation_id = 'op-1'",
                    )
                }.isFailure shouldBe true
                runCatching {
                    f.execute(
                        "UPDATE sync_outbox SET writer_rowid = (SELECT max(id) FROM sync_writer_key) " +
                            "WHERE operation_id = 'op-1'",
                    )
                }.isFailure shouldBe true
                runCatching {
                    f.execute("UPDATE sync_outbox SET original_bytes = X'' WHERE operation_id = 'op-1'")
                }.isFailure shouldBe true
                runCatching {
                    f.execute("UPDATE sync_outbox SET suppressed = 0 WHERE operation_id = 'op-3'")
                }.isFailure shouldBe true

                val colARevBeforeDelete = requireNotNull(
                    f.scalar(
                        "SELECT revision FROM sync_incorporation_revision " +
                            "WHERE collection_id = 'col-a' AND data_epoch = 'ep-1'",
                    ),
                ).toLong()
                f.execute("DELETE FROM sync_outbox WHERE operation_id = 'op-1'")
                f.execute("DELETE FROM sync_event WHERE operation_id = 'op-1'")
                f.scalar("SELECT count(*) FROM sync_review_projection_event WHERE operation_id = 'op-1'") shouldBe "0"
                f.scalar(
                    "SELECT revision FROM sync_incorporation_revision " +
                        "WHERE collection_id = 'col-a' AND data_epoch = 'ep-1'",
                ) shouldBe (colARevBeforeDelete + 1L).toString()

                val secBeforeMove = requireNotNull(
                    f.scalar("SELECT revision FROM sync_secondary_revision WHERE parent_id = 10"),
                ).toLong()
                val colARevBeforeMove = requireNotNull(
                    f.scalar(
                        "SELECT revision FROM sync_incorporation_revision " +
                            "WHERE collection_id = 'col-a' AND data_epoch = 'ep-1'",
                    ),
                ).toLong()
                val colBindRevBeforeMove = requireNotNull(
                    f.scalar(
                        "SELECT revision FROM sync_incorporation_revision " +
                            "WHERE collection_id = 'col-bind-only' AND data_epoch = 'ep-bind'",
                    ),
                ).toLong()
                f.execute(
                    "UPDATE sync_binding SET scope_rowid = " +
                        "(SELECT id FROM sync_scope_key WHERE collection_id = 'col-a' AND data_epoch = 'ep-1') " +
                        "WHERE entity_kind = 'item' AND stable_id = 'it-1'",
                )
                f.scalar("SELECT revision FROM sync_secondary_revision WHERE parent_id = 10") shouldBe
                    (secBeforeMove + 1L).toString()
                f.scalar(
                    "SELECT revision FROM sync_incorporation_revision " +
                        "WHERE collection_id = 'col-a' AND data_epoch = 'ep-1'",
                ) shouldBe (colARevBeforeMove + 1L).toString()
                f.scalar(
                    "SELECT revision FROM sync_incorporation_revision " +
                        "WHERE collection_id = 'col-bind-only' AND data_epoch = 'ep-bind'",
                ) shouldBe (colBindRevBeforeMove + 1L).toString()

                f.execute(
                    "INSERT INTO catalog_personal_state VALUES " +
                        "('', '', 3, 'ed-fp', 'it-fp', '/title-a', '/item', 'Item', 1, 0, 12, 0, 500, 99)",
                )
                f.execute("INSERT INTO legacy_history_clear VALUES (3, 'ed-fp', 'it-fp')")
                f.scalar(
                    "SELECT COALESCE(CAST(history_at AS TEXT), 'null') || ':' || history_duration " +
                        "FROM catalog_personal_state WHERE source_id = 3 AND item_fingerprint = 'it-fp'",
                ) shouldBe "null:0"

                val escaped = directory.resolve("$stack.db").toString().replace("'", "''")
                f.execute("VACUUM INTO '$escaped'")
            }

            val kind = Stack.valueOf(stack.uppercase())
            SyncSqliteFixture(kind, directory, create = false).use { reopened ->
                val owners = when (kind) {
                    Stack.MANGA -> requireNotNull(reopened.mangaHandler).await {
                        syncIncorporationQueries.foreignContentOwners("unseen-collection", "unseen-epoch")
                            .executeAsList().toSet()
                    }
                    Stack.ANIME -> requireNotNull(reopened.animeHandler).await {
                        syncIncorporationQueries.foreignContentOwners("unseen-collection", "unseen-epoch")
                            .executeAsList().toSet()
                    }
                }
                owners shouldBe setOf(10L, 20L)
                reopened.scalar("PRAGMA integrity_check") shouldBe "ok"
                reopened.scalar("PRAGMA foreign_key_check") shouldBe null
            }
        } finally {
            directory.toFile().deleteRecursively()
        }
    }
}
