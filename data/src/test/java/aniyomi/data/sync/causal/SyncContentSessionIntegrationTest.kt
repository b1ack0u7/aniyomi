package aniyomi.data.sync.causal

import aniyomi.domain.sync.causal.Advance
import aniyomi.domain.sync.causal.CategoryMembershipDecision
import aniyomi.domain.sync.causal.ContentConflictException
import aniyomi.domain.sync.causal.ContentSession
import aniyomi.domain.sync.causal.ContentSessions
import aniyomi.domain.sync.causal.ContentSyncProvider
import aniyomi.domain.sync.causal.ContentSyncTarget
import aniyomi.domain.sync.causal.DeclareEdition
import aniyomi.domain.sync.causal.DeclareItem
import aniyomi.domain.sync.causal.EditionKey
import aniyomi.domain.sync.causal.Field
import aniyomi.domain.sync.causal.FieldRef
import aniyomi.domain.sync.causal.ItemKey
import aniyomi.domain.sync.causal.PersistencePoint
import aniyomi.domain.sync.causal.Position
import aniyomi.domain.sync.causal.RecordActivity
import aniyomi.domain.sync.causal.Reposition
import aniyomi.domain.sync.causal.SecondaryContentIdentity
import aniyomi.domain.sync.causal.SecondaryContentWriter
import aniyomi.domain.sync.causal.SetBookmark
import aniyomi.domain.sync.causal.SetCompletion
import aniyomi.domain.sync.causal.SimulatedReplica
import aniyomi.domain.sync.causal.Stack
import aniyomi.domain.sync.causal.SyncPersistence
import io.kotest.matchers.shouldBe
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource

class SyncContentSessionIntegrationTest {
    @AfterEach
    fun detach() {
        ContentSessions.provider = null
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `public checkpoint commits progress completion history metadata and intent together`(
        stack: Stack,
    ) = runBlocking<Unit> {
        SyncSqliteFixture(stack).use { f ->
            val bound = f.connected()
            val session = bound.open()
            session.checkpoint(position(stack, 12), true, 1700000000123, 25) shouldBe true
            f.scalar("SELECT ${f.progressColumn} FROM ${f.itemTable}") shouldBe "12"
            f.scalar("SELECT ${f.completionColumn} FROM ${f.itemTable}") shouldBe "1"
            f.scalar("SELECT COUNT(*) FROM ${f.historyTable}") shouldBe "1"
            bound.repo.outbox().size shouldBe 5
            bound.repo.outbox().drop(2).map { it.operation.payload::class } shouldBe
                listOf(Advance::class, SetCompletion::class, RecordActivity::class)
            if (stack == Stack.MANGA) f.scalar("SELECT time_read FROM history") shouldBe "25"
            if (stack == Stack.ANIME) f.scalar("SELECT remote_total_seconds FROM episode") shouldBe "1000"
        }
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `outbox failure rolls back progress history sequence and metadata`(stack: Stack) = runBlocking<Unit> {
        SyncSqliteFixture(stack).use { f ->
            val bound = f.connected()
            val faulty = f.repository(failpoint = { if (it == PersistencePoint.OUTBOX) error("injected") })
            ContentSessions.provider =
                ContentSyncProvider { _, _, _ -> ContentSyncTarget(faulty, bound.edition, bound.item) }
            val session = bound.open()
            val before = bound.repo.outbox()
            assertThrows<IllegalStateException> { session.checkpoint(position(stack, 18), true, 1700000000123, 50) }
            f.scalar("SELECT ${f.progressColumn} FROM ${f.itemTable}") shouldBe "0"
            f.scalar("SELECT ${f.completionColumn} FROM ${f.itemTable}") shouldBe "0"
            f.scalar("SELECT COUNT(*) FROM ${f.historyTable}") shouldBe "0"
            bound.repo.outbox() shouldBe before
            bound.repo.checkpoints() shouldBe mapOf("phone" to 2L)
            ContentSessions.provider =
                ContentSyncProvider { _, _, _ -> ContentSyncTarget(bound.repo, bound.edition, bound.item) }
            bound.open(session.resumeToken()).checkpoint(position(stack, 18), true, 1700000000123, 50)
            bound.repo.outbox().size shouldBe 5
        }
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `metadata failure rolls back the already projected batch`(stack: Stack) = runBlocking<Unit> {
        SyncSqliteFixture(stack).use { f ->
            val bound = f.connected()
            val table = if (stack == Stack.MANGA) "history" else "episode"
            val column = if (stack == Stack.MANGA) "time_read" else "remote_total_seconds"
            f.execute(
                "CREATE TRIGGER content_abort BEFORE UPDATE OF $column ON $table BEGIN SELECT RAISE(ABORT, 'stop'); END",
            )
            val before = bound.repo.outbox()
            assertThrows<Exception> { bound.open().checkpoint(position(stack, 8), true, 1700000000123, 70) }
            bound.repo.outbox() shouldBe before
            f.scalar("SELECT ${f.progressColumn} FROM ${f.itemTable}") shouldBe "0"
            f.scalar("SELECT COUNT(*) FROM ${f.historyTable}") shouldBe "0"
        }
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `unacknowledged public result replay keeps exact commands and does not add duration twice`(
        stack: Stack,
    ) = runBlocking<Unit> {
        SyncSqliteFixture(stack).use { f ->
            val bound = f.connected()
            val session = bound.open()
            val pendingToken = session.resumeToken()
            session.checkpoint(position(stack, 35), true, 1700000000456, 45)
            val committed = bound.repo.outbox()
            val resumed = bound.open(pendingToken, replayPending = true)
            resumed.checkpoint(position(stack, 35), true, 1700000000456, 45)
            bound.repo.outbox() shouldBe committed
            bound.repo.state().history.eligibleActivities.size shouldBe 1
            if (stack == Stack.MANGA) f.scalar("SELECT time_read FROM history") shouldBe "45"
            resumed.checkpoint(position(stack, 36), occurredAtUtcMs = 1700000000500, elapsedMs = 5)
            bound.repo.state().history.eligibleActivities.values.single().checkpoint shouldBe 1
            if (stack == Stack.MANGA) f.scalar("SELECT time_read FROM history") shouldBe "50"
        }
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `private commands never consult sync or write any database or wal bytes`(stack: Stack) = runBlocking<Unit> {
        SyncSqliteFixture(stack).use { f ->
            val (title, item) = f.seed()
            fun durableBytes() = f.directory.toFile().listFiles().orEmpty()
                .filter { it.name.endsWith(".db") || it.name.endsWith("-wal") }
                .associate { it.name to it.readBytes().toList() }
            val before = durableBytes()
            ContentSessions.provider = ContentSyncProvider { _, _, _ -> error("private provider escape") }
            val session = ContentSessions.open(stack, title, item, true)
            session.checkpoint(position(stack, 999), true, 1700000000123, 300, editionName = "PRIVATE_SECRET") shouldBe
                true
            session.bookmark(true) shouldBe true
            session.completion(false, resetPosition = true) shouldBe true
            session.favorite(true) shouldBe true
            session.localMemberships(setOf(99)) shouldBe true
            if (stack == Stack.ANIME) session.filler(true) shouldBe true
            session.permitsEffects shouldBe false
            session.resumeToken() shouldBe null
            session.close()
            session.checkpoint(position(stack, 1000), true, 1700000000555) shouldBe true
            durableBytes() shouldBe before
        }
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `no enrollment leaves public mutation to legacy without fabricating sync state`(
        stack: Stack,
    ) = runBlocking<Unit> {
        SyncSqliteFixture(stack).use { f ->
            val (title, item) = f.seed()
            val session = ContentSessions.open(stack, title, item, false)
            session.checkpoint(position(stack, 1), true, 1700000000123) shouldBe false
            session.bookmark(true) shouldBe false
            session.favorite(true) shouldBe false
            session.resumeToken() shouldBe null
            session.permitsEffects shouldBe true
            f.scalar("SELECT COUNT(*) FROM sync_event") shouldBe "0"
            f.scalar("SELECT COUNT(*) FROM sync_scope") shouldBe "0"
        }
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `restored checkpoint retains deliberate branch and old basis after remote reposition`(
        stack: Stack,
    ) = runBlocking<Unit> {
        SyncSqliteFixture(stack).use { f ->
            val bound = f.connected()
            val session = bound.open()
            session.checkpoint(position(stack, 20), occurredAtUtcMs = 1700000000001)
            session.checkpoint(position(stack, 4), deliberate = true)
            val local = bound.repo.outbox().last().operation
            val token = session.resumeToken()
            val remote = SimulatedReplica("collection", stack, "epoch", "tablet")
            bound.repo.outbox().forEach(remote::receive)
            val field =
                FieldRef(Field.POSITION, bound.edition.id, bound.item.id, cycle = (local.payload as Reposition).cycle)
            val candidate = remote.state.registers.getValue(field)
            val remoteIntent = remote.author(
                Reposition(
                    bound.edition.id,
                    bound.item.id,
                    (local.payload as Reposition).cycle,
                    position(stack, 2),
                    "tablet-${stack.name.lowercase()}-1",
                ),
                candidate.provenance,
            )
            val outboxSize = bound.repo.outbox().size
            bound.repo.receive(remoteIntent.bytes())
            bound.repo.outbox().size shouldBe outboxSize
            val resumed = bound.open(token)
            resumed.checkpoint(position(stack, 6))
            val written = bound.repo.outbox().last().operation
            (written.payload as Advance).branchId shouldBe local.operationId
            written.basis shouldBe setOf(local.operationId)
            written.basis.contains(remoteIntent.operation.operationId) shouldBe false
            bound.repo.state().blockedEditions.contains(bound.edition.id) shouldBe true
            assertThrows<ContentConflictException> { bound.open() }
            ContentSessions.open(stack, bound.titleId, bound.itemId, true).isPrivate shouldBe true
        }
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `manual unmark and reset stay distinct from automatic completion`(stack: Stack) = runBlocking<Unit> {
        SyncSqliteFixture(stack).use { f ->
            val bound = f.connected()
            val session = bound.open()
            session.checkpoint(position(stack, 80), true)
            (bound.repo.outbox().last().operation.payload as SetCompletion).manual shouldBe false
            session.completion(false, resetPosition = true)
            val commands = bound.repo.outbox().takeLast(2).map { it.operation }
            (commands[0].payload as SetCompletion).manual shouldBe true
            (commands[0].payload as SetCompletion).value shouldBe false
            (commands[1].payload as Reposition).position shouldBe position(stack, 0, false)
            session.checkpoint(position(stack, 3))
            (bound.repo.outbox().last().operation.payload as Advance).branchId shouldBe commands[1].operationId
            f.scalar("SELECT ${f.completionColumn} FROM ${f.itemTable}") shouldBe "0"
        }
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `deleted and reused destination rejects active session rather than mutating the new row`(
        stack: Stack,
    ) = runBlocking<Unit> {
        SyncSqliteFixture(stack).use { f ->
            val bound = f.connected()
            val session = bound.open()
            val old = bound.repo.outbox()
            f.execute("DELETE FROM ${f.itemTable} WHERE id = ${bound.itemId}")
            val replacement = f.seed(url = "/replacement", itemUrl = "/replacement-item")
            replacement.second shouldBe bound.itemId
            assertThrows<IllegalArgumentException> { session.checkpoint(position(stack, 99), true, 1700000000123) }
            bound.repo.outbox() shouldBe old
            f.scalar("SELECT ${f.progressColumn} FROM ${f.itemTable} WHERE id = ${replacement.second}") shouldBe "0"
        }
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `title only manual changes and local category mapping use explicit bound identities`(
        stack: Stack,
    ) = runBlocking<Unit> {
        SyncSqliteFixture(stack).use { f ->
            val bound = f.connected()
            f.seedCategory(9, "Personal", flags = 33, hidden = true)
            bound.repo.bindCategory("personal-nine", 9)
            bound.repo.createCategory("personal-nine", "Personal")
            ContentSessions.provider = ContentSyncProvider { _, _, _ -> ContentSyncTarget(bound.repo, bound.edition) }
            val session = ContentSessions.openEdition(stack, bound.titleId, false)
            session.favorite(true) shouldBe true
            suspend fun decision() = CategoryMembershipDecision(
                stack,
                SecondaryContentIdentity(bound.titleId, bound.edition.sourceId, bound.edition.url),
                false,
            ) { true }.also { it.observe() }
            val noLegacy = SecondaryContentWriter { _, _ -> error("Unexpected legacy write") }
            decision().commit(setOf(9), noLegacy) shouldBe true
            f.scalar("SELECT favorite FROM ${f.titleTable} WHERE id = ${bound.titleId}") shouldBe "1"
            f.scalar("SELECT category_id FROM ${f.membershipTable}") shouldBe "9"
            f.scalar("SELECT flags FROM category WHERE id=9") shouldBe "33"
            decision().commit(emptySet(), noLegacy) shouldBe true
            f.scalar("SELECT COUNT(*) FROM ${f.membershipTable}") shouldBe "0"
            assertThrows<IllegalArgumentException> { decision().commit(setOf(12345), noLegacy) }
            assertThrows<ContentConflictException> { session.localMemberships(setOf(9)) }
        }
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `local time survives checkpoints and remote metadata projection without duplication`(
        stack: Stack,
    ) = runBlocking<Unit> {
        SyncSqliteFixture(stack).use { f ->
            val bound = f.connected()
            if (stack == Stack.MANGA) {
                f.execute(
                    "INSERT INTO history(chapter_id,last_read,time_read) VALUES (${bound.itemId},1700000000000,90)",
                )
            }
            val session = bound.open()
            session.checkpoint(position(stack, 11), occurredAtUtcMs = 1700000000001, elapsedMs = 10)
            session.checkpoint(position(stack, 12), occurredAtUtcMs = 1700000000002, elapsedMs = 20)
            val remote = SimulatedReplica("collection", stack, "epoch", "tablet")
            bound.repo.outbox().forEach(remote::receive)
            val mark = remote.author(SetBookmark(bound.edition.id, bound.item.id, true))
            val pending = bound.repo.outbox()
            bound.repo.receive(mark.bytes())
            bound.repo.outbox() shouldBe pending
            f.scalar("SELECT user_bookmark FROM ${f.itemTable}") shouldBe "1"
            if (stack == Stack.MANGA) f.scalar("SELECT time_read FROM history") shouldBe "120"
            bound.repo.state().history.eligibleActivities.values.single().checkpoint shouldBe 1
        }
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `stale saved state recovers own committed session without adopting unknown remote decisions`(
        stack: Stack,
    ) = runBlocking<Unit> {
        SyncSqliteFixture(stack).use { f ->
            val bound = f.connected()
            val session = bound.open()
            val staleToken = session.resumeToken()
            session.checkpoint(position(stack, 3), occurredAtUtcMs = 1700000000001, elapsedMs = 10)
            val firstProgress = bound.repo.outbox().first { it.operation.payload is Advance }.operation.operationId
            val remote = SimulatedReplica("collection", stack, "epoch", "tablet")
            bound.repo.outbox().forEach(remote::receive)
            val remoteMark = remote.author(SetBookmark(bound.edition.id, bound.item.id, true))
            bound.repo.receive(remoteMark.bytes())
            val resumed = bound.open(staleToken)
            resumed.checkpoint(position(stack, 4), occurredAtUtcMs = 1700000000002, elapsedMs = 20)
            f.scalar("SELECT ${f.progressColumn} FROM ${f.itemTable}") shouldBe "4"
            val progress = bound.repo.outbox().last { it.operation.payload is Advance }.operation
            progress.basis shouldBe setOf(firstProgress)
            progress.basis.contains(remoteMark.operation.operationId) shouldBe false
            bound.repo.state().history.eligibleActivities.size shouldBe 1
            bound.repo.state().history.eligibleActivities.values.single().checkpoint shouldBe 1
            if (stack == Stack.MANGA) f.scalar("SELECT time_read FROM history") shouldBe "30"
        }
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `manual membership rejects category row reuse without modifying replacement`(stack: Stack) = runBlocking<Unit> {
        SyncSqliteFixture(stack).use { f ->
            val bound = f.connected()
            f.seedCategory(9, "Old")
            bound.repo.bindCategory("old-nine", 9)
            bound.repo.createCategory("old-nine", "Old")
            val session = bound.open()
            f.execute("DELETE FROM category WHERE id=9")
            f.seedCategory(9, "Replacement", flags = 17)
            val before = bound.repo.outbox()
            assertThrows<IllegalArgumentException> { session.memberships(setOf("old-nine")) }
            bound.repo.outbox() shouldBe before
            f.scalar("SELECT name FROM category WHERE id=9") shouldBe "Replacement"
            f.scalar("SELECT flags FROM category WHERE id=9") shouldBe "17"
            f.scalar("SELECT COUNT(*) FROM ${f.membershipTable}") shouldBe "0"
        }
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `manual title membership rejects edition id reuse without emitting intent`(stack: Stack) = runBlocking<Unit> {
        SyncSqliteFixture(stack).use { f ->
            val bound = f.connected()
            ContentSessions.provider = ContentSyncProvider { _, _, _ -> ContentSyncTarget(bound.repo, bound.edition) }
            val session = ContentSessions.openEdition(stack, bound.titleId, false)
            f.execute("DELETE FROM ${f.titleTable} WHERE id=${bound.titleId}")
            val replacement = f.seed(url = "/replacement", itemUrl = "/replacement-item")
            replacement.first shouldBe bound.titleId
            val before = bound.repo.outbox()
            assertThrows<IllegalArgumentException> { session.memberships(emptySet()) }
            bound.repo.outbox() shouldBe before
            f.scalar("SELECT favorite FROM ${f.titleTable} WHERE id=${replacement.first}") shouldBe "0"
        }
    }

    private suspend fun SyncSqliteFixture.connected(): Bound {
        val (title, itemId) = seed()
        val repo = repository()
        val edition = EditionKey("collection", stack, 1, "/title")
        val item = ItemKey(edition.id, "/item")
        repo.bindEdition(edition, title)
        repo.bindItem(item, itemId)
        repo.author(DeclareEdition(edition, "Public title", "Source"))
        repo.author(DeclareItem(item, "Public item"))
        ContentSessions.provider = ContentSyncProvider { _, _, _ -> ContentSyncTarget(repo, edition, item) }
        return Bound(stack, title, itemId, repo, edition, item)
    }

    private data class Bound(
        val stack: Stack,
        val titleId: Long,
        val itemId: Long,
        val repo: SyncPersistence,
        val edition: EditionKey,
        val item: ItemKey,
    ) {
        suspend fun open(token: String? = null, replayPending: Boolean = false): ContentSession =
            ContentSessions.open(stack, titleId, itemId, false, token, replayPending)
    }

    private fun position(stack: Stack, value: Long, duration: Boolean = true): Position =
        if (stack == Stack.MANGA) Position.Pages(value) else Position.Milliseconds(value, if (duration) 1000 else null)
}
