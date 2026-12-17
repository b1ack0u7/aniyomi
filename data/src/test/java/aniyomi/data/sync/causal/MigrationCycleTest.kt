package aniyomi.data.sync.causal

import aniyomi.domain.sync.causal.CycleRef
import aniyomi.domain.sync.causal.DeclareEdition
import aniyomi.domain.sync.causal.DeclareItem
import aniyomi.domain.sync.causal.EditionKey
import aniyomi.domain.sync.causal.ItemKey
import aniyomi.domain.sync.causal.LocalIncorporationStatus
import aniyomi.domain.sync.causal.MigrationChoices
import aniyomi.domain.sync.causal.MigrationPair
import aniyomi.domain.sync.causal.ProgressCycles
import aniyomi.domain.sync.causal.ResetProgress
import aniyomi.domain.sync.causal.Stack
import io.kotest.matchers.shouldBe
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource

class MigrationCycleTest {
    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `migration cannot retire source while its chosen progress is ignored by destinations current cycle`(
        stack: Stack,
    ) = runBlocking<Unit> {
        SyncSqliteFixture(stack).use { f ->
            val (source, sourceItem) = f.seed("/source", "/source-child", 31)
            val (destination, destinationItem) = f.seed("/target", "/target-child", 32)
            f.execute("UPDATE ${f.titleTable} SET favorite=1 WHERE id=$source")
            f.execute(
                "UPDATE ${f.itemTable} SET ${f.completionColumn}=1, ${f.progressColumn}=7, user_bookmark=1 " +
                    "WHERE id=$sourceItem",
            )
            val repository = f.repository()
            var job = repository.startLocalIncorporation(repository.previewLocalIncorporation { true }) { true }
            while (job.status == LocalIncorporationStatus.RUNNING) {
                job = repository.resumeLocalIncorporation(job.jobId, 32) { true }
            }
            val edition = EditionKey("collection", stack, 32, "/target")
            val item = ItemKey(edition.id, "/target-child")
            repository.bindEdition(edition, destination)
            repository.bindItem(item, destinationItem)
            repository.author(DeclareEdition(edition, "Title", "Controlled source"))
            repository.author(DeclareItem(item, "Item"))
            val state = repository.state()
            val editionCycle = state.editionCycles[edition.id] ?: ProgressCycles.editionRoot(
                "collection",
                stack,
                edition.id,
            )
            val previousCycle = state.itemCycles[item.id] ?: CycleRef(
                editionCycle,
                ProgressCycles.itemRoot(editionCycle, item.id),
            )
            repository.author(ResetProgress(edition.id, item.id, previousCycle))
            (repository.state().itemCycles.getValue(item.id) != previousCycle) shouldBe true
            val snapshot = repository.observeMigration(source, destination) { true }
            val plan = repository.planMigration(
                snapshot,
                MigrationChoices(true, listOf(MigrationPair(sourceItem, destinationItem))),
            ) { true }
            val outbox = repository.outbox()
            val result = runCatching { repository.commitMigration(plan) { true } }
            if (result.isSuccess) {
                result.getOrThrow().complete shouldBe true
                f.scalar("SELECT ${f.completionColumn} FROM ${f.itemTable} WHERE id=$destinationItem") shouldBe "1"
                f.scalar("SELECT ${f.progressColumn} FROM ${f.itemTable} WHERE id=$destinationItem") shouldBe "7"
                f.scalar("SELECT user_bookmark FROM ${f.itemTable} WHERE id=$destinationItem") shouldBe "1"
                f.scalar("SELECT favorite FROM ${f.titleTable} WHERE id=$source") shouldBe "0"
            } else {
                f.scalar("SELECT favorite FROM ${f.titleTable} WHERE id=$source") shouldBe "1"
                f.scalar("SELECT ${f.completionColumn} FROM ${f.itemTable} WHERE id=$destinationItem") shouldBe "0"
                f.scalar("SELECT ${f.progressColumn} FROM ${f.itemTable} WHERE id=$destinationItem") shouldBe "0"
                f.scalar("SELECT count(*) FROM sync_migration_receipt") shouldBe "0"
                repository.outbox() shouldBe outbox
            }
        }
    }
}
