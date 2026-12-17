package aniyomi.data.sync.causal

import aniyomi.domain.sync.causal.Advance
import aniyomi.domain.sync.causal.AliasEdition
import aniyomi.domain.sync.causal.ClearHistory
import aniyomi.domain.sync.causal.CycleRef
import aniyomi.domain.sync.causal.DeclareEdition
import aniyomi.domain.sync.causal.DeclareItem
import aniyomi.domain.sync.causal.DurableReceipt
import aniyomi.domain.sync.causal.EditionKey
import aniyomi.domain.sync.causal.Field
import aniyomi.domain.sync.causal.FieldRef
import aniyomi.domain.sync.causal.HistoryScope
import aniyomi.domain.sync.causal.ImportDecision
import aniyomi.domain.sync.causal.ItemKey
import aniyomi.domain.sync.causal.Origin
import aniyomi.domain.sync.causal.PersistencePoint
import aniyomi.domain.sync.causal.Position
import aniyomi.domain.sync.causal.ProgressCycles
import aniyomi.domain.sync.causal.RecordActivity
import aniyomi.domain.sync.causal.Reposition
import aniyomi.domain.sync.causal.ResetProgress
import aniyomi.domain.sync.causal.SetBookmark
import aniyomi.domain.sync.causal.SetCompletion
import aniyomi.domain.sync.causal.SetFavorite
import aniyomi.domain.sync.causal.SimulatedReplica
import aniyomi.domain.sync.causal.Stack
import aniyomi.domain.sync.causal.StoredOperation
import aniyomi.domain.sync.causal.SyncPersistence
import aniyomi.domain.sync.causal.SyncReducer
import aniyomi.domain.sync.causal.SyncScope
import aniyomi.domain.sync.causal.Value
import aniyomi.domain.sync.causal.normalized
import io.kotest.matchers.shouldBe
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource

class SyncPersistenceIntegrationTest {
    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `favorite progress and completion commit together with exact bytes and reopen`(
        stack: Stack,
    ) = runBlocking<Unit> {
        val original = SyncSqliteFixture(stack)
        val directory = original.directory
        val (titleId, itemId) = original.seed()
        val repo = original.repository()
        val setup = setup(repo, stack, titleId, itemId)
        val favorite = repo.author(SetFavorite(setup.edition.id, true))
        val advance = repo.author(setup.advance(50))
        val completion = repo.author(SetCompletion(setup.edition.id, setup.item.id, setup.cycle, true, true))
        val expected = listOf(setup.declaration, setup.itemDeclaration, favorite, advance, completion)
        original.scalar("SELECT favorite FROM ${original.titleTable} WHERE id = $titleId") shouldBe "1"
        original.scalar("SELECT ${original.progressColumn} FROM ${original.itemTable} WHERE id = $itemId") shouldBe "50"
        original.scalar("SELECT ${original.completionColumn} FROM ${original.itemTable} WHERE id = $itemId") shouldBe
            "1"
        original.closeConnection()
        SyncSqliteFixture(stack, directory, create = false).use { reopened ->
            val next = reopened.repository()
            next.outbox() shouldBe expected
            next.outbox().map { it.operation.sequence } shouldBe (1L..5L).toList()
            next.checkpoints() shouldBe mapOf("phone" to 5L)
            next.state().normalized() shouldBe SyncReducer.reduce(expected.map { it.operation }).normalized()
            next.author(SetBookmark(setup.edition.id, setup.item.id, true)).operation.sequence shouldBe 6L
        }
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `local failure after every SQL boundary rolls back projection intention sequence and outbox`(stack: Stack) =
        runBlocking<Unit> {
            val points = listOf(
                PersistencePoint.EVENT,
                PersistencePoint.SEQUENCE,
                PersistencePoint.PROJECTION,
                PersistencePoint.OUTBOX,
                PersistencePoint.CHECKPOINT,
            )
            points.forEach { point ->
                SyncSqliteFixture(stack).use { f ->
                    val (title, item) = f.seed()
                    var fail: PersistencePoint? = null
                    val repo = f.repository(failpoint = { if (it == fail) error("injected-$point") })
                    val keys = setup(repo, stack, title, item)
                    val before = repo.state()
                    val outgoing = repo.outbox()
                    fail = point
                    runCatching { repo.author(SetFavorite(keys.edition.id, true)) }.isFailure shouldBe true
                    f.scalar("SELECT favorite FROM ${f.titleTable} WHERE id = $title") shouldBe "0"
                    repo.state() shouldBe before
                    repo.outbox() shouldBe outgoing
                    repo.checkpoints() shouldBe mapOf("phone" to 2L)
                    fail = null
                    repo.author(SetFavorite(keys.edition.id, true)).operation.sequence shouldBe 3L
                }
            }
        }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `SQLite abort trigger after projection proves rollback through real handler and driver`(stack: Stack) =
        runBlocking<Unit> {
            SyncSqliteFixture(stack).use { f ->
                val (title, item) = f.seed()
                val repo = f.repository()
                val keys = setup(repo, stack, title, item)
                f.execute(
                    "CREATE TRIGGER sync_test_abort BEFORE INSERT ON sync_outbox " +
                        "BEGIN SELECT RAISE(ABORT, 'outbox-write-failed'); END",
                )
                runCatching { repo.author(SetFavorite(keys.edition.id, true)) }.isFailure shouldBe true
                f.scalar("SELECT favorite FROM ${f.titleTable} WHERE id = $title") shouldBe "0"
                f.scalar("SELECT count(*) FROM sync_event") shouldBe "2"
                f.scalar("SELECT next_sequence FROM sync_scope") shouldBe "3"
                f.scalar("SELECT count(*) FROM sync_outbox") shouldBe "2"
                repo.checkpoints() shouldBe mapOf("phone" to 2L)
                f.execute("DROP TRIGGER sync_test_abort")
                repo.author(SetFavorite(keys.edition.id, true)).operation.sequence shouldBe 3L
            }
        }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `remote failure rolls back inbox projection and checkpoint then exact retry applies once`(stack: Stack) =
        runBlocking<Unit> {
            SyncSqliteFixture(stack).use { f ->
                val (title, item) = f.seed()
                var fail: PersistencePoint? = null
                val repo = f.repository(failpoint = { if (it == fail) error("receive-$it") })
                val keys = setup(repo, stack, title, item)
                val remote = remote(stack, keys)
                val favorite = remote.author(SetFavorite(keys.edition.id, true))
                val originalEvents = repo.state().appliedOperationIds
                listOf(
                    PersistencePoint.EVENT,
                    PersistencePoint.PROJECTION,
                    PersistencePoint.CHECKPOINT,
                ).forEach { point ->
                    fail = point
                    runCatching { repo.receive(favorite.bytes()) }.isFailure shouldBe true
                    repo.state().appliedOperationIds shouldBe originalEvents
                    repo.checkpoints() shouldBe mapOf("phone" to 2L)
                    f.scalar("SELECT favorite FROM ${f.titleTable} WHERE id = $title") shouldBe "0"
                }
                fail = null
                repo.receive(favorite.bytes())
                repo.receive(favorite.bytes())
                f.scalar("SELECT favorite FROM ${f.titleTable} WHERE id = $title") shouldBe "1"
                repo.checkpoints() shouldBe mapOf("phone" to 2L, "tablet" to 1L)
                repo.outbox().size shouldBe 2
                f.scalar("SELECT count(*) FROM sync_event") shouldBe "3"
            }
        }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `commit response discarded and exact retry after reopen has one activity without echo`(stack: Stack) =
        runBlocking<Unit> {
            val f = SyncSqliteFixture(stack)
            val (title, item) = f.seed()
            val keys = setup(f.repository(), stack, title, item)
            val remote = remote(stack, keys)
            val activity = remote.author(keys.activity("one-activity", 4567))
            f.repository().receive(activity.bytes())
            f.closeConnection()
            SyncSqliteFixture(stack, f.directory, create = false).use { reopened ->
                val repo = reopened.repository()
                repo.receive(activity.bytes())
                repo.state().history.eligibleActivities.keys shouldBe setOf("one-activity")
                reopened.scalar("SELECT count(*) FROM ${reopened.historyTable}") shouldBe "1"
                reopened.scalar("SELECT count(*) FROM sync_event") shouldBe "3"
                repo.outbox().map { it.operation.operationId }.toSet() shouldBe
                    setOf(keys.declaration.operation.operationId, keys.itemDeclaration.operation.operationId)
            }
        }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `operation ID and dot byte collisions fail without changing durable state`(stack: Stack) = runBlocking<Unit> {
        SyncSqliteFixture(stack).use { f ->
            val (title, item) = f.seed()
            val repo = f.repository()
            val keys = setup(repo, stack, title, item)
            val remote = remote(stack, keys)
            val favorite = remote.author(SetFavorite(keys.edition.id, true))
            repo.receive(favorite.bytes())
            val before = repo.state()
            val differentPayload = StoredOperation.create(
                favorite.operation.copy(payload = SetFavorite(keys.edition.id, false)),
            )
            val differentId = StoredOperation.create(favorite.operation.copy(operationId = "different-id"))
            val differentDot = StoredOperation.create(
                favorite.operation.copy(deviceId = "other-device", context = mapOf("phone" to 2L)),
            )
            listOf(differentPayload, differentId, differentDot).forEach { colliding ->
                runCatching { repo.receive(colliding.bytes()) }.isFailure shouldBe true
                repo.state() shouldBe before
                f.scalar("SELECT favorite FROM ${f.titleTable} WHERE id = $title") shouldBe "1"
            }
        }
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `gaps and missing identity proof stay pending without advancing prefix`(stack: Stack) = runBlocking<Unit> {
        SyncSqliteFixture(stack).use { f ->
            val (title, item) = f.seed()
            val repo = f.repository()
            val keys = setup(repo, stack, title, item)
            val remote = remote(stack, keys)
            val first = remote.author(SetFavorite(keys.edition.id, true))
            val second = remote.author(keys.advance(17))
            repo.receive(second.bytes())
            repo.state().pendingOperationIds shouldBe setOf(second.operation.operationId)
            repo.checkpoints() shouldBe mapOf("phone" to 2L)
            f.scalar("SELECT ${f.progressColumn} FROM ${f.itemTable} WHERE id = $item") shouldBe "0"
            repo.receive(first.bytes())
            repo.state().pendingOperationIds shouldBe emptySet()
            repo.checkpoints() shouldBe mapOf("phone" to 2L, "tablet" to 2L)
            f.scalar("SELECT ${f.progressColumn} FROM ${f.itemTable} WHERE id = $item") shouldBe "17"
            val unproved = StoredOperation.create(
                first.operation.copy(
                    deviceId = "unproved",
                    operationId = "unproved-favorite",
                    payload = SetFavorite("unknown-edition", true),
                    context = emptyMap(),
                ),
            )
            repo.receive(unproved.bytes())
            repo.state().pendingOperationIds shouldBe setOf("unproved-favorite")
            ("unproved" in repo.checkpoints()) shouldBe false
        }
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `unknown wire capability and incognito cannot mutate public storage or advance checkpoint`(stack: Stack) =
        runBlocking<Unit> {
            SyncSqliteFixture(stack).use { f ->
                val (title, item) = f.seed()
                val repo = f.repository()
                val keys = setup(repo, stack, title, item)
                val before = repo.state()
                val wire = remote(stack, keys).author(SetFavorite(keys.edition.id, true))
                val unknown = wire.bytes().toString(Charsets.UTF_8)
                    .replace("\"operationVersion\":1", "\"operationVersion\":2").toByteArray()
                runCatching { repo.receive(unknown) }.isFailure shouldBe true
                runCatching { repo.author(SetFavorite(keys.edition.id, true), origin = Origin.INCOGNITO) }
                    .isFailure shouldBe true
                runCatching { repo.author(SetFavorite(keys.edition.id, true), origin = Origin.REMOTE) }
                    .isFailure shouldBe true
                val privateWire = StoredOperation.create(wire.operation.copy(origin = Origin.INCOGNITO))
                runCatching { repo.receive(privateWire.bytes()) }.isFailure shouldBe true
                repo.state() shouldBe before
                repo.checkpoints() shouldBe mapOf("phone" to 2L)
                f.scalar("SELECT favorite FROM ${f.titleTable} WHERE id = $title") shouldBe "0"
            }
        }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `ACK is exact scoped durable and an old receipt never removes newer work`(stack: Stack) = runBlocking<Unit> {
        val f = SyncSqliteFixture(stack)
        val (title, item) = f.seed()
        var fail = false
        val repo = f.repository(failpoint = { if (fail && it == PersistencePoint.ACK) error("ack-failed") })
        val keys = setup(repo, stack, title, item)
        val favorite = repo.author(SetFavorite(keys.edition.id, true))
        val bookmark = repo.author(SetBookmark(keys.edition.id, keys.item.id, true))
        val receipt = favorite.receipt()
        listOf(
            receipt.copy(collectionId = "other"),
            receipt.copy(dataEpoch = "other"),
            receipt.copy(stack = if (stack == Stack.MANGA) Stack.ANIME else Stack.MANGA),
            receipt.copy(operationHash = "0".repeat(64)),
        ).forEach { invalid -> runCatching { repo.acknowledge(invalid) }.isFailure shouldBe true }
        fail = true
        runCatching { repo.acknowledge(receipt) }.isFailure shouldBe true
        (favorite in repo.outbox()) shouldBe true
        fail = false
        repo.acknowledge(receipt)
        repo.acknowledge(receipt)
        (favorite in repo.outbox()) shouldBe false
        (bookmark in repo.outbox()) shouldBe true
        f.closeConnection()
        SyncSqliteFixture(stack, f.directory, create = false).use { reopened ->
            (favorite in reopened.repository().outbox()) shouldBe false
            (bookmark in reopened.repository().outbox()) shouldBe true
        }
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `session basis and conflict candidates survive background update and reopen`(stack: Stack) =
        runBlocking<Unit> {
            val f = SyncSqliteFixture(stack)
            val (title, item) = f.seed()
            val repo = f.repository()
            val keys = setup(repo, stack, title, item)
            val first = repo.author(keys.advance(30))
            val sessionBasis = setOf(first.operation.operationId)
            val remote = remote(stack, keys)
            remote.receive(first)
            val background = remote.author(keys.advance(50), sessionBasis)
            repo.receive(background.bytes())
            val rewind = repo.author(
                Reposition(keys.edition.id, keys.item.id, keys.cycle, keys.position(12), "rewind-branch"),
                sessionBasis,
                operationId = "rewind-branch",
            )
            rewind.operation.basis shouldBe sessionBasis
            (background.operation.operationId in rewind.operation.basis) shouldBe false
            val field = FieldRef(Field.POSITION, keys.edition.id, keys.item.id, cycle = keys.cycle)
            val expected = setOf(
                Value.PositionValue(keys.position(50), ProgressCycles.forwardBranch(keys.cycle)),
                Value.PositionValue(keys.position(12), "rewind-branch"),
            )
            repo.state().registers.getValue(field).candidates.map { it.value }.toSet() shouldBe expected
            repo.state().blockedEditions shouldBe setOf(keys.edition.id)
            val oracle = SyncReducer.reduce((repo.outbox() + background).map { it.operation }).normalized()
            f.closeConnection()
            SyncSqliteFixture(stack, f.directory, create = false).use { reopened ->
                reopened.repository().state().normalized() shouldBe oracle
                reopened.repository().state().registers.getValue(field).candidates.map { it.value }.toSet() shouldBe
                    expected
            }
        }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `reset cycle survives reopen and stale progress cannot overwrite new cycle`(stack: Stack) = runBlocking<Unit> {
        val f = SyncSqliteFixture(stack)
        val (title, item) = f.seed()
        val repo = f.repository()
        val keys = setup(repo, stack, title, item)
        repo.author(keys.advance(99))
        repo.author(ResetProgress(keys.edition.id, keys.item.id, keys.cycle))
        val nextCycle = repo.state().itemCycles.getValue(keys.item.id)
        (nextCycle == keys.cycle) shouldBe false
        val fresh = repo.author(keys.advance(7, nextCycle))
        val remote = remote(stack, keys)
        val stale = remote.author(keys.advance(150))
        repo.receive(stale.bytes())
        f.scalar("SELECT ${f.progressColumn} FROM ${f.itemTable} WHERE id = $item") shouldBe "7"
        f.closeConnection()
        SyncSqliteFixture(stack, f.directory, create = false).use { reopened ->
            val state = reopened.repository().state()
            state.itemCycles.getValue(keys.item.id) shouldBe nextCycle
            val field = FieldRef(Field.POSITION, keys.edition.id, keys.item.id, cycle = nextCycle)
            state.registers.getValue(field).provenance shouldBe setOf(fresh.operation.operationId)
            reopened.scalar("SELECT ${reopened.progressColumn} FROM ${reopened.itemTable} WHERE id = $item") shouldBe
                "7"
        }
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `distinct database IDs map to one shared identity while reused local ID is never retargeted`(stack: Stack) =
        runBlocking<Unit> {
            SyncSqliteFixture(stack).use { phone ->
                SyncSqliteFixture(stack).use { tablet ->
                    tablet.seed(url = "/unrelated", itemUrl = "/unrelated-item")
                    val (phoneTitle, phoneItem) = phone.seed()
                    val (tabletTitle, tabletItem) = tablet.seed()
                    (phoneTitle == tabletTitle) shouldBe false
                    (phoneItem == tabletItem) shouldBe false
                    val a = phone.repository()
                    val b = tablet.repository(SyncScope("collection", "epoch", "tablet"))
                    val keys = setup(a, stack, phoneTitle, phoneItem)
                    b.bindEdition(keys.edition, tabletTitle)
                    b.bindItem(keys.item, tabletItem)
                    a.outbox().forEach { b.receive(it.bytes()) }
                    val advance = a.author(keys.advance(22))
                    b.receive(advance.bytes())
                    tablet.scalar(
                        "SELECT ${tablet.progressColumn} FROM ${tablet.itemTable} WHERE id = $tabletItem",
                    ) shouldBe
                        "22"
                    tablet.scalar("SELECT ${tablet.progressColumn} FROM ${tablet.itemTable} WHERE id = 1") shouldBe "0"
                    tablet.execute("DELETE FROM ${tablet.titleTable} WHERE id = $tabletTitle")
                    val (replacementTitle, replacementItem) = tablet.seed(
                        url = "/replacement",
                        itemUrl = "/replacement-item",
                    )
                    replacementTitle shouldBe tabletTitle
                    replacementItem shouldBe tabletItem
                    val later = a.author(keys.advance(44))
                    b.receive(later.bytes())
                    tablet.scalar(
                        "SELECT ${tablet.progressColumn} FROM ${tablet.itemTable} WHERE id = $replacementItem",
                    ) shouldBe
                        "0"
                    b.state().registers.values.any { register ->
                        register.value ==
                            Value.PositionValue(keys.position(44), ProgressCycles.forwardBranch(keys.cycle))
                    } shouldBe true
                }
            }
        }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `collection epoch and device stay isolated and reject cross scope receive`(stack: Stack) = runBlocking<Unit> {
        SyncSqliteFixture(stack).use { f ->
            val (title, item) = f.seed()
            val a = f.repository()
            val keys = setup(a, stack, title, item)
            val b = f.repository(SyncScope("other-collection", "epoch", "phone"))
            val epoch = f.repository(SyncScope("collection", "next-epoch", "phone"))
            val device = f.repository(SyncScope("collection", "epoch", "tablet"))
            val declarationB = b.author(
                DeclareEdition(EditionKey("other-collection", stack, 1, "/title"), "B", "Source"),
            )
            val declarationEpoch = epoch.author(DeclareEdition(keys.edition, "Next epoch", "Source"))
            declarationB.operation.sequence shouldBe 1L
            declarationEpoch.operation.sequence shouldBe 1L
            val deviceWrite = device.author(SetFavorite(keys.edition.id, true))
            deviceWrite.operation.sequence shouldBe 1L
            runCatching { a.receive(declarationB.bytes()) }.isFailure shouldBe true
            runCatching { a.receive(declarationEpoch.bytes()) }.isFailure shouldBe true
            a.checkpoints() shouldBe mapOf("phone" to 2L, "tablet" to 1L)
            b.checkpoints() shouldBe mapOf("phone" to 1L)
            epoch.checkpoints() shouldBe mapOf("phone" to 1L)
            b.outbox() shouldBe listOf(declarationB)
            epoch.outbox() shouldBe listOf(declarationEpoch)
        }
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `barrier redacts active history on reopen and retains technical retry receipt`(stack: Stack) =
        runBlocking<Unit> {
            val f = SyncSqliteFixture(stack)
            val (title, item) = f.seed()
            val repo = f.repository()
            val keys = setup(repo, stack, title, item)
            val activity = repo.author(keys.activity("private-history", 87654321))
            val bytes = activity.bytes()
            repo.author(keys.advance(23))
            val clear = repo.author(ClearHistory(HistoryScope()))
            repo.state().history.eligibleActivities shouldBe emptyMap()
            repo.state().history.barriers.keys shouldBe setOf(clear.operation.operationId)
            f.scalar("SELECT count(*) FROM ${f.historyTable}") shouldBe "0"
            f.scalar("SELECT ${f.progressColumn} FROM ${f.itemTable} WHERE id = $item") shouldBe "23"
            (activity in repo.outbox()) shouldBe false
            repo.privacyHeld().single().operationId shouldBe activity.operation.operationId
            f.scalar(
                "SELECT count(*) FROM sync_event WHERE CAST(projection_bytes AS TEXT) LIKE '%Secret edition%' " +
                    "OR CAST(projection_bytes AS TEXT) LIKE '%Secret item%' " +
                    "OR CAST(projection_bytes AS TEXT) LIKE '%87654321%'",
            ) shouldBe "0"
            f.scalar(
                "SELECT hex(original_bytes) FROM sync_outbox WHERE operation_id = '${activity.operation.operationId}'",
            ) shouldBe ""
            f.closeConnection()
            SyncSqliteFixture(stack, f.directory, create = false).use { reopened ->
                val next = reopened.repository()
                next.state().history.eligibleActivities shouldBe emptyMap()
                next.receive(bytes)
                next.state().history.eligibleActivities shouldBe emptyMap()
                next.state().history.barriers.keys shouldBe setOf(clear.operation.operationId)
                next.privacyHeld().single().hash shouldBe activity.hash
                next.acknowledge(activity.receipt())
                next.privacyHeld() shouldBe emptyList()
                reopened.scalar(
                    "SELECT count(*) FROM sync_outbox WHERE operation_id = '${activity.operation.operationId}'",
                ) shouldBe
                    "0"
            }
        }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `late offline history is suppressed and informed activity survives reopen`(stack: Stack) =
        runBlocking<Unit> {
            val f = SyncSqliteFixture(stack)
            val (title, item) = f.seed()
            val repo = f.repository()
            val keys = setup(repo, stack, title, item)
            val offline = remote(stack, keys).author(keys.activity("offline-session", 999999))
            val clear = repo.author(ClearHistory(HistoryScope(keys.edition.id)))
            repo.receive(offline.bytes())
            repo.state().history.eligibleActivities shouldBe emptyMap()
            val informed = repo.author(
                keys.activity("new-informed-session", 1000000, setOf(clear.operation.operationId)),
            )
            repo.state().history.eligibleActivities.keys shouldBe setOf("new-informed-session")
            val expected = repo.state().normalized()
            f.closeConnection()
            SyncSqliteFixture(stack, f.directory, create = false).use { reopened ->
                reopened.repository().state().normalized() shouldBe expected
                reopened.repository().state().history.eligibleActivities.getValue("new-informed-session")
                    .provenance shouldBe setOf(informed.operation.operationId)
                reopened.scalar("SELECT count(*) FROM ${reopened.historyTable}") shouldBe "1"
            }
        }

    @Test
    fun `same database IDs and one stack failure cannot confirm or roll back the other`() = runBlocking<Unit> {
        SyncSqliteFixture(Stack.MANGA).use { manga ->
            SyncSqliteFixture(Stack.ANIME).use { anime ->
                val mangaIds = manga.seed()
                val animeIds = anime.seed()
                mangaIds shouldBe animeIds
                val a = manga.repository()
                var fail = false
                val b = anime.repository(failpoint = {
                    if (fail &&
                        it == PersistencePoint.CHECKPOINT
                    ) {
                        error("anime-fail")
                    }
                })
                val m = setup(a, Stack.MANGA, mangaIds.first, mangaIds.second)
                val n = setup(b, Stack.ANIME, animeIds.first, animeIds.second)
                val favorite = a.author(SetFavorite(m.edition.id, true))
                fail = true
                runCatching { b.author(SetFavorite(n.edition.id, true)) }.isFailure shouldBe true
                manga.scalar("SELECT favorite FROM manga") shouldBe "1"
                anime.scalar("SELECT favorite FROM anime") shouldBe "0"
                a.checkpoints() shouldBe mapOf("phone" to 3L)
                b.checkpoints() shouldBe mapOf("phone" to 2L)
                runCatching { b.acknowledge(favorite.receipt()) }.isFailure shouldBe true
                (favorite in a.outbox()) shouldBe true
                fail = false
                val animeFavorite = b.author(SetFavorite(n.edition.id, true))
                a.acknowledge(favorite.receipt())
                (animeFavorite in b.outbox()) shouldBe true
                manga.execute(
                    "CREATE TRIGGER sync_test_abort BEFORE INSERT ON sync_outbox BEGIN SELECT RAISE(ABORT, 'manga-fail'); END",
                )
                runCatching { a.author(m.advance(10)) }.isFailure shouldBe true
                b.author(n.advance(12))
                manga.scalar("SELECT user_last_page_read FROM chapter") shouldBe "0"
                anime.scalar("SELECT user_last_second_seen FROM episode") shouldBe "12"
            }
        }
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `out of order activity checkpoint survives reopen before its inception`(stack: Stack) = runBlocking<Unit> {
        val f = SyncSqliteFixture(stack)
        val (title, item) = f.seed()
        val repo = f.repository()
        val keys = setup(repo, stack, title, item)
        val remote = remote(stack, keys)
        val start = remote.author(keys.activity("checkpoint-session", 100))
        val checkpoint = remote.author(
            keys.activity(
                "checkpoint-session",
                200,
            ).copy(checkpoint = 1, startOperationId = start.operation.operationId),
        )
        repo.receive(checkpoint.bytes())
        repo.state().pendingOperationIds shouldBe setOf(checkpoint.operation.operationId)
        repo.state().history.eligibleActivities shouldBe emptyMap()
        f.closeConnection()
        SyncSqliteFixture(stack, f.directory, create = false).use { reopened ->
            val next = reopened.repository()
            next.receive(start.bytes())
            val history = next.state().history.eligibleActivities.getValue("checkpoint-session")
            history.checkpoint shouldBe 1L
            history.occurredAtUtcMs shouldBe 200L
            history.itemName shouldBe "Secret item"
            next.state().pendingOperationIds shouldBe emptySet()
            next.checkpoints() shouldBe mapOf("phone" to 2L, "tablet" to 2L)
        }
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `contradictory activity checkpoints quarantine and redact without a barrier`(stack: Stack) =
        runBlocking<Unit> {
            val f = SyncSqliteFixture(stack)
            val (title, item) = f.seed()
            val repo = f.repository()
            val keys = setup(repo, stack, title, item)
            val first = repo.author(keys.activity("ambiguous-session", 100))
            val remote = remote(stack, keys)
            val conflicting = remote.author(keys.activity("ambiguous-session", 200))
            repo.receive(conflicting.bytes())
            repo.state().history.invalidActivities shouldBe setOf("ambiguous-session")
            repo.state().history.eligibleActivities shouldBe emptyMap()
            f.scalar("SELECT count(*) FROM ${f.historyTable}") shouldBe "0"
            f.scalar(
                "SELECT count(*) FROM sync_event WHERE CAST(projection_bytes AS TEXT) LIKE '%Secret edition%'",
            ) shouldBe "0"
            f.closeConnection()
            SyncSqliteFixture(stack, f.directory, create = false).use { reopened ->
                val next = reopened.repository()
                next.receive(first.bytes())
                next.receive(conflicting.bytes())
                next.state().history.invalidActivities shouldBe setOf("ambiguous-session")
                next.state().history.eligibleActivities shouldBe emptyMap()
                reopened.scalar("SELECT count(*) FROM ${reopened.historyTable}") shouldBe "0"
            }
        }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `late edition alias keeps redacted fingerprint binding and cannot resurrect erased history`(stack: Stack) =
        runBlocking<Unit> {
            val f = SyncSqliteFixture(stack)
            val (title, item) = f.seed()
            val repo = f.repository()
            val keys = setup(repo, stack, title, item)
            val old = repo.author(keys.activity("alias-history", 5500))
            val clear = repo.author(ClearHistory(HistoryScope(keys.edition.id)))
            val renamed = keys.edition.copy(url = "/renamed-title")
            val alias = repo.author(AliasEdition(keys.edition, renamed, "verified-source-redirect"))
            val before = repo.state()
            before.history.eligibleActivities shouldBe emptyMap()
            before.editionAliases.keys shouldBe setOf(keys.edition.id, renamed.id)
            val canonicalItem = ItemKey(minOf(keys.edition.id, renamed.id), keys.item.url).id
            (before.itemAliases[keys.item.id] ?: keys.item.id) shouldBe canonicalItem
            val marker = f.scalar(
                "SELECT CAST(projection_bytes AS TEXT) FROM sync_event WHERE operation_id = '${old.operation.operationId}'",
            )!!
            marker.contains(keys.item.urlHash) shouldBe true
            marker.contains("Secret edition") shouldBe false
            marker.contains("Secret item") shouldBe false
            marker.contains("5500") shouldBe false
            f.closeConnection()
            SyncSqliteFixture(stack, f.directory, create = false).use { reopened ->
                val next = reopened.repository()
                next.receive(old.bytes())
                next.receive(alias.bytes())
                next.state().normalized() shouldBe before.normalized()
                next.state().history.barriers.keys shouldBe setOf(clear.operation.operationId)
                next.state().history.eligibleActivities shouldBe emptyMap()
                reopened.scalar("SELECT count(*) FROM ${reopened.historyTable}") shouldBe "0"
            }
        }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `invalid event keeps rejected receipt on reopen and blocks its next sequence`(stack: Stack) =
        runBlocking<Unit> {
            val f = SyncSqliteFixture(stack)
            val (title, item) = f.seed()
            val repo = f.repository()
            val keys = setup(repo, stack, title, item)
            val valid = remote(stack, keys).author(keys.advance(10))
            val invalid = StoredOperation.create(
                valid.operation.copy(payload = keys.advance(10, CycleRef("unknown-cycle", "unknown-item-cycle"))),
            )
            repo.receive(invalid.bytes())
            repo.state().rejected.keys shouldBe setOf(invalid.operation.operationId)
            repo.checkpoints() shouldBe mapOf("phone" to 2L)
            val following = StoredOperation.create(
                valid.operation.copy(
                    operationId = "after-invalid",
                    sequence = 2,
                    payload = SetFavorite(keys.edition.id, true),
                    context = mapOf("phone" to 2L, "tablet" to 1L),
                ),
            )
            repo.receive(following.bytes())
            repo.state().pendingOperationIds shouldBe setOf("after-invalid")
            f.closeConnection()
            SyncSqliteFixture(stack, f.directory, create = false).use { reopened ->
                val next = reopened.repository()
                next.receive(invalid.bytes())
                next.state().rejected.keys shouldBe setOf(invalid.operation.operationId)
                next.state().pendingOperationIds shouldBe setOf("after-invalid")
                next.checkpoints() shouldBe mapOf("phone" to 2L)
                reopened.scalar(
                    "SELECT ${reopened.progressColumn} FROM ${reopened.itemTable} WHERE id = $item",
                ) shouldBe
                    "0"
                reopened.scalar("SELECT favorite FROM ${reopened.titleTable} WHERE id = $title") shouldBe "0"
            }
        }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `history cleanup stays within collection bindings and accepts alias scope`(stack: Stack) = runBlocking<Unit> {
        SyncSqliteFixture(stack).use { f ->
            val (titleA, itemA) = f.seed()
            val (titleB, itemB) = f.seed(url = "/title-b", itemUrl = "/item-b")
            val a = f.repository()
            val keys = setup(a, stack, titleA, itemA)
            val b = f.repository(SyncScope("collection-b", "epoch", "phone"))
            val editionB = EditionKey("collection-b", stack, 1, "/title-b")
            val childB = ItemKey(editionB.id, "/item-b")
            b.bindEdition(editionB, titleB)
            b.bindItem(childB, itemB)
            b.author(DeclareEdition(editionB, "B", "Source"))
            b.author(DeclareItem(childB, "Item B"))
            val cycleB = ProgressCycles.editionRoot("collection-b", stack, editionB.id).let {
                CycleRef(it, ProgressCycles.itemRoot(it, childB.id))
            }
            b.author(RecordActivity("b-activity", childB, cycleB, 200, 0, emptySet(), "B", "Item B"))
            a.author(keys.activity("a-activity", 100))
            runCatching { b.bindEdition(editionB.copy(url = "/title"), titleA) }.isFailure shouldBe true
            val aliasKey = keys.edition.copy(url = "/alias")
            a.author(AliasEdition(keys.edition, aliasKey, "source-evidence"))
            val noncanonical = maxOf(keys.edition.id, aliasKey.id)
            a.author(ClearHistory(HistoryScope(noncanonical)))
            a.state().history.eligibleActivities shouldBe emptyMap()
            b.state().history.eligibleActivities.keys shouldBe setOf("b-activity")
            f.scalar("SELECT count(*) FROM ${f.historyTable}") shouldBe "1"
            val itemForeignKey = if (stack == Stack.MANGA) "chapter_id" else "episode_id"
            f.scalar("SELECT $itemForeignKey FROM ${f.historyTable}") shouldBe itemB.toString()
            a.author(ClearHistory(HistoryScope()))
            f.scalar("SELECT count(*) FROM ${f.historyTable}") shouldBe "1"
            b.state().history.eligibleActivities.keys shouldBe setOf("b-activity")
        }
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `explicit import recovery preserves historical payload after observed barrier and reopen`(stack: Stack) =
        runBlocking<Unit> {
            val f = SyncSqliteFixture(stack)
            val (title, item) = f.seed()
            val repo = f.repository()
            val keys = setup(repo, stack, title, item)
            val clear = repo.author(ClearHistory(HistoryScope()))
            val preview = setOf(clear.operation.operationId)
            val imported = repo.author(
                ImportDecision(
                    "a".repeat(64),
                    "restore-history",
                    preview,
                    recoverHistory = true,
                    activity = keys.activity("recovered-history", 1234),
                ),
                basis = preview,
                origin = Origin.IMPORT,
            )
            repo.state().history.eligibleActivities.keys shouldBe setOf("recovered-history")
            (imported in repo.outbox()) shouldBe true
            repo.privacyHeld() shouldBe emptyList()
            f.closeConnection()
            SyncSqliteFixture(stack, f.directory, create = false).use { reopened ->
                val next = reopened.repository()
                val recovered = next.state().history.eligibleActivities.getValue("recovered-history")
                recovered.occurredAtUtcMs shouldBe 1234L
                recovered.itemName shouldBe "Secret item"
                recovered.observedBarriers shouldBe emptySet()
                recovered.provenance shouldBe setOf(imported.operation.operationId)
                (imported in next.outbox()) shouldBe true
                reopened.scalar("SELECT count(*) FROM ${reopened.historyTable}") shouldBe "1"
            }
        }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `pending invalid checkpoint keeps validation proof through barrier redaction and reopen`(stack: Stack) =
        runBlocking<Unit> {
            val f = SyncSqliteFixture(stack)
            val (title, item) = f.seed()
            val repo = f.repository()
            val keys = setup(repo, stack, title, item)
            val remote = remote(stack, keys)
            val start = remote.author(keys.activity("real-session", 100))
            val checkpoint = remote.author(
                keys.activity("real-session", 200).copy(checkpoint = 1, startOperationId = start.operation.operationId),
            )
            val invalid = StoredOperation.create(
                checkpoint.operation.copy(
                    payload = (checkpoint.operation.payload as RecordActivity).copy(activityId = "wrong-session"),
                ),
            )
            repo.receive(invalid.bytes())
            repo.state().pendingOperationIds shouldBe setOf(invalid.operation.operationId)
            val clear = repo.author(ClearHistory(HistoryScope()))
            val oracle = SyncReducer.reduce(
                listOf(keys.declaration, keys.itemDeclaration, clear, start, invalid).map { it.operation },
            )
            oracle.rejected[invalid.operation.operationId] shouldBe "changed-activity-identity"
            f.scalar(
                "SELECT count(*) FROM sync_event WHERE CAST(projection_bytes AS TEXT) LIKE '%Secret edition%'",
            ) shouldBe "0"
            f.closeConnection()
            SyncSqliteFixture(stack, f.directory, create = false).use { reopened ->
                val next = reopened.repository()
                next.receive(start.bytes())
                next.state().rejected.keys shouldBe setOf(invalid.operation.operationId)
                next.state().appliedOperationIds shouldBe oracle.appliedOperationIds
                next.state().pendingOperationIds shouldBe emptySet()
                next.checkpoints() shouldBe mapOf("phone" to 3L, "tablet" to 1L)
                next.state().history.eligibleActivities shouldBe emptyMap()
                reopened.scalar("SELECT count(*) FROM ${reopened.historyTable}") shouldBe "0"
                next.receive(invalid.bytes())
                next.checkpoints() shouldBe mapOf("phone" to 3L, "tablet" to 1L)
            }
        }

    private suspend fun setup(repo: SyncPersistence, stack: Stack, title: Long, item: Long): Keys {
        val edition = EditionKey("collection", stack, 1, "/title")
        val child = ItemKey(edition.id, "/item")
        repo.bindEdition(edition, title)
        repo.bindItem(child, item)
        val declaration = repo.author(DeclareEdition(edition, "Title", "Source"))
        val itemDeclaration = repo.author(DeclareItem(child, "Item"))
        return Keys(stack, edition, child, declaration, itemDeclaration)
    }

    private fun remote(stack: Stack, keys: Keys) = SimulatedReplica("collection", stack, "epoch", "tablet").also {
        it.receive(keys.declaration)
        it.receive(keys.itemDeclaration)
    }

    private data class Keys(
        val stack: Stack,
        val edition: EditionKey,
        val item: ItemKey,
        val declaration: StoredOperation,
        val itemDeclaration: StoredOperation,
    ) {
        val cycle: CycleRef get() {
            val editionCycle = ProgressCycles.editionRoot("collection", stack, edition.id)
            return CycleRef(editionCycle, ProgressCycles.itemRoot(editionCycle, item.id))
        }

        fun position(value: Long): Position = if (stack ==
            Stack.MANGA
        ) {
            Position.Pages(value)
        } else {
            Position.Milliseconds(value)
        }

        fun advance(value: Long, targetCycle: CycleRef = cycle): Advance = Advance(
            edition.id,
            item.id,
            targetCycle,
            position(value),
            ProgressCycles.forwardBranch(targetCycle),
        )

        fun activity(id: String, time: Long, barriers: Set<String> = emptySet()): RecordActivity = RecordActivity(
            id,
            item,
            cycle,
            time,
            0,
            barriers,
            "Secret edition",
            "Secret item",
        )
    }
}

internal fun SyncSqliteFixture.repository(
    scope: SyncScope = SyncScope("collection", "epoch", "phone"),
    failpoint: (PersistencePoint) -> Unit = {},
): SyncPersistence = if (stack == Stack.MANGA) {
    MangaSyncRepository(requireNotNull(mangaHandler), scope, failpoint)
} else {
    AnimeSyncRepository(requireNotNull(animeHandler), scope, failpoint)
}

internal fun StoredOperation.receipt(): DurableReceipt = DurableReceipt(
    operation.collectionId,
    operation.stack,
    operation.dataEpoch,
    operation.operationId,
    hash,
)
