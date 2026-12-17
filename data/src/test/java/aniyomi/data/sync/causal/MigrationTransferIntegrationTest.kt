package aniyomi.data.sync.causal

import aniyomi.domain.sync.causal.ClearHistory
import aniyomi.domain.sync.causal.ConfirmedMigrationTransfer
import aniyomi.domain.sync.causal.DeclareEdition
import aniyomi.domain.sync.causal.DeclareItem
import aniyomi.domain.sync.causal.EditionKey
import aniyomi.domain.sync.causal.Field
import aniyomi.domain.sync.causal.FieldRef
import aniyomi.domain.sync.causal.HistoryScope
import aniyomi.domain.sync.causal.ImportDecision
import aniyomi.domain.sync.causal.ItemKey
import aniyomi.domain.sync.causal.MigrationChoices
import aniyomi.domain.sync.causal.MigrationContinuityStatus
import aniyomi.domain.sync.causal.MigrationLocator
import aniyomi.domain.sync.causal.MigrationPair
import aniyomi.domain.sync.causal.MigrationTransferPersistence
import aniyomi.domain.sync.causal.Operation
import aniyomi.domain.sync.causal.Origin
import aniyomi.domain.sync.causal.Position
import aniyomi.domain.sync.causal.ProgressCycles
import aniyomi.domain.sync.causal.Reposition
import aniyomi.domain.sync.causal.ResetProgress
import aniyomi.domain.sync.causal.SetBookmark
import aniyomi.domain.sync.causal.SetCompletion
import aniyomi.domain.sync.causal.Stack
import aniyomi.domain.sync.causal.StoredOperation
import aniyomi.domain.sync.causal.SyncPersistence
import aniyomi.domain.sync.causal.SyncScope
import aniyomi.domain.sync.causal.SyncState
import aniyomi.domain.sync.causal.Value
import aniyomi.domain.sync.causal.identityHash
import io.kotest.assertions.throwables.shouldThrowAny
import io.kotest.matchers.shouldBe
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource

class MigrationTransferIntegrationTest {
    private suspend fun migrate(f: SyncSqliteFixture): SyncPersistence {
        val source = f.seed("/old", "/old-child", 31)
        val destination = f.seed("/new", "/new-child", 32)
        f.execute("UPDATE ${f.itemTable} SET user_bookmark=1 WHERE id=${source.second}")
        return f.repository().also { repository ->
            val plan = repository.planMigration(
                repository.observeMigration(source.first, destination.first) { true },
                MigrationChoices(true, listOf(MigrationPair(source.second, destination.second))),
            ) { true }
            repository.commitMigration(plan) { true }
            for ((sourceId, url, childUrl) in listOf(
                Triple(31L, "/old", "/old-child"),
                Triple(32L, "/new", "/new-child"),
            )) {
                val edition = EditionKey(repository.scope.collectionId, f.stack, sourceId, url)
                val child = ItemKey(edition.id, childUrl)
                val state = repository.state()
                if (state.editions.values.flatten().none { it.value.key == edition }) {
                    repository.author(DeclareEdition(edition, "Title", "Source $sourceId"))
                }
                if (state.items.values.flatten().none { it.value.key == child }) {
                    repository.author(DeclareItem(child, "Item"))
                }
                val native = if (sourceId == 31L) source else destination
                repository.bindEdition(edition, native.first)
                repository.bindItem(child, native.second)
            }
        }
    }

    private suspend fun bind(f: SyncSqliteFixture, repository: SyncPersistence) {
        for (source in listOf(true, false)) {
            val (edition, item) = repository.key(f.stack, source)
            val parent = requireNotNull(
                f.scalar(
                    "SELECT id FROM ${f.titleTable} WHERE source_id=${edition.sourceId} AND remote_url='${edition.url}'",
                ),
            ).toLong()
            val child = requireNotNull(
                f.scalar(
                    "SELECT id FROM ${f.itemTable} WHERE ${f.titleTable}_id=$parent AND remote_url='${item.url}'",
                ),
            ).toLong()
            repository.bindEdition(edition, parent)
            repository.bindItem(item, child)
        }
    }

    private fun SyncPersistence.transfer() = this as MigrationTransferPersistence
    private fun SyncPersistence.key(stack: Stack, source: Boolean): Pair<EditionKey, ItemKey> {
        val edition = EditionKey(scope.collectionId, stack, if (source) 31 else 32, if (source) "/old" else "/new")
        return edition to ItemKey(edition.id, if (source) "/old-child" else "/new-child")
    }

    private suspend fun SyncPersistence.complete(stack: Stack, value: Boolean) {
        val (edition, item) = key(stack, true)
        val state = state()
        val cycle = state.itemCycles.getValue(item.id)
        val field = FieldRef(Field.COMPLETION, edition.id, item.id, cycle = cycle)
        author(SetCompletion(edition.id, item.id, cycle, value, true), state.registers[field]?.provenance.orEmpty())
    }

    private fun SyncState.completed(repository: SyncPersistence, stack: Stack): Boolean {
        val (edition, item) = repository.key(stack, false)
        val cycle = itemCycles.getValue(item.id)
        return (registers[FieldRef(Field.COMPLETION, edition.id, item.id, cycle = cycle)]?.value as? Value.BooleanValue)
            ?.value ?: false
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `keeping destination progress survives an unrelated later source bookmark change`(stack: Stack) =
        runBlocking<Unit> {
            for (corruption in listOf(null, "{}", "not-json")) {
                SyncSqliteFixture(stack).use { f ->
                    val repository = migrate(f)
                    repository.complete(stack, true)
                    val (destination, target) = repository.key(stack, false)
                    var state = repository.state()
                    var cycle = state.itemCycles.getValue(target.id)
                    val completed = FieldRef(Field.COMPLETION, destination.id, target.id, cycle = cycle)
                    repository.author(
                        SetCompletion(destination.id, target.id, cycle, false, true),
                        state.registers[completed]?.provenance.orEmpty(),
                    )
                    state = repository.state()
                    cycle = state.itemCycles.getValue(target.id)
                    val position = FieldRef(Field.POSITION, destination.id, target.id, cycle = cycle)
                    val retainedPosition = identityHash("destination-retained-position", stack.name)
                    repository.author(
                        Reposition(
                            destination.id,
                            target.id,
                            cycle,
                            if (stack == Stack.MANGA) Position.Pages(500) else Position.Milliseconds(500),
                            retainedPosition,
                        ),
                        state.registers[position]?.provenance.orEmpty(),
                        operationId = retainedPosition,
                    )
                    repository.complete(stack, true)
                    val manifest = repository.pendingMigrationContinuity().single()
                    manifest.status shouldBe
                        MigrationContinuityStatus.NEEDS_REVIEW
                    val review = repository.previewMigrationPositionReview(manifest.migrationId, "/old-child")
                    repository.resolveMigrationPositionReview(review, copyPosition = false) { true }
                    repository.pendingMigrationContinuity().single().status shouldBe
                        MigrationContinuityStatus.WAITING_FOR_SERVER
                    if (corruption != null) {
                        f.execute("UPDATE sync_migration_link_item SET source_field_baselines='$corruption'")
                    }
                    val (source, child) = repository.key(stack, true)
                    val bookmark = FieldRef(Field.BOOKMARK, source.id, child.id)
                    repository.author(
                        SetBookmark(source.id, child.id, false),
                        repository.state().registers[bookmark]?.provenance.orEmpty(),
                    )
                    val native = requireNotNull(f.scalar("SELECT id FROM ${f.itemTable} WHERE remote_url='/new-child'"))
                    listOf(
                        f.scalar("SELECT ${f.completionColumn} FROM ${f.itemTable} WHERE id=$native"),
                        f.scalar("SELECT ${f.progressColumn} FROM ${f.itemTable} WHERE id=$native"),
                        f.scalar("SELECT user_bookmark FROM ${f.itemTable} WHERE id=$native"),
                    ) shouldBe listOf("0", "500", "0")
                    repository.state().completed(repository, stack) shouldBe false
                    repository.complete(stack, true)
                    listOf(
                        f.scalar("SELECT ${f.completionColumn} FROM ${f.itemTable} WHERE id=$native"),
                        f.scalar("SELECT ${f.progressColumn} FROM ${f.itemTable} WHERE id=$native"),
                        f.scalar("SELECT user_bookmark FROM ${f.itemTable} WHERE id=$native"),
                    ) shouldBe listOf("1", "500", "0")
                    val sourceState = repository.state()
                    val sourceCycle = sourceState.itemCycles.getValue(child.id)
                    val sourcePosition = FieldRef(Field.POSITION, source.id, child.id, cycle = sourceCycle)
                    val zero = identityHash("source-explicit-zero-position", stack.name, corruption.orEmpty())
                    repository.author(
                        Reposition(
                            source.id,
                            child.id,
                            sourceCycle,
                            if (stack == Stack.MANGA) Position.Pages(0) else Position.Milliseconds(0),
                            zero,
                        ),
                        sourceState.registers[sourcePosition]?.provenance.orEmpty(),
                        operationId = zero,
                    )
                    f.scalar("SELECT ${f.progressColumn} FROM ${f.itemTable} WHERE id=$native") shouldBe "0"
                    repository.state().rejected shouldBe emptyMap()
                }
            }
        }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `scoped partial position copy uses a reviewed valid idempotent import branch`(stack: Stack) =
        runBlocking<Unit> {
            SyncSqliteFixture(stack).use { f ->
                val repository = migrate(f)
                val (edition, child) = repository.key(stack, true)
                val state = repository.state()
                val cycle = state.itemCycles.getValue(child.id)
                val field = FieldRef(Field.POSITION, edition.id, child.id, cycle = cycle)
                val reposition = identityHash("source-partial-position", stack.name)
                repository.author(
                    Reposition(
                        edition.id,
                        child.id,
                        cycle,
                        if (stack == Stack.MANGA) Position.Pages(150) else Position.Milliseconds(150),
                        reposition,
                    ),
                    state.registers[field]?.provenance.orEmpty(),
                    operationId = reposition,
                )
                val manifest = repository.pendingMigrationContinuity().single()
                manifest.status shouldBe MigrationContinuityStatus.NEEDS_POSITION_REVIEW
                val review = repository.previewMigrationPositionReview(manifest.migrationId, "/old-child")
                repository.resolveMigrationPositionReview(review, copyPosition = true) { true }
                val beforeRetry = repository.outbox()
                repository.resolveMigrationPositionReview(review, copyPosition = true) { true }
                repository.outbox() shouldBe beforeRetry
                val native = requireNotNull(f.scalar("SELECT id FROM ${f.itemTable} WHERE remote_url='/new-child'"))
                f.scalar("SELECT ${f.progressColumn} FROM ${f.itemTable} WHERE id=$native") shouldBe "150"
                val decision = repository.outbox().last {
                    (it.operation.payload as? ImportDecision)?.field?.kind ==
                        Field.POSITION
                }
                    .operation.payload as ImportDecision
                (decision.choice as Value.PositionValue).branchId shouldBe
                    ProgressCycles.importBranch(decision.importSourceId, decision.decisionId)
                repository.state().rejected shouldBe emptyMap()
            }
        }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `manual position copy keeps its causal protection against an earlier peer reset`(stack: Stack) =
        runBlocking<Unit> {
            SyncSqliteFixture(stack).use { a ->
                val first = migrate(a)
                val frozen = first.transfer().pendingMigrationTransfers(4) { true }.single()
                val (source, child) = first.key(stack, true)
                val state = first.state()
                val cycle = state.itemCycles.getValue(child.id)
                val field = FieldRef(Field.POSITION, source.id, child.id, cycle = cycle)
                val id = identityHash("source-position-before-copy", stack.name)
                first.author(
                    Reposition(
                        source.id,
                        child.id,
                        cycle,
                        if (stack == Stack.MANGA) Position.Pages(150) else Position.Milliseconds(150),
                        id,
                    ),
                    state.registers[field]?.provenance.orEmpty(),
                    operationId = id,
                )
                SyncSqliteFixture(stack).use { b ->
                    b.seed("/old", "/old-child", 31)
                    b.seed("/new", "/new-child", 32)
                    val second = b.repository(SyncScope("collection", "epoch", "tablet"))
                    first.outbox().forEach { second.receive(it.bytes()) }
                    bind(b, second)
                    second.transfer().applyMigrationTransfers(
                        0,
                        1,
                        listOf(ConfirmedMigrationTransfer(frozen, 1, "d".repeat(64))),
                    ) { true }
                    second.reconcileMigrationContinuity { true }
                    val remote = second.author(
                        ResetProgress(source.id, child.id, second.state().itemCycles.getValue(child.id)),
                    )
                    val review = first.previewMigrationPositionReview(frozen.migrationId, "/old-child")
                    first.resolveMigrationPositionReview(review, copyPosition = true) { true }
                    val target = requireNotNull(a.scalar("SELECT id FROM ${a.itemTable} WHERE remote_url='/new-child'"))
                    first.receive(remote.bytes())
                    a.scalar("SELECT ${a.progressColumn} FROM ${a.itemTable} WHERE id=$target") shouldBe "150"
                    first.pendingMigrationContinuity().single().status shouldBe MigrationContinuityStatus.NEEDS_REVIEW
                    first.author(ResetProgress(source.id, child.id, first.state().itemCycles.getValue(child.id)))
                    a.scalar("SELECT ${a.progressColumn} FROM ${a.itemTable} WHERE id=$target") shouldBe "0"
                    first.state().rejected shouldBe emptyMap()
                }
            }
        }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `half enrolled destination without a reviewed favorite basis cannot overwrite the incorporation intent`(
        stack: Stack,
    ) = runBlocking<Unit> {
        SyncSqliteFixture(stack).use { f ->
            val source = f.seed("/old", "/old-child", 31)
            val destination = f.seed("/new", "/new-child", 32)
            val repository = f.repository()
            for ((sourceId, url, childUrl) in listOf(
                Triple(31L, "/old", "/old-child"),
                Triple(32L, "/new", "/new-child"),
            )) {
                val edition = EditionKey(repository.scope.collectionId, stack, sourceId, url)
                val native = if (sourceId == 31L) source else destination
                repository.author(DeclareEdition(edition, "Title", "Source $sourceId"))
                repository.author(DeclareItem(ItemKey(edition.id, childUrl), "Item"))
                repository.bindEdition(edition, native.first)
                repository.bindItem(ItemKey(edition.id, childUrl), native.second)
            }
            val plan = repository.planMigration(
                repository.observeMigration(source.first, destination.first) { true },
                MigrationChoices(true, listOf(MigrationPair(source.second, destination.second))),
            ) { true }
            val before = repository.outbox().map { it.bytes().toList() }
            val favorites = f.rows("SELECT id, favorite FROM ${f.titleTable} ORDER BY id", 2)
            shouldThrowAny { repository.commitMigration(plan) { true } }
            repository.outbox().map { it.bytes().toList() } shouldBe before
            f.rows("SELECT id, favorite FROM ${f.titleTable} ORDER BY id", 2) shouldBe favorites
            repository.pendingMigrationContinuity() shouldBe emptyList()
            f.scalar("SELECT COUNT(*) FROM sync_migration_transport") shouldBe "0"
        }
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `frozen migration survives local mutation restart and response loss before acknowledged removal`(stack: Stack) =
        runBlocking<Unit> {
            val queries = mutableListOf<String>()
            val f = SyncSqliteFixture(stack, observeQuery = queries::add)
            var closed = false
            try {
                val repository = migrate(f)
                val transfer = repository.transfer()
                val frozen = transfer.pendingMigrationTransfers(4) { true }.single()
                repository.complete(stack, true)
                transfer.pendingMigrationTransfers(4) { true }.single() shouldBe frozen
                val outbox = repository.outbox().associate { it.operation.operationId to it.bytes().toList() }
                f.closeConnection()
                closed = true
                SyncSqliteFixture(stack, f.directory, create = false, observeQuery = queries::add).use { reopened ->
                    val restored = reopened.repository()
                    restored.transfer().pendingMigrationTransfers(4) { true }.single() shouldBe frozen
                    val confirmed = ConfirmedMigrationTransfer(frozen, 1, "d".repeat(64))
                    shouldThrowAny { restored.transfer().confirmMigrationTransfer(confirmed) { false } }
                    restored.transfer().pendingMigrationTransfers(4) { true }.size shouldBe 1
                    restored.transfer().confirmMigrationTransfer(confirmed) { true }
                    restored.transfer().confirmMigrationTransfer(confirmed) { true }
                    queries.clear()
                    restored.transfer().pendingMigrationTransfers(4) { true } shouldBe emptyList()
                    queries.none { "FROM sync_migration_link_item" in it } shouldBe true
                    restored.pendingMigrationContinuity().single().serverRevision shouldBe 1L
                    restored.outbox().associate { it.operation.operationId to it.bytes().toList() } shouldBe outbox
                    restored.transfer().migrationTransferRevision { true } shouldBe 0L
                    reopened.scalar("PRAGMA integrity_check") shouldBe "ok"
                }
            } finally {
                if (!closed) f.close()
            }
        }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `remote non digest migration identity retains offline progress and explicit unread`(
        stack: Stack,
    ) = runBlocking<Unit> {
        SyncSqliteFixture(stack).use { a ->
            val first = migrate(a)
            val frozen = first.transfer().pendingMigrationTransfers(4) {
                true
            }.single().copy(migrationId = "migration-test")
            SyncSqliteFixture(stack).use { b ->
                b.seed("/old", "/old-child", 31)
                b.seed("/new", "/new-child", 32)
                b.seed("/unrelated", "/unrelated-item", 99)
                val second = b.repository(SyncScope("collection", "epoch", "tablet"))
                first.outbox().forEach { second.receive(it.bytes()) }
                bind(b, second)
                second.complete(stack, true)
                val confirmed = ConfirmedMigrationTransfer(frozen, 1, "d".repeat(64))
                second.transfer().applyMigrationTransfers(0, 1, listOf(confirmed)) { true }
                second.transfer().migrationTransferRevision { true } shouldBe 1L
                second.resolveMigrationContinuity(MigrationLocator(31, "/old", "/old-child")).destination shouldBe
                    MigrationLocator(32, "/new", "/new-child")
                second.reconcileMigrationContinuity { true }
                second.state().completed(second, stack) shouldBe true
                second.pendingMigrationContinuity().single().baselineVersion shouldBe 2
                val (edition, item) = second.key(stack, false)
                val binding = b.scalar("SELECT local_id FROM sync_binding WHERE stable_id='${item.id}'")
                (binding?.toLongOrNull()?.let { it > 0 } == true) shouldBe true
                second.complete(stack, false)
                second.reconcileMigrationContinuity { true }
                second.state().completed(second, stack) shouldBe false
                second.pendingMigrationContinuity().single().status shouldBe
                    MigrationContinuityStatus.WAITING_FOR_SERVER
                second.transfer().pendingMigrationTransfers(4) { true } shouldBe emptyList()
                b.scalar("SELECT COUNT(*) FROM sync_migration_cursor") shouldBe "1"
                edition.sourceId shouldBe 32
            }
        }
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `destination intent after the portable anchor blocks automatic overwrite and wrong epoch rolls back cursor`(
        stack: Stack,
    ) = runBlocking<Unit> {
        SyncSqliteFixture(stack).use { a ->
            val first = migrate(a)
            val frozen = first.transfer().pendingMigrationTransfers(4) { true }.single()
            SyncSqliteFixture(stack).use { b ->
                b.seed("/old", "/old-child", 31)
                b.seed("/new", "/new-child", 32)
                val second = b.repository(SyncScope("collection", "epoch", "tablet"))
                first.outbox().forEach { second.receive(it.bytes()) }
                bind(b, second)
                val (edition, item) = second.key(stack, false)
                second.author(SetBookmark(edition.id, item.id, true))
                second.complete(stack, true)
                val confirmed = ConfirmedMigrationTransfer(frozen, 1, "d".repeat(64))
                shouldThrowAny {
                    second.transfer().applyMigrationTransfers(
                        0,
                        1,
                        listOf(
                            confirmed.copy(
                                manifest = frozen.copy(dataEpoch = "other-epoch"),
                            ),
                        ),
                    ) { true }
                }
                second.transfer().migrationTransferRevision { true } shouldBe 0L
                second.pendingMigrationContinuity() shouldBe emptyList()
                second.transfer().applyMigrationTransfers(0, 1, listOf(confirmed)) { true }
                second.reconcileMigrationContinuity { true }.needsReview shouldBe 1
                second.state().completed(second, stack) shouldBe false
                second.pendingMigrationContinuity().single().status shouldBe
                    MigrationContinuityStatus.NEEDS_REVIEW
                shouldThrowAny { second.transfer().applyMigrationTransfers(0, 1, listOf(confirmed)) { true } }
                second.transfer().migrationTransferRevision { true } shouldBe 1L
                b.scalar("PRAGMA integrity_check") shouldBe "ok"
            }
        }
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `export preserves reviewed anchors when conflicting destination intent already requires review`(stack: Stack) =
        runBlocking<Unit> {
            for (legacyBaseline in listOf(false, true)) {
                SyncSqliteFixture(stack).use { a ->
                    val first = migrate(a)
                    val reviewed = first.pendingMigrationContinuity().single().pairs.single()
                    val (destination, child) = first.key(stack, false)
                    first.author(SetBookmark(destination.id, child.id, true))
                    first.complete(stack, true)
                    first.pendingMigrationContinuity().single().status shouldBe
                        MigrationContinuityStatus.NEEDS_REVIEW
                    if (legacyBaseline) {
                        a.execute("UPDATE sync_migration_link SET baseline_version=1")
                        a.execute(
                            "UPDATE sync_migration_link_item SET source_baseline='${"0".repeat(64)}', " +
                                "destination_baseline='${"1".repeat(64)}'",
                        )
                    }
                    val frozen = first.transfer().pendingMigrationTransfers(4) { true }.single()
                    if (!legacyBaseline) {
                        frozen.pairs.single().sourceBaseline shouldBe reviewed.sourceBaseline
                        frozen.pairs.single().destinationBaseline shouldBe reviewed.destinationBaseline
                    }
                    SyncSqliteFixture(stack).use { b ->
                        b.seed("/old", "/old-child", 31)
                        b.seed("/new", "/new-child", 32)
                        val second = b.repository(SyncScope("collection", "epoch", "tablet"))
                        first.outbox().forEach { second.receive(it.bytes()) }
                        bind(b, second)
                        second.transfer().applyMigrationTransfers(
                            0,
                            1,
                            listOf(ConfirmedMigrationTransfer(frozen, 1, "d".repeat(64))),
                        ) { true }
                        second.reconcileMigrationContinuity { true }.needsReview shouldBe 1
                        second.pendingMigrationContinuity().single().status shouldBe
                            MigrationContinuityStatus.NEEDS_REVIEW
                        second.state().completed(second, stack) shouldBe false
                    }
                }
            }
        }

    private suspend fun derivedTwins(
        stack: Stack,
        action: suspend (SyncPersistence, SyncPersistence) -> Unit,
    ) {
        SyncSqliteFixture(stack).use { a ->
            val first = migrate(a)
            val frozen = first.transfer().pendingMigrationTransfers(4) { true }.single()
            val initial = first.outbox()
            SyncSqliteFixture(stack).use { b ->
                b.seed("/old", "/old-child", 31)
                b.seed("/new", "/new-child", 32)
                val second = b.repository(SyncScope("collection", "epoch", "tablet"))
                initial.forEach { second.receive(it.bytes()) }
                bind(b, second)
                second.transfer().applyMigrationTransfers(
                    0,
                    1,
                    listOf(ConfirmedMigrationTransfer(frozen, 1, "d".repeat(64))),
                ) { true }
                val (edition, child) = first.key(stack, true)
                val sourceState = first.state()
                val cycle = sourceState.itemCycles.getValue(child.id)
                val remote = StoredOperation.create(
                    Operation(
                        "collection",
                        stack,
                        "epoch",
                        "laptop",
                        1,
                        "late-source-completion",
                        SetCompletion(edition.id, child.id, cycle, true, true),
                        initial.groupBy { it.operation.deviceId }.mapValues { (_, events) ->
                            events.maxOf { it.operation.sequence }
                        },
                    ),
                )
                first.receive(remote.bytes())
                second.receive(remote.bytes())
                first.reconcileMigrationContinuity { true }
                second.reconcileMigrationContinuity { true }
                val decisionsA = first.outbox().filter { it.operation.payload is ImportDecision }
                    .filter { it.operation.operationId !in initial.map { it.operation.operationId }.toSet() }
                val decisionsB = second.outbox().filter { it.operation.payload is ImportDecision }
                decisionsA.isNotEmpty() shouldBe true
                decisionsB.isNotEmpty() shouldBe true
                decisionsA.map { it.operation.operationId }.toSet()
                    .intersect(decisionsB.map { it.operation.operationId }.toSet()) shouldBe emptySet()
                decisionsA.forEach { second.receive(it.bytes()) }
                decisionsB.forEach { first.receive(it.bytes()) }
                first.state().completed(first, stack) shouldBe true
                second.state().completed(second, stack) shouldBe true
                action(first, second)
            }
        }
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `two writers retain later explicit unread after merging their independent derived decisions`(stack: Stack) =
        runBlocking<Unit> {
            derivedTwins(stack) { first, second ->
                first.complete(stack, false)
                first.pendingMigrationContinuity().single().status shouldBe
                    MigrationContinuityStatus.WAITING_FOR_SERVER
                first.state().completed(first, stack) shouldBe false
                first.outbox().forEach { second.receive(it.bytes()) }
                second.outbox().forEach { first.receive(it.bytes()) }
                first.reconcileMigrationContinuity { true }
                second.reconcileMigrationContinuity { true }
                first.pendingMigrationContinuity().single().status shouldBe
                    MigrationContinuityStatus.WAITING_FOR_SERVER
                second.pendingMigrationContinuity().single().status shouldBe
                    MigrationContinuityStatus.WAITING_FOR_SERVER
                first.state().completed(first, stack) shouldBe false
                second.state().completed(second, stack) shouldBe false
            }
        }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `explicit unread source no op remains a destination intent against another device offline read`(
        stack: Stack,
    ) = runBlocking<Unit> {
        SyncSqliteFixture(stack).use { a ->
            val first = migrate(a)
            val frozen = first.transfer().pendingMigrationTransfers(4) { true }.single()
            SyncSqliteFixture(stack).use { b ->
                b.seed("/old", "/old-child", 31)
                b.seed("/new", "/new-child", 32)
                val second = b.repository(SyncScope("collection", "epoch", "tablet"))
                first.outbox().forEach { second.receive(it.bytes()) }
                bind(b, second)
                second.transfer().applyMigrationTransfers(
                    0,
                    1,
                    listOf(ConfirmedMigrationTransfer(frozen, 1, "d".repeat(64))),
                ) { true }
                second.reconcileMigrationContinuity { true }
                first.complete(stack, false)
                val (edition, child) = second.key(stack, false)
                val state = second.state()
                val cycle = state.itemCycles.getValue(child.id)
                val field = FieldRef(Field.COMPLETION, edition.id, child.id, cycle = cycle)
                second.author(
                    SetCompletion(edition.id, child.id, cycle, true, true),
                    state.registers[field]?.provenance.orEmpty(),
                )
                first.outbox().forEach { second.receive(it.bytes()) }
                second.outbox().forEach { first.receive(it.bytes()) }
                for (repository in listOf(first, second)) {
                    val candidates = repository.state().registers.getValue(field).candidates
                    candidates.map { it.value }.toSet() shouldBe
                        setOf(Value.BooleanValue(false), Value.BooleanValue(true))
                }
            }
        }
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `source intent concurrent with keep destination cannot silently override the reviewed unread state`(
        stack: Stack,
    ) = runBlocking<Unit> {
        derivedTwins(stack) { first, second ->
            val (destination, target) = first.key(stack, false)
            val state = first.state()
            val cycle = state.itemCycles.getValue(target.id)
            val field = FieldRef(Field.COMPLETION, destination.id, target.id, cycle = cycle)
            first.author(
                SetCompletion(destination.id, target.id, cycle, false, true),
                state.registers[field]?.provenance.orEmpty(),
            )
            first.outbox().forEach { second.receive(it.bytes()) }
            second.state().completed(second, stack) shouldBe false
            val known = second.outbox().map { it.operation.operationId }.toSet()
            second.complete(stack, true)
            val queued = second.outbox().filter { it.operation.operationId !in known }
            queued.size shouldBe 1
            first.complete(stack, true)
            val migration = first.pendingMigrationContinuity().single()
            migration.status shouldBe MigrationContinuityStatus.NEEDS_REVIEW
            val review = first.previewMigrationPositionReview(migration.migrationId, "/old-child")
            first.resolveMigrationPositionReview(review, copyPosition = false) { true }
            first.state().completed(first, stack) shouldBe false
            queued.forEach { first.receive(it.bytes()) }
            first.state().completed(first, stack) shouldBe false
            first.pendingMigrationContinuity().single().status shouldBe MigrationContinuityStatus.NEEDS_REVIEW
            val (source, child) = first.key(stack, true)
            val sourceState = first.state()
            val sourceCycle = sourceState.itemCycles.getValue(child.id)
            val sourceField = FieldRef(Field.COMPLETION, source.id, child.id, cycle = sourceCycle)
            val wrapper = identityHash("unproved-import-wrapper", stack.name)
            val basis = sourceState.registers[sourceField]?.provenance.orEmpty()
            first.author(
                ImportDecision("f".repeat(64), wrapper, basis, sourceField, Value.BooleanValue(true)),
                basis,
                Origin.IMPORT,
                wrapper,
            )
            first.state().completed(first, stack) shouldBe false
            first.pendingMigrationContinuity().single().status shouldBe MigrationContinuityStatus.NEEDS_REVIEW
            first.complete(stack, true)
            first.state().completed(first, stack) shouldBe true
            first.pendingMigrationContinuity().single().status shouldBe MigrationContinuityStatus.WAITING_FOR_SERVER
        }
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `current privacy history barriers remain in exact cuts without blocking derived progress reconciliation`(
        stack: Stack,
    ) = runBlocking<Unit> {
        derivedTwins(stack) { first, second ->
            first.author(ClearHistory(HistoryScope()))
            first.complete(stack, false)
            first.pendingMigrationContinuity().single().status shouldBe
                MigrationContinuityStatus.WAITING_FOR_SERVER
            first.state().completed(first, stack) shouldBe false
            first.outbox().forEach { second.receive(it.bytes()) }
            second.reconcileMigrationContinuity { true }
            second.pendingMigrationContinuity().single().status shouldBe
                MigrationContinuityStatus.WAITING_FOR_SERVER
            second.state().completed(second, stack) shouldBe false
            second.state().history.barriers.isNotEmpty() shouldBe true
        }
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `derived proof never discards same value ABA reset or unrelated import destination intentions`(stack: Stack) =
        runBlocking<Unit> {
            for (mode in listOf("same-value", "aba", "reset", "foreign-import", "forged-choice", "forged-same-value")) {
                derivedTwins(stack) { first, second ->
                    val (edition, child) = first.key(stack, false)
                    fun bookmarkField() = FieldRef(Field.BOOKMARK, edition.id, child.id)
                    suspend fun bookmark(value: Boolean) {
                        val field = bookmarkField()
                        first.author(
                            SetBookmark(edition.id, child.id, value),
                            first.state().registers[field]?.provenance.orEmpty(),
                        )
                    }
                    when (mode) {
                        "same-value" -> bookmark(true)
                        "aba" -> {
                            bookmark(false)
                            bookmark(true)
                        }
                        "reset" -> {
                            val state = first.state()
                            first.author(ResetProgress(edition.id, child.id, state.itemCycles.getValue(child.id)))
                            val reset = first.state()
                            val cycle = reset.itemCycles.getValue(child.id)
                            val field = FieldRef(Field.COMPLETION, edition.id, child.id, cycle = cycle)
                            first.author(
                                SetCompletion(edition.id, child.id, cycle, true, true),
                                reset.registers[field]?.provenance.orEmpty(),
                            )
                        }
                        else -> {
                            val field = bookmarkField()
                            val basis = first.state().registers[field]?.provenance.orEmpty()
                            val manifest = first.pendingMigrationContinuity().single()
                            val forged = mode.startsWith("forged-")
                            val id = if (forged) {
                                identityHash(
                                    "migration-continuity-decision-v2",
                                    manifest.migrationId,
                                    manifest.pairs.single().sourceBaseline,
                                    field.toString(),
                                    first.scope.deviceId,
                                )
                            } else {
                                "explicit-destination-import"
                            }
                            val source = if (forged) migrationImportSource(manifest.migrationId) else "e".repeat(64)
                            first.author(
                                ImportDecision(source, id, basis, field, Value.BooleanValue(mode != "forged-choice")),
                                basis,
                                Origin.IMPORT,
                                id,
                            )
                        }
                    }
                    first.complete(stack, false)
                    first.pendingMigrationContinuity().single().status shouldBe
                        MigrationContinuityStatus.NEEDS_REVIEW
                    first.state().completed(first, stack) shouldBe true
                    first.outbox().forEach { second.receive(it.bytes()) }
                    second.reconcileMigrationContinuity { true }
                    second.pendingMigrationContinuity().single().status shouldBe
                        MigrationContinuityStatus.NEEDS_REVIEW
                    second.state().completed(second, stack) shouldBe true
                }
            }
        }
}
