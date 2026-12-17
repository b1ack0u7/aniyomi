package aniyomi.data.sync.causal

import aniyomi.domain.sync.causal.AliasEdition
import aniyomi.domain.sync.causal.CycleRef
import aniyomi.domain.sync.causal.DeclareEdition
import aniyomi.domain.sync.causal.DeclareItem
import aniyomi.domain.sync.causal.EditionKey
import aniyomi.domain.sync.causal.Field
import aniyomi.domain.sync.causal.ItemKey
import aniyomi.domain.sync.causal.LocalIncorporationStatus
import aniyomi.domain.sync.causal.MigrationCatalogItem
import aniyomi.domain.sync.causal.MigrationChoices
import aniyomi.domain.sync.causal.MigrationPair
import aniyomi.domain.sync.causal.MigrationPersistence
import aniyomi.domain.sync.causal.ProgressCycles
import aniyomi.domain.sync.causal.SelectContinue
import aniyomi.domain.sync.causal.SetFavorite
import aniyomi.domain.sync.causal.SimulatedReplica
import aniyomi.domain.sync.causal.Stack
import aniyomi.domain.sync.causal.SyncDisplayValue
import io.kotest.assertions.throwables.shouldThrowAny
import io.kotest.matchers.collections.shouldContain
import io.kotest.matchers.collections.shouldNotContain
import io.kotest.matchers.ints.shouldBeLessThanOrEqual
import io.kotest.matchers.shouldBe
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource

class SourceMigrationTest {
    private fun SyncSqliteFixture.legacy(): MigrationPersistence = when (stack) {
        Stack.MANGA -> MangaMigrationRepository(requireNotNull(mangaHandler))
        Stack.ANIME -> AnimeMigrationRepository(requireNotNull(animeHandler))
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `number proposals never select or copy progress without explicit correspondence`(stack: Stack) =
        runBlocking<Unit> {
            SyncSqliteFixture(stack).use { f ->
                val (old, oldItem) = f.seed("/old", "/old-item", 31)
                val (target, targetItem) = f.seed("/target", "/target-item", 32)
                f.execute("UPDATE ${f.itemTable} SET ${f.completionColumn}=1, ${f.progressColumn}=7 WHERE id=$oldItem")
                val repository = f.legacy()
                val snapshot = repository.observeMigration(old, target) { true }
                val plan = repository.planMigration(snapshot, MigrationChoices(replace = true)) { true }
                repository.commitMigration(plan) { true }.complete shouldBe true
                f.scalar("SELECT ${f.progressColumn} FROM ${f.itemTable} WHERE id=$targetItem") shouldBe "0"
                f.scalar("SELECT favorite FROM ${f.titleTable} WHERE id=$target") shouldBe "1"
                f.scalar("SELECT COUNT(*) FROM sync_event") shouldBe "0"
            }
        }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `legacy correspondence copies exact progress and receipt makes response loss idempotent`(stack: Stack) =
        runBlocking<Unit> {
            SyncSqliteFixture(stack).use { f ->
                val (old, oldItem) = f.seed("/old", "/old-item", 31)
                val (target, targetItem) = f.seed("/target", "/target-item", 32)
                f.execute("UPDATE ${f.titleTable} SET favorite=1, date_added=123456 WHERE id=$old")
                f.execute("UPDATE ${f.itemTable} SET ${f.completionColumn}=1, ${f.progressColumn}=7 WHERE id=$oldItem")
                val repository = f.legacy()
                val snapshot = repository.observeMigration(old, target) { true }
                val plan = repository.planMigration(
                    snapshot,
                    MigrationChoices(true, listOf(MigrationPair(oldItem, targetItem))),
                ) { true }
                repository.commitMigration(plan) { true }.replayed shouldBe false
                repository.commitMigration(plan) { true }.replayed shouldBe true
                f.scalar("SELECT ${f.progressColumn} FROM ${f.itemTable} WHERE id=$targetItem") shouldBe "7"
                f.scalar("SELECT favorite FROM ${f.titleTable} WHERE id=$old") shouldBe "0"
                f.scalar("SELECT date_added FROM ${f.titleTable} WHERE id=$target") shouldBe "123456"
                f.scalar("SELECT COUNT(*) FROM sync_migration_receipt") shouldBe "1"
                f.legacy().observeMigration(old, target) { true }.previousReceipts shouldBe listOf(plan.id)
                f.scalar("PRAGMA integrity_check") shouldBe "ok"
            }
        }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `later local progress rejects migration without retiring source`(stack: Stack) =
        runBlocking<Unit> {
            SyncSqliteFixture(stack).use { f ->
                val (old, oldItem) = f.seed("/old", "/old-item", 31)
                val (target, targetItem) = f.seed("/target", "/target-item", 32)
                f.execute("UPDATE ${f.titleTable} SET favorite=1, date_added=123456 WHERE id=$old")
                val repository = f.legacy()
                val snapshot = repository.observeMigration(old, target) { true }
                val plan = repository.planMigration(
                    snapshot,
                    MigrationChoices(true, listOf(MigrationPair(oldItem, targetItem))),
                ) { true }
                f.execute("UPDATE ${f.itemTable} SET ${f.progressColumn}=13 WHERE id=$targetItem")
                shouldThrowAny { repository.commitMigration(plan) { true } }
                f.scalar("SELECT favorite FROM ${f.titleTable} WHERE id=$old") shouldBe "1"
                f.scalar("SELECT ${f.progressColumn} FROM ${f.itemTable} WHERE id=$targetItem") shouldBe "13"
                f.scalar("SELECT COUNT(*) FROM sync_migration_receipt") shouldBe "0"
            }
        }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `scoped migration imports selected destination values and keeps editions separate`(stack: Stack) =
        runBlocking<Unit> {
            SyncSqliteFixture(stack).use { f ->
                val (old, oldItem) = f.seed("/old", "/old-item", 31)
                val (target, targetItem) = f.seed("/target", "/target-item", 32)
                f.execute("UPDATE ${f.titleTable} SET favorite=1, date_added=123456 WHERE id=$old")
                f.execute("UPDATE ${f.itemTable} SET ${f.completionColumn}=1, ${f.progressColumn}=7 WHERE id=$oldItem")
                val repository = f.repository()
                val snapshot = repository.observeMigration(old, target) { true }
                val plan = repository.planMigration(
                    snapshot,
                    MigrationChoices(true, listOf(MigrationPair(oldItem, targetItem))),
                ) { true }
                val result = repository.commitMigration(plan) { true }
                result.complete shouldBe true
                result.destination shouldBe repository.observeMigration(old, target) { true }.destination.identity
                f.scalar("SELECT ${f.progressColumn} FROM ${f.itemTable} WHERE id=$targetItem") shouldBe "7"
                f.scalar("SELECT favorite FROM ${f.titleTable} WHERE id=$old") shouldBe "0"
                f.scalar("SELECT date_added FROM ${f.titleTable} WHERE id=$target") shouldBe "123456"
                repository.state().editions.size shouldBe 2
                repository.state().editionAliases.isEmpty() shouldBe true
                val outbox = repository.outbox().size
                val replay = repository.commitMigration(plan) { true }
                replay.replayed shouldBe true
                replay.destination shouldBe null
                repository.outbox().size shouldBe outbox
            }
        }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `expired context before commit writes neither progress nor receipt`(stack: Stack) =
        runBlocking<Unit> {
            SyncSqliteFixture(stack).use { f ->
                val (old, _) = f.seed("/old", "/old-item", 31)
                val (target, _) = f.seed("/target", "/target-item", 32)
                val repository = f.repository()
                val snapshot = repository.observeMigration(old, target) { true }
                val plan = repository.planMigration(snapshot, MigrationChoices(true)) { true }
                shouldThrowAny { repository.commitMigration(plan) { false } }
                f.scalar("SELECT favorite FROM ${f.titleTable} WHERE id=$target") shouldBe "0"
                f.scalar("SELECT COUNT(*) FROM sync_event") shouldBe "0"
                f.scalar("SELECT COUNT(*) FROM sync_migration_receipt") shouldBe "0"
            }
        }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `nonfavorite source without personal data can copy without a fabricated retirement command`(stack: Stack) =
        runBlocking<Unit> {
            SyncSqliteFixture(stack).use { f ->
                val (old, _) = f.seed("/empty-old", "/old-item", 31)
                val (target, _) = f.seed("/empty-target", "/target-item", 32)
                val repository = f.repository()
                val plan = repository.planMigration(
                    repository.observeMigration(old, target) { true },
                    MigrationChoices(replace = true),
                ) { true }
                repository.commitMigration(plan) { true }.complete shouldBe true
                f.scalar("SELECT favorite FROM ${f.titleTable} WHERE id=$old") shouldBe "0"
                f.scalar("SELECT favorite FROM ${f.titleTable} WHERE id=$target") shouldBe "1"
                repository.outbox().none { it.operation.operationId == "${plan.id}:retire" } shouldBe true
            }
        }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `refreshMigrationCatalog heals unrecognized negative numbers without overwriting recognized ones`(
        stack: Stack,
    ) = runBlocking<Unit> {
        SyncSqliteFixture(stack).use { f ->
            val (old, _) = f.seed("/old", "/old-item", 31)
            val (target, targetItem) = f.seed("/target", "/ch-89", 32)
            val numberCol = if (stack == Stack.MANGA) "remote_chapter_number" else "remote_episode_number"
            f.execute("UPDATE ${f.itemTable} SET $numberCol = -1.0 WHERE id = $targetItem")
            val repository = f.legacy()
            val initial = repository.observeMigration(old, target) { true }
            initial.destination.items.single().number shouldBe -1.0

            repository.refreshMigrationCatalog(
                initial,
                listOf(
                    MigrationCatalogItem("/ch-89", "Vol.11 Ch.089", 89.0, 0L, 1000L),
                    MigrationCatalogItem("/ch-90", "Vol.11 Ch.090", 90.0, 1L, 2000L),
                ),
            ) { true }

            val healed = repository.observeMigration(old, target) { true }
            healed.destination.items.associate { it.identity.itemUrl to it.number } shouldBe mapOf(
                "/ch-89" to 89.0,
                "/ch-90" to 90.0,
            )

            repository.refreshMigrationCatalog(
                healed,
                listOf(MigrationCatalogItem("/ch-89", "Vol.11 Ch.089", 999.0, 0L, 1000L)),
            ) { true }
            val preserved = repository.observeMigration(old, target) { true }
            preserved.destination.items.single { it.identity.itemUrl == "/ch-89" }.number shouldBe 89.0
        }
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `scoped migration with one category in a multi-category library emits no category order discrepancy`(
        stack: Stack,
    ) = runBlocking<Unit> {
        SyncSqliteFixture(stack).use { f ->
            val joinTable = if (stack == Stack.MANGA) "manga_category" else "anime_category"
            val parentCol = if (stack == Stack.MANGA) "manga_id" else "anime_id"
            val (old, oldItem) = f.seed("/old", "/old-item", 31)
            val (target, targetItem) = f.seed("/target", "/target-item", 32)
            f.execute("INSERT INTO category(name, sort, flags) VALUES ('Romance', 1, 0)")
            f.execute("INSERT INTO category(name, sort, flags) VALUES ('Accion', 2, 0)")
            val cat2 = requireNotNull(f.scalar("SELECT id FROM category WHERE name = 'Accion'")).toLong()
            f.execute("UPDATE ${f.titleTable} SET favorite=1 WHERE id=$old")
            f.execute("INSERT INTO $joinTable($parentCol, category_id) VALUES ($old, $cat2)")

            val repository = f.repository()
            val incPreview = repository.previewLocalIncorporation { true }
            var incJob = repository.startLocalIncorporation(incPreview) { true }
            while (incJob.status == aniyomi.domain.sync.causal.LocalIncorporationStatus.RUNNING) {
                incJob = repository.resumeLocalIncorporation(incJob.jobId, 32) { true }
            }

            val snapshot = repository.observeMigration(old, target) { true }
            val plan = repository.planMigration(
                snapshot,
                MigrationChoices(
                    replace = true,
                    pairs = listOf(MigrationPair(oldItem, targetItem)),
                    categories = true,
                ),
            ) { true }

            val categoryOrderDiffs = plan.importPreview?.discrepancies.orEmpty()
                .filter { it.field == Field.CATEGORY_ORDER }
            categoryOrderDiffs shouldBe emptyList()

            val result = repository.commitMigration(plan) { true }
            result.complete shouldBe true
            f.scalar("SELECT COUNT(*) FROM $joinTable WHERE $parentCol=$target AND category_id=$cat2") shouldBe "1"
            val orderAfter = repository.state().organization.registers[
                aniyomi.domain.sync.causal.FieldRef(Field.CATEGORY_ORDER),
            ]?.candidates?.singleOrNull()?.value as? aniyomi.domain.sync.causal.Value.IdsValue
            orderAfter?.ids?.size shouldBe 2
        }
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `scoped migration ignores unrelated synced editions and does not materialize unreviewed remote titles`(
        stack: Stack,
    ) = runBlocking<Unit> {
        SyncSqliteFixture(stack).use { f ->
            val (old, oldItem) = f.seed("/old", "/old-item", 31)
            val (target, targetItem) = f.seed("/target", "/target-item", 32)
            f.execute("UPDATE ${f.titleTable} SET favorite=1 WHERE id=$old")
            f.execute("UPDATE ${f.itemTable} SET ${f.completionColumn}=1, ${f.progressColumn}=7 WHERE id=$oldItem")
            repeat(5) { idx ->
                val (other, _) = f.seed("/other-$idx", "/other-item-$idx", 40L + idx)
                f.execute("UPDATE ${f.titleTable} SET favorite=1 WHERE id=$other")
            }

            val repository = f.repository()
            val incPreview = repository.previewLocalIncorporation { true }
            var incJob = repository.startLocalIncorporation(incPreview) { true }
            while (incJob.status == LocalIncorporationStatus.RUNNING) {
                incJob = repository.resumeLocalIncorporation(incJob.jobId, 32) { true }
            }

            val remote = SimulatedReplica(repository.scope.collectionId, stack, repository.scope.dataEpoch, "tablet")
            repository.outbox().forEach(remote::receive)
            val remoteOnly = EditionKey(repository.scope.collectionId, stack, 99, "/remote-only")
            val declareRemote = remote.author(DeclareEdition(remoteOnly, "Remote Only", "Remote Source"))
            val favRemote = remote.author(SetFavorite(remoteOnly.id, true))
            repository.receive(declareRemote.bytes())
            repository.receive(favRemote.bytes())

            val beforeJobs = f.scalar("SELECT COUNT(*) FROM sync_incorporation_job")?.toInt() ?: 0
            val snapshot = repository.observeMigration(old, target) { true }
            val plan = repository.planMigration(
                snapshot,
                MigrationChoices(replace = true, pairs = listOf(MigrationPair(oldItem, targetItem))),
            ) { true }

            val entryUrls = plan.importPreview?.localPreview?.entries.orEmpty().map { it.url }
            entryUrls shouldNotContain "/remote-only"
            entryUrls shouldNotContain "/other-0"
            entryUrls.size shouldBeLessThanOrEqual 2

            val result = repository.commitMigration(plan) { true }
            result.complete shouldBe true
            f.scalar("SELECT COUNT(*) FROM ${f.titleTable}") shouldBe "7"
            f.scalar("SELECT COUNT(*) FROM sync_binding WHERE stable_id='${remoteOnly.id}'") shouldBe "0"

            val latestTotal = f.scalar(
                "SELECT total FROM sync_incorporation_job ORDER BY rowid DESC LIMIT 1",
            )?.toInt() ?: -1
            (f.scalar("SELECT COUNT(*) FROM sync_incorporation_job")?.toInt() ?: 0) shouldBe (beforeJobs + 1)
            latestTotal shouldBeLessThanOrEqual 2
            f.scalar("SELECT favorite FROM ${f.titleTable} WHERE id=$target") shouldBe "1"
            f.scalar("SELECT favorite FROM ${f.titleTable} WHERE id=$old") shouldBe "0"
            f.scalar("SELECT ${f.progressColumn} FROM ${f.itemTable} WHERE id=$targetItem") shouldBe "7"
        }
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `scoped migration completes cleanly with zero-unit local bootstrap while unrelated synced titles exist`(
        stack: Stack,
    ) = runBlocking<Unit> {
        SyncSqliteFixture(stack).use { f ->
            val (old, oldItem) = f.seed("/old", "/old-item", 31)
            val (target, targetItem) = f.seed("/target", "/target-item", 32)
            val (other, _) = f.seed("/other", "/other-item", 41)
            f.execute("UPDATE ${f.titleTable} SET favorite=1 WHERE id=$other")

            val repository = f.repository()
            val incPreview = repository.previewLocalIncorporation { true }
            var incJob = repository.startLocalIncorporation(incPreview) { true }
            while (incJob.status == LocalIncorporationStatus.RUNNING) {
                incJob = repository.resumeLocalIncorporation(incJob.jobId, 32) { true }
            }

            // Migrate nonfavorite old -> untouched target while unrelated synced title exists: 0 bootstrap units.
            val snapshot = repository.observeMigration(old, target) { true }
            val plan = repository.planMigration(
                snapshot,
                MigrationChoices(replace = true, pairs = listOf(MigrationPair(oldItem, targetItem))),
            ) { true }
            plan.importPreview?.localPreview?.entries shouldBe emptyList()

            val result = repository.commitMigration(plan) { true }
            result.complete shouldBe true

            val latestTotal = f.scalar(
                "SELECT total FROM sync_incorporation_job ORDER BY rowid DESC LIMIT 1",
            )?.toInt() ?: -1
            latestTotal shouldBe 0
            f.scalar("SELECT favorite FROM ${f.titleTable} WHERE id=$target") shouldBe "1"
            f.scalar("SELECT favorite FROM ${f.titleTable} WHERE id=$other") shouldBe "1"
        }
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `scoped migration preserves retained snapshots from an interrupted full incorporation job`(
        stack: Stack,
    ) = runBlocking<Unit> {
        SyncSqliteFixture(stack).use { f ->
            val (old, oldItem) = f.seed("/old", "/old-item", 31)
            val (target, targetItem) = f.seed("/target", "/target-item", 32)
            val (unrelated, _) = f.seed("/unrelated", "/unrelated-item", 41)
            f.execute("UPDATE ${f.titleTable} SET favorite=1 WHERE id IN ($old, $unrelated)")

            val repository = f.repository()
            val incPreview = repository.previewLocalIncorporation { true }
            val runningJob = repository.startLocalIncorporation(incPreview) { true }
            runningJob.status shouldBe LocalIncorporationStatus.RUNNING

            val snapshot = repository.observeMigration(old, target) { true }
            val plan = repository.planMigration(
                snapshot,
                MigrationChoices(replace = true, pairs = listOf(MigrationPair(oldItem, targetItem))),
            ) { true }

            val entryUrls = plan.importPreview?.localPreview?.entries.orEmpty().map { it.url }
            entryUrls shouldContain "/unrelated"
            repository.commitMigration(plan) { true }.complete shouldBe true
        }
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `scoped migration includes aliased destination edition and resolves aliased item names`(
        stack: Stack,
    ) = runBlocking<Unit> {
        SyncSqliteFixture(stack).use { f ->
            val (old, oldItem) = f.seed("/old", "/old-item", 31)
            val (target, targetItem) = f.seed("/target", "/target-item", 32)
            f.execute("UPDATE ${f.titleTable} SET favorite=1 WHERE id=$old")
            f.execute("UPDATE ${f.itemTable} SET ${f.progressColumn}=5 WHERE id=$oldItem")

            val repository = f.repository()
            val incPreview = repository.previewLocalIncorporation { true }
            var incJob = repository.startLocalIncorporation(incPreview) { true }
            while (incJob.status == LocalIncorporationStatus.RUNNING) {
                incJob = repository.resumeLocalIncorporation(incJob.jobId, 32) { true }
            }

            val remote = SimulatedReplica(repository.scope.collectionId, stack, repository.scope.dataEpoch, "tablet")
            repository.outbox().forEach(remote::receive)
            val targetKey = EditionKey(repository.scope.collectionId, stack, 32, "/target")
            val aliasedKey = EditionKey(repository.scope.collectionId, stack, 32, "/target-legacy")
            val aliasedItem = ItemKey(aliasedKey.id, "/legacy-ep-1")
            repository.receive(remote.author(DeclareEdition(aliasedKey, "Legacy Target", "Source 32")).bytes())
            repository.receive(remote.author(DeclareItem(aliasedItem, "Aliased Chapter Name")).bytes())
            repository.receive(remote.author(DeclareEdition(targetKey, "Target", "Source 32")).bytes())
            repository.receive(remote.author(AliasEdition(aliasedKey, targetKey, "verified-redirect")).bytes())
            val canonicalDest = repository.state().editionAliases[targetKey.id] ?: targetKey.id
            val canonicalEdRoot = ProgressCycles.editionRoot(repository.scope.collectionId, stack, canonicalDest)
            val aliasedContinueCycle = CycleRef(
                canonicalEdRoot,
                ProgressCycles.itemRoot(canonicalEdRoot, aliasedItem.id),
            )
            repository.receive(
                remote.author(SelectContinue(canonicalDest, aliasedItem.id, aliasedContinueCycle)).bytes(),
            )

            f.execute("UPDATE ${f.titleTable} SET favorite=1 WHERE id=$target")
            f.execute("UPDATE ${f.itemTable} SET ${f.progressColumn}=3 WHERE id=$targetItem")

            val snapshot = repository.observeMigration(old, target) { true }
            val plan = repository.planMigration(
                snapshot,
                MigrationChoices(replace = false, pairs = listOf(MigrationPair(oldItem, targetItem))),
            ) { true }

            val entryIds = plan.importPreview?.localPreview?.entries.orEmpty().map { it.stableId }
            entryIds shouldContain canonicalDest
            val continueDiff = plan.importPreview?.localPreview?.discrepancies.orEmpty()
                .firstOrNull { it.field == Field.CONTINUE }
            val remoteNames = continueDiff?.sharedValues.orEmpty()
                .filterIsInstance<SyncDisplayValue.ContinueVal>()
                .mapNotNull { it.itemName }
            remoteNames shouldContain "Aliased Chapter Name"
        }
    }
}
