package aniyomi.data.sync.causal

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
import aniyomi.domain.sync.causal.PersistencePoint
import aniyomi.domain.sync.causal.ProgressCycles
import aniyomi.domain.sync.causal.RecordActivity
import aniyomi.domain.sync.causal.SetCompletion
import aniyomi.domain.sync.causal.SetFavorite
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

class LocalIncorporationTest {
    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `existing libraries combine exact keys and preserve contradictory legacy candidates`(stack: Stack) =
        runBlocking<Unit> {
            SyncSqliteFixture(stack).use { phone ->
                SyncSqliteFixture(stack).use { tablet ->
                    val (sharedPhone, itemPhone) = phone.seed("/shared", "/part", 41)
                    val (phoneOnly, _) = phone.seed("/phone-only", "/part", 41)
                    phone.execute("UPDATE ${phone.titleTable} SET favorite=1")
                    phone.execute(
                        "UPDATE ${phone.itemTable} SET ${phone.completionColumn}=1, " +
                            "user_bookmark=1, ${phone.progressColumn}=73 WHERE id=$itemPhone",
                    )
                    val remote = phone.repository()
                    remote.finish()
                    val (sharedTablet, itemTablet) = tablet.seed("/shared", "/part", 41)
                    tablet.seed("/tablet-only", "/part", 41)
                    tablet.seed("/shared", "/part", 42)
                    tablet.execute("UPDATE ${tablet.titleTable} SET favorite=1 WHERE id!=$sharedTablet")
                    tablet.execute("UPDATE ${tablet.itemTable} SET ${tablet.progressColumn}=12 WHERE id=$itemTablet")
                    val local = tablet.repository(SyncScope("collection", "epoch", "tablet"))
                    remote.outbox().forEach { local.receive(it.bytes()) }
                    val preview = local.previewLocalIncorporation { true }
                    preview.canRestoreAutomatically shouldBe false
                    preview.entries.map { it.sourceId to it.url }.toSet() shouldBe setOf(
                        41L to "/shared",
                        41L to "/phone-only",
                        41L to "/tablet-only",
                        42L to "/shared",
                    )
                    preview.entries.count { it.matching } shouldBe 1
                    preview.discrepancies.isNotEmpty() shouldBe true
                    local.finish(preview = preview)
                    val key = EditionKey("collection", stack, 41, "/shared")
                    val child = ItemKey(key.id, "/part")
                    val state = local.state()
                    state.registers.getValue(FieldRef(Field.FAVORITE, editionId = key.id)).candidates
                        .map { it.value }.toSet() shouldBe setOf(Value.BooleanValue(false), Value.BooleanValue(true))
                    state.registers.getValue(FieldRef(Field.BOOKMARK, editionId = key.id, itemId = child.id)).candidates
                        .map { it.value }.toSet() shouldBe setOf(Value.BooleanValue(false), Value.BooleanValue(true))
                    state.registers.filterKeys { it.kind == Field.COMPLETION && it.itemId == child.id }.values
                        .single().candidates.map { it.value }.toSet() shouldBe
                        setOf(Value.BooleanValue(false), Value.BooleanValue(true))
                    state.registers.filterKeys { it.kind == Field.POSITION && it.itemId == child.id }.values
                        .single().candidates.size shouldBe 2
                    tablet.scalar("SELECT COUNT(*) FROM ${tablet.titleTable}") shouldBe "4"
                    tablet.scalar("SELECT COUNT(*) FROM ${tablet.itemTable}") shouldBe "3"
                    tablet.scalar(
                        "SELECT ${tablet.progressColumn} FROM ${tablet.itemTable} WHERE id=$itemTablet",
                    ) shouldBe "12"
                    tablet.scalar("SELECT remote_title FROM ${tablet.titleTable} WHERE remote_url='/phone-only'")
                        .isNullOrBlank() shouldBe false
                    local.outbox().any { it.operation.payload is RecordActivity } shouldBe false
                    phone.scalar("SELECT id FROM ${phone.titleTable} WHERE id=$sharedPhone") shouldBe "$sharedPhone"
                    phone.scalar("SELECT id FROM ${phone.titleTable} WHERE id=$phoneOnly") shouldBe "$phoneOnly"
                    tablet.scalar("PRAGMA integrity_check") shouldBe "ok"
                    tablet.scalar("PRAGMA foreign_key_check") shouldBe null
                }
            }
        }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `sparse suppression clears only the selected edition and preserves unrelated legacy history`(stack: Stack) =
        runBlocking<Unit> {
            SyncSqliteFixture(stack).use { fixture ->
                val (_, clearItem) = fixture.seed("/clear", "/same", 1)
                val (_, keepItem) = fixture.seed("/keep", "/same", 2)
                fixture.execute("UPDATE ${fixture.titleTable} SET favorite=1")
                if (stack == Stack.MANGA) {
                    fixture.execute(
                        "INSERT INTO history(chapter_id,last_read,time_read) " +
                            "VALUES($clearItem,100,0),($keepItem,200,0)",
                    )
                } else {
                    fixture.execute(
                        "INSERT INTO anime_history(episode_id,last_seen) VALUES($clearItem,100),($keepItem,200)",
                    )
                }
                val edition = EditionKey("collection", stack, 1, "/clear")
                val remote = SimulatedReplica("collection", stack, "epoch", "remote")
                remote.author(aniyomi.domain.sync.causal.DeclareEdition(edition, "Clear", "Source"))
                remote.author(ClearHistory(HistoryScope(edition.id)))
                val repository = fixture.repository()
                remote.operations.forEach { repository.receive(it.bytes()) }
                repository.finish()
                fixture.scalar("SELECT COUNT(*) FROM ${fixture.historyTable}") shouldBe "1"
                val foreignKey = if (stack == Stack.MANGA) "chapter_id" else "episode_id"
                fixture.scalar("SELECT $foreignKey FROM ${fixture.historyTable}") shouldBe keepItem.toString()
                repository.state().history.eligibleActivities.values.single().occurredAtUtcMs shouldBe 200L
                fixture.scalar("SELECT COUNT(*) FROM sync_binding WHERE entity_kind='item'") shouldBe "1"
            }
        }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `native sparse history suppression cannot erase a row owned by another profile`(stack: Stack) =
        runBlocking<Unit> {
            SyncSqliteFixture(stack).use { fixture ->
                val (title, item) = fixture.seed()
                if (stack == Stack.MANGA) {
                    fixture.execute("INSERT INTO history(chapter_id,last_read,time_read) VALUES($item,100,0)")
                } else {
                    fixture.execute("INSERT INTO anime_history(episode_id,last_seen) VALUES($item,100)")
                }
                val foreignScope = fixture.scopeRowId("foreign", "epoch")
                fixture.execute(
                    "INSERT INTO sync_binding(scope_rowid,entity_kind,stable_id,local_id," +
                        "source_id,parent_stable_id,url_fingerprint) " +
                        "VALUES($foreignScope,'edition','foreign-title',$title,1,NULL,'fingerprint')",
                )
                when (stack) {
                    Stack.MANGA -> requireNotNull(fixture.mangaHandler).await {
                        syncIncorporationQueries.suppressNativeHistory(listOf(item), "collection", "epoch")
                    }
                    Stack.ANIME -> requireNotNull(fixture.animeHandler).await {
                        syncIncorporationQueries.suppressNativeHistory(listOf(item), "collection", "epoch")
                    }
                }
                fixture.scalar("SELECT COUNT(*) FROM ${fixture.historyTable}") shouldBe "1"
            }
        }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `same child url under separate parents never merges progress`(stack: Stack) = runBlocking<Unit> {
        SyncSqliteFixture(stack).use { f ->
            val (a, x) = f.seed("/A", "/same", 53)
            val (b, y) = f.seed("/B", "/same", 53)
            f.execute("UPDATE ${f.titleTable} SET favorite=1")
            f.execute("UPDATE ${f.itemTable} SET ${f.progressColumn}=31 WHERE id=$x")
            f.execute("UPDATE ${f.itemTable} SET ${f.progressColumn}=7 WHERE id=$y")
            val repository = f.repository()
            repository.finish()
            val state = repository.state()
            state.items.size shouldBe 2
            f.scalar("SELECT ${f.progressColumn} FROM ${f.itemTable} WHERE id=$x") shouldBe "31"
            f.scalar("SELECT ${f.progressColumn} FROM ${f.itemTable} WHERE id=$y") shouldBe "7"
            f.scalar("SELECT COUNT(*) FROM ${f.titleTable} WHERE id IN ($a,$b)") shouldBe "2"
        }
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `preview rejects same identity delete and reinsert ABA without creating a job`(
        stack: Stack,
    ) = runBlocking<Unit> {
        SyncSqliteFixture(stack).use { f ->
            val (_, item) = f.seed()
            f.execute("UPDATE ${f.titleTable} SET favorite=1")
            val repository = f.repository()
            val preview = repository.previewLocalIncorporation { true }
            f.execute("CREATE TABLE same_item AS SELECT * FROM ${f.itemTable} WHERE id=$item")
            f.execute("DELETE FROM ${f.itemTable} WHERE id=$item")
            f.execute("INSERT INTO ${f.itemTable} SELECT * FROM same_item")
            f.execute("DROP TABLE same_item")
            runCatching { repository.startLocalIncorporation(preview) { true } }.isFailure shouldBe true
            repository.localIncorporationJobs() shouldBe emptyList()
            repository.outbox() shouldBe emptyList()
            f.scalar("SELECT COUNT(*) FROM sync_event") shouldBe "0"
        }
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `scope substitution and expired context cannot authorize preview or commit`(stack: Stack) = runBlocking<Unit> {
        SyncSqliteFixture(stack).use { f ->
            f.seed()
            f.execute("UPDATE ${f.titleTable} SET favorite=1")
            val repository = f.repository()
            val preview = repository.previewLocalIncorporation { true }
            runCatching { repository.previewLocalIncorporation { false } }.isFailure shouldBe true
            runCatching { repository.startLocalIncorporation(preview) { false } }.isFailure shouldBe true
            runCatching {
                repository.startLocalIncorporation(preview.copy(scope = SyncScope("another", "epoch", "phone"))) {
                    true
                }
            }.isFailure shouldBe true
            repository.localIncorporationJobs() shouldBe emptyList()
            repository.outbox() shouldBe emptyList()
        }
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `an existing eight-step batch resumes one durable step at a time`(stack: Stack) = runBlocking<Unit> {
        val f = SyncSqliteFixture(stack)
        try {
            val (partial, committed) = try {
                repeat(25) { f.seed("/title/$it") }
                f.execute("UPDATE ${f.titleTable} SET favorite=1")
                val original = f.repository()
                val started = original.startLocalIncorporation(original.previewLocalIncorporation { true }) { true }
                original.resumeLocalIncorporation(started.jobId, 8) { true } to original.outbox()
            } finally {
                f.closeConnection()
            }
            partial.completed shouldBe 8
            partial.total shouldBe 25

            SyncSqliteFixture(stack, f.directory, create = false).use { reopened ->
                val repository = reopened.repository()
                repository.localIncorporationJobs().single() shouldBe partial
                var result = partial
                while (result.status == LocalIncorporationStatus.RUNNING) {
                    val previous = result.completed
                    result = repository.resumeLocalIncorporation(partial.jobId, 1) { true }
                    result.completed shouldBe (previous + 1)
                }
                result.status shouldBe LocalIncorporationStatus.COMPLETE
                result.completed shouldBe 25
                val outbox = repository.outbox()
                outbox.take(committed.size) shouldBe committed
                outbox.map { it.operation.operationId }.toSet().size shouldBe outbox.size
                repository.resumeLocalIncorporation(partial.jobId, 1) { true } shouldBe result
                repository.outbox() shouldBe outbox
            }
        } finally {
            f.directory.toFile().deleteRecursively()
        }
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `batch failure rolls back and reopens with an idempotent durable cursor`(stack: Stack) = runBlocking<Unit> {
        val f = SyncSqliteFixture(stack)
        try {
            f.seed("/one")
            f.seed("/two")
            f.seed("/three")
            f.execute("UPDATE ${f.titleTable} SET favorite=1")
            var fail = false
            val repository = f.repository(failpoint = {
                if (fail && it == PersistencePoint.OUTBOX) error("independent injected failure")
            })
            val started = repository.startLocalIncorporation(repository.previewLocalIncorporation { true }) { true }
            val partial = repository.resumeLocalIncorporation(started.jobId, 1) { true }
            partial.completed shouldBe 1
            partial.status shouldBe LocalIncorporationStatus.RUNNING
            val outbox = repository.outbox()
            fail = true
            runCatching { repository.resumeLocalIncorporation(started.jobId, 1) { true } }.isFailure shouldBe true
            repository.localIncorporationJobs().single().completed shouldBe 1
            repository.outbox() shouldBe outbox
            f.closeConnection()
            SyncSqliteFixture(stack, f.directory, create = false).use { reopened ->
                val next = reopened.repository()
                next.localIncorporationJobs().single().completed shouldBe 1
                var result = next.resumeLocalIncorporation(started.jobId, 1) { true }
                while (result.status == LocalIncorporationStatus.RUNNING) {
                    result = next.resumeLocalIncorporation(started.jobId, 1) { true }
                }
                result.status shouldBe LocalIncorporationStatus.COMPLETE
                result.completed shouldBe 3
                val committed = next.outbox()
                next.resumeLocalIncorporation(started.jobId, 1) { true } shouldBe result
                next.outbox() shouldBe committed
                reopened.scalar("PRAGMA integrity_check") shouldBe "ok"
            }
        } finally {
            f.directory.toFile().deleteRecursively()
        }
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `history suppression excludes legacy timestamps without fabricating activity`(
        stack: Stack,
    ) = runBlocking<Unit> {
        SyncSqliteFixture(stack).use { f ->
            val (_, item) = f.seed()
            f.execute("UPDATE ${f.titleTable} SET favorite=1")
            if (stack == Stack.MANGA) {
                f.execute("INSERT INTO history(chapter_id,last_read,time_read) VALUES($item,99999,4000)")
            } else {
                f.execute("INSERT INTO anime_history(episode_id,last_seen) VALUES($item,99999)")
            }
            val remote = SimulatedReplica("collection", stack, "epoch", "tablet")
            val clear = remote.author(ClearHistory(HistoryScope()))
            val repository = f.repository()
            repository.receive(clear.bytes())
            repository.finish()
            f.scalar("SELECT COUNT(*) FROM ${f.historyTable}") shouldBe "0"
            repository.state().history.eligibleActivities shouldBe emptyMap()
            repository.state().history.barriers.keys shouldBe setOf(clear.operation.operationId)
            repository.outbox().any { it.operation.payload is RecordActivity } shouldBe false
            repository.outbox().any { it.operation.payload is aniyomi.domain.sync.causal.DeclareItem } shouldBe false
            f.scalar("SELECT COUNT(*) FROM sync_binding WHERE entity_kind='item'") shouldBe "0"
            f.scalar("SELECT COUNT(*) FROM ${f.itemTable}") shouldBe "1"
        }
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `Local0 never contributes a declaration and does not block automatic restore`(stack: Stack) =
        runBlocking<Unit> {
            SyncSqliteFixture(stack).use { f ->
                f.seed("/local", source = 0)
                f.execute("UPDATE ${f.titleTable} SET favorite=1")
                val repository = f.repository()
                val preview = repository.previewLocalIncorporation { true }
                preview.entries shouldBe emptyList()
                preview.canRestoreAutomatically shouldBe true
                preview.excludedCount shouldBe 1
                repository.finish(preview = preview).status shouldBe LocalIncorporationStatus.COMPLETE
                repository.outbox() shouldBe emptyList()
                f.scalar("SELECT favorite FROM ${f.titleTable}") shouldBe "1"
            }
        }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `empty first library still needs a preview and never emits content`(stack: Stack) = runBlocking<Unit> {
        SyncSqliteFixture(stack).use { f ->
            val repository = f.repository()
            repository.localIncorporationJobs() shouldBe emptyList()
            val preview = repository.previewLocalIncorporation { true }
            preview.entries shouldBe emptyList()
            preview.canRestoreAutomatically shouldBe true
            preview.scope shouldBe SyncScope("collection", "epoch", "phone")
            preview.stack shouldBe stack
            repository.localIncorporationJobs() shouldBe emptyList()
            val complete = repository.finish(preview)
            complete.completed shouldBe 0
            complete.total shouldBe 0
            repository.outbox() shouldBe emptyList()
            f.scalar("SELECT COUNT(*) FROM ${f.titleTable}") shouldBe "0"
        }
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `secret url is visibly excluded without entering declarations or outbox`(stack: Stack) = runBlocking<Unit> {
        SyncSqliteFixture(stack).use { f ->
            f.seed("/title?token=private-sentinel", source = 67)
            f.execute("UPDATE ${f.titleTable} SET favorite=1")
            val repository = f.repository()
            val preview = repository.previewLocalIncorporation { true }
            preview.entries shouldBe emptyList()
            preview.excludedCount shouldBe 1
            preview.exclusions.isNotEmpty() shouldBe true
            repository.finish(preview)
            repository.outbox() shouldBe emptyList()
            repository.state().editions shouldBe emptyMap()
            f.scalar("SELECT favorite FROM ${f.titleTable}") shouldBe "1"
        }
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `secret child url cannot leak through a durable incorporation plan`(stack: Stack) = runBlocking<Unit> {
        SyncSqliteFixture(stack).use { f ->
            f.seed(itemUrl = "/item?token=private-child-sentinel", source = 67)
            f.execute("UPDATE ${f.titleTable} SET favorite=1")
            val repository = f.repository()
            val preview = runCatching { repository.previewLocalIncorporation { true } }
            if (preview.isSuccess) {
                val observed = preview.getOrThrow()
                observed.exclusions.isNotEmpty() shouldBe true
                observed.entries.flatMap { it.items }.any { it.url.contains("private-child-sentinel") } shouldBe false
                repository.finish(observed)
            }
            f.scalar("SELECT COUNT(*) FROM sync_incorporation_job WHERE plan LIKE '%private-child-sentinel%'") shouldBe
                "0"
            repository.outbox().any { it.bytes().toString(Charsets.UTF_8).contains("private-child-sentinel") } shouldBe
                false
            f.scalar("SELECT COUNT(*) FROM ${f.itemTable} WHERE remote_url LIKE '%private-child-sentinel%'") shouldBe
                "1"
        }
    }

    @Test
    fun `manga success survives anime rollback with independent durable results`() = runBlocking<Unit> {
        SyncSqliteFixture(Stack.MANGA).use { manga ->
            SyncSqliteFixture(Stack.ANIME).use { anime ->
                manga.seed(source = 91)
                anime.seed(source = 91)
                manga.execute("UPDATE manga SET favorite=1")
                anime.execute("UPDATE anime SET favorite=1")
                val mangaRepository = manga.repository()
                val mangaResult = mangaRepository.finish()
                val mangaBytes = mangaRepository.outbox()
                val animeRepository = anime.repository(failpoint = {
                    if (it == PersistencePoint.OUTBOX) error("anime-only failure")
                })
                val animePreview = animeRepository.previewLocalIncorporation { true }
                val animeJob = animeRepository.startLocalIncorporation(animePreview) { true }
                runCatching {
                    animeRepository.resumeLocalIncorporation(animeJob.jobId, 1) { true }
                }.isFailure shouldBe true
                mangaResult.status shouldBe LocalIncorporationStatus.COMPLETE
                mangaRepository.localIncorporationJobs().single().status shouldBe LocalIncorporationStatus.COMPLETE
                mangaRepository.outbox() shouldBe mangaBytes
                animeRepository.localIncorporationJobs().single().completed shouldBe 0
                animeRepository.outbox() shouldBe emptyList()
                anime.scalar("SELECT COUNT(*) FROM sync_event") shouldBe "0"
                val recovered = anime.repository()
                var result = recovered.resumeLocalIncorporation(animeJob.jobId, 1) { true }
                while (result.status == LocalIncorporationStatus.RUNNING) {
                    result = recovered.resumeLocalIncorporation(animeJob.jobId, 1) { true }
                }
                result.status shouldBe LocalIncorporationStatus.COMPLETE
                mangaRepository.outbox() shouldBe mangaBytes
            }
        }
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `eligible legacy history outside favorites retains its date and import provenance without adding time`(
        stack: Stack,
    ) = runBlocking<Unit> {
        SyncSqliteFixture(stack).use { f ->
            val (_, item) = f.seed(source = 94)
            if (stack == Stack.MANGA) {
                f.execute("INSERT INTO history(chapter_id,last_read,time_read) VALUES($item,1234567,4000)")
            } else {
                f.execute("INSERT INTO anime_history(episode_id,last_seen) VALUES($item,1234567)")
            }
            val repository = f.repository()
            repository.finish()
            f.scalar("SELECT COUNT(*) FROM ${f.historyTable}") shouldBe "1"
            f.scalar("SELECT favorite FROM ${f.titleTable}") shouldBe "0"
            val history = repository.state().history.eligibleActivities.values.single()
            history.occurredAtUtcMs shouldBe 1234567L
            history.importSources.isNotEmpty() shouldBe true
            val outgoing = repository.outbox()
            outgoing.none { it.operation.payload is RecordActivity } shouldBe true
            val imported = outgoing.mapNotNull {
                it.operation.payload as? ImportDecision
            }.single { it.activity != null }
            imported.recoverHistory shouldBe false
            imported.activity?.occurredAtUtcMs shouldBe 1234567L
            if (stack == Stack.MANGA) {
                f.scalar("SELECT time_read FROM history") shouldBe "4000"
                outgoing.any { it.bytes().toString(Charsets.UTF_8).contains("time_read") } shouldBe false
            }
        }
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `first preview includes empty categories and their manual order before publication`(stack: Stack) =
        runBlocking<Unit> {
            SyncSqliteFixture(stack).use { f ->
                f.seedCategory(10, "Empty queue", order = 2)
                f.seedCategory(20, "Finished", order = 7)
                val repository = f.repository()
                val preview = repository.previewLocalIncorporation { true }
                preview.entries shouldBe emptyList()
                preview.categories.map { it.name to it.order }.toSet() shouldBe
                    setOf("Empty queue" to 2L, "Finished" to 7L)
                preview.categories.map { it.stableId }.toSet().size shouldBe 2
                repository.outbox() shouldBe emptyList()
                repository.finish(preview)
                repository.state().organization.registers.filterKeys { it.kind == Field.CATEGORY_NAME }.values
                    .map { it.value }.toSet() shouldBe
                    setOf(Value.TextValue("Empty queue"), Value.TextValue("Finished"))
                f.scalar("SELECT COUNT(*) FROM ${f.titleTable}") shouldBe "0"
            }
        }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `omitProgressForSource incorporates organization while omitting progress and history`(stack: Stack) =
        runBlocking<Unit> {
            SyncSqliteFixture(stack).use { f ->
                val (favTitle, favItem) = f.seed("/incognito-fav", "/incognito-part", source = 99)
                val (pubTitle, pubItem) = f.seed("/public-fav", "/public-part", source = 41)
                val (_, progressOnlyItem) = f.seed("/incognito-nonfav", "/nonfav-part", source = 99)
                f.execute("UPDATE ${f.titleTable} SET favorite=1 WHERE id IN ($favTitle, $pubTitle)")
                f.execute(
                    "UPDATE ${f.itemTable} SET ${f.completionColumn}=1, user_bookmark=1, ${f.progressColumn}=50 " +
                        "WHERE id IN ($favItem, $pubItem, $progressOnlyItem)",
                )
                if (stack == Stack.MANGA) {
                    f.execute("INSERT INTO history(chapter_id,last_read,time_read) VALUES($favItem,1000000,100)")
                    f.execute("INSERT INTO history(chapter_id,last_read,time_read) VALUES($pubItem,2000000,200)")
                } else {
                    f.execute("INSERT INTO anime_history(episode_id,last_seen) VALUES($favItem,1000000)")
                    f.execute("INSERT INTO anime_history(episode_id,last_seen) VALUES($pubItem,2000000)")
                }
                val scope = SyncScope("collection", "epoch", "phone")
                val repository: SyncPersistence = if (stack == Stack.MANGA) {
                    MangaSyncRepository(
                        requireNotNull(f.mangaHandler),
                        scope,
                        omitProgressForSource = { it == 99L },
                    )
                } else {
                    AnimeSyncRepository(
                        requireNotNull(f.animeHandler),
                        scope,
                        omitProgressForSource = { it == 99L },
                    )
                }
                val preview = repository.previewLocalIncorporation { true }
                preview.entries.map { it.url }.toSet() shouldBe setOf("/incognito-fav", "/public-fav")
                preview.entries.single { it.url == "/incognito-fav" }.items shouldBe emptyList()
                preview.entries.single { it.url == "/public-fav" }.items.size shouldBe 1

                repository.finish(preview)
                val state = repository.state()
                val incognitoEdition = EditionKey(scope.collectionId, stack, 99L, "/incognito-fav").id
                val publicEdition = EditionKey(scope.collectionId, stack, 41L, "/public-fav").id
                state.registers[FieldRef(Field.FAVORITE, incognitoEdition)]?.value shouldBe
                    Value.BooleanValue(true)
                state.items.values.flatten().none { it.value.key.editionId == incognitoEdition } shouldBe true
                state.registers.keys
                    .filter { it.editionId == incognitoEdition }
                    .map { it.kind } shouldBe listOf(Field.FAVORITE)
                state.history.eligibleActivities.values.none { it.item.editionId == incognitoEdition } shouldBe true
                state.items.values.flatten().any { it.value.key.editionId == publicEdition } shouldBe true
                // Pre-existing SQLite progress on the incognito title stays frozen read-only.
                f.scalar("SELECT ${f.completionColumn} FROM ${f.itemTable} WHERE id=$favItem") shouldBe "1"
                f.scalar("SELECT ${f.progressColumn} FROM ${f.itemTable} WHERE id=$favItem") shouldBe "50"
            }
        }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `materializeRemote materializes skipped remote items after incognito turns off without DB writes`(
        stack: Stack,
    ) = runBlocking<Unit> {
        SyncSqliteFixture(stack).use { f ->
            var incognito = true
            val scope = SyncScope("collection", "epoch", "phone")
            val repository: SyncPersistence = if (stack == Stack.MANGA) {
                MangaSyncRepository(
                    requireNotNull(f.mangaHandler),
                    scope,
                    omitProgressForSource = { incognito && it == 99L },
                )
            } else {
                AnimeSyncRepository(
                    requireNotNull(f.animeHandler),
                    scope,
                    omitProgressForSource = { incognito && it == 99L },
                )
            }
            // Approve initial incorporation on empty library before receiving remote updates.
            repository.finish()

            val remote = SimulatedReplica(scope.collectionId, stack, scope.dataEpoch, "tablet")
            val edition = EditionKey(scope.collectionId, stack, 99L, "/remote-incognito")
            val item = ItemKey(edition.id, "/ep-1")
            val rootCycle = ProgressCycles.editionRoot(scope.collectionId, stack, edition.id)
            val cycle = CycleRef(rootCycle, ProgressCycles.itemRoot(rootCycle, item.id))
            listOf(
                DeclareEdition(edition, "Remote Title", "Source"),
                SetFavorite(edition.id, true),
                DeclareItem(item, "Part 1"),
                SetCompletion(edition.id, item.id, cycle, true, true),
            ).forEach { repository.receive(remote.author(it).bytes()) }

            // While incognito is active, edition materializes (favorite) but remote progress item is omitted.
            val firstPass = repository.materializeRemoteLibrary(32) { true }
            firstPass.complete shouldBe true
            f.scalar("SELECT COUNT(*) FROM ${f.titleTable} WHERE favorite = 1") shouldBe "1"
            f.scalar("SELECT COUNT(*) FROM ${f.itemTable}") shouldBe "0"

            // Exiting incognito with zero intermediate SQLite writes must still materialize the skipped item.
            incognito = false
            val secondPass = repository.materializeRemoteLibrary(32) { true }
            secondPass.complete shouldBe true
            secondPass.applied shouldBe 1
            f.scalar("SELECT COUNT(*) FROM ${f.itemTable}") shouldBe "1"
            f.scalar("SELECT ${f.completionColumn} FROM ${f.itemTable}") shouldBe "1"
        }
    }

    private suspend fun SyncPersistence.finish(
        preview: aniyomi.domain.sync.causal.LocalIncorporationPreview? = null,
    ): LocalIncorporationJob {
        var job = startLocalIncorporation(preview ?: previewLocalIncorporation { true }) { true }
        while (job.status == LocalIncorporationStatus.RUNNING) {
            job = resumeLocalIncorporation(job.jobId, 1) { true }
        }
        job.status shouldBe LocalIncorporationStatus.COMPLETE
        return job
    }
}
