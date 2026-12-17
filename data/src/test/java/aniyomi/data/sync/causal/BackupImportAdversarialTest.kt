package aniyomi.data.sync.causal

import aniyomi.domain.sync.causal.BackupImportCategory
import aniyomi.domain.sync.causal.BackupImportConstraint
import aniyomi.domain.sync.causal.BackupImportConstraintException
import aniyomi.domain.sync.causal.BackupImportEdition
import aniyomi.domain.sync.causal.BackupImportItem
import aniyomi.domain.sync.causal.BackupImportSource
import aniyomi.domain.sync.causal.BackupImportTitle
import aniyomi.domain.sync.causal.ClearHistory
import aniyomi.domain.sync.causal.CycleRef
import aniyomi.domain.sync.causal.DeclareEdition
import aniyomi.domain.sync.causal.DeclareItem
import aniyomi.domain.sync.causal.EditionKey
import aniyomi.domain.sync.causal.Field
import aniyomi.domain.sync.causal.FieldRef
import aniyomi.domain.sync.causal.HistoryScope
import aniyomi.domain.sync.causal.ImportDecision
import aniyomi.domain.sync.causal.ItemKey
import aniyomi.domain.sync.causal.LocalIncorporationJob
import aniyomi.domain.sync.causal.LocalIncorporationStatus
import aniyomi.domain.sync.causal.Origin
import aniyomi.domain.sync.causal.Position
import aniyomi.domain.sync.causal.ProgressCycles
import aniyomi.domain.sync.causal.RecordActivity
import aniyomi.domain.sync.causal.SimulatedReplica
import aniyomi.domain.sync.causal.Stack
import aniyomi.domain.sync.causal.SyncPersistence
import aniyomi.domain.sync.causal.SyncScope
import aniyomi.domain.sync.causal.Value
import io.kotest.matchers.shouldBe
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource

class BackupImportAdversarialTest {
    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `same bytes history only then full import accepts previously unselected fields without false defaults`(
        stack: Stack,
    ) =
        runBlocking<Unit> {
            SyncSqliteFixture(stack).use { f ->
                val repository = f.repository()
                val full = source(stack)
                val historyOnly = full.copy(
                    titles = full.titles.map { title ->
                        title.copy(
                            includeFavorite = false,
                            includeCategories = false,
                            includeSeason = false,
                            items = title.items.map { it.copy(includeProgress = false) },
                        )
                    },
                )
                repository.finish(historyOnly)
                val edition = EditionKey("review", stack, 81, "/title")
                repository.state().registers.keys.none { it.kind == Field.FAVORITE } shouldBe true
                repository.state().registers.keys.none { it.kind == Field.POSITION } shouldBe true
                repository.state().history.eligibleActivities.size shouldBe 1
                repository.finish(full)
                repository.state().registers.getValue(FieldRef(Field.FAVORITE, edition.id)).value shouldBe
                    Value.BooleanValue(true)
                repository.state().registers.filterKeys {
                    it.kind == Field.POSITION
                }.values.single().candidates.size shouldBe
                    1
                f.scalar("SELECT favorite FROM ${f.titleTable}") shouldBe "1"
                f.scalar("SELECT ${f.progressColumn} FROM ${f.itemTable}") shouldBe "27"
                repository.state().history.eligibleActivities.size shouldBe 1
                repository.outbox().none { it.operation.payload is RecordActivity } shouldBe true
            }
        }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `same bytes category option upgrade imports previously unselected membership`(
        stack: Stack,
    ) = runBlocking<Unit> {
        SyncSqliteFixture(stack).use { f ->
            val repository = f.repository()
            val full = source(stack).copy(
                categoriesPresent = true,
                categories = listOf(BackupImportCategory(1, "Review queue", 0)),
                titles = source(stack).titles.map { it.copy(categories = listOf(1), includeCategories = true) },
            )
            repository.finish(
                full.copy(
                    categoriesPresent = false,
                    categories = emptyList(),
                    titles = full.titles.map { it.copy(includeCategories = false) },
                ),
            )
            f.scalar("SELECT COUNT(*) FROM ${f.membershipTable}") shouldBe "0"
            repository.finish(full)
            f.scalar("SELECT COUNT(*) FROM category WHERE name='Review queue'") shouldBe "1"
            f.scalar("SELECT COUNT(*) FROM ${f.membershipTable}") shouldBe "1"
            val memberships = repository.state().organization.registers.filterKeys { it.kind == Field.MEMBERSHIP }
            memberships.values.single().value shouldBe Value.BooleanValue(true)
        }
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `barrier redacts pending imported dates and resume cannot use the old selected recovery`(stack: Stack) =
        runBlocking<Unit> {
            SyncSqliteFixture(stack).use { f ->
                val repository = f.repository()
                repository.author(ClearHistory(HistoryScope()))
                val source = source(stack)
                val preview = repository.previewBackupImport(source) { true }
                val recovery = preview.recoverableHistory.single().id
                val initial = repository.startBackupImport(preview, setOf(recovery)) { true }
                val partial = repository.resumeBackupImport(initial.jobId, 1) { true }
                partial.status shouldBe LocalIncorporationStatus.RUNNING
                repository.author(ClearHistory(HistoryScope()))
                f.scalar("SELECT plan FROM sync_backup_import_job")!!.contains(UTC.toString()) shouldBe false
                val resumed = f.repository().resumeBackupImport(initial.jobId, 8) { true }
                resumed.status shouldBe LocalIncorporationStatus.STALE
                repository.state().history.eligibleActivities shouldBe emptyMap()
                f.scalar("SELECT COUNT(*) FROM ${f.historyTable}") shouldBe "0"
                val fresh = repository.previewBackupImport(source) { true }
                repository.finish(repository.startBackupImport(fresh) { true })
                repository.state().history.eligibleActivities shouldBe emptyMap()
                val selected = repository.previewBackupImport(source) { true }
                repository.finish(
                    repository.startBackupImport(
                        selected,
                        setOf(selected.recoverableHistory.single().id),
                    ) { true },
                )
                repository.state().history.eligibleActivities.values.map { it.occurredAtUtcMs } shouldBe listOf(UTC)
                val imports = repository.outbox().mapNotNull { it.operation.payload as? ImportDecision }
                imports.count { it.recoverHistory } shouldBe 1
                imports.single { it.recoverHistory }.previewBasis.size shouldBe 2
            }
        }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `date in another edition never satisfies a recovery receipt for the same child url`(stack: Stack) =
        runBlocking<Unit> {
            SyncSqliteFixture(stack).use { f ->
                val repository = f.repository()
                repository.author(ClearHistory(HistoryScope()))
                val source = source(stack).let { original ->
                    original.copy(titles = original.titles + original.titles.single().copy(sourceId = 82))
                }
                val preview = repository.previewBackupImport(source) { true }
                preview.recoverableHistory.size shouldBe 2
                val selected = preview.recoverableHistory.first().id
                repository.finish(repository.startBackupImport(preview, setOf(selected)) { true })
                repository.state().history.eligibleActivities.size shouldBe 1
                val imported = repository.state().history.eligibleActivities.values.single()
                val expected = ItemKey(EditionKey("review", stack, 81, "/title").id, "/child")
                imported.item shouldBe expected
                imported.occurredAtUtcMs shouldBe UTC
                val next = repository.previewBackupImport(source) { true }
                next.recoverableHistory.map { it.id }.toSet().size shouldBe 2
                repository.finish(source)
                repository.state().history.eligibleActivities.size shouldBe 1
            }
        }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `concurrent imports on two devices have distinct operations and exchange without collisions`(stack: Stack) =
        runBlocking<Unit> {
            SyncSqliteFixture(stack).use { a ->
                SyncSqliteFixture(stack).use { b ->
                    val first = a.repository("device-a")
                    val second = b.repository("device-b")
                    first.finish(source(stack))
                    second.finish(source(stack))
                    val firstMessages = first.outbox()
                    val secondMessages = second.outbox()
                    firstMessages.map { it.operation.operationId }.toSet()
                        .intersect(secondMessages.map { it.operation.operationId }.toSet()) shouldBe emptySet()
                    firstMessages.forEach { second.receive(it.bytes()) }
                    secondMessages.forEach { first.receive(it.bytes()) }
                    first.state().history.eligibleActivities.size shouldBe 1
                    second.state().history.eligibleActivities.size shouldBe 1
                    first.state().registers.getValue(
                        FieldRef(
                            Field.FAVORITE,
                            EditionKey("review", stack, 81, "/title").id,
                        ),
                    ).value shouldBe Value.BooleanValue(true)
                    second.state().registers.getValue(
                        FieldRef(
                            Field.FAVORITE,
                            EditionKey("review", stack, 81, "/title").id,
                        ),
                    ).value shouldBe Value.BooleanValue(true)
                }
            }
        }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `later local SQL values are retained when another related archive is accepted`(
        stack: Stack,
    ) = runBlocking<Unit> {
        SyncSqliteFixture(stack).use { f ->
            val repository = f.repository()
            repository.finish(source(stack))
            f.execute("UPDATE ${f.itemTable} SET ${f.progressColumn}=31")
            val related = source(stack).copy(importSourceId = "e".repeat(64))
            val preview = repository.previewBackupImport(related) { true }
            preview.discrepancies.isNotEmpty() shouldBe true
            repository.finish(related)
            f.scalar("SELECT ${f.progressColumn} FROM ${f.itemTable}") shouldBe "31"
            repository.state().registers.filterKeys { it.kind == Field.POSITION }.values.single()
                .candidates.map { (it.value as Value.PositionValue).position.toString() }.toSet().size shouldBe 2
        }
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `related archive respects a later decision superseding an import received from another device`(stack: Stack) =
        runBlocking<Unit> {
            SyncSqliteFixture(stack).use { a ->
                SyncSqliteFixture(stack).use { b ->
                    val first = a.repository("device-a")
                    val second = b.repository("device-b")
                    first.finish(source(stack))
                    val (localTitle, localItem) = b.seed("/title", "/child", 81)
                    first.outbox().forEach { second.receive(it.bytes()) }
                    val key = EditionKey("review", stack, 81, "/title")
                    second.bindEdition(key, localTitle)
                    second.bindItem(ItemKey(key.id, "/child"), localItem)
                    b.scalar("SELECT COUNT(*) FROM sync_backup_import_observation") shouldBe "0"
                    val field = FieldRef(Field.FAVORITE, key.id)
                    val seen = second.state().registers.getValue(field).provenance
                    second.setFavorite(requireNotNull(field.editionId), false, seen)
                    second.finish(source(stack).copy(importSourceId = "e".repeat(64)))
                    second.state().registers.getValue(field).value shouldBe Value.BooleanValue(false)
                    second.state().history.eligibleActivities.size shouldBe 1
                }
            }
        }

    @Test
    fun `season projection fingerprint includes the exact current identity of its local parent`() = runBlocking<Unit> {
        SyncSqliteFixture(Stack.ANIME).use { f ->
            val repository = f.repository()
            val source = source(Stack.ANIME).let { original ->
                original.copy(
                    seasonsPresent = true,
                    titles = listOf(
                        original.titles.single().copy(parent = BackupImportEdition(81, "/parent"), seasonNumber = "1"),
                        BackupImportTitle(81, "/parent", "Parent", true, emptyList(), emptyList()),
                    ),
                )
            }
            repository.finish(source)
            val parentId = requireNotNull(f.scalar("SELECT id FROM anime WHERE remote_url='/parent'"))
            f.execute(
                "UPDATE anime SET source_id=82, remote_url='/replacement', remote_title='Replacement' WHERE id=$parentId",
            )
            val child = EditionKey("review", Stack.ANIME, 81, "/title")
            val replacement = EditionKey("review", Stack.ANIME, 82, "/replacement")
            val related = source.copy(importSourceId = "e".repeat(64))
            val preview = repository.previewBackupImport(related) { true }
            preview.entries.flatMap { it.details }.any { it.contains("/replacement") } shouldBe true
            repository.finish(related)
            repository.state().organization.registers.getValue(FieldRef(Field.SEASON_PARENT, child.id))
                .candidates.map { (it.value as Value.SeasonParentValue).parentId }.toSet()
                .contains(replacement.id) shouldBe true
            f.scalar("SELECT source_id FROM anime WHERE id=$parentId") shouldBe "82"
            f.scalar("PRAGMA integrity_check") shouldBe "ok"
        }
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `unapplied imported receipt cannot satisfy a valid file decision`(stack: Stack) = runBlocking<Unit> {
        SyncSqliteFixture(stack).use { a ->
            SyncSqliteFixture(stack).use { b ->
                val first = a.repository("device-a")
                val second = b.repository("device-b")
                first.finish(source(stack))
                val unfulfilled = first.outbox().single {
                    (it.operation.payload as? ImportDecision)?.field?.kind == Field.FAVORITE
                }
                (unfulfilled.operation.sequence > 1) shouldBe true
                second.receive(unfulfilled.bytes())
                second.state().pendingOperationIds.contains(unfulfilled.operation.operationId) shouldBe true
                second.state().registers.keys.none { it.kind == Field.FAVORITE } shouldBe true
                second.finish(source(stack))
                val field = FieldRef(Field.FAVORITE, EditionKey("review", stack, 81, "/title").id)
                second.state().registers.getValue(field).value shouldBe Value.BooleanValue(true)
                second.state().pendingOperationIds.contains(unfulfilled.operation.operationId) shouldBe true
                second.outbox().count {
                    (it.operation.payload as? ImportDecision)?.field == field
                } shouldBe 1
            }
        }
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `old projection value never hides a later SQL change after an intervening shared decision`(stack: Stack) =
        runBlocking<Unit> {
            SyncSqliteFixture(stack).use { f ->
                val repository = f.repository()
                repository.finish(source(stack))
                val field = FieldRef(Field.FAVORITE, EditionKey("review", stack, 81, "/title").id)
                repository.setFavorite(
                    requireNotNull(field.editionId),
                    false,
                    repository.state().registers.getValue(field).provenance,
                )
                f.scalar("SELECT favorite FROM ${f.titleTable}") shouldBe "0"
                f.execute("UPDATE ${f.titleTable} SET favorite=1")
                val related = source(stack).copy(importSourceId = "e".repeat(64))
                val preview = repository.previewBackupImport(related) { true }
                preview.discrepancies.isNotEmpty() shouldBe true
                repository.finish(related)
                f.scalar("SELECT favorite FROM ${f.titleTable}") shouldBe "1"
                repository.state().registers.getValue(field).candidates.map { it.value }.toSet() shouldBe
                    setOf(Value.BooleanValue(true), Value.BooleanValue(false))
            }
        }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `unprojected default never becomes an import candidate when two pending positions apply as a conflict`(
        stack: Stack,
    ) = runBlocking<Unit> {
        SyncSqliteFixture(stack).use { f ->
            val repository = f.repository()
            val historyOnly = source(stack).let { original ->
                original.copy(
                    titles = original.titles.map { title ->
                        title.copy(
                            includeFavorite = false,
                            includeCategories = false,
                            includeSeason = false,
                            items = title.items.map { it.copy(includeProgress = false) },
                        )
                    },
                )
            }
            repository.finish(historyOnly)
            f.scalar("SELECT ${f.progressColumn} FROM ${f.itemTable}") shouldBe "0"
            val edition = EditionKey("review", stack, 81, "/title")
            val item = ItemKey(edition.id, "/child")
            val editionCycle = ProgressCycles.editionRoot("review", stack, edition.id)
            val cycle = CycleRef(editionCycle, ProgressCycles.itemRoot(editionCycle, item.id))
            val field = FieldRef(Field.POSITION, edition.id, item.id, cycle = cycle)
            val descriptors = SimulatedReplica("review", stack, "epoch", "descriptors")
            val titleDeclaration = descriptors.author(DeclareEdition(edition, "Ambiguous name", "Source 81"))
            val itemDeclaration = descriptors.author(DeclareItem(item, "Same item"))
            val positions = listOf(13L, 27L).map { position ->
                val remote = SimulatedReplica("review", stack, "epoch", "remote-$position")
                remote.receive(titleDeclaration)
                remote.receive(itemDeclaration)
                val importId = position.toString().repeat(32).take(64)
                val decision = "legacy-$position"
                remote.author(
                    ImportDecision(
                        importId,
                        decision,
                        emptySet(),
                        field,
                        Value.PositionValue(
                            if (stack == Stack.MANGA) {
                                Position.Pages(position)
                            } else {
                                Position.Milliseconds(position)
                            },
                            ProgressCycles.importBranch(importId, decision),
                        ),
                    ),
                    origin = Origin.IMPORT,
                )
            }
            positions.forEach { repository.receive(it.bytes()) }
            repository.state().pendingOperationIds.size shouldBe 2
            repository.receive(titleDeclaration.bytes())
            repository.receive(itemDeclaration.bytes())
            repository.state().registers.getValue(field).candidates.size shouldBe 2
            f.scalar("SELECT ${f.progressColumn} FROM ${f.itemTable}") shouldBe "0"
            repository.finish(historyOnly.copy(importSourceId = "e".repeat(64)))
            repository.state().registers.getValue(field).candidates.map {
                (it.value as Value.PositionValue).position.toString()
            }.toSet() shouldBe if (stack == Stack.MANGA) {
                setOf(Position.Pages(13).toString(), Position.Pages(27).toString())
            } else {
                setOf(Position.Milliseconds(13).toString(), Position.Milliseconds(27).toString())
            }
            f.scalar("SELECT ${f.progressColumn} FROM ${f.itemTable}") shouldBe "0"
        }
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `oversized backup category is rejected before durable work and category opt out remains usable`(stack: Stack) =
        runBlocking<Unit> {
            SyncSqliteFixture(stack).use { f ->
                f.seedCategory(10, "Existing local", 0)
                val repository = f.repository()
                val invalid = source(stack).copy(
                    categoriesPresent = true,
                    categories = listOf(BackupImportCategory(1, "x".repeat(4097), 0)),
                    titles = source(stack).titles.map { it.copy(categories = listOf(1), includeCategories = true) },
                )
                runCatching { repository.previewBackupImport(invalid) { true } }.isFailure shouldBe true
                repository.backupImportJobs() shouldBe emptyList()
                repository.localIncorporationJobs() shouldBe emptyList()
                repository.outbox() shouldBe emptyList()
                f.scalar("SELECT name FROM category WHERE id=10") shouldBe "Existing local"
                repository.finish(
                    invalid.copy(
                        categories = emptyList(),
                        categoriesPresent = false,
                        titles = invalid.titles.map { it.copy(includeCategories = false) },
                    ),
                )
                f.scalar("SELECT COUNT(*) FROM category WHERE length(name)>4096") shouldBe "0"
                f.scalar("SELECT favorite FROM ${f.titleTable} WHERE remote_url='/title'") shouldBe "1"
                f.scalar("SELECT ${f.progressColumn} FROM ${f.itemTable} WHERE remote_url='/child'") shouldBe "27"
                repository.backupImportJobs().none { it.status == LocalIncorporationStatus.RUNNING } shouldBe true
            }
        }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `unrepresentable backup category order cannot create a stuck job or silently truncate the collection`(
        stack: Stack,
    ) =
        runBlocking<Unit> {
            SyncSqliteFixture(stack).use { f ->
                f.seedCategory(10, "Existing local", 0)
                val repository = f.repository()
                val invalid = source(stack).copy(
                    categoriesPresent = true,
                    categories = (1L..257L).map { BackupImportCategory(it, "Backup category $it", it) },
                )
                runCatching { repository.previewBackupImport(invalid) { true } }.isFailure shouldBe true
                repository.backupImportJobs() shouldBe emptyList()
                repository.localIncorporationJobs() shouldBe emptyList()
                repository.outbox() shouldBe emptyList()
                f.scalar("SELECT COUNT(*) FROM category WHERE id>0") shouldBe "1"
                repository.finish(
                    invalid.copy(
                        categories = emptyList(),
                        categoriesPresent = false,
                        titles = invalid.titles.map { it.copy(includeCategories = false) },
                    ),
                )
                f.scalar("SELECT COUNT(*) FROM category WHERE name LIKE 'Backup category %'") shouldBe "0"
                f.scalar("SELECT name FROM category WHERE id=10") shouldBe "Existing local"
                f.scalar("SELECT favorite FROM ${f.titleTable} WHERE remote_url='/title'") shouldBe "1"
                repository.backupImportJobs().none { it.status == LocalIncorporationStatus.RUNNING } shouldBe true
            }
        }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `unrepresentable local bootstrap order is rejected before either importer creates work`(stack: Stack) =
        runBlocking<Unit> {
            SyncSqliteFixture(stack).use { f ->
                for (category in 1L..257L) f.seedCategory(category, "Local category $category", category)
                val repository = f.repository()
                runCatching { repository.previewBackupImport(source(stack)) { true } }.isFailure shouldBe true
                repository.backupImportJobs() shouldBe emptyList()
                repository.localIncorporationJobs() shouldBe emptyList()
                repository.outbox() shouldBe emptyList()
                f.scalar("SELECT COUNT(*) FROM category WHERE id>0") shouldBe "257"
                f.scalar("SELECT COUNT(*) FROM ${f.titleTable}") shouldBe "0"
            }
        }

    @Test
    fun `cyclic backup season edges are rejected before durable work and history only remains usable`() =
        runBlocking<Unit> {
            SyncSqliteFixture(Stack.ANIME).use { f ->
                val (currentTitle, currentItem) = f.seed("/current", "/current-item", 91)
                f.execute("UPDATE anime SET favorite=1 WHERE id=$currentTitle")
                f.execute("UPDATE episode SET user_last_second_seen=13 WHERE id=$currentItem")
                val repository = f.repository()
                val cyclic = source(Stack.ANIME).let { original ->
                    original.copy(
                        seasonsPresent = true,
                        titles = listOf(
                            original.titles.single().copy(
                                parent = BackupImportEdition(81, "/other"),
                                seasonNumber = "1",
                            ),
                            BackupImportTitle(
                                81,
                                "/other",
                                "Other season",
                                true,
                                emptyList(),
                                emptyList(),
                                parent = BackupImportEdition(81, "/title"),
                                seasonNumber = "2",
                            ),
                        ),
                    )
                }
                runCatching { repository.previewBackupImport(cyclic) { true } }.isFailure shouldBe true
                repository.backupImportJobs() shouldBe emptyList()
                repository.localIncorporationJobs() shouldBe emptyList()
                repository.outbox() shouldBe emptyList()
                f.scalar("SELECT COUNT(*) FROM anime") shouldBe "1"
                val historyOnly = cyclic.copy(
                    seasonsPresent = false,
                    titles = cyclic.titles.filter { title -> title.items.any { it.historyUtcMs.isNotEmpty() } }
                        .map { title ->
                            title.copy(
                                includeFavorite = false,
                                includeCategories = false,
                                includeSeason = false,
                                items = title.items.map { it.copy(includeProgress = false) },
                            )
                        },
                )
                repository.finish(historyOnly)
                repository.state().organization.registers.keys.none {
                    it.kind == Field.SEASON_PARENT || it.kind == Field.SEASON_ORDER
                } shouldBe true
                f.scalar("SELECT favorite FROM anime WHERE id=$currentTitle") shouldBe "1"
                f.scalar("SELECT user_last_second_seen FROM episode WHERE id=$currentItem") shouldBe "13"
                repository.state().history.eligibleActivities.values.map { it.occurredAtUtcMs } shouldBe listOf(UTC)
                repository.backupImportJobs().none { it.status == LocalIncorporationStatus.RUNNING } shouldBe true
            }
        }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `oversized current title metadata cannot hide exact matched local progress from the backup preview`(
        stack: Stack,
    ) =
        runBlocking<Unit> { assertUnsupportedLocalMetadata(stack, titleMetadata = true) }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `oversized current child metadata cannot hide exact matched local progress from the backup preview`(
        stack: Stack,
    ) =
        runBlocking<Unit> { assertUnsupportedLocalMetadata(stack, titleMetadata = false) }

    private suspend fun assertUnsupportedLocalMetadata(stack: Stack, titleMetadata: Boolean) {
        SyncSqliteFixture(stack).use { f ->
            val (title, item) = f.seed("/title", "/child", 81)
            f.execute("UPDATE ${f.titleTable} SET favorite=0 WHERE id=$title")
            f.execute("UPDATE ${f.itemTable} SET ${f.progressColumn}=31, user_bookmark=1 WHERE id=$item")
            if (titleMetadata) {
                f.execute("UPDATE ${f.titleTable} SET remote_title='${"x".repeat(4097)}' WHERE id=$title")
            } else {
                f.execute("UPDATE ${f.itemTable} SET remote_name='${"x".repeat(4097)}' WHERE id=$item")
            }
            val dateColumn = if (stack == Stack.MANGA) "last_read" else "last_seen"
            val extraColumns = if (stack == Stack.MANGA) ", time_read" else ""
            val extraValues = if (stack == Stack.MANGA) ", 19" else ""
            f.execute(
                "INSERT INTO ${f.historyTable} (${f.itemTable}_id, $dateColumn$extraColumns) " +
                    "VALUES ($item, ${UTC - 1000}$extraValues)",
            )
            val beforeHistory = f.rows("SELECT * FROM ${f.historyTable}", if (stack == Stack.MANGA) 4 else 3)
            val repository = f.repository()
            val failure = runCatching { repository.previewBackupImport(source(stack)) { true } }.exceptionOrNull()
            (failure as? BackupImportConstraintException)?.constraint shouldBe BackupImportConstraint.LOCAL_ORGANIZATION
            repository.backupImportJobs() shouldBe emptyList()
            repository.localIncorporationJobs() shouldBe emptyList()
            repository.outbox() shouldBe emptyList()
            f.scalar("SELECT favorite FROM ${f.titleTable} WHERE id=$title") shouldBe "0"
            f.scalar("SELECT ${f.progressColumn} FROM ${f.itemTable} WHERE id=$item") shouldBe "31"
            f.scalar("SELECT user_bookmark FROM ${f.itemTable} WHERE id=$item") shouldBe "1"
            f.rows("SELECT * FROM ${f.historyTable}", if (stack == Stack.MANGA) 4 else 3) shouldBe beforeHistory
            if (titleMetadata) {
                f.execute("UPDATE ${f.titleTable} SET remote_title='Repaired title' WHERE id=$title")
            } else {
                f.execute("UPDATE ${f.itemTable} SET remote_name='Repaired child' WHERE id=$item")
            }
            repository.finish(source(stack))
            f.scalar("SELECT favorite FROM ${f.titleTable} WHERE id=$title") shouldBe "0"
            f.scalar("SELECT ${f.progressColumn} FROM ${f.itemTable} WHERE id=$item") shouldBe "31"
            val field = FieldRef(Field.FAVORITE, EditionKey("review", stack, 81, "/title").id)
            repository.state().registers.getValue(field).candidates.map { it.value }.toSet() shouldBe
                setOf(Value.BooleanValue(true), Value.BooleanValue(false))
            repository.state().history.eligibleActivities.values.map { it.occurredAtUtcMs }.toSet() shouldBe
                setOf(UTC - 1000, UTC)
            if (stack == Stack.MANGA) f.scalar("SELECT time_read FROM history") shouldBe "19"
        }
    }

    private fun source(stack: Stack) = BackupImportSource(
        "d".repeat(64),
        stack,
        listOf(
            BackupImportTitle(
                81,
                "/title",
                "Ambiguous name",
                true,
                listOf(BackupImportItem("/child", "Same item", true, true, 27, historyUtcMs = listOf(UTC))),
                emptyList(),
            ),
        ),
        emptyList(),
        categoriesPresent = false,
        seasonsPresent = false,
    )

    private fun SyncSqliteFixture.repository(device: String = "reviewer"): SyncPersistence = if (stack == Stack.MANGA) {
        MangaSyncRepository(requireNotNull(mangaHandler), SyncScope("review", "epoch", device))
    } else {
        AnimeSyncRepository(requireNotNull(animeHandler), SyncScope("review", "epoch", device))
    }

    private suspend fun SyncPersistence.finish(source: BackupImportSource) =
        finish(startBackupImport(previewBackupImport(source) { true }) { true })

    private suspend fun SyncPersistence.finish(initial: LocalIncorporationJob): LocalIncorporationJob {
        var job = initial
        var attempts = 0
        while (job.status == LocalIncorporationStatus.RUNNING) {
            check(attempts++ < 100) { "Import did not advance" }
            job = resumeBackupImport(job.jobId, 1) { true }
        }
        job.status shouldBe LocalIncorporationStatus.COMPLETE
        return job
    }

    private companion object {
        const val UTC = 1_777_222_333_444L
    }
}
