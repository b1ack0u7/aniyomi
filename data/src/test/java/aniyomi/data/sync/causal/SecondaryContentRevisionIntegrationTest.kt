package aniyomi.data.sync.causal

import aniyomi.domain.sync.causal.Stack
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource
import tachiyomi.data.migration.LibrarySchemaMigrationTest.Fixture
import java.sql.SQLException

class SecondaryContentRevisionIntegrationTest {
    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `child identity revisions ignore progress and metadata but detect replacement`(
        stack: Stack,
    ) = runBlocking<Unit> {
        SyncSqliteFixture(stack).use { fixture ->
            val (parent, child) = fixture.seed()
            val original = fixture.proof(parent)
            fixture.execute(
                "UPDATE ${fixture.itemTable} SET ${fixture.completionColumn} = 1, remote_name = 'New' " +
                    "WHERE id = $child",
            )
            fixture.proof(parent) shouldBe original
            fixture.execute("UPDATE ${fixture.itemTable} SET remote_url = '/renamed' WHERE id = $child")
            val renamed = fixture.proof(parent)
            renamed shouldNotBe original
            fixture.execute("UPDATE ${fixture.itemTable} SET remote_url = '/renamed' WHERE id = $child")
            fixture.proof(parent) shouldBe renamed
            fixture.execute("CREATE TABLE saved_child AS SELECT * FROM ${fixture.itemTable} WHERE id = $child")
            fixture.execute("DELETE FROM ${fixture.itemTable} WHERE id = $child")
            fixture.execute("INSERT INTO ${fixture.itemTable} SELECT * FROM saved_child")
            fixture.proof(parent) shouldNotBe renamed
            fixture.assertIntegrity()
        }
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `bindings and row lifetimes invalidate only their owning parent`(stack: Stack) = runBlocking<Unit> {
        SyncSqliteFixture(stack).use { fixture ->
            val (parent, child) = fixture.seed()
            val (other, _) = fixture.seed("/other", "/other-item")
            val original = fixture.proof(parent)
            val otherOriginal = fixture.proof(other)
            val mainScope = fixture.scopeRowId("collection", "epoch")
            fixture.execute(
                "INSERT INTO sync_binding VALUES " +
                    "($mainScope, 'item', 'stable', $child, NULL, 'parent', 'url')",
            )
            val bound = fixture.proof(parent)
            bound shouldNotBe original
            fixture.proof(other) shouldBe otherOriginal
            fixture.execute("UPDATE sync_binding SET url_fingerprint = url_fingerprint WHERE stable_id = 'stable'")
            fixture.proof(parent) shouldBe bound
            fixture.execute("UPDATE sync_binding SET url_fingerprint = 'changed' WHERE stable_id = 'stable'")
            val changed = fixture.proof(parent)
            changed shouldNotBe bound
            fixture.execute("DELETE FROM sync_binding WHERE stable_id = 'stable'")
            val unbound = fixture.proof(parent)
            unbound shouldNotBe changed
            fixture.execute(
                "UPDATE sync_incorporation_row SET generation = generation + 1 " +
                    "WHERE entity_kind = 'item' AND local_id = $child",
            )
            fixture.proof(parent) shouldNotBe unbound
            fixture.proof(other) shouldBe otherOriginal
            fixture.assertIntegrity()
        }
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `moving children invalidates both parents and rollback preserves their proofs`(
        stack: Stack,
    ) = runBlocking<Unit> {
        SyncSqliteFixture(stack).use { fixture ->
            val (parent, child) = fixture.seed()
            val (other, _) = fixture.seed("/other", "/other-item")
            val parentColumn = "${fixture.titleTable}_id"
            val original = fixture.proof(parent)
            val otherOriginal = fixture.proof(other)
            assertThrows<Rollback> {
                fixture.inTransaction {
                    fixture.driver.execute(
                        null,
                        "UPDATE ${fixture.itemTable} SET $parentColumn = $other WHERE id = $child",
                        0,
                    ).value
                    fixture.proofNow(parent) shouldNotBe original
                    fixture.proofNow(other) shouldNotBe otherOriginal
                    throw Rollback()
                }
            }
            fixture.proof(parent) shouldBe original
            fixture.proof(other) shouldBe otherOriginal
            fixture.execute("UPDATE ${fixture.itemTable} SET $parentColumn = $other WHERE id = $child")
            fixture.proof(parent) shouldNotBe original
            fixture.proof(other) shouldNotBe otherOriginal
            fixture.assertIntegrity()
        }
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `parent id reuse has a different proof even with identical child urls`(stack: Stack) = runBlocking<Unit> {
        SyncSqliteFixture(stack).use { fixture ->
            val (parent, _) = fixture.seed()
            val original = fixture.proof(parent)
            fixture.execute("CREATE TABLE saved_parent AS SELECT * FROM ${fixture.titleTable} WHERE id = $parent")
            fixture.execute("CREATE TABLE saved_child AS SELECT * FROM ${fixture.itemTable}")
            fixture.execute("DELETE FROM ${fixture.titleTable} WHERE id = $parent")
            fixture.execute("INSERT INTO ${fixture.titleTable} SELECT * FROM saved_parent")
            fixture.execute("INSERT INTO ${fixture.itemTable} SELECT * FROM saved_child")
            fixture.proof(parent) shouldNotBe original
            fixture.assertIntegrity()
        }
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `migration initializes existing titles without rewriting their content`(stack: Stack) {
        Fixture(stack.name.lowercase()).use { fixture ->
            fixture.title(1, favorite = true, url = "/title")
            fixture.item(2, 1, read = true, bookmark = true, progress = 31)
            fixture.migrate()
            fixture.scalar("SELECT revision FROM sync_secondary_revision WHERE parent_id = 1") shouldBe "0"
            fixture.scalar("SELECT remote_url || ':' || favorite FROM ${fixture.newTitle} WHERE id = 1") shouldBe
                "/title:1"
            fixture.scalar("SELECT remote_url FROM ${fixture.newItem} WHERE id = 2") shouldBe "/item"
            fixture.execute("UPDATE ${fixture.newItem} SET remote_url = '/after-migration' WHERE id = 2")
            fixture.scalar("SELECT revision > 0 FROM sync_secondary_revision WHERE parent_id = 1") shouldBe "1"
            fixture.scalar("SELECT remote_url FROM ${fixture.newTitle} WHERE id = 1") shouldBe "/title"
            fixture.assertIntegrity()
        }
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `moving a binding invalidates the old and new parent`(stack: Stack) = runBlocking<Unit> {
        SyncSqliteFixture(stack).use { fixture ->
            val (parent, child) = fixture.seed()
            val (other, otherChild) = fixture.seed("/other", "/other-item")
            val mainScope = fixture.scopeRowId("collection", "epoch")
            fixture.execute(
                "INSERT INTO sync_binding VALUES " +
                    "($mainScope, 'item', 'stable', $child, NULL, 'parent', 'url')",
            )
            val original = fixture.proof(parent)
            val otherOriginal = fixture.proof(other)
            fixture.execute("UPDATE sync_binding SET local_id = $otherChild WHERE stable_id = 'stable'")
            fixture.proof(parent) shouldNotBe original
            fixture.proof(other) shouldNotBe otherOriginal
            fixture.assertIntegrity()
        }
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `revision overflow aborts the structural change without reusing a proof`(stack: Stack) = runBlocking<Unit> {
        SyncSqliteFixture(stack).use { fixture ->
            val (parent, child) = fixture.seed()
            fixture.execute(
                "UPDATE sync_secondary_revision SET revision = 9223372036854775807 WHERE parent_id = $parent",
            )
            val original = fixture.proof(parent)
            assertThrows<SQLException> {
                fixture.execute("UPDATE ${fixture.itemTable} SET remote_url = '/overflow' WHERE id = $child")
            }
            fixture.proof(parent) shouldBe original
            fixture.scalar("SELECT remote_url FROM ${fixture.itemTable} WHERE id = $child") shouldBe "/item"
            fixture.assertIntegrity()
        }
    }

    private class Rollback : RuntimeException()

    private suspend fun <T> SyncSqliteFixture.inTransaction(block: () -> T): T = when (stack) {
        Stack.MANGA -> requireNotNull(mangaHandler).await(inTransaction = true) { block() }
        Stack.ANIME -> requireNotNull(animeHandler).await(inTransaction = true) { block() }
    }

    private suspend fun SyncSqliteFixture.proof(parent: Long): String = withContext(dispatcher) {
        proofNow(parent)
    }

    private fun SyncSqliteFixture.proofNow(parent: Long): String =
        if (stack == Stack.MANGA) {
            requireNotNull(manga).syncSecondaryRevisionQueries.childSetRevisions(listOf(parent)).executeAsOne().let {
                "${it.parent_generation}:${it.revision}"
            }
        } else {
            requireNotNull(anime).syncSecondaryRevisionQueries.childSetRevisions(listOf(parent)).executeAsOne().let {
                "${it.parent_generation}:${it.revision}"
            }
        }

    private suspend fun SyncSqliteFixture.assertIntegrity() {
        scalar("PRAGMA integrity_check") shouldBe "ok"
        scalar("PRAGMA foreign_key_check") shouldBe null
    }
}
