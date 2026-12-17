package aniyomi.data.sync.causal
import aniyomi.domain.sync.causal.AliasEdition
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
import aniyomi.domain.sync.causal.LocalIncorporationStatus
import aniyomi.domain.sync.causal.Operation
import aniyomi.domain.sync.causal.Origin
import aniyomi.domain.sync.causal.PersistencePoint
import aniyomi.domain.sync.causal.Position
import aniyomi.domain.sync.causal.ProgressCycles
import aniyomi.domain.sync.causal.ResetProgress
import aniyomi.domain.sync.causal.ReviewedBackupBatchMode
import aniyomi.domain.sync.causal.ReviewedBackupBatchStats
import aniyomi.domain.sync.causal.Stack
import aniyomi.domain.sync.causal.StoredOperation
import aniyomi.domain.sync.causal.SyncPersistence
import aniyomi.domain.sync.causal.SyncReducer
import aniyomi.domain.sync.causal.SyncScope
import aniyomi.domain.sync.causal.SyncState
import aniyomi.domain.sync.causal.Value
import io.kotest.matchers.shouldBe
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.Arguments
import org.junit.jupiter.params.provider.EnumSource
import org.junit.jupiter.params.provider.MethodSource
import java.util.Base64
import java.util.stream.Stream
class StableIncorporationBatchTest {
    private data class Golden(
        val bytes: List<String>,
        val state: SyncState,
        val checkpoints: Map<String, Long>,
        val bindings: List<List<String?>>,
        val progress: List<List<String?>>,
        val controls: List<List<String?>>,
        val inputPlan: String? = null,
    )

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `actual local title incorporation preserves legacy bytes and selects one continue candidate`(stack: Stack) =
        runBlocking<Unit> {
            val legacy = localGolden(stack, legacy = true)
            val batch = localGolden(stack, legacy = false, sharedPlan = requireNotNull(legacy.inputPlan))
            batch shouldBe legacy
            batch.state.pendingOperationIds shouldBe emptySet()
            batch.state.rejected shouldBe emptyMap()
            batch.state.blockedEditions shouldBe emptySet()
            val continuation = batch.state.registers.filterKeys { it.kind == Field.CONTINUE }.values.single()
            continuation.candidates.size shouldBe 1
            continuation.conflictId shouldBe null
            batch.state.history.eligibleActivities.isNotEmpty() shouldBe true
        }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `old pending job resumes its exact authored prefix after index version warmup`(
        stack: Stack,
    ) = runBlocking<Unit> {
        val legacy = localGolden(stack, legacy = true, twoTitles = true)
        localGolden(
            stack,
            legacy = false,
            mixed = true,
            twoTitles = true,
            sharedPlan = requireNotNull(legacy.inputPlan),
        ) shouldBe legacy
    }
    private suspend fun localGolden(
        stack: Stack,
        legacy: Boolean,
        mixed: Boolean = false,
        twoTitles: Boolean = false,
        sharedPlan: String? = null,
    ): Golden = SyncSqliteFixture(stack).use { fixture ->
        val (title, firstItem) = fixture.seed(itemUrl = "/item-0")
        fixture.extraItems(title, 3)
        val secondTitle = if (twoTitles) fixture.seed(url = "/second-title", itemUrl = "/second-item").first else null
        fixture.seedCategory(11, "Pinned")
        fixture.execute(
            "INSERT INTO ${fixture.membershipTable}(${fixture.titleTable}_id," +
                "category_id) VALUES($title,11)",
        )
        fixture.execute("UPDATE ${fixture.titleTable} SET favorite=1")
        fixture.execute(
            "UPDATE ${fixture.itemTable} SET ${fixture.progressColumn}=id*7, " +
                "${fixture.completionColumn}=1, user_bookmark=1",
        )
        if (stack == Stack.MANGA) {
            fixture.execute("INSERT INTO history(chapter_id,last_read,time_read) VALUES($firstItem,1234567,4000)")
        } else {
            fixture.execute("INSERT INTO anime_history(episode_id,last_seen) VALUES($firstItem,1234567)")
        }
        val repository = fixture.repository()
        repository.author(
            DeclareEdition(EditionKey("collection", stack, 99, "/unrelated"), "Other", "Source"),
            operationId = "unrelated",
        )
        if (legacy || mixed) {
            fixture.execute(
                "UPDATE sync_review_projection_event SET " +
                    "projection_kind='global-fallback' WHERE operation_id='unrelated'",
            )
            fixture.execute(
                "INSERT INTO sync_review_projection_migration(collection_id,data_epoch," +
                    "through_row_id,projection_version,complete) " +
                    "VALUES('collection','epoch',(SELECT max(rowid) FROM sync_event)," +
                    "${ReviewedProjectionIndex.VERSION},1)",
            )
        }
        val preview = repository.previewLocalIncorporation { true }
        val started = repository.startLocalIncorporation(preview) { true }
        val originalJob = "stable-incorporation-job"
        val inputPlan = sharedPlan ?: requireNotNull(
            fixture.scalar("SELECT plan FROM sync_incorporation_job WHERE job_id='${started.jobId}'"),
        )
        val escapedPlan = inputPlan.replace("'", "''")
        fixture.execute(
            "UPDATE sync_incorporation_job SET job_id='$originalJob', plan='$escapedPlan' " +
                "WHERE job_id='${started.jobId}'",
        )
        var job = started.copy(jobId = originalJob)
        val localIds = listOfNotNull(title, secondTitle).joinToString(",")
        var switched = false
        var legacyPrefix: List<String>? = null
        while (job.status == LocalIncorporationStatus.RUNNING) {
            job = repository.resumeLocalIncorporation(job.jobId, 1) { true }
            job.jobId shouldBe originalJob
            val localComplete = fixture.scalar(
                "SELECT count(*) FROM sync_incorporation_receipt AS receipt " +
                    "JOIN sync_binding AS binding ON receipt.stable_id=binding.stable_id " +
                    "WHERE binding.entity_kind='edition' AND binding.local_id IN ($localIds)",
            )?.toInt() ?: 0
            if (mixed && !switched && localComplete == 1 && job.status == LocalIncorporationStatus.RUNNING) {
                legacyPrefix = repository.outbox().map { Base64.getEncoder().encodeToString(it.bytes()) }
                val revision = fixture.scalar("SELECT revision FROM sync_incorporation_clock")
                fixture.execute("UPDATE sync_review_projection_migration SET projection_version=4")
                fixture.execute(
                    "UPDATE sync_review_projection_event SET projection_kind='global-fallback' " +
                        "WHERE edition_id IS NULL AND import_source_id IS NOT NULL",
                )
                fixture.scalar("SELECT revision FROM sync_incorporation_clock") shouldBe revision
                switched = true
            }
        }
        if (mixed) {
            switched shouldBe true
            repository.outbox().take(requireNotNull(legacyPrefix).size).map {
                Base64.getEncoder().encodeToString(it.bytes())
            } shouldBe legacyPrefix
            repository.outbox().map { it.operation.dot }.distinct().size shouldBe repository.outbox().size
            fixture.scalar("SELECT projection_version FROM sync_review_projection_migration") shouldBe
                ReviewedProjectionIndex.VERSION.toString()
        }
        job.status shouldBe LocalIncorporationStatus.COMPLETE
        fixture.scalar("PRAGMA integrity_check") shouldBe "ok"
        fixture.scalar("PRAGMA foreign_key_check") shouldBe null
        Golden(
            repository.outbox().map { Base64.getEncoder().encodeToString(it.bytes()) },
            repository.state(),
            repository.checkpoints(),
            fixture.rows(
                "SELECT entity_kind,stable_id,local_id,parent_stable_id," +
                    "url_fingerprint FROM sync_binding ORDER BY entity_kind,stable_id",
                5,
            ),
            fixture.rows(
                "SELECT remote_url,${fixture.progressColumn}," +
                    "${fixture.completionColumn},user_bookmark FROM ${fixture.itemTable} " +
                    "ORDER BY remote_url",
                4,
            ),
            fixture.rows(
                "SELECT request_digest,original_hash,hex(receipt_bytes) FROM " +
                    "sync_control ORDER BY request_digest",
                3,
            ),
            inputPlan,
        )
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `ordered chunks preserve reset causal bytes and stable retries`(stack: Stack) = runBlocking<Unit> {
        val sequential = commandGolden(stack, batched = false)
        val batched = commandGolden(stack, batched = true)
        batched shouldBe sequential
    }
    private suspend fun commandGolden(
        stack: Stack,
        batched: Boolean,
    ): Golden = SyncSqliteFixture(stack).use { fixture ->
        val (title, item) = fixture.seed(itemUrl = "/item-0")
        val repository = fixture.repository()
        val edition = EditionKey("collection", stack, 1, "/title")
        val child = ItemKey(edition.id, "/item-0")
        repository.author(DeclareEdition(edition, "Title", "Source"), operationId = "declaration")
        repository.author(DeclareItem(child, "Item"), operationId = "item")
        repository.bindEdition(edition, title)
        repository.bindItem(child, item)
        val originalCycle = repository.state().itemCycles.getValue(child.id)
        repository.author(ResetProgress(edition.id, child.id, originalCycle), operationId = "reset")
        val cycle = repository.state().itemCycles.getValue(child.id)
        val source = "a".repeat(64)
        val position = if (stack == Stack.MANGA) Position.Pages(17) else Position.Milliseconds(17)
        val commands = listOf(
            StableReviewedOperation(
                "import-completion",
                ImportDecision(
                    source,
                    "completion",
                    emptySet(),
                    FieldRef(Field.COMPLETION, edition.id, child.id, cycle = cycle),
                    Value.BooleanValue(true),
                ),
            ),
            StableReviewedOperation(
                "import-bookmark",
                ImportDecision(
                    source,
                    "bookmark",
                    emptySet(),
                    FieldRef(Field.BOOKMARK, edition.id, child.id),
                    Value.BooleanValue(true),
                ),
            ),
            StableReviewedOperation(
                "import-position",
                ImportDecision(
                    source,
                    "position",
                    emptySet(),
                    FieldRef(Field.POSITION, edition.id, child.id, cycle = cycle),
                    Value.PositionValue(position, ProgressCycles.importBranch(source, "position")),
                ),
            ),
        )
        if (batched) {
            repository.stable(edition) { batch ->
                commands.chunked(2).forEach(batch::authorStable)
                batch.bindEdition(edition, title)
                batch.bindItem(child, item)
                true
            } shouldBe true
            val before = repository.outbox().map { Base64.getEncoder().encodeToString(it.bytes()) }
            repository.stable(edition) { batch ->
                batch.authorStable(commands)
                true
            } shouldBe true
            repository.outbox().map { Base64.getEncoder().encodeToString(it.bytes()) } shouldBe before
            runCatching {
                repository.stable(edition) { batch ->
                    batch.authorStable(listOf(commands.first().copy(payload = commands.last().payload)))
                    true
                }
            }.isFailure shouldBe true
        } else {
            commands.forEach { repository.author(it.payload, it.basis, Origin.IMPORT, it.operationId) }
        }
        Golden(
            repository.outbox().map { Base64.getEncoder().encodeToString(it.bytes()) },
            repository.state(),
            repository.checkpoints(),
            fixture.rows(
                "SELECT entity_kind,stable_id,local_id,parent_stable_id," +
                    "url_fingerprint FROM sync_binding ORDER BY entity_kind,stable_id",
                5,
            ),
            fixture.rows(
                "SELECT remote_url,${fixture.progressColumn}," +
                    "${fixture.completionColumn},user_bookmark FROM ${fixture.itemTable} " +
                    "ORDER BY remote_url",
                4,
            ),
            fixture.rows(
                "SELECT request_digest,original_hash,hex(receipt_bytes) FROM " +
                    "sync_control ORDER BY request_digest",
                3,
            ),
        )
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `large title chunks never request a global replay`(stack: Stack) = runBlocking<Unit> {
        SyncSqliteFixture(stack).use { fixture ->
            val (title, _) = fixture.seed(itemUrl = "/item-0")
            fixture.extraItems(title, 257)
            val repository = fixture.repository()
            val edition = EditionKey("collection", stack, 1, "/title")
            val items = (0 until 257).map { ItemKey(edition.id, "/item-$it") }
            val stats = mutableListOf<ReviewedBackupBatchStats>()
            repository.stable(edition, { stats += it }) { batch ->
                batch.authorStable(
                    listOf(
                        StableReviewedOperation(
                            "large-title",
                            DeclareEdition(edition, "Title", "Source"),
                        ),
                    ),
                )
                items.mapIndexed {
                        index,
                        key,
                    ->
                    StableReviewedOperation("large-item-$index", DeclareItem(key, "Item $index"))
                }
                    .chunked(128).forEach(batch::authorStable)
                batch.bindEdition(edition, title)
                items.forEachIndexed { index, key -> batch.bindItem(key, index + 1L) }
                true
            } shouldBe true
            stats.single().mode shouldBe ReviewedBackupBatchMode.INDEXED
            stats.single().replayCount shouldBe 0
            stats.single().operations shouldBe 258
            repository.outbox().size shouldBe 258
        }
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `deferred title projections preserve exact wires intermediate reads defaults and continue conflicts`(
        stack: Stack,
    ) = runBlocking<Unit> {
        SyncSqliteFixture(stack).use { fixture ->
            val (title, _) = fixture.seed(itemUrl = "/item-0")
            fixture.extraItems(title, 129)
            val repository = fixture.repository()
            val edition = EditionKey("collection", stack, 1, "/title")
            val items = (0 until 129).map { ItemKey(edition.id, "/item-$it") }
            val source = "d".repeat(64)
            val declarations = listOf(StableReviewedOperation("title", DeclareEdition(edition, "Title", "Source"))) +
                items.mapIndexed { index, key ->
                    StableReviewedOperation("item-$index", DeclareItem(key, "Item $index"))
                }
            val decisions = items.flatMapIndexed { index, item ->
                val cycle = CycleRef(
                    ProgressCycles.editionRoot("collection", stack, edition.id),
                    ProgressCycles.itemRoot(ProgressCycles.editionRoot("collection", stack, edition.id), item.id),
                )
                val position = if (stack == Stack.MANGA) {
                    Position.Pages(index.toLong())
                } else {
                    Position.Milliseconds(index.toLong())
                }
                buildList {
                    fun decision(id: String, field: FieldRef, value: Value) = StableReviewedOperation(
                        id,
                        ImportDecision(source, id, emptySet(), field, value),
                    )
                    add(
                        decision(
                            "completion-$index",
                            FieldRef(Field.COMPLETION, edition.id, item.id, cycle = cycle),
                            Value.BooleanValue(false),
                        ),
                    )
                    add(
                        decision(
                            "bookmark-$index",
                            FieldRef(Field.BOOKMARK, edition.id, item.id),
                            Value.BooleanValue(false),
                        ),
                    )
                    add(
                        decision(
                            "position-$index",
                            FieldRef(Field.POSITION, edition.id, item.id, cycle = cycle),
                            Value.PositionValue(position, ProgressCycles.importBranch(source, "position-$index")),
                        ),
                    )
                    if (index < 3) {
                        add(
                            decision(
                                "continue-$index",
                                FieldRef(
                                    Field.CONTINUE,
                                    edition.id,
                                    cycle = CycleRef(cycle.editionCycleId, "continue"),
                                ),
                                Value.NullableIdValue(item.id),
                            ),
                        )
                    }
                }
            }
            val commands = declarations + decisions
            val expected = commands.mapIndexed { index, command ->
                StoredOperation.create(
                    Operation(
                        "collection", stack, "epoch", "phone", index + 1L, command.operationId, command.payload,
                        if (index == 0) emptyMap() else mapOf("phone" to index.toLong()), command.basis,
                        origin = Origin.IMPORT,
                    ),
                )
            }
            val observed = mutableListOf<Pair<Int, SyncState>>()
            var authored = 0
            val stats = mutableListOf<ReviewedBackupBatchStats>()
            repository.stable(edition, stats::add) { batch ->
                declarations.chunked(128).forEach { chunk ->
                    batch.authorStable(chunk)
                    authored += chunk.size
                }
                observed += authored to batch.state
                batch.bindEdition(edition, title)
                items.forEachIndexed { index, key -> batch.bindItem(key, index + 1L) }
                decisions.chunked(128).forEachIndexed { index, chunk ->
                    batch.authorStable(chunk)
                    authored += chunk.size
                    if (index == 1) observed += authored to batch.state
                }
                observed += authored to batch.state
                true
            } shouldBe true
            repository.outbox().map { Base64.getEncoder().encodeToString(it.bytes()) } shouldBe
                expected.map { Base64.getEncoder().encodeToString(it.bytes()) }
            observed.forEach { (size, state) ->
                val reduced = SyncReducer.reduce(expected.take(size).map { it.operation })
                state shouldBe reduced.copy(
                    history = reduced.history.copy(
                        importDecisions = emptyMap(),
                        importDecisionHashes = emptyMap(),
                    ),
                )
            }
            val terminal = repository.state()
            terminal shouldBe SyncReducer.reduce(expected.map { it.operation })
            terminal.registers.filterKeys { it.kind == Field.CONTINUE }.values.single().candidates.size shouldBe 3
            stats.single().mode shouldBe ReviewedBackupBatchMode.INDEXED
            stats.single().replayCount shouldBe 0
            val bytes = repository.outbox().map { Base64.getEncoder().encodeToString(it.bytes()) }
            repository.stable(edition) { batch ->
                commands.chunked(128).forEach(batch::authorStable)
                true
            } shouldBe true
            repository.outbox().map { Base64.getEncoder().encodeToString(it.bytes()) } shouldBe bytes
        }
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `category import metadata warms and keeps the title on indexed projection`(stack: Stack) = runBlocking<Unit> {
        SyncSqliteFixture(stack).use { fixture ->
            val (title, item) = fixture.seed(itemUrl = "/item-0")
            fixture.seedCategory(11, "Pinned")
            val repository = fixture.repository()
            val source = "a".repeat(64)
            repository.author(CreateCategory("category", "Original"), operationId = "category-create")
            repository.author(
                ImportDecision(
                    source,
                    "category-name",
                    emptySet(),
                    FieldRef(Field.CATEGORY_NAME, categoryId = "category"),
                    Value.TextValue("Pinned"),
                ),
                origin = Origin.IMPORT,
                operationId = "category-name",
            )
            repository.author(
                ImportDecision(
                    source,
                    "category-order",
                    emptySet(),
                    FieldRef(Field.CATEGORY_ORDER),
                    Value.IdsValue(listOf("category")),
                ),
                origin = Origin.IMPORT,
                operationId = "category-order",
            )
            repository.author(
                ImportDecision(
                    source,
                    "category-deleted",
                    emptySet(),
                    FieldRef(Field.CATEGORY_DELETED, categoryId = "category"),
                    Value.BooleanValue(false),
                ),
                origin = Origin.IMPORT,
                operationId = "category-deleted",
            )
            (requireNotNull(repository.categoryBindings()["category"]) > 0) shouldBe true
            fixture.execute(
                "UPDATE sync_review_projection_event SET " +
                    "projection_kind='global-fallback' WHERE operation_id IN " +
                    "('category-name','category-order','category-deleted')",
            )
            fixture.execute(
                "INSERT INTO sync_review_projection_migration(collection_id,data_epoch," +
                    "through_row_id,projection_version,complete) " +
                    "VALUES('collection','epoch',(SELECT max(rowid) FROM sync_event),4,1)",
            )
            val edition = EditionKey("collection", stack, 1, "/title")
            val child = ItemKey(edition.id, "/item-0")
            val stats = mutableListOf<ReviewedBackupBatchStats>()
            var indexedState: SyncState? = null
            repository.stable(edition, { stats += it }) { batch ->
                batch.authorStable(
                    listOf(
                        StableReviewedOperation("category-title", DeclareEdition(edition, "Title", "Source")),
                        StableReviewedOperation("category-item", DeclareItem(child, "Item")),
                        StableReviewedOperation(
                            "category-membership",
                            ImportDecision(
                                source,
                                "membership-choice",
                                emptySet(),
                                FieldRef(Field.MEMBERSHIP, edition.id, categoryId = "category"),
                                Value.BooleanValue(true),
                            ),
                        ),
                    ),
                )
                batch.bindEdition(edition, title)
                batch.bindItem(child, item)
                indexedState = batch.state
                true
            } shouldBe true
            stats.single().mode shouldBe ReviewedBackupBatchMode.INDEXED
            stats.single().replayCount shouldBe 0
            val projected = repository.state()
            projected shouldBe aniyomi.domain.sync.causal.SyncReducer.reduce(repository.outbox().map { it.operation })
            requireNotNull(indexedState).organization shouldBe projected.organization
            projected.organization.registers.containsKey(
                FieldRef(Field.CATEGORY_NAME, categoryId = "category"),
            ) shouldBe true
            fixture.scalar("SELECT count(*) FROM ${fixture.membershipTable}") shouldBe "1"
            fixture.scalar("SELECT projection_version FROM sync_review_projection_migration") shouldBe
                ReviewedProjectionIndex.VERSION.toString()
        }
    }

    @ParameterizedTest
    @MethodSource("rollbackCases")
    fun `stable prefix and bindings roll back at durable boundaries`(
        stack: Stack,
        point: PersistencePoint,
    ) = runBlocking<Unit> {
        SyncSqliteFixture(stack).use { fixture ->
            val (title, item) = fixture.seed(itemUrl = "/item-0")
            val repository = fixture.repository(failpoint = { if (it == point) error("Injected stable batch failure") })
            val edition = EditionKey("collection", stack, 1, "/title")
            val child = ItemKey(edition.id, "/item-0")
            runCatching {
                repository.stable(edition) { batch ->
                    batch.authorStable(
                        listOf(
                            StableReviewedOperation(
                                "rollback-title",
                                DeclareEdition(edition, "Title", "Source"),
                            ),
                        ),
                    )
                    batch.authorStable(listOf(StableReviewedOperation("rollback-item", DeclareItem(child, "Item"))))
                    batch.authorStable(
                        listOf(
                            StableReviewedOperation(
                                "rollback-favorite",
                                ImportDecision(
                                    "a".repeat(64),
                                    "rollback-choice",
                                    emptySet(),
                                    FieldRef(Field.FAVORITE, edition.id),
                                    Value.BooleanValue(true),
                                ),
                            ),
                        ),
                    )
                    batch.bindEdition(edition, title)
                    batch.bindItem(child, item)
                    true
                }
            }.isFailure shouldBe true
            fixture.repository().outbox() shouldBe emptyList()
            fixture.scalar("SELECT count(*) FROM sync_event") shouldBe "0"
            fixture.scalar("SELECT count(*) FROM sync_binding") shouldBe "0"
            fixture.scalar("SELECT favorite FROM ${fixture.titleTable}") shouldBe "0"
            fixture.scalar("PRAGMA integrity_check") shouldBe "ok"
        }
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `aliases and pending entries retain the sequential path while history barriers stay indexed`(stack: Stack) =
        runBlocking<Unit> {
            for (mode in listOf("alias", "pending")) {
                SyncSqliteFixture(stack).use { fixture ->
                    val repository = fixture.repository()
                    val edition = EditionKey("collection", stack, 1, "/title")
                    when (mode) {
                        "alias" -> {
                            val other = edition.copy(url = "/other")
                            repository.author(DeclareEdition(edition, "Title", "Source"), operationId = "left")
                            repository.author(DeclareEdition(other, "Other", "Source"), operationId = "right")
                            repository.author(AliasEdition(edition, other, "evidence"), operationId = "alias")
                        }
                        else -> {
                            repository.author(DeclareEdition(edition, "Title", "Source"), operationId = "pending")
                            fixture.execute("UPDATE sync_event SET status='pending'")
                            fixture.execute("UPDATE sync_review_projection_event SET event_status='pending'")
                        }
                    }
                    val before = fixture.scalar("SELECT count(*) FROM sync_event")
                    repository.stable(
                        edition,
                    ) { error("Ineligible index must not enter the authoring block") } shouldBe null
                    fixture.scalar("SELECT count(*) FROM sync_event") shouldBe before
                }
            }
            SyncSqliteFixture(stack).use { fixture ->
                val repository = fixture.repository()
                val edition = EditionKey("collection", stack, 1, "/title")
                repository.author(ClearHistory(HistoryScope()), operationId = "barrier")
                val stats = mutableListOf<ReviewedBackupBatchStats>()
                repository.stable(edition, observer = { stats += it }) { batch ->
                    batch.state.history.barriers.keys shouldBe setOf("barrier")
                    batch.authorStable(
                        listOf(
                            StableReviewedOperation(
                                "declare-after-barrier",
                                DeclareEdition(edition, "Title", "Source"),
                            ),
                        ),
                    )
                    true
                } shouldBe true
                stats.single().mode shouldBe ReviewedBackupBatchMode.INDEXED
                stats.single().replayCount shouldBe 0
            }
        }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `stable point lookups never adopt another collection or epoch operation`(stack: Stack) = runBlocking<Unit> {
        SyncSqliteFixture(stack).use { fixture ->
            listOf(SyncScope("foreign", "epoch", "elsewhere"), SyncScope("collection", "old-epoch", "elsewhere"))
                .forEach { foreignScope ->
                    val foreign = fixture.repository(foreignScope)
                    val otherKey = EditionKey(foreignScope.collectionId, stack, 1, "/other")
                    foreign.author(DeclareEdition(otherKey, "Other", "Source"), operationId = "shared-id")
                }
            val repository = fixture.repository()
            val edition = EditionKey("collection", stack, 1, "/title")
            repository.stable(edition) { batch ->
                batch.authorStable(
                    listOf(
                        StableReviewedOperation(
                            "shared-id",
                            DeclareEdition(edition, "Title", "Source"),
                        ),
                    ),
                )
                true
            } shouldBe true
            repository.outbox().single().operation.collectionId shouldBe "collection"
            fixture.scalar("SELECT count(*) FROM sync_event WHERE operation_id='shared-id'") shouldBe "3"
        }
    }
    private suspend fun SyncPersistence.stable(
        edition: EditionKey,
        observer: ((ReviewedBackupBatchStats) -> Unit)? = null,
        block: (StableReviewedBatch) -> Boolean?,
    ): Boolean? = when (this) {
        is MangaSyncRepository -> writeStableIncorporationBatch(edition, observer = observer, block = block)
        is AnimeSyncRepository -> writeStableIncorporationBatch(edition, observer = observer, block = block)
        else -> error("Actual SQLite repository required")
    }
    private suspend fun SyncSqliteFixture.extraItems(title: Long, count: Int) {
        for (index in 1 until count) {
            if (stack == Stack.MANGA) {
                execute(
                    "INSERT INTO chapter(manga_id,remote_url,remote_name,user_read," +
                        "user_bookmark,user_last_page_read,remote_chapter_number," +
                        "remote_source_order,state_date_fetch,remote_date_upload) " +
                        "VALUES($title,'/item-$index','Item $index',0,0,0,-1,$index,0,0)",
                )
            } else {
                execute(
                    "INSERT INTO episode(anime_id,remote_url,remote_name,user_seen," +
                        "user_bookmark,user_last_second_seen,remote_total_seconds," +
                        "remote_episode_number,remote_source_order,state_date_fetch," +
                        "remote_date_upload,user_fillermark) VALUES($title,'/item-$index'," +
                        "'Item $index',0,0,0,0,-1,$index,0,0,0)",
                )
            }
        }
    }
    companion object {
        @JvmStatic
        fun rollbackCases(): Stream<Arguments> = Stack.entries.flatMap { stack ->
            listOf(
                PersistencePoint.EVENT,
                PersistencePoint.OUTBOX,
                PersistencePoint.CHECKPOINT,
                PersistencePoint.PROJECTION,
            )
                .map { Arguments.of(stack, it) }
        }.stream()
    }
}
