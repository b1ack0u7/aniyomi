package aniyomi.data.sync.causal

import aniyomi.domain.sync.causal.ClearHistory
import aniyomi.domain.sync.causal.HistoryScope
import aniyomi.domain.sync.causal.Stack
import aniyomi.domain.sync.causal.StoredOperation
import io.kotest.matchers.shouldBe
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource

class HistoryBarrierTest {
    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `three concurrent applicable barriers require their whole union regardless of future UTC`(stack: Stack) =
        runBlocking<Unit> {
            ControlledPrivacyAuthority().use { authority ->
                SyncSqliteFixture(stack).use { fixture ->
                    val repository = fixture.controlledRepository(authority)
                    val keys = fixture.prepare(repository)
                    val declarations = repository.outbox()
                    val barriers = listOf(
                        HistoryScope(),
                        HistoryScope(keys.edition.id),
                        HistoryScope(keys.edition.id, keys.item.id),
                    ).mapIndexed { index, scope ->
                        SyncSqliteFixture(stack).use { peer ->
                            val remote = peer.controlledRepository(authority, "peer-$index")
                            declarations.forEach { remote.receive(it.bytes()) }
                            remote.author(ClearHistory(scope), operationId = "barrier-$index")
                        }
                    }
                    barriers.reversed().forEach { repository.receive(it.bytes()) }
                    val all = barriers.map { it.operation.operationId }.toSet()
                    for (missing in all) {
                        repository.author(
                            keys.activity("missing-$missing").copy(
                                observedBarriers = all - missing,
                                occurredAtUtcMs = 4_102_444_800_000,
                            ),
                            operationId = "unknown-$missing",
                        )
                    }
                    repository.state().history.eligibleActivities shouldBe emptyMap()
                    repository.author(
                        keys.activity("fresh-whole-union").copy(observedBarriers = all, occurredAtUtcMs = 17),
                        operationId = "known-all",
                    )
                    repository.state().history.eligibleActivities.keys shouldBe setOf("fresh-whole-union")
                    repository.state().history.eligibleActivities.getValue("fresh-whole-union").occurredAtUtcMs shouldBe
                        17L
                    fixture.scalar(
                        "SELECT ${if (stack == Stack.MANGA) "last_read" else "last_seen"} " +
                            "FROM ${fixture.historyTable}",
                    ) shouldBe "17"
                    repository.state().history.barriers.keys shouldBe all
                }
            }
        }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `late checkpoint cannot acquire a barrier for the same historical identity`(stack: Stack) = runBlocking<Unit> {
        ControlledPrivacyAuthority().use { authority ->
            SyncSqliteFixture(stack).use { fixture ->
                val repository = fixture.controlledRepository(authority)
                val keys = fixture.prepare(repository)
                val start = repository.author(keys.activity("old-identity"), operationId = "old-start")
                repository.author(keys.advance(72), operationId = "preserved-progress")
                repository.author(ClearHistory(HistoryScope()), operationId = "delete")
                for (barriers in listOf(emptySet(), setOf("delete"))) {
                    val late = start.operation.copy(
                        operationId = if (barriers.isEmpty()) "late-unaware" else "late-forged-aware",
                        deviceId = if (barriers.isEmpty()) "late-device-a" else "late-device-b",
                        sequence = 1,
                        context = repository.checkpoints(),
                        payload = keys.activity("old-identity").copy(
                            checkpoint = 1,
                            startOperationId = "old-start",
                            observedBarriers = barriers,
                            occurredAtUtcMs = Long.MAX_VALUE,
                        ),
                    )
                    repository.receive(StoredOperation.create(late).bytes())
                }
                repository.state().history.eligibleActivities shouldBe emptyMap()
                fixture.scalar("SELECT count(*) FROM ${fixture.historyTable}") shouldBe "0"
                fixture.scalar("SELECT ${fixture.progressColumn} FROM ${fixture.itemTable}") shouldBe "72"
                repository.author(
                    keys.activity("real-new-identity").copy(observedBarriers = setOf("delete"), occurredAtUtcMs = 32),
                    operationId = "real-new-start",
                )
                repository.state().history.eligibleActivities.keys shouldBe setOf("real-new-identity")
                fixture.scalar("SELECT ${fixture.progressColumn} FROM ${fixture.itemTable}") shouldBe "72"
            }
        }
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `whole title and stack deletion include local historical rows without a sync binding`(stack: Stack) =
        runBlocking<Unit> {
            for (wholeStack in listOf(false, true)) {
                ControlledPrivacyAuthority().use { authority ->
                    SyncSqliteFixture(stack).use { fixture ->
                        val repository = fixture.controlledRepository(authority)
                        val keys = fixture.prepare(repository)
                        repository.author(keys.activity("bound-history"), operationId = "bound-activity")
                        val title = requireNotNull(fixture.scalar("SELECT id FROM ${fixture.titleTable}")).toLong()
                        val (_, unboundChild) = fixture.seed("/legacy", "/legacy-child")
                        val parent = if (stack == Stack.MANGA) "manga_id" else "anime_id"
                        fixture.execute("UPDATE ${fixture.itemTable} SET $parent=$title WHERE id=$unboundChild")
                        if (stack == Stack.MANGA) {
                            fixture.execute(
                                "INSERT INTO history(chapter_id,last_read,time_read) VALUES($unboundChild,81818181,0)",
                            )
                        } else {
                            fixture.execute(
                                "INSERT INTO anime_history(episode_id,last_seen) VALUES($unboundChild,81818181)",
                            )
                        }
                        val preview = repository.previewHistoryClear(if (wholeStack) null else title, null) { true }
                        repository.clearHistory(preview, "clear-whole-target") { true }
                        fixture.scalar("SELECT count(*) FROM ${fixture.historyTable}") shouldBe "0"
                        fixture.scalar(
                            "SELECT count(*) FROM sync_binding " +
                                "WHERE local_id=$unboundChild AND entity_kind='item'",
                        ) shouldBe "0"
                        fixture.scalar("SELECT count(*) FROM ${fixture.itemTable}") shouldBe "2"
                    }
                }
            }
        }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `exact committed deletion retry acknowledges success without erasing replacement row history`(stack: Stack) =
        runBlocking<Unit> {
            ControlledPrivacyAuthority().use { authority ->
                SyncSqliteFixture(stack).use { fixture ->
                    val repository = fixture.controlledRepository(authority)
                    val keys = fixture.prepare(repository)
                    repository.author(keys.activity("original-history"), operationId = "before-retry")
                    val title = requireNotNull(fixture.scalar("SELECT id FROM ${fixture.titleTable}")).toLong()
                    val child = requireNotNull(fixture.scalar("SELECT id FROM ${fixture.itemTable}")).toLong()
                    val preview = repository.previewHistoryClear(title, null) { true }
                    val committed = repository.clearHistory(preview, "committed-before-death") { true }
                    fixture.execute("UPDATE ${fixture.titleTable} SET remote_url='/replacement' WHERE id=$title")
                    if (stack == Stack.MANGA) {
                        fixture.execute("INSERT INTO history(chapter_id,last_read,time_read) VALUES($child,93939393,0)")
                    } else {
                        fixture.execute("INSERT INTO anime_history(episode_id,last_seen) VALUES($child,93939393)")
                    }
                    val before = fixture.rows(
                        "SELECT operation_id, original_hash FROM sync_event ORDER BY operation_id",
                        2,
                    )
                    val retried = repository.clearHistory(preview, "committed-before-death") { true }
                    retried.bytes().contentEquals(committed.bytes()) shouldBe true
                    fixture.rows(
                        "SELECT operation_id, original_hash FROM sync_event ORDER BY operation_id",
                        2,
                    ) shouldBe before
                    fixture.scalar("SELECT count(*) FROM ${fixture.historyTable}") shouldBe "1"
                    fixture.scalar(
                        "SELECT ${if (stack == Stack.MANGA) "last_read" else "last_seen"} FROM ${fixture.historyTable}",
                    ) shouldBe "93939393"
                }
            }
        }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `received barrier cannot claim unbound local history belongs to its old scope`(stack: Stack) =
        runBlocking<Unit> {
            ControlledPrivacyAuthority().use { authority ->
                SyncSqliteFixture(stack).use { fixture ->
                    SyncSqliteFixture(stack).use { peer ->
                        val repository = fixture.controlledRepository(authority)
                        val keys = fixture.prepare(repository)
                        repository.author(keys.activity("owned-history"), operationId = "owned-activity")
                        val (_, unboundChild) = fixture.seed("/unclaimed", "/unclaimed-child")
                        if (stack == Stack.MANGA) {
                            fixture.execute(
                                "INSERT INTO history(chapter_id,last_read,time_read) VALUES($unboundChild,75757575,0)",
                            )
                        } else {
                            fixture.execute(
                                "INSERT INTO anime_history(episode_id,last_seen) VALUES($unboundChild,75757575)",
                            )
                        }
                        val remote = peer.controlledRepository(authority, "remote")
                        repository.outbox().forEach { remote.receive(it.bytes()) }
                        val barrier = remote.author(ClearHistory(HistoryScope()), operationId = "received-old-scope")
                        repository.receive(barrier.bytes())
                        repository.state().history.eligibleActivities shouldBe emptyMap()
                        fixture.scalar("SELECT count(*) FROM ${fixture.historyTable}") shouldBe "1"
                        fixture.scalar(
                            "SELECT ${if (stack == Stack.MANGA) "last_read" else "last_seen"} " +
                                "FROM ${fixture.historyTable}",
                        ) shouldBe "75757575"
                    }
                }
            }
        }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `logical deletion removes readable history from active retries while preserving original receipt`(
        stack: Stack,
    ) =
        runBlocking<Unit> {
            ControlledPrivacyAuthority().use { authority ->
                SyncSqliteFixture(stack).use { fixture ->
                    val repository = fixture.controlledRepository(authority)
                    val keys = fixture.prepare(repository)
                    val original = repository.author(
                        keys.activity("sensitive-session").copy(
                            editionName = "ERASE-ME-HISTORY-TITLE",
                            itemName = "ERASE-ME-HISTORY-CHILD",
                            occurredAtUtcMs = 1_777_123_456_789,
                        ),
                        operationId = "sensitive-operation",
                    )
                    repository.author(ClearHistory(HistoryScope()), operationId = "privacy-delete")
                    repository.outbox().any { it.operation.operationId == "sensitive-operation" } shouldBe false
                    val projection = requireNotNull(
                        fixture.scalar(
                            "SELECT CAST(projection_bytes AS TEXT) FROM sync_event " +
                                "WHERE operation_id='sensitive-operation'",
                        ),
                    )
                    projection.contains("ERASE-ME") shouldBe false
                    projection.contains("1777123456789") shouldBe false
                    fixture.scalar(
                        "SELECT original_hash FROM sync_event WHERE operation_id='sensitive-operation'",
                    ) shouldBe original.hash
                    val retained = fixture.rows("SELECT CAST(original_bytes AS TEXT) FROM sync_outbox", 1)
                        .flatten().filterNotNull().joinToString("\n")
                    retained.contains("ERASE-ME") shouldBe false
                    retained.contains("1777123456789") shouldBe false
                    fixture.scalar("SELECT remote_title FROM ${fixture.titleTable}") shouldBe "Title"
                    fixture.scalar("SELECT remote_name FROM ${fixture.itemTable}") shouldBe "Item"
                }
            }
        }
}
