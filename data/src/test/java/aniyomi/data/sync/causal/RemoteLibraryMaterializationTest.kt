package aniyomi.data.sync.causal

import aniyomi.domain.sync.causal.AliasEdition
import aniyomi.domain.sync.causal.BackupImportItem
import aniyomi.domain.sync.causal.BackupImportSource
import aniyomi.domain.sync.causal.BackupImportTitle
import aniyomi.domain.sync.causal.ClearHistory
import aniyomi.domain.sync.causal.CreateCategory
import aniyomi.domain.sync.causal.DeclareEdition
import aniyomi.domain.sync.causal.DeclareItem
import aniyomi.domain.sync.causal.EditCategory
import aniyomi.domain.sync.causal.EditionKey
import aniyomi.domain.sync.causal.Field
import aniyomi.domain.sync.causal.FieldRef
import aniyomi.domain.sync.causal.HistoryScope
import aniyomi.domain.sync.causal.ItemKey
import aniyomi.domain.sync.causal.LocalIncorporationStatus
import aniyomi.domain.sync.causal.Payload
import aniyomi.domain.sync.causal.PersistencePoint
import aniyomi.domain.sync.causal.RecordActivity
import aniyomi.domain.sync.causal.RemoteLibraryMaterialization
import aniyomi.domain.sync.causal.SetBookmark
import aniyomi.domain.sync.causal.SetCompletion
import aniyomi.domain.sync.causal.SetFavorite
import aniyomi.domain.sync.causal.SetMembership
import aniyomi.domain.sync.causal.SimulatedReplica
import aniyomi.domain.sync.causal.Stack
import aniyomi.domain.sync.causal.SyncPersistence
import aniyomi.domain.sync.causal.SyncScope
import aniyomi.domain.sync.causal.Value
import io.kotest.matchers.shouldBe
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource
import tachiyomi.data.items.chapter.ChapterRepositoryImpl
import tachiyomi.data.items.episode.EpisodeRepositoryImpl
import tachiyomi.domain.items.chapter.model.Chapter
import tachiyomi.domain.items.episode.model.Episode

class RemoteLibraryMaterializationTest {
    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `empty approval admits later remote editions in durable sparse batches without authoring`(stack: Stack) =
        runBlocking<Unit> {
            val original = SyncSqliteFixture(stack)
            try {
                val repository = original.repository()
                repository.approveEmpty()
                repository.materializeRemoteLibrary(1) { true } shouldBe RemoteLibraryMaterialization(0, true)
                val remote = SimulatedReplica("collection", stack, "epoch", "remote")
                repository.receiveTitle(remote, "/first")
                repository.receiveTitle(remote, "/second")
                repository.materializeRemoteLibrary(1) { true } shouldBe RemoteLibraryMaterialization(1, false)
                original.scalar("SELECT count(*) FROM ${original.titleTable}") shouldBe "1"
                original.rows("SELECT device_id,next_sequence FROM sync_scope", 2) shouldBe
                    listOf(listOf("phone", "1"))
                original.closeConnection()

                SyncSqliteFixture(stack, original.directory, create = false).use { reopened ->
                    val current = reopened.repository()
                    current.materializeRemoteLibrary(1) { true } shouldBe RemoteLibraryMaterialization(1, true)
                    reopened.scalar("SELECT count(*) FROM ${reopened.titleTable} WHERE favorite=1") shouldBe "2"
                    reopened.scalar("SELECT count(*) FROM ${reopened.itemTable}") shouldBe "2"
                    reopened.scalar("SELECT count(*) FROM ${reopened.itemTable} WHERE ${reopened.completionColumn}=1")
                        .shouldBe("2")
                    val revision = reopened.scalar("SELECT revision FROM sync_incorporation_clock")
                    current.materializeRemoteLibrary(1) { true } shouldBe RemoteLibraryMaterialization(0, true)
                    reopened.repository().materializeRemoteLibrary(32) { true } shouldBe
                        RemoteLibraryMaterialization(0, true)
                    reopened.scalar("SELECT revision FROM sync_incorporation_clock") shouldBe revision
                    reopened.rows("SELECT device_id,next_sequence FROM sync_scope", 2) shouldBe
                        listOf(listOf("phone", "1"))
                    current.outbox() shouldBe emptyList()
                    current.state() shouldBe remote.state
                    reopened.scalar("SELECT count(*) FROM sync_event") shouldBe remote.operations.size.toString()
                    reopened.scalar("PRAGMA integrity_check") shouldBe "ok"
                    reopened.scalar("PRAGMA foreign_key_check") shouldBe null
                }
            } finally {
                original.close()
            }
        }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `approved occupied receivers add only new remote editions and never publish unrelated local catalog`(
        stack: Stack,
    ) = runBlocking<Unit> {
        SyncSqliteFixture(stack).use { fixture ->
            val repository = fixture.repository()
            repository.approveEmpty()
            val remote = SimulatedReplica("collection", stack, "epoch", "remote")
            repository.receiveTitle(remote, "/first")
            repository.materializeRemoteLibrary(32) { true }.complete shouldBe true
            val (local, _) = fixture.seed("/local-catalog")
            repository.receiveTitle(remote, "/second")
            repository.materializeRemoteLibrary(32) { true } shouldBe RemoteLibraryMaterialization(1, true)
            fixture.scalar("SELECT favorite FROM ${fixture.titleTable} WHERE id=$local") shouldBe "0"
            fixture.scalar("SELECT count(*) FROM ${fixture.titleTable} WHERE favorite=1") shouldBe "2"
            fixture.scalar("SELECT count(*) FROM sync_binding WHERE entity_kind='edition'") shouldBe "2"
            repository.outbox() shouldBe emptyList()
            fixture.scalar("SELECT count(*) FROM sync_event") shouldBe remote.operations.size.toString()
        }
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `intact unbound catalog collisions require review without overwriting their rows`(stack: Stack) =
        runBlocking<Unit> {
            SyncSqliteFixture(stack).use { fixture ->
                val repository = fixture.repository()
                repository.approveEmpty()
                val (local, localItem) = fixture.seed("/collision", "/local-item")
                fixture.execute("UPDATE ${fixture.itemTable} SET user_bookmark=1 WHERE id=$localItem")
                val remote = SimulatedReplica("collection", stack, "epoch", "remote")
                repository.receiveTitle(remote, "/collision")
                repository.materializeRemoteLibrary(32) { true } shouldBe
                    RemoteLibraryMaterialization(0, false, requiresReview = true)
                fixture.scalar("SELECT count(*) FROM ${fixture.titleTable}") shouldBe "1"
                fixture.scalar("SELECT favorite FROM ${fixture.titleTable} WHERE id=$local") shouldBe "0"
                fixture.scalar("SELECT count(*) FROM sync_binding") shouldBe "0"
                fixture.rows("SELECT device_id,next_sequence FROM sync_scope", 2) shouldBe
                    listOf(listOf("phone", "1"))
                fixture.scalar("SELECT count(*) FROM ${fixture.itemTable} WHERE remote_url='/local-item'") shouldBe "1"
                repository.outbox() shouldBe emptyList()
            }
        }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `stale bindings and receipts cannot recreate a previously materialized title`(stack: Stack) =
        runBlocking<Unit> {
            SyncSqliteFixture(stack).use { fixture ->
                val repository = fixture.repository()
                repository.approveEmpty()
                val remote = SimulatedReplica("collection", stack, "epoch", "remote")
                val (edition, _) = repository.receiveTitle(remote, "/removed")
                repository.materializeRemoteLibrary(32) { true }.complete shouldBe true
                fixture.execute("DELETE FROM ${fixture.itemTable}")
                fixture.execute("DELETE FROM ${fixture.titleTable}")
                repository.receive(remote, SetFavorite(edition.id, false))
                repository.materializeRemoteLibrary(32) { true }.requiresReview shouldBe true
                fixture.execute("DELETE FROM sync_binding")
                fixture.repository().materializeRemoteLibrary(32) { true }.requiresReview shouldBe true
                fixture.scalar("SELECT count(*) FROM ${fixture.titleTable}") shouldBe "0"
                repository.outbox() shouldBe emptyList()
            }
        }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `legacy remote incorporation gains read only writer metadata before exporting or reattaching children`(
        stack: Stack,
    ) = runBlocking<Unit> {
        val original = SyncSqliteFixture(stack)
        try {
            val repository = original.repository()
            val remote = SimulatedReplica("collection", stack, "epoch", "remote")
            val (edition, item) = repository.receiveTitle(remote, "/legacy")
            val job = repository.startLocalIncorporation(repository.previewLocalIncorporation { true }) { true }
            repository.resumeLocalIncorporation(job.jobId, 32) { true }.status shouldBe
                LocalIncorporationStatus.COMPLETE
            original.scalar("SELECT count(*) FROM sync_scope") shouldBe "0"
            original.closeConnection()
            SyncSqliteFixture(stack, original.directory, create = false).use { reopened ->
                val current = reopened.repository()
                current.materializeRemoteLibrary(32) { true } shouldBe RemoteLibraryMaterialization(0, true)
                reopened.rows("SELECT device_id,next_sequence FROM sync_scope", 2) shouldBe
                    listOf(listOf("phone", "1"))
                val title = requireNotNull(reopened.scalar("SELECT id FROM ${reopened.titleTable}")).toLong()
                val child = requireNotNull(reopened.scalar("SELECT id FROM ${reopened.itemTable}")).toLong()
                reopened.refreshCatalog(title, child, "/replacement")
                current.receive(remote, SetBookmark(edition.id, item.id, true))
                while (!current.prepareReviewedBackupProjection(128) {}) { }
                reopened.detachedContent(title) shouldBe listOf(
                    DetachedCatalogContent(title, "/personal", "Personal child", true, true, 0, false, null),
                )
                reopened.refreshCatalog(title, null, "/personal")
                val parent = if (stack == Stack.MANGA) "manga_id" else "anime_id"
                reopened.rows(
                    "SELECT ${reopened.completionColumn},user_bookmark FROM ${reopened.itemTable} " +
                        "WHERE $parent=$title AND remote_url='/personal'",
                    2,
                ) shouldBe listOf(listOf("1", "1"))
                reopened.rows("SELECT device_id,next_sequence FROM sync_scope", 2) shouldBe
                    listOf(listOf("phone", "1"))
                current.outbox() shouldBe emptyList()
                reopened.scalar("SELECT count(*) FROM sync_event") shouldBe remote.operations.size.toString()
                reopened.scalar("SELECT count(*) FROM ${reopened.historyTable}") shouldBe "0"
            }
        } finally {
            original.close()
        }
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `foreign scopes and missing approval never materialize received editions`(stack: Stack) = runBlocking<Unit> {
        SyncSqliteFixture(stack).use { fixture ->
            val repository = fixture.repository()
            val remote = SimulatedReplica("collection", stack, "epoch", "remote")
            repository.receiveTitle(remote, "/first")
            repository.materializeRemoteLibrary(32) { true }.requiresReview shouldBe true
            val initial = repository.startLocalIncorporation(repository.previewLocalIncorporation { true }) { true }
            repository.resumeLocalIncorporation(initial.jobId, 32) { true }.status shouldBe
                LocalIncorporationStatus.COMPLETE
            for (scope in listOf(SyncScope("foreign", "epoch", "phone"), SyncScope("collection", "new", "phone"))) {
                runCatching { fixture.repository(scope).materializeRemoteLibrary(32) { true } }
                    .isFailure shouldBe true
            }
            fixture.scalar("SELECT count(*) FROM ${fixture.titleTable}") shouldBe "1"
            repository.outbox() shouldBe emptyList()
        }
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `unconfirmed privacy work and unfinished backup imports keep materialization pending`(stack: Stack) =
        runBlocking<Unit> {
            SyncSqliteFixture(stack).use { fixture ->
                val repository = fixture.repository()
                repository.approveEmpty()
                val remote = SimulatedReplica("collection", stack, "epoch", "remote")
                repository.receiveTitle(remote, "/remote")
                repository.author(ClearHistory(HistoryScope()))
                val pending = repository.outbox()
                repository.materializeRemoteLibrary(32) { true } shouldBe RemoteLibraryMaterialization(0, false)
                repository.outbox() shouldBe pending
                fixture.scalar("SELECT count(*) FROM ${fixture.titleTable}") shouldBe "0"
            }
            SyncSqliteFixture(stack).use { fixture ->
                val repository = fixture.repository()
                repository.approveEmpty()
                val source = BackupImportSource(
                    "a".repeat(64),
                    stack,
                    listOf(
                        BackupImportTitle(
                            1,
                            "/backup",
                            "Backup",
                            true,
                            listOf(BackupImportItem("/child", "Child", true, false, 0)),
                            emptyList(),
                        ),
                    ),
                    emptyList(),
                )
                val pending = repository.startBackupImport(repository.previewBackupImport(source) { true }) { true }
                val remote = SimulatedReplica("collection", stack, "epoch", "remote")
                repository.receiveTitle(remote, "/remote")
                repository.materializeRemoteLibrary(32) { true } shouldBe RemoteLibraryMaterialization(0, false)
                fixture.scalar("SELECT count(*) FROM ${fixture.titleTable}") shouldBe "0"
                repository.outbox() shouldBe emptyList()
                repository.resumeBackupImport(pending.jobId, 1) { true }.status shouldBe
                    LocalIncorporationStatus.STALE
                val reviewed = source.copy(importSourceId = "b".repeat(64), titles = emptyList())
                repository.startBackupImport(repository.previewBackupImport(reviewed) { true }) { true }
                    .status shouldBe LocalIncorporationStatus.COMPLETE
                repository.materializeRemoteLibrary(32) { true } shouldBe RemoteLibraryMaterialization(1, true)
                repository.backupImportJobs().single { it.jobId == pending.jobId }.status shouldBe
                    LocalIncorporationStatus.STALE
                fixture.scalar("SELECT count(*) FROM ${fixture.titleTable} WHERE remote_url='/backup'") shouldBe "0"
                repository.outbox() shouldBe emptyList()
            }
        }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `expired authority rolls back the current batch and reopening retains only its committed prefix`(
        stack: Stack,
    ) = runBlocking<Unit> {
        SyncSqliteFixture(stack).use { fixture ->
            val repository = fixture.repository()
            repository.approveEmpty()
            val remote = SimulatedReplica("collection", stack, "epoch", "remote")
            repository.receiveTitle(remote, "/first")
            repository.receiveTitle(remote, "/second")
            repository.materializeRemoteLibrary(1) { true }.applied shouldBe 1
            var current = true
            val interrupted = fixture.repository(failpoint = {
                if (it == PersistencePoint.PROJECTION) current = false
            })
            runCatching { interrupted.materializeRemoteLibrary(32) { current } }.isFailure shouldBe true
            fixture.scalar("SELECT count(*) FROM ${fixture.titleTable}") shouldBe "1"
            fixture.repository().materializeRemoteLibrary(32) { true } shouldBe RemoteLibraryMaterialization(1, true)
            runCatching { repository.materializeRemoteLibrary(32) { false } }.isFailure shouldBe true
            fixture.scalar("SELECT count(*) FROM ${fixture.titleTable}") shouldBe "2"
            repository.outbox() shouldBe emptyList()
            fixture.scalar("PRAGMA foreign_key_check") shouldBe null
        }
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `history barriers and detached catalog children remain excluded during later edition materialization`(
        stack: Stack,
    ) = runBlocking<Unit> {
        SyncSqliteFixture(stack).use { fixture ->
            val repository = fixture.repository()
            repository.approveEmpty()
            val remote = SimulatedReplica("collection", stack, "epoch", "remote")
            val (edition, item) = repository.receiveTitle(remote, "/first")
            val cycle = remote.state.itemCycles.getValue(item.id)
            repository.receive(
                remote,
                RecordActivity("activity", item, cycle, 1_790_000_000_000L, 0, emptySet(), "Title", "Item"),
            )
            repository.receive(remote, ClearHistory(HistoryScope(editionId = edition.id)))
            repository.materializeRemoteLibrary(32) { true }.complete shouldBe true
            fixture.scalar("SELECT count(*) FROM ${fixture.historyTable}") shouldBe "0"
            val title = requireNotNull(fixture.scalar("SELECT id FROM ${fixture.titleTable}")).toLong()
            val child = requireNotNull(fixture.scalar("SELECT id FROM ${fixture.itemTable}")).toLong()
            fixture.refreshCatalog(title, child, "/replacement")
            repository.receive(remote, SetBookmark(edition.id, item.id, true))
            repository.receiveTitle(remote, "/second")
            repository.materializeRemoteLibrary(32) { true } shouldBe RemoteLibraryMaterialization(1, true)
            val parent = if (stack == Stack.MANGA) "manga_id" else "anime_id"
            fixture.scalar("SELECT count(*) FROM ${fixture.itemTable} WHERE $parent=$title AND remote_url='/personal'")
                .shouldBe("0")
            fixture.scalar(
                "SELECT count(*) FROM sync_binding WHERE entity_kind='item' " +
                    "AND stable_id='${item.id}' AND local_id IS NULL",
            ) shouldBe "1"
            while (!repository.prepareReviewedBackupProjection(128) {}) { }
            fixture.detachedContent(title) shouldBe listOf(
                DetachedCatalogContent(title, "/personal", "Personal child", true, true, 0, false, null),
            )
            repository.state().history.barriers.keys shouldBe remote.state.history.barriers.keys
            fixture.scalar("SELECT count(*) FROM ${fixture.historyTable}") shouldBe "0"
            repository.outbox() shouldBe emptyList()
            fixture.refreshCatalog(title, null, "/personal")
            while (!repository.prepareReviewedBackupProjection(128) {}) { }
            repository.reconcileCatalogProjection(setOf(title)) { true }
            fixture.rows(
                "SELECT ${fixture.completionColumn},user_bookmark FROM ${fixture.itemTable} " +
                    "WHERE $parent=$title AND remote_url='/personal'",
                2,
            ) shouldBe listOf(listOf("1", "1"))
            fixture.scalar("SELECT count(*) FROM ${fixture.historyTable}") shouldBe "0"
            fixture.scalar("SELECT count(*) FROM sync_event") shouldBe remote.operations.size.toString()
            repository.outbox() shouldBe emptyList()
        }
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `distinct source identities joined by a remote alias require review before physical materialization`(
        stack: Stack,
    ) = runBlocking<Unit> {
        SyncSqliteFixture(stack).use { fixture ->
            val repository = fixture.repository()
            repository.approveEmpty()
            val remote = SimulatedReplica("collection", stack, "epoch", "remote")
            val (first, _) = repository.receiveTitle(remote, "/first")
            val (second, _) = repository.receiveTitle(remote, "/second")
            repository.receive(remote, AliasEdition(first, second, "reviewed-alias"))
            repository.materializeRemoteLibrary(32) { true }.requiresReview shouldBe true
            fixture.scalar("SELECT count(*) FROM ${fixture.titleTable}") shouldBe "0"
            repository.outbox() shouldBe emptyList()
        }
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `a new edition with disputed category metadata cannot silently choose a category name`(stack: Stack) =
        runBlocking<Unit> {
            SyncSqliteFixture(stack).use { fixture ->
                val repository = fixture.repository()
                repository.approveEmpty()
                val remote = SimulatedReplica("collection", stack, "epoch", "remote")
                repository.receive(remote, CreateCategory("category", "Original"))
                val concurrent = SimulatedReplica("collection", stack, "epoch", "other")
                remote.operations.forEach(concurrent::receive)
                repository.receive(remote, EditCategory("category", "First"))
                repository.receive(concurrent.author(EditCategory("category", "Second")).bytes())
                val (edition, _) = repository.receiveTitle(remote, "/first")
                repository.receive(remote, SetMembership(edition.id, "category", true))
                val categories = fixture.rows("SELECT id,name,sort FROM category WHERE id>0 ORDER BY id", 3)
                val bindings = repository.categoryBindings()
                val nameField = FieldRef(Field.CATEGORY_NAME, categoryId = "category")
                val names = repository.state().organization.registers.getValue(nameField)
                repository.materializeRemoteLibrary(32) { true } shouldBe
                    RemoteLibraryMaterialization(0, false, requiresReview = true)
                fixture.scalar("SELECT count(*) FROM ${fixture.titleTable}") shouldBe "0"
                fixture.rows("SELECT id,name,sort FROM category WHERE id>0 ORDER BY id", 3) shouldBe categories
                repository.categoryBindings() shouldBe bindings
                repository.state().organization.categoryConflicts.keys shouldBe setOf("category")
                repository.state().organization.registers.getValue(nameField) shouldBe names
                names.candidates.map { (it.value as Value.TextValue).value }.toSet()
                    .containsAll(setOf("First", "Second")) shouldBe true
                repository.outbox() shouldBe emptyList()
            }
        }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `another account cannot materialize rows through an otherwise approved scope`(stack: Stack) =
        runBlocking<Unit> {
            SyncSqliteFixture(stack).use { fixture ->
                val repository = fixture.repository()
                repository.approveEmpty()
                val remote = SimulatedReplica("collection", stack, "epoch", "remote")
                repository.receiveTitle(remote, "/first")
                fixture.execute("INSERT INTO sync_delivery_owner VALUES(1,'owner','collection')")
                val foreign: SyncPersistence = if (stack == Stack.MANGA) {
                    MangaSyncRepository(
                        requireNotNull(fixture.mangaHandler),
                        repository.scope,
                        controlAccountId = "other",
                    )
                } else {
                    AnimeSyncRepository(
                        requireNotNull(fixture.animeHandler),
                        repository.scope,
                        controlAccountId = "other",
                    )
                }
                runCatching { foreign.materializeRemoteLibrary(32) { true } }.isFailure shouldBe true
                fixture.scalar("SELECT count(*) FROM ${fixture.titleTable}") shouldBe "0"
                repository.outbox() shouldBe emptyList()
            }
        }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `materialized remote titles start uninitialized with zero addition and fetch timestamps`(stack: Stack) =
        runBlocking<Unit> {
            SyncSqliteFixture(stack).use { fixture ->
                val repository = fixture.repository()
                repository.approveEmpty()
                val remote = SimulatedReplica("collection", stack, "epoch", "remote")
                repository.receiveTitle(remote, "/stub")

                repository.materializeRemoteLibrary(32) { true } shouldBe RemoteLibraryMaterialization(1, true)

                fixture.rows(
                    "SELECT favorite, state_initialized FROM ${fixture.titleTable}",
                    2,
                ) shouldBe listOf(listOf("1", "0"))
                (fixture.scalar("SELECT date_added FROM ${fixture.titleTable}")!!.toLong() > 0L) shouldBe true
                fixture.rows(
                    "SELECT ${fixture.completionColumn}, state_date_fetch, remote_date_upload " +
                        "FROM ${fixture.itemTable}",
                    3,
                ) shouldBe listOf(listOf("1", "0", "0"))
                repository.outbox() shouldBe emptyList()
            }
        }

    private suspend fun SyncPersistence.approveEmpty() {
        val job = startLocalIncorporation(previewLocalIncorporation { true }) { true }
        job.status shouldBe LocalIncorporationStatus.COMPLETE
        job.total shouldBe 0
        job.automaticRestore shouldBe true
    }

    private suspend fun SyncSqliteFixture.refreshCatalog(title: Long, removed: Long?, url: String) {
        if (stack == Stack.MANGA) {
            ChapterRepositoryImpl(requireNotNull(mangaHandler)).syncChapters(
                listOf(Chapter.create().copy(mangaId = title, url = url, name = "Catalog child")),
                emptyList(),
                listOfNotNull(removed),
            )
        } else {
            EpisodeRepositoryImpl(requireNotNull(animeHandler)).syncEpisodes(
                listOf(Episode.create().copy(animeId = title, url = url, name = "Catalog child")),
                emptyList(),
                listOfNotNull(removed),
            )
        }
    }

    private suspend fun SyncSqliteFixture.detachedContent(title: Long) = if (stack == Stack.MANGA) {
        requireNotNull(mangaHandler).await(inTransaction = true) { detachedCausalCatalogContent(listOf(title)) }
    } else {
        requireNotNull(animeHandler).await(inTransaction = true) { detachedCausalCatalogContent(listOf(title)) }
    }

    private suspend fun SyncPersistence.receive(remote: SimulatedReplica, payload: Payload) =
        receive(remote.author(payload).bytes())

    private suspend fun SyncPersistence.receiveTitle(remote: SimulatedReplica, url: String): Pair<EditionKey, ItemKey> {
        val edition = EditionKey(scope.collectionId, remote.stack, 1, url)
        val item = ItemKey(edition.id, "/personal")
        receive(remote, DeclareEdition(edition, "Remote $url", "Source"))
        receive(remote, DeclareItem(item, "Personal child"))
        receive(remote, DeclareItem(ItemKey(edition.id, "/intact"), "Intact catalog child"))
        receive(remote, SetFavorite(edition.id, true))
        receive(remote, SetCompletion(edition.id, item.id, remote.state.itemCycles.getValue(item.id), true, true))
        return edition to item
    }
}
