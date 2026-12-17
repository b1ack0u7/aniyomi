package aniyomi.data.sync.causal

import aniyomi.domain.sync.causal.Advance
import aniyomi.domain.sync.causal.ClearHistory
import aniyomi.domain.sync.causal.CreateCategory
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
import aniyomi.domain.sync.causal.LocalIncorporationPreview
import aniyomi.domain.sync.causal.LocalIncorporationStatus
import aniyomi.domain.sync.causal.Origin
import aniyomi.domain.sync.causal.Position
import aniyomi.domain.sync.causal.ProgressCycles
import aniyomi.domain.sync.causal.RecordActivity
import aniyomi.domain.sync.causal.SetCategoryOrder
import aniyomi.domain.sync.causal.SetFavorite
import aniyomi.domain.sync.causal.SimulatedReplica
import aniyomi.domain.sync.causal.Stack
import aniyomi.domain.sync.causal.SyncDisplayValue
import aniyomi.domain.sync.causal.SyncPersistence
import aniyomi.domain.sync.causal.Value
import io.kotest.matchers.shouldBe
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource

class LocalIncorporationAdversarialTest {
    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `incorporating received titles does not publish categories already projected by sync`(stack: Stack) =
        runBlocking<Unit> {
            SyncSqliteFixture(stack).use { f ->
                val repository = f.repository()
                val remote = SimulatedReplica("collection", stack, "epoch", "source-writer")
                val title = EditionKey("collection", stack, 71, "/remote")
                listOf(
                    CreateCategory("first", "First"),
                    CreateCategory("second", "Second"),
                    DeclareEdition(title, "Remote title", "Source"),
                    SetFavorite(title.id, true),
                ).forEach { repository.receive(remote.author(it).bytes()) }
                f.scalar("SELECT COUNT(*) FROM category WHERE id > 0") shouldBe "2"
                f.scalar("SELECT COUNT(*) FROM ${f.titleTable} WHERE favorite = 1") shouldBe "0"
                val before = repository.state().appliedOperationIds

                val preview = repository.previewLocalIncorporation { true }
                preview.canRestoreAutomatically shouldBe true
                repository.finish(preview)

                f.scalar("SELECT COUNT(*) FROM ${f.titleTable} WHERE favorite = 1") shouldBe "1"
                repository.state().appliedOperationIds shouldBe before
                repository.outbox() shouldBe emptyList()
            }
        }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `incorporation retains a local category and its reviewed order beside received categories`(stack: Stack) =
        runBlocking<Unit> {
            SyncSqliteFixture(stack).use { f ->
                val repository = f.repository()
                val remote = SimulatedReplica("collection", stack, "epoch", "source-writer")
                repository.receive(remote.author(CreateCategory("shared", "Shared")).bytes())
                repository.receive(remote.author(SetCategoryOrder(listOf("shared"))).bytes())
                f.seedCategory(42L, "Personal", order = -1L)

                val preview = repository.previewLocalIncorporation { true }
                preview.canRestoreAutomatically shouldBe false
                repository.finish(preview)

                val personal = preview.categoryIdentities.getValue(42L)
                val payloads = repository.outbox().map { it.operation.payload }
                payloads.filterIsInstance<CreateCategory>() shouldBe listOf(CreateCategory(personal, "Personal"))
                val decisions = payloads.filterIsInstance<ImportDecision>()
                decisions.map { it.field?.kind } shouldBe listOf(Field.CATEGORY_ORDER)
                decisions.single().choice shouldBe Value.IdsValue(listOf(personal, "shared"))
            }
        }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `partial shared order leaves projected rows unchanged and still admits a later local reorder`(stack: Stack) =
        runBlocking<Unit> {
            SyncSqliteFixture(stack).use { f ->
                val repository = f.repository()
                val remote = SimulatedReplica("collection", stack, "epoch", "source-writer")
                for (name in listOf("First", "Second", "Third")) {
                    repository.receive(remote.author(CreateCategory(name.lowercase(), name)).bytes())
                }
                val full = remote.author(SetCategoryOrder(listOf("first", "second", "third")))
                repository.receive(full.bytes())
                val partial = remote.author(SetCategoryOrder(listOf("first")), setOf(full.operation.operationId))
                repository.receive(partial.bytes())
                f.scalar("SELECT sort FROM category WHERE name = 'Second'") shouldBe "1"

                repository.finish()
                repository.outbox() shouldBe emptyList()

                f.execute("UPDATE category SET sort = 3 WHERE name = 'Second'")
                repository.finish()

                val decision = repository.outbox().single().operation.payload as ImportDecision
                decision.field?.kind shouldBe Field.CATEGORY_ORDER
                decision.choice shouldBe Value.IdsValue(listOf("first", "third", "second"))
            }
        }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `homonymous categories collapse 1-to-1 preserving local presentation and stay separate when ambiguous`(
        stack: Stack,
    ) =
        runBlocking<Unit> {
            SyncSqliteFixture(stack).use { f ->
                val (title, _) = f.seed(source = 71)
                f.execute("UPDATE ${f.titleTable} SET favorite=1")
                f.seedCategory(10, "Same name", flags = 77, hidden = true)
                f.execute("INSERT INTO ${f.membershipTable} (${f.titleTable}_id,category_id) VALUES($title,10)")
                val remote = SimulatedReplica("collection", stack, "epoch", "tablet")
                val repository = f.repository()
                repository.receive(remote.author(CreateCategory("remote-category", "Same name")).bytes())
                val preview = repository.previewLocalIncorporation { true }
                preview.categoryIdentities.getValue(10L) shouldBe "remote-category"
                repository.finish(preview)
                repository.state().organization.aliases shouldBe emptyMap()
                f.scalar("SELECT COUNT(*) FROM category WHERE name='Same name'") shouldBe "1"
                f.scalar("SELECT flags || ':' || hidden FROM category WHERE id=10") shouldBe "77:1"
                val bindings = repository.categoryBindings()
                bindings.getValue("remote-category") shouldBe 10L
                bindings.values.filterNotNull().toSet() shouldBe setOf(10L)
                f.scalar("SELECT category_id FROM ${f.membershipTable} WHERE ${f.titleTable}_id=$title") shouldBe "10"
            }

            // Ambiguous homonymous categories (two remote categories with the same name) remain separate.
            SyncSqliteFixture(stack).use { f ->
                val (title, _) = f.seed(source = 71)
                f.execute("UPDATE ${f.titleTable} SET favorite=1")
                f.seedCategory(10, "Same name", flags = 77, hidden = true)
                f.execute("INSERT INTO ${f.membershipTable} (${f.titleTable}_id,category_id) VALUES($title,10)")
                val remote = SimulatedReplica("collection", stack, "epoch", "tablet")
                val repository = f.repository()
                repository.receive(remote.author(CreateCategory("remote-cat-1", "Same name")).bytes())
                repository.receive(remote.author(CreateCategory("remote-cat-2", "Same name")).bytes())
                val preview = repository.previewLocalIncorporation { true }
                preview.categoryAssociations.isNotEmpty() shouldBe true
                repository.finish(preview)
                repository.state().organization.aliases shouldBe emptyMap()
                f.scalar("SELECT COUNT(*) FROM category WHERE name='Same name'") shouldBe "3"
                f.scalar("SELECT flags || ':' || hidden FROM category WHERE id=10") shouldBe "77:1"
                val bindings = repository.categoryBindings()
                (bindings.getValue("remote-cat-1") == 10L) shouldBe false
                (bindings.getValue("remote-cat-2") == 10L) shouldBe false
                bindings.values.filterNotNull().toSet().size shouldBe 3
                f.scalar("SELECT category_id FROM ${f.membershipTable} WHERE ${f.titleTable}_id=$title") shouldBe "10"
            }
        }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `repreview after completed incorporation never imports legacy values again`(stack: Stack) = runBlocking<Unit> {
        SyncSqliteFixture(stack).use { f ->
            f.seed(source = 71)
            f.execute("UPDATE ${f.titleTable} SET favorite=1")
            f.seedCategory(10, "Independent")
            val repository = f.repository()
            repository.finish()
            val outbox = repository.outbox()
            val candidates = repository.state()
            repository.finish()
            repository.outbox() shouldBe outbox
            repository.state() shouldBe candidates
            f.scalar("SELECT COUNT(*) FROM category WHERE name='Independent'") shouldBe "1"
        }
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `incoming event between batches invalidates authorization for the unprocessed suffix`(stack: Stack) =
        runBlocking<Unit> {
            SyncSqliteFixture(stack).use { f ->
                f.seed("/one", source = 71)
                f.seed("/two", source = 71)
                f.execute("UPDATE ${f.titleTable} SET favorite=1")
                val repository = f.repository()
                val started = repository.startLocalIncorporation(repository.previewLocalIncorporation { true }) { true }
                val first = repository.resumeLocalIncorporation(started.jobId, 1) { true }
                first.completed shouldBe 1
                first.status shouldBe LocalIncorporationStatus.RUNNING
                val remote = SimulatedReplica("collection", stack, "epoch", "tablet")
                repository.receive(
                    remote.author(DeclareEdition(EditionKey("collection", stack, 71, "/remote"), "Remote", "Source"))
                        .bytes(),
                )
                val before = repository.outbox()
                val result = runCatching { repository.resumeLocalIncorporation(started.jobId, 1) { true } }
                (result.isFailure || result.getOrThrow().status == LocalIncorporationStatus.STALE) shouldBe true
                repository.localIncorporationJobs().single().completed shouldBe 1
                repository.outbox() shouldBe before
            }
        }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `binding alone is completed with declarations and personal state before success`(
        stack: Stack,
    ) = runBlocking<Unit> {
        SyncSqliteFixture(stack).use { f ->
            val (title, item) = f.seed(source = 71)
            f.execute("UPDATE ${f.titleTable} SET favorite=1")
            f.execute("UPDATE ${f.itemTable} SET user_bookmark=1, ${f.progressColumn}=23 WHERE id=$item")
            val repository = f.repository()
            val key = EditionKey("collection", stack, 71, "/title")
            val child = ItemKey(key.id, "/item")
            repository.bindEdition(key, title)
            repository.bindItem(child, item)
            repository.state().editions shouldBe emptyMap()
            repository.finish()
            repository.state().editions.containsKey(key.id) shouldBe true
            repository.state().items.containsKey(child.id) shouldBe true
            f.scalar("SELECT ${f.progressColumn} FROM ${f.itemTable} WHERE id=$item") shouldBe "23"
            f.scalar("SELECT favorite FROM ${f.titleTable} WHERE id=$title") shouldBe "1"
        }
    }

    @Test
    fun `anime legacy parent and remote parent remain alternatives after materializing shared content`() =
        runBlocking<Unit> {
            SyncSqliteFixture(Stack.ANIME).use { phone ->
                SyncSqliteFixture(Stack.ANIME).use { tablet ->
                    val (phoneParent, _) = phone.seed("/parent-A", source = 71)
                    val (phoneChild, _) = phone.seed("/season", source = 71)
                    phone.execute("UPDATE anime SET favorite=1 WHERE id=$phoneChild")
                    phone.execute("UPDATE anime SET parent_id=$phoneParent,remote_season_number=2 WHERE id=$phoneChild")
                    val remote = phone.repository()
                    remote.finish()
                    val (tabletParent, _) = tablet.seed("/parent-B", source = 71)
                    val (tabletChild, _) = tablet.seed("/season", source = 71)
                    tablet.execute("UPDATE anime SET favorite=1 WHERE id=$tabletChild")
                    tablet.execute(
                        "UPDATE anime SET parent_id=$tabletParent,remote_season_number=2 WHERE id=$tabletChild",
                    )
                    val repository = tablet.repository(
                        aniyomi.domain.sync.causal.SyncScope("collection", "epoch", "tablet"),
                    )
                    remote.outbox().forEach { repository.receive(it.bytes()) }
                    val preview = repository.previewLocalIncorporation { true }
                    preview.discrepancies.any { it.field == Field.SEASON_PARENT } shouldBe true
                    repository.finish(preview)
                    val childKey = EditionKey("collection", Stack.ANIME, 71, "/season")
                    val parentA = EditionKey("collection", Stack.ANIME, 71, "/parent-A")
                    val parentB = EditionKey("collection", Stack.ANIME, 71, "/parent-B")
                    val parentRegister = repository.state().organization.registers.getValue(
                        FieldRef(Field.SEASON_PARENT, childKey.id),
                    )
                    parentRegister.candidates.map { (it.value as Value.SeasonParentValue).parentId }.toSet() shouldBe
                        setOf(parentA.id, parentB.id)
                    (parentRegister.conflictId != null) shouldBe true
                    tablet.scalar("SELECT COUNT(*) FROM anime") shouldBe "3"
                    tablet.scalar("PRAGMA foreign_key_check") shouldBe null
                }
            }
        }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `a newly discovered child is incorporated even when its parent already has a receipt`(stack: Stack) =
        runBlocking<Unit> {
            SyncSqliteFixture(stack).use { f ->
                val (title, _) = f.seed(source = 71)
                f.execute("UPDATE ${f.titleTable} SET favorite=1")
                val repository = f.repository()
                repository.finish()
                if (stack == Stack.MANGA) {
                    f.execute(
                        "INSERT INTO chapter(manga_id,remote_url,remote_name,user_read,user_bookmark," +
                            "user_last_page_read,remote_chapter_number,remote_source_order," +
                            "state_date_fetch,remote_date_upload) " +
                            "VALUES($title,'/new-child','New child',0,1,47,-1,0,0,0)",
                    )
                } else {
                    f.execute(
                        "INSERT INTO episode(anime_id,remote_url,remote_name,user_seen,user_bookmark," +
                            "user_last_second_seen,remote_total_seconds,remote_episode_number,remote_source_order," +
                            "state_date_fetch,remote_date_upload,user_fillermark) " +
                            "VALUES($title,'/new-child','New child',0,1,47,0,-1,0,0,0,0)",
                    )
                }
                repository.finish()
                val edition = EditionKey("collection", stack, 71, "/title")
                val child = ItemKey(edition.id, "/new-child")
                repository.state().items.containsKey(child.id) shouldBe true
                f.scalar(
                    "SELECT COUNT(*) FROM sync_binding WHERE entity_kind='item' AND stable_id='${child.id}'",
                ) shouldBe
                    "1"
                repository.state().registers.getValue(FieldRef(Field.BOOKMARK, edition.id, child.id)).value shouldBe
                    Value.BooleanValue(true)
            }
        }

    @Test
    fun `a stale job after title units cannot lose the unprocessed anime season units`() = runBlocking<Unit> {
        SyncSqliteFixture(Stack.ANIME).use { f ->
            val (parent, _) = f.seed("/parent", source = 71)
            val (child, _) = f.seed("/season", source = 71)
            f.execute("UPDATE anime SET favorite=1")
            f.execute("UPDATE anime SET parent_id=$parent,remote_season_number=2 WHERE id=$child")
            val repository = f.repository()
            val started = repository.startLocalIncorporation(repository.previewLocalIncorporation { true }) { true }
            val partial = repository.resumeLocalIncorporation(started.jobId, 2) { true }
            partial.status shouldBe LocalIncorporationStatus.RUNNING
            f.execute("UPDATE anime SET remote_title='New title' WHERE id=$parent")
            repository.resumeLocalIncorporation(started.jobId, 1) { true }.status shouldBe
                LocalIncorporationStatus.STALE
            repository.finish()
            val key = EditionKey("collection", Stack.ANIME, 71, "/season")
            val parentKey = EditionKey("collection", Stack.ANIME, 71, "/parent")
            repository.state().organization.registers.getValue(FieldRef(Field.SEASON_PARENT, key.id)).value shouldBe
                Value.SeasonParentValue(parentKey.id, "2.0")
            f.scalar("SELECT parent_id FROM anime WHERE id=$child") shouldBe "$parent"
        }
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `a stale job after category units cannot lose the unprocessed manual category order`(stack: Stack) =
        runBlocking<Unit> {
            SyncSqliteFixture(stack).use { f ->
                val (title, _) = f.seed(source = 71)
                f.execute("UPDATE ${f.titleTable} SET favorite=1")
                f.seedCategory(10, "First", order = 0)
                f.seedCategory(20, "Second", order = 1)
                val repository = f.repository()
                val preview = repository.previewLocalIncorporation { true }
                val started = repository.startLocalIncorporation(preview) { true }
                val partial = repository.resumeLocalIncorporation(started.jobId, 2) { true }
                partial.status shouldBe LocalIncorporationStatus.RUNNING
                f.execute("UPDATE ${f.titleTable} SET remote_title='New title' WHERE id=$title")
                repository.resumeLocalIncorporation(started.jobId, 1) { true }.status shouldBe
                    LocalIncorporationStatus.STALE
                repository.finish()
                repository.state().organization.registers.getValue(FieldRef(Field.CATEGORY_ORDER)).value shouldBe
                    Value.IdsValue(
                        listOf(preview.categoryIdentities.getValue(10), preview.categoryIdentities.getValue(20)),
                    )
                f.scalar("SELECT sort FROM category WHERE id=10") shouldBe "0"
                f.scalar("SELECT sort FROM category WHERE id=20") shouldBe "1"
            }
        }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `stale repreview retains pending legacy values when incoming projection has changed the bound row`(
        stack: Stack,
    ) =
        runBlocking<Unit> {
            SyncSqliteFixture(stack).use { f ->
                f.seed("/one", source = 71)
                f.seed("/two", source = 71)
                f.execute("UPDATE ${f.titleTable} SET favorite=1")
                f.execute("UPDATE ${f.itemTable} SET ${f.progressColumn}=12")
                val repository = f.repository()
                val initial = repository.previewLocalIncorporation { true }
                val pending = initial.entries.last()
                val key = EditionKey("collection", stack, pending.sourceId, pending.url)
                val localId = requireNotNull(pending.localId)
                val itemId = requireNotNull(f.scalar("SELECT id FROM ${f.itemTable} WHERE ${f.titleTable}_id=$localId"))
                    .toLong()
                val item = ItemKey(key.id, "/item")
                repository.bindEdition(key, localId)
                repository.bindItem(item, itemId)
                f.scalar("SELECT favorite FROM ${f.titleTable} WHERE id=$localId") shouldBe "1"
                f.scalar("SELECT ${f.progressColumn} FROM ${f.itemTable} WHERE id=$itemId") shouldBe "12"
                val started = repository.startLocalIncorporation(repository.previewLocalIncorporation { true }) { true }
                repository.resumeLocalIncorporation(started.jobId, 1) { true }.completed shouldBe 1
                val remote = SimulatedReplica("collection", stack, "epoch", "tablet")
                repository.receive(remote.author(DeclareEdition(key, "Remote name", "Source 71")).bytes())
                repository.receive(remote.author(DeclareItem(item, "Remote item")).bytes())
                repository.receive(remote.author(SetFavorite(key.id, false)).bytes())
                val titleCycle = ProgressCycles.editionRoot("collection", stack, key.id)
                val cycle = CycleRef(titleCycle, ProgressCycles.itemRoot(titleCycle, item.id))
                val position = if (stack == Stack.MANGA) Position.Pages(73) else Position.Milliseconds(73)
                repository.receive(
                    remote.author(
                        Advance(key.id, item.id, cycle, position, ProgressCycles.forwardBranch(cycle)),
                    ).bytes(),
                )
                f.scalar("SELECT favorite FROM ${f.titleTable} WHERE id=$localId") shouldBe "0"
                f.scalar("SELECT ${f.progressColumn} FROM ${f.itemTable} WHERE id=$itemId") shouldBe "73"
                repository.resumeLocalIncorporation(started.jobId, 1) { true }.status shouldBe
                    LocalIncorporationStatus.STALE
                val renewed = repository.previewLocalIncorporation { true }
                renewed.discrepancies.any {
                    it.field == Field.FAVORITE &&
                        it.localValue == SyncDisplayValue.BooleanVal(true) &&
                        SyncDisplayValue.BooleanVal(false) in it.sharedValues
                } shouldBe true
                repository.finish(renewed)
                repository.state().registers.getValue(FieldRef(Field.FAVORITE, key.id)).candidates.map {
                    it.value
                }.toSet()
                    .shouldBe(setOf(Value.BooleanValue(true), Value.BooleanValue(false)))
                val positions = repository.state().registers.values.flatMap { it.candidates }
                    .mapNotNull { (it.value as? Value.PositionValue)?.position }
                (position in positions) shouldBe true
                ((if (stack == Stack.MANGA) Position.Pages(12) else Position.Milliseconds(12)) in positions) shouldBe
                    true
            }
        }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `history barrier scrubs frozen pending plans and stale reopen never restores the erased timestamp`(
        stack: Stack,
    ) =
        runBlocking<Unit> {
            val f = SyncSqliteFixture(stack)
            var closed = false
            try {
                val (_, item) = f.seed(source = 71)
                f.execute("UPDATE ${f.titleTable} SET favorite=1")
                if (stack == Stack.MANGA) {
                    f.execute("INSERT INTO history(chapter_id,last_read,time_read) VALUES($item,987654321,7000)")
                } else {
                    f.execute("INSERT INTO anime_history(episode_id,last_seen) VALUES($item,987654321)")
                }
                val repository = f.repository()
                val started = repository.startLocalIncorporation(repository.previewLocalIncorporation { true }) { true }
                f.scalar("SELECT group_concat(plan) FROM sync_incorporation_job")!!.contains("987654321") shouldBe true
                val remote = SimulatedReplica("collection", stack, "epoch", "tablet")
                val clear = remote.author(ClearHistory(HistoryScope()))
                repository.receive(clear.bytes())
                f.scalar("SELECT group_concat(plan) FROM sync_incorporation_job")!!.contains("987654321") shouldBe false
                repository.resumeLocalIncorporation(started.jobId, 1) { true }.status shouldBe
                    LocalIncorporationStatus.STALE
                f.closeConnection()
                closed = true
                SyncSqliteFixture(stack, f.directory, create = false).use { reopened ->
                    val next = reopened.repository()
                    next.finish()
                    reopened.scalar("SELECT COUNT(*) FROM ${reopened.historyTable}") shouldBe "0"
                    next.state().history.eligibleActivities shouldBe emptyMap()
                    next.state().history.barriers.keys shouldBe setOf(clear.operation.operationId)
                    reopened.scalar(
                        "SELECT group_concat(plan) FROM sync_incorporation_job",
                    )!!.contains("987654321") shouldBe
                        false
                    next.outbox().any { stored -> stored.bytes().decodeToString().contains("987654321") } shouldBe false
                }
            } finally {
                if (!closed) f.closeConnection()
                f.directory.toFile().deleteRecursively()
            }
        }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `stale before the first category unit preserves its unbound identity through a new preview`(stack: Stack) =
        runBlocking<Unit> {
            SyncSqliteFixture(stack).use { f ->
                val (title, _) = f.seed(source = 71)
                f.execute("UPDATE ${f.titleTable} SET favorite=1")
                f.seedCategory(10, "Independent category")
                val repository = f.repository()
                val initial = repository.previewLocalIncorporation { true }
                val categoryIdentity = initial.categoryIdentities.getValue(10)
                val started = repository.startLocalIncorporation(initial) { true }
                f.execute("UPDATE ${f.titleTable} SET remote_title='Changed after preview' WHERE id=$title")
                repository.resumeLocalIncorporation(started.jobId, 1) { true }.status shouldBe
                    LocalIncorporationStatus.STALE
                val renewed = repository.previewLocalIncorporation { true }
                renewed.categoryIdentities.getValue(10) shouldBe categoryIdentity
                repository.finish(renewed)
                repository.categoryBindings().getValue(categoryIdentity) shouldBe 10L
                f.scalar("SELECT COUNT(*) FROM category WHERE name='Independent category'") shouldBe "1"
                repository.state().organization.aliases shouldBe emptyMap()
            }
        }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `completed receipts cannot discard newly reviewed local values after a stale preview`(stack: Stack) =
        runBlocking<Unit> {
            SyncSqliteFixture(stack).use { f ->
                val (title, child) = f.seed(source = 71)
                f.execute("UPDATE ${f.titleTable} SET favorite=1 WHERE id=$title")
                f.execute("UPDATE ${f.itemTable} SET user_bookmark=1,${f.progressColumn}=4 WHERE id=$child")
                val repository = f.repository()
                repository.finish()
                val key = EditionKey("collection", stack, 71, "/title")
                val item = ItemKey(key.id, "/item")
                val original = repository.state()
                val outbox = repository.outbox()
                val outdated = repository.previewLocalIncorporation { true }
                f.execute("UPDATE ${f.titleTable} SET favorite=0 WHERE id=$title")
                f.execute("UPDATE ${f.itemTable} SET user_bookmark=0,${f.progressColumn}=9 WHERE id=$child")
                runCatching { repository.startLocalIncorporation(outdated) { true } }.isFailure shouldBe true
                repository.outbox() shouldBe outbox
                repository.localIncorporationJobs().size shouldBe 1
                val renewed = repository.previewLocalIncorporation { true }
                renewed.discrepancies.any { it.field == Field.FAVORITE } shouldBe true
                renewed.discrepancies.any { it.field == Field.BOOKMARK } shouldBe true
                repository.finish(renewed)
                val state = repository.state()
                state.registers.getValue(FieldRef(Field.FAVORITE, key.id)).candidates.map { it.value }.toSet() shouldBe
                    setOf(Value.BooleanValue(true), Value.BooleanValue(false))
                state.registers.getValue(FieldRef(Field.BOOKMARK, key.id, item.id)).candidates.map { it.value }.toSet()
                    .shouldBe(setOf(Value.BooleanValue(true), Value.BooleanValue(false)))
                val oldProgress = original.registers.filterKeys { it.kind == Field.POSITION && it.itemId == item.id }
                    .values.single()
                val progress = state.registers.filterKeys { it.kind == Field.POSITION && it.itemId == item.id }
                    .values.single()
                val firstPosition = if (stack == Stack.MANGA) Position.Pages(4) else Position.Milliseconds(4)
                val nextPosition = if (stack == Stack.MANGA) Position.Pages(9) else Position.Milliseconds(9)
                progress.candidates.map { (it.value as Value.PositionValue).position }.toSet() shouldBe
                    setOf(firstPosition, nextPosition)
                progress.provenance.containsAll(oldProgress.provenance) shouldBe true
                f.scalar("SELECT favorite FROM ${f.titleTable} WHERE id=$title") shouldBe "0"
                f.scalar("SELECT user_bookmark FROM ${f.itemTable} WHERE id=$child") shouldBe "0"
                f.scalar("SELECT ${f.progressColumn} FROM ${f.itemTable} WHERE id=$child") shouldBe "9"
            }
        }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `completed category receipt cannot discard a newly reviewed name`(stack: Stack) = runBlocking<Unit> {
        SyncSqliteFixture(stack).use { f ->
            f.seed(source = 71)
            f.execute("UPDATE ${f.titleTable} SET favorite=1")
            f.seedCategory(10, "Before")
            val repository = f.repository()
            repository.finish()
            val category = repository.categoryBindings().entries.single { it.value == 10L }.key
            val old = repository.previewLocalIncorporation { true }
            f.execute("UPDATE category SET name='After' WHERE id=10")
            runCatching { repository.startLocalIncorporation(old) { true } }.isFailure shouldBe true
            val renewed = repository.previewLocalIncorporation { true }
            renewed.categories.any { it.stableId == category && it.name == "After" } shouldBe true
            repository.finish(renewed)
            val names = repository.state().organization.registers.getValue(
                FieldRef(Field.CATEGORY_NAME, categoryId = category),
            )
            names.candidates.map { it.value }.toSet() shouldBe
                setOf(Value.TextValue("Before"), Value.TextValue("After"))
            (names.conflictId != null) shouldBe true
            f.scalar("SELECT name FROM category WHERE id=10") shouldBe "After"
            f.scalar("SELECT COUNT(*) FROM category WHERE id>0") shouldBe "1"
        }
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `completed item receipt cannot discard new legacy history or turn it into a live activity`(stack: Stack) =
        runBlocking<Unit> {
            SyncSqliteFixture(stack).use { f ->
                val (_, item) = f.seed(source = 71)
                f.execute("UPDATE ${f.titleTable} SET favorite=1")
                val timestampColumn = if (stack == Stack.MANGA) "last_read" else "last_seen"
                if (stack == Stack.MANGA) {
                    f.execute("INSERT INTO history(chapter_id,last_read,time_read) VALUES($item,100,7000)")
                } else {
                    f.execute("INSERT INTO anime_history(episode_id,last_seen) VALUES($item,100)")
                }
                val repository = f.repository()
                repository.finish()
                val original = repository.state().history.eligibleActivities.values.single()
                original.occurredAtUtcMs shouldBe 100L
                val old = repository.previewLocalIncorporation { true }
                f.execute("UPDATE ${f.historyTable} SET $timestampColumn=200")
                runCatching { repository.startLocalIncorporation(old) { true } }.isFailure shouldBe true
                repository.finish()
                val activities = repository.state().history.eligibleActivities.values
                activities.map { it.occurredAtUtcMs }.toSet() shouldBe setOf(100L, 200L)
                activities.first { it.occurredAtUtcMs == 100L }.provenance shouldBe original.provenance
                val outbox = repository.outbox()
                outbox.any { it.operation.payload is RecordActivity } shouldBe false
                val imported = outbox.single {
                    (it.operation.payload as? ImportDecision)?.activity?.occurredAtUtcMs == 200L
                }
                imported.operation.origin shouldBe Origin.IMPORT
                (imported.operation.payload as ImportDecision).recoverHistory shouldBe false
                f.scalar("SELECT $timestampColumn FROM ${f.historyTable}") shouldBe "200"
                if (stack == Stack.MANGA) f.scalar("SELECT time_read FROM history") shouldBe "7000"
            }
        }

    private suspend fun SyncPersistence.finish(
        preview: LocalIncorporationPreview? = null,
    ): LocalIncorporationJob {
        val observed = preview ?: previewLocalIncorporation { true }
        var job = startLocalIncorporation(observed) { true }
        while (job.status == LocalIncorporationStatus.RUNNING) {
            job = resumeLocalIncorporation(job.jobId, 1) { true }
        }
        job.status shouldBe LocalIncorporationStatus.COMPLETE
        return job
    }
}
