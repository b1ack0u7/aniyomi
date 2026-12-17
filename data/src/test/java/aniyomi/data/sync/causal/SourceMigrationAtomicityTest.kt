package aniyomi.data.sync.causal

import aniyomi.domain.sync.causal.MigrationChoices
import aniyomi.domain.sync.causal.MigrationPair
import aniyomi.domain.sync.causal.MigrationPersistence
import aniyomi.domain.sync.causal.Stack
import io.kotest.assertions.throwables.shouldThrowAny
import io.kotest.matchers.shouldBe
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource

class SourceMigrationAtomicityTest {
    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `matching item number proposes correspondence without transferring personal progress`(
        stack: Stack,
    ) = runBlocking<Unit> {
        Fixture(stack).use { f ->
            val observed = f.repository.observeMigration(f.source, f.destination) { true }
            observed.proposals() shouldBe listOf(MigrationPair(f.sourceChild, f.destinationChild))
            val plan = f.repository.planMigration(observed, MigrationChoices(replace = false)) { true }
            f.repository.commitMigration(plan) { true }.complete shouldBe true
            f.scalar("${f.db.completionColumn}", f.destinationChild) shouldBe "0"
            f.scalar(f.db.progressColumn, f.destinationChild) shouldBe "7"
            f.scalar("user_bookmark", f.destinationChild) shouldBe "0"
        }
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `new destination progress after preview preserves source and refuses old transfer`(
        stack: Stack,
    ) = runBlocking<Unit> {
        Fixture(stack).use { f ->
            val observed = f.repository.observeMigration(f.source, f.destination) { true }
            val plan = f.repository.planMigration(observed, f.choices()) { true }
            f.db.execute("UPDATE ${f.db.itemTable} SET ${f.db.progressColumn} = 73 WHERE id = ${f.destinationChild}")
            shouldThrowAny { f.repository.commitMigration(plan) { true } }
            f.favorite(f.source) shouldBe "1"
            f.favorite(f.destination) shouldBe "0"
            f.scalar(f.db.progressColumn, f.destinationChild) shouldBe "73"
            f.db.scalar("SELECT count(*) FROM sync_migration_receipt") shouldBe "0"
        }
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `failure retiring source rolls destination back and retry commits once`(stack: Stack) = runBlocking<Unit> {
        Fixture(stack).use { f ->
            val observed = f.repository.observeMigration(f.source, f.destination) { true }
            val plan = f.repository.planMigration(observed, f.choices()) { true }
            f.db.execute(
                "CREATE TRIGGER reject_retire BEFORE UPDATE ON ${f.db.titleTable} " +
                    "WHEN old.id = ${f.source} AND new.favorite = 0 " +
                    "BEGIN SELECT RAISE(ABORT, 'controlled retirement failure'); END",
            )
            shouldThrowAny { f.repository.commitMigration(plan) { true } }
            f.favorite(f.source) shouldBe "1"
            f.favorite(f.destination) shouldBe "0"
            f.scalar(f.db.progressColumn, f.destinationChild) shouldBe "7"
            f.db.scalar("SELECT count(*) FROM sync_migration_receipt") shouldBe "0"
            f.db.execute("DROP TRIGGER reject_retire")
            f.repository.commitMigration(plan) { true }.complete shouldBe true
            f.favorite(f.source) shouldBe "0"
            f.favorite(f.destination) shouldBe "1"
            f.scalar(f.db.progressColumn, f.destinationChild) shouldBe "41"
            f.repository.commitMigration(plan) { true }.replayed shouldBe true
            f.db.scalar("SELECT count(*) FROM sync_migration_receipt") shouldBe "1"
        }
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `old identity plan cannot transfer to a replacement child with reused id`(stack: Stack) = runBlocking<Unit> {
        Fixture(stack).use { f ->
            val observed = f.repository.observeMigration(f.source, f.destination) { true }
            val plan = f.repository.planMigration(observed, f.choices()) { true }
            f.db.execute(
                "CREATE TABLE replacement AS SELECT * FROM ${f.db.itemTable} WHERE id = ${f.destinationChild}",
            )
            f.db.execute("DELETE FROM ${f.db.itemTable} WHERE id = ${f.destinationChild}")
            f.db.execute("INSERT INTO ${f.db.itemTable} SELECT * FROM replacement")
            f.db.execute("DROP TABLE replacement")
            shouldThrowAny { f.repository.commitMigration(plan) { true } }
            f.favorite(f.source) shouldBe "1"
            f.favorite(f.destination) shouldBe "0"
            f.scalar("${f.db.completionColumn}", f.destinationChild) shouldBe "0"
        }
    }

    private class Fixture(val stack: Stack) : AutoCloseable {
        val db = SyncSqliteFixture(stack)
        val repository: MigrationPersistence = if (stack == Stack.MANGA) {
            MangaMigrationRepository(requireNotNull(db.mangaHandler))
        } else {
            AnimeMigrationRepository(requireNotNull(db.animeHandler))
        }
        var source: Long = 0
            private set
        var sourceChild: Long = 0
            private set
        var destination: Long = 0
            private set
        var destinationChild: Long = 0
            private set

        init {
            runBlocking<Unit> {
                val old = db.seed()
                source = old.first
                sourceChild = old.second
                val new = db.seed("/destination", "/item", 2)
                destination = new.first
                destinationChild = new.second
                val number = if (stack == Stack.MANGA) "remote_chapter_number" else "remote_episode_number"
                db.execute("UPDATE ${db.titleTable} SET favorite = 1 WHERE id = $source")
                db.execute(
                    "UPDATE ${db.itemTable} SET $number = 1, ${db.completionColumn} = 1, user_bookmark = 1, " +
                        "${db.progressColumn} = 41 WHERE id = $sourceChild",
                )
                db.execute(
                    "UPDATE ${db.itemTable} SET $number = 1, ${db.progressColumn} = 7 WHERE id = $destinationChild",
                )
            }
        }

        fun choices() = MigrationChoices(replace = true, pairs = listOf(MigrationPair(sourceChild, destinationChild)))
        suspend fun scalar(column: String, child: Long) =
            db.scalar("SELECT $column FROM ${db.itemTable} WHERE id = $child")
        suspend fun favorite(parent: Long) = db.scalar("SELECT favorite FROM ${db.titleTable} WHERE id = $parent")
        override fun close() = db.close()
    }
}
