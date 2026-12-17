package aniyomi.data.sync.causal

import aniyomi.domain.sync.causal.DeclareEdition
import aniyomi.domain.sync.causal.EditionKey
import aniyomi.domain.sync.causal.MigrationChoices
import aniyomi.domain.sync.causal.MigrationPair
import aniyomi.domain.sync.causal.Operation
import aniyomi.domain.sync.causal.Origin
import aniyomi.domain.sync.causal.Stack
import aniyomi.domain.sync.causal.StoredOperation
import aniyomi.domain.sync.causal.SyncDeliveryCut
import aniyomi.domain.sync.causal.SyncScope
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.shouldBe
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource

class IncognitoOutboxInvariantTest {

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `causal outbox rejects enqueueing Origin INCOGNITO operations`(stack: Stack) = runBlocking<Unit> {
        SyncSqliteFixture(stack).use { f ->
            val scope = SyncScope("collection", "epoch-1", "phone")
            val edition = EditionKey(scope.collectionId, stack, 42L, "/incognito-title")
            val incognitoOp = StoredOperation.create(
                Operation(
                    collectionId = scope.collectionId,
                    stack = stack,
                    dataEpoch = scope.dataEpoch,
                    deviceId = scope.deviceId,
                    sequence = 1L,
                    operationId = "incognito-op-1",
                    payload = DeclareEdition(edition, "Secret", "Ext"),
                    origin = Origin.INCOGNITO,
                ),
            )
            val repo = if (stack == Stack.MANGA) {
                MangaSyncRepository(requireNotNull(f.mangaHandler), scope, controlAccountId = "acct")
            } else {
                AnimeSyncRepository(requireNotNull(f.animeHandler), scope, controlAccountId = "acct")
            }
            repo.transaction { store ->
                shouldThrow<IllegalArgumentException> {
                    store.enqueue(incognitoOp)
                }
                shouldThrow<IllegalArgumentException> {
                    store.enqueueReviewed(Event(incognitoOp, incognitoOp.hash, "applied"))
                }
            }
        }
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `publication queue hard-asserts if an Origin INCOGNITO row is ever present in outbox`(stack: Stack) =
        runBlocking<Unit> {
            SyncSqliteFixture(stack).use { f ->
                val scope = SyncScope("collection", "epoch-1", "phone")
                val repo = if (stack == Stack.MANGA) {
                    MangaSyncRepository(requireNotNull(f.mangaHandler), scope, controlAccountId = "acct")
                } else {
                    AnimeSyncRepository(requireNotNull(f.animeHandler), scope, controlAccountId = "acct")
                }
                repo.activateDelivery(emptyDeliveryCut()) { true }

                val edition = EditionKey(scope.collectionId, stack, 42L, "/incognito-title")
                val incognitoOp = StoredOperation.create(
                    Operation(
                        collectionId = scope.collectionId,
                        stack = stack,
                        dataEpoch = scope.dataEpoch,
                        deviceId = scope.deviceId,
                        sequence = 1L,
                        operationId = "corrupt-incognito-op",
                        payload = DeclareEdition(edition, "Secret", "Ext"),
                        origin = Origin.INCOGNITO,
                    ),
                )
                val scopeRowId = f.scopeRowId(scope.collectionId, scope.dataEpoch)
                val writerRowId = f.writerRowId(scope.deviceId)
                val hex = incognitoOp.bytes().joinToString("") { "%02x".format(it) }
                f.execute(
                    "INSERT INTO sync_event(" +
                        "scope_rowid, operation_id, writer_rowid, sequence, original_hash, " +
                        "projection_bytes, status" +
                        ") VALUES (" +
                        "$scopeRowId, 'corrupt-incognito-op', $writerRowId, 1, '${incognitoOp.hash}', " +
                        "X'$hex', 'pending'" +
                        ")",
                )
                f.execute(
                    "INSERT INTO sync_outbox(" +
                        "scope_rowid, operation_id, writer_rowid, sequence, original_hash, " +
                        "original_bytes, suppressed" +
                        ") VALUES (" +
                        "$scopeRowId, 'corrupt-incognito-op', $writerRowId, 1, '${incognitoOp.hash}', X'$hex', 0" +
                        ")",
                )

                shouldThrow<IllegalStateException> {
                    repo.nextPublication { true }
                }
                shouldThrow<IllegalStateException> {
                    repo.nextPublications(16, 262_144) { true }
                }
            }
        }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `incognito title migration declares undeclared source edition and exports zero pairs without leaking item URLs`(
        stack: Stack,
    ) = runBlocking<Unit> {
        SyncSqliteFixture(stack).use { f ->
            val scope = SyncScope("collection", "epoch-1", "phone")
            val (sourceTitleId, sourceItemId) = f.seed(url = "/old-incognito", itemUrl = "/secret-ch-1", source = 31L)
            val (destTitleId, destItemId) = f.seed(url = "/new-incognito", itemUrl = "/secret-dest-1", source = 32L)
            f.execute("UPDATE ${f.titleTable} SET favorite = 1 WHERE id = $sourceTitleId")
            f.execute("UPDATE ${f.itemTable} SET ${f.completionColumn} = 1 WHERE id = $sourceItemId")

            val repo = if (stack == Stack.MANGA) {
                MangaSyncRepository(
                    requireNotNull(f.mangaHandler),
                    scope,
                    controlAccountId = "acct",
                    omitProgressForSource = { it == 31L || it == 32L },
                )
            } else {
                AnimeSyncRepository(
                    requireNotNull(f.animeHandler),
                    scope,
                    controlAccountId = "acct",
                    omitProgressForSource = { it == 31L || it == 32L },
                )
            }
            repo.activateDelivery(emptyDeliveryCut()) { true }

            val snapshot = repo.observeMigration(sourceTitleId, destTitleId) { true }
            val choices = MigrationChoices(
                replace = true,
                pairs = listOf(MigrationPair(sourceItemId, destItemId)),
                categories = false,
                associations = false,
                history = true,
            )
            val plan = repo.planMigration(snapshot, choices) { true }
            val result = repo.commitMigration(plan, emptySet()) { true }
            result.complete shouldBe true

            // Both source (pre-plan undeclared) and destination editions are declared in sync state.
            val state = repo.state()
            val sourceEditionId = EditionKey(scope.collectionId, stack, 31L, "/old-incognito").id
            val destEditionId = EditionKey(scope.collectionId, stack, 32L, "/new-incognito").id
            (sourceEditionId in state.editions) shouldBe true
            (destEditionId in state.editions) shouldBe true
            // Zero items declared for incognito titles.
            state.items shouldBe emptyMap()

            // Exported transfer manifest emits pairCount = 0 (no incognito item URLs leaked).
            val pending = repo.pendingMigrationTransfers(4) { true }
            pending.size shouldBe 1
            pending.single().pairs shouldBe emptyList()
        }
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `turning off Global Incognito before export still leaks zero incognito migration pairs`(stack: Stack) =
        runBlocking<Unit> {
            SyncSqliteFixture(stack).use { f ->
                val scope = SyncScope("collection", "epoch-1", "phone")
                val (sourceTitleId, sourceItemId) = f.seed(url = "/old-global", itemUrl = "/secret-a", source = 31L)
                val (destTitleId, destItemId) = f.seed(url = "/new-global", itemUrl = "/secret-b", source = 32L)
                f.execute("UPDATE ${f.titleTable} SET favorite = 1 WHERE id = $sourceTitleId")
                f.execute("UPDATE ${f.itemTable} SET ${f.completionColumn} = 1 WHERE id = $sourceItemId")

                var globalIncognito = true
                val repo = if (stack == Stack.MANGA) {
                    MangaSyncRepository(
                        requireNotNull(f.mangaHandler),
                        scope,
                        controlAccountId = "acct",
                        omitProgressForSource = { globalIncognito },
                    )
                } else {
                    AnimeSyncRepository(
                        requireNotNull(f.animeHandler),
                        scope,
                        controlAccountId = "acct",
                        omitProgressForSource = { globalIncognito },
                    )
                }
                repo.activateDelivery(emptyDeliveryCut()) { true }

                val snapshot = repo.observeMigration(sourceTitleId, destTitleId) { true }
                val choices = MigrationChoices(
                    replace = true,
                    pairs = listOf(MigrationPair(sourceItemId, destItemId)),
                    history = true,
                )
                val plan = repo.planMigration(snapshot, choices) { true }
                repo.commitMigration(plan, emptySet()) { true }.complete shouldBe true

                // Continuity persisted during Global Incognito must contain zero incognito pairs.
                repo.pendingMigrationContinuity().single().pairs shouldBe emptyList()

                // Turning off Global Incognito before export must still export zero pairs.
                globalIncognito = false
                val exported = repo.pendingMigrationTransfers(4) { true }.single()
                exported.pairs shouldBe emptyList()
            }
        }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `migration continuity reconcile skips links whose source or destination is incognito`(stack: Stack) =
        runBlocking<Unit> {
            SyncSqliteFixture(stack).use { f ->
                val scope = SyncScope("collection", "epoch-1", "phone")
                val (sourceTitleId, sourceItemId) = f.seed(url = "/pub-src", itemUrl = "/ch-1", source = 31L)
                val (destTitleId, destItemId) = f.seed(url = "/pub-dst", itemUrl = "/ch-1", source = 32L)
                f.execute("UPDATE ${f.titleTable} SET favorite = 1 WHERE id = $sourceTitleId")

                var incognitoSources = emptySet<Long>()
                val repo = if (stack == Stack.MANGA) {
                    MangaSyncRepository(
                        requireNotNull(f.mangaHandler),
                        scope,
                        controlAccountId = "acct",
                        omitProgressForSource = { it in incognitoSources },
                    )
                } else {
                    AnimeSyncRepository(
                        requireNotNull(f.animeHandler),
                        scope,
                        controlAccountId = "acct",
                        omitProgressForSource = { it in incognitoSources },
                    )
                }
                repo.activateDelivery(emptyDeliveryCut()) { true }

                val snapshot = repo.observeMigration(sourceTitleId, destTitleId) { true }
                val choices = MigrationChoices(
                    replace = true,
                    pairs = listOf(MigrationPair(sourceItemId, destItemId)),
                )
                val plan = repo.planMigration(snapshot, choices) { true }
                repo.commitMigration(plan, emptySet()) { true }.complete shouldBe true
                repo.pendingMigrationContinuity().single().pairs.size shouldBe 1

                // Mark destination source incognito and mutate source item completion.
                incognitoSources = setOf(32L)
                f.execute("UPDATE ${f.itemTable} SET ${f.completionColumn} = 1 WHERE id = $sourceItemId")

                val reconciled = repo.reconcileMigrationContinuity { true }
                reconciled.applied shouldBe 0
                f.scalar("SELECT ${f.completionColumn} FROM ${f.itemTable} WHERE id = $destItemId") shouldBe "0"
            }
        }

    private fun emptyDeliveryCut() =
        SyncDeliveryCut("empty", "0".repeat(64), 0, 0, emptyList(), emptyList(), emptyList())
}
