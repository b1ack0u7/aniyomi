package aniyomi.data.sync.causal

import aniyomi.domain.sync.causal.ClearHistory
import aniyomi.domain.sync.causal.HistoryScope
import aniyomi.domain.sync.causal.Operation
import aniyomi.domain.sync.causal.PersistencePoint
import aniyomi.domain.sync.causal.SetBookmark
import aniyomi.domain.sync.causal.Stack
import aniyomi.domain.sync.causal.SyncReducer
import io.kotest.matchers.shouldBe
import io.mockk.every
import io.mockk.mockkObject
import io.mockk.unmockkObject
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource

class LocalAuthorReplayTest {
    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `a local bookmark reuses the accepted state instead of replaying again for redaction`(stack: Stack) =
        runBlocking<Unit> {
            SyncSqliteFixture(stack).use { fixture ->
                val repository = fixture.repository()
                val keys = fixture.prepare(repository)
                val replays = mutableListOf<Int>()
                mockkObject(SyncReducer)
                try {
                    every { SyncReducer.reduce(any(), any()) } answers {
                        replays += firstArg<Collection<Operation>>().size
                        callOriginal()
                    }
                    repository.author(SetBookmark(keys.edition.id, keys.item.id, true), operationId = "bookmark")
                    replays shouldBe listOf(3)
                } finally {
                    unmockkObject(SyncReducer)
                }
                fixture.scalar("SELECT user_bookmark FROM ${fixture.itemTable}") shouldBe "1"
                repository.outbox().map { it.operation.operationId }.toSet() shouldBe
                    setOf("declare-title", "declare-item", "bookmark")
            }
        }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `late local activity is atomically suppressed after enqueue and survives reopen without readable history`(
        stack: Stack,
    ) = runBlocking<Unit> {
        val fixture = SyncSqliteFixture(stack)
        var connectionClosed = false
        try {
            var fail = false
            val repository = fixture.repository(failpoint = {
                if (fail && it == PersistencePoint.OUTBOX) error("Interrupted before suppression")
            })
            val keys = fixture.prepare(repository)
            repository.author(ClearHistory(HistoryScope()), operationId = "barrier")
            val before = repository.checkpoints()
            fail = true
            runCatching {
                repository.author(keys.activity("late-session"), operationId = "late-activity")
            }.isFailure shouldBe true
            repository.checkpoints() shouldBe before
            fixture.scalar("SELECT count(*) FROM sync_event WHERE operation_id='late-activity'") shouldBe "0"
            fixture.scalar("SELECT count(*) FROM sync_outbox WHERE operation_id='late-activity'") shouldBe "0"
            fail = false
            val original = repository.author(keys.activity("late-session"), operationId = "late-activity")
            fixture.scalar("SELECT suppressed FROM sync_outbox WHERE operation_id='late-activity'") shouldBe "1"
            fixture.scalar("SELECT length(original_bytes) FROM sync_outbox WHERE operation_id='late-activity'") shouldBe
                "0"
            fixture.scalar("SELECT original_hash FROM sync_event WHERE operation_id='late-activity'") shouldBe
                original.hash
            val projection = requireNotNull(
                fixture.scalar(
                    "SELECT CAST(projection_bytes AS TEXT) FROM sync_event WHERE operation_id='late-activity'",
                ),
            )
            projection.contains("Secret activity") shouldBe false
            repository.state().history.eligibleActivities shouldBe emptyMap()
            fixture.closeConnection()
            connectionClosed = true
            SyncSqliteFixture(stack, fixture.directory, create = false).use { reopened ->
                reopened.repository().outbox().any { it.operation.operationId == "late-activity" } shouldBe false
                reopened.scalar("SELECT suppressed FROM sync_outbox WHERE operation_id='late-activity'") shouldBe "1"
                reopened.scalar("SELECT count(*) FROM ${reopened.historyTable}") shouldBe "0"
                reopened.scalar("PRAGMA integrity_check") shouldBe "ok"
                reopened.scalar("PRAGMA foreign_key_check") shouldBe null
            }
        } finally {
            if (!connectionClosed) fixture.closeConnection()
            fixture.directory.toFile().deleteRecursively()
        }
    }
}
