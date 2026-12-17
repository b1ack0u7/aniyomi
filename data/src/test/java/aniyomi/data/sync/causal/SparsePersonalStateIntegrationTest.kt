package aniyomi.data.sync.causal

import aniyomi.domain.sync.causal.BackupImportItem
import aniyomi.domain.sync.causal.BackupImportSource
import aniyomi.domain.sync.causal.BackupImportTitle
import aniyomi.domain.sync.causal.DeclareEdition
import aniyomi.domain.sync.causal.DeclareItem
import aniyomi.domain.sync.causal.EditionKey
import aniyomi.domain.sync.causal.Field
import aniyomi.domain.sync.causal.FieldRef
import aniyomi.domain.sync.causal.ImportDecision
import aniyomi.domain.sync.causal.ItemKey
import aniyomi.domain.sync.causal.LocalIncorporationStatus
import aniyomi.domain.sync.causal.Origin
import aniyomi.domain.sync.causal.Position
import aniyomi.domain.sync.causal.ProgressCycles
import aniyomi.domain.sync.causal.SetFavorite
import aniyomi.domain.sync.causal.SimulatedReplica
import aniyomi.domain.sync.causal.Stack
import aniyomi.domain.sync.causal.SyncPersistence
import aniyomi.domain.sync.causal.SyncReducer
import aniyomi.domain.sync.causal.Value
import io.kotest.matchers.shouldBe
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource

class SparsePersonalStateIntegrationTest {
    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `incorporation publishes only personal children while keeping the complete local catalogue`(stack: Stack) =
        runBlocking<Unit> {
            SyncSqliteFixture(stack).use { fixture ->
                val (title, first) = fixture.seed(itemUrl = "/item-0")
                fixture.addItems(title, 200)
                fixture.execute("UPDATE ${fixture.titleTable} SET favorite=1")
                fixture.execute("UPDATE ${fixture.itemTable} SET ${fixture.completionColumn}=1 WHERE id=$first")
                fixture.execute("UPDATE ${fixture.itemTable} SET user_bookmark=1 WHERE remote_url='/item-1'")
                fixture.execute(
                    "UPDATE ${fixture.itemTable} SET ${fixture.progressColumn}=17 WHERE remote_url='/item-2'",
                )
                val repository = fixture.repository()
                repository.incorporate()
                val outgoing = repository.outbox()
                outgoing.mapNotNull { it.operation.payload as? DeclareItem }.size shouldBe 3
                val fields = outgoing.mapNotNull { (it.operation.payload as? ImportDecision)?.field }
                fields.count { it.kind == Field.COMPLETION } shouldBe 1
                fields.count { it.kind == Field.BOOKMARK } shouldBe 1
                fields.count { it.kind == Field.POSITION } shouldBe 1
                fields.count { it.kind == Field.FILLER } shouldBe 0
                fixture.scalar("SELECT COUNT(*) FROM ${fixture.itemTable}") shouldBe "200"
                fixture.scalar("SELECT COUNT(*) FROM sync_binding WHERE entity_kind='item'") shouldBe "3"
                repository.previewLocalIncorporation { true }.entries.single().incorporated shouldBe true
                val original = outgoing.map { it.hash }
                repository.incorporate()
                repository.outbox().map { it.hash } shouldBe original
            }
        }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `reviewed backup defaults remain local and do not publish an untouched catalogue`(stack: Stack) =
        runBlocking<Unit> {
            SyncSqliteFixture(stack).use { fixture ->
                val repository = fixture.repository()
                repository.restore(backup(stack, 100))
                fixture.scalar("SELECT COUNT(*) FROM ${fixture.itemTable}") shouldBe "100"
                repository.outbox().any { it.operation.payload is DeclareItem } shouldBe false
                repository.outbox().mapNotNull { (it.operation.payload as? ImportDecision)?.field }
                    .any { it.itemId != null } shouldBe false
                fixture.scalar("SELECT COUNT(*) FROM sync_binding WHERE entity_kind='item'") shouldBe "0"
                val hashes = repository.outbox().map { it.hash }
                repository.restore(backup(stack, 100))
                repository.outbox().map { it.hash } shouldBe hashes
            }
        }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `reviewed backup unread and zero retain their contradiction to a positive local baseline`(stack: Stack) =
        runBlocking<Unit> {
            SyncSqliteFixture(stack).use { fixture ->
                val (_, child) = fixture.seed("/backup", "/item-0", 1)
                fixture.execute(
                    "UPDATE ${fixture.itemTable} SET ${fixture.completionColumn}=1, " +
                        "${fixture.progressColumn}=19 WHERE id=$child",
                )
                val repository = fixture.repository()
                repository.restore(backup(stack, 1))
                val fields = repository.outbox().mapNotNull { it.operation.payload as? ImportDecision }
                fields.filter { it.field?.kind == Field.COMPLETION }.map { it.choice }.toSet() shouldBe
                    setOf(Value.BooleanValue(true), Value.BooleanValue(false))
                fields.filter { it.field?.kind == Field.POSITION }.map {
                    when (val position = (it.choice as Value.PositionValue).position) {
                        is Position.Pages -> position.pageIndex
                        is Position.Milliseconds -> position.positionMs
                    }
                }.toSet() shouldBe setOf(0L, 19L)
                fixture.scalar("SELECT ${fixture.completionColumn} FROM ${fixture.itemTable}") shouldBe "1"
                fixture.scalar("SELECT ${fixture.progressColumn} FROM ${fixture.itemTable}") shouldBe "19"
            }
        }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `remote legacy declarations and default imports do not recreate an untouched catalogue`(stack: Stack) =
        runBlocking<Unit> {
            SyncSqliteFixture(stack).use { fixture ->
                val writer = SimulatedReplica("collection", stack, "epoch", "remote")
                val edition = EditionKey("collection", stack, 1, "/remote")
                writer.author(DeclareEdition(edition, "Remote", "Source"))
                writer.author(SetFavorite(edition.id, true))
                repeat(100) { index ->
                    val child = ItemKey(edition.id, "/item-$index")
                    writer.author(DeclareItem(child, "Item $index"))
                    val cycle = aniyomi.domain.sync.causal.CycleRef(
                        ProgressCycles.editionRoot("collection", stack, edition.id),
                        "placeholder",
                    ).let { it.copy(itemCycleId = ProgressCycles.itemRoot(it.editionCycleId, child.id)) }
                    writer.author(
                        ImportDecision(
                            "a".repeat(64),
                            "read-$index",
                            emptySet(),
                            FieldRef(Field.COMPLETION, edition.id, child.id, cycle = cycle),
                            Value.BooleanValue(index == 0),
                        ),
                        origin = Origin.IMPORT,
                    )
                }
                val repository = fixture.repository()
                writer.operations.forEach { repository.receive(it.bytes()) }
                repository.incorporate()
                fixture.scalar("SELECT COUNT(*) FROM ${fixture.titleTable}") shouldBe "1"
                fixture.scalar("SELECT COUNT(*) FROM ${fixture.itemTable}") shouldBe "1"
                fixture.scalar("SELECT ${fixture.completionColumn} FROM ${fixture.itemTable}") shouldBe "1"
                repository.outbox() shouldBe emptyList()
                repository.state() shouldBe SyncReducer.reduce(writer.operations.map { it.operation })
            }
        }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `persisted legacy plans retain their full catalogue and exact outbox prefix on resume`(stack: Stack) =
        runBlocking<Unit> {
            SyncSqliteFixture(stack).use { fixture ->
                val (title, _) = fixture.seed(itemUrl = "/item-0")
                fixture.addItems(title, 3)
                fixture.execute("UPDATE ${fixture.titleTable} SET favorite=1")
                val repository = fixture.repository()
                val started = repository.startLocalIncorporation(repository.previewLocalIncorporation { true }) { true }
                val plan = Json.decodeFromString<IncorporationPlan>(
                    requireNotNull(
                        fixture.scalar("SELECT plan FROM sync_incorporation_job WHERE job_id='${started.jobId}'"),
                    ),
                )
                plan.sparseItems shouldBe true
                val legacyItems = fixture.rows(
                    "SELECT id, remote_url, remote_name FROM ${fixture.itemTable} ORDER BY id",
                    3,
                ).map { row ->
                    IncorporationLocalItem(
                        requireNotNull(row[0]).toLong(),
                        requireNotNull(row[1]),
                        requireNotNull(row[2]),
                        false,
                        false,
                        0,
                        if (stack == Stack.ANIME) false else null,
                    )
                }
                val legacy = plan.copy(
                    sparseItems = false,
                    snapshots = plan.snapshots.map {
                        it.copy(title = it.title.copy(items = legacyItems, fieldMask = null))
                    },
                )
                val encoded = Json.encodeToString(legacy).replace("'", "''")
                fixture.execute("UPDATE sync_incorporation_job SET plan='$encoded' WHERE job_id='${started.jobId}'")
                var job = repository.resumeLocalIncorporation(started.jobId, 1) { true }
                val original = repository.outbox().map { it.hash }
                while (job.status == LocalIncorporationStatus.RUNNING) {
                    job = repository.resumeLocalIncorporation(job.jobId, 1) { true }
                }
                repository.outbox().take(original.size).map { it.hash } shouldBe original
                repository.outbox().mapNotNull { it.operation.payload as? DeclareItem }.size shouldBe 3
                repository.outbox().mapNotNull { (it.operation.payload as? ImportDecision)?.field }
                    .count { it.kind == Field.COMPLETION } shouldBe 3
            }
        }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `detached backup state remains durable without recreating a catalogue child`(stack: Stack) =
        runBlocking<Unit> {
            SyncSqliteFixture(stack).use { fixture ->
                val source = backup(stack, 1).let { original ->
                    original.copy(
                        titles = original.titles.map { title ->
                            title.copy(items = title.items.map { it.copy(catalogAvailable = false) })
                        },
                    )
                }
                val decoded = Json.decodeFromString<BackupImportSource>(Json.encodeToString(source))
                decoded.titles.single().items.single().catalogAvailable shouldBe false
                val repository = fixture.repository()
                repository.restore(decoded)
                fixture.scalar("SELECT COUNT(*) FROM ${fixture.itemTable}") shouldBe "0"
                fixture.scalar("SELECT COUNT(*) FROM sync_binding WHERE entity_kind='item'") shouldBe "0"
                fixture.scalar("SELECT COUNT(*) FROM catalog_personal_state") shouldBe "0"
                val incoming = repository.outbox()
                incoming.mapNotNull { it.operation.payload as? DeclareItem }.size shouldBe 1
                incoming.mapNotNull { it.operation.payload as? ImportDecision }.filter {
                    it.field?.kind == Field.COMPLETION
                }.map { it.choice } shouldBe listOf(Value.BooleanValue(false))
                incoming.mapNotNull { it.operation.payload as? ImportDecision }.filter {
                    it.field?.kind == Field.POSITION
                }.map { (it.choice as Value.PositionValue).position } shouldBe listOf(
                    if (stack == Stack.MANGA) Position.Pages(0) else Position.Milliseconds(0),
                )
                val hashes = incoming.map { it.hash }
                fixture.closeConnection()
                SyncSqliteFixture(stack, fixture.directory, create = false).use { reopened ->
                    val restored = reopened.repository()
                    restored.outbox().map { it.hash } shouldBe hashes
                    restored.restore(decoded)
                    restored.outbox().map { it.hash } shouldBe hashes
                    reopened.scalar("SELECT COUNT(*) FROM ${reopened.itemTable}") shouldBe "0"
                    val attached = decoded.copy(
                        titles = decoded.titles.map { title ->
                            title.copy(items = title.items.map { it.copy(catalogAvailable = true) })
                        },
                    )
                    restored.restore(attached)
                    reopened.scalar("SELECT COUNT(*) FROM ${reopened.itemTable}") shouldBe "1"
                    reopened.scalar("SELECT ${reopened.completionColumn} FROM ${reopened.itemTable}") shouldBe "0"
                    reopened.scalar("SELECT ${reopened.progressColumn} FROM ${reopened.itemTable}") shouldBe "0"
                }
            }
        }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `legacy backup item defaults to an available local catalogue`(stack: Stack) = runBlocking<Unit> {
        val original = backup(stack, 1)
        val wire = Json.encodeToString(original)
        wire.contains("catalogAvailable") shouldBe false
        val decoded = Json.decodeFromString<BackupImportSource>(wire)
        decoded.titles.single().items.single().catalogAvailable shouldBe true
        SyncSqliteFixture(stack).use { fixture ->
            fixture.repository().restore(decoded)
            fixture.scalar("SELECT COUNT(*) FROM ${fixture.itemTable}") shouldBe "1"
        }
    }

    private fun backup(stack: Stack, count: Int) = BackupImportSource(
        "a".repeat(64),
        stack,
        listOf(
            BackupImportTitle(
                1,
                "/backup",
                "Backup",
                true,
                List(count) { index -> BackupImportItem("/item-$index", "Item $index", false, false, 0) },
                emptyList(),
            ),
        ),
        emptyList(),
    )

    private suspend fun SyncPersistence.incorporate() {
        var job = startLocalIncorporation(previewLocalIncorporation { true }) { true }
        while (job.status == LocalIncorporationStatus.RUNNING) job = resumeLocalIncorporation(job.jobId, 1) { true }
        job.status shouldBe LocalIncorporationStatus.COMPLETE
    }

    private suspend fun SyncPersistence.restore(source: BackupImportSource) {
        var job = startBackupImport(previewBackupImport(source) { true }) { true }
        while (job.status == LocalIncorporationStatus.RUNNING) job = resumeBackupImport(job.jobId, 1) { true }
        job.status shouldBe LocalIncorporationStatus.COMPLETE
    }

    private suspend fun SyncSqliteFixture.addItems(title: Long, count: Int) {
        for (index in 1 until count) {
            if (stack == Stack.MANGA) {
                execute(
                    "INSERT INTO chapter(manga_id,remote_url,remote_name,user_read,user_bookmark," +
                        "user_last_page_read,remote_chapter_number,remote_source_order," +
                        "state_date_fetch,remote_date_upload) " +
                        "VALUES($title,'/item-$index','Item $index',0,0,0,-1,$index,0,0)",
                )
            } else {
                execute(
                    "INSERT INTO episode(anime_id,remote_url,remote_name,user_seen,user_bookmark," +
                        "user_last_second_seen,remote_total_seconds,remote_episode_number,remote_source_order," +
                        "state_date_fetch,remote_date_upload,user_fillermark) " +
                        "VALUES($title,'/item-$index','Item $index',0,0,0,0,-1,$index,0,0,0)",
                )
            }
        }
    }
}
