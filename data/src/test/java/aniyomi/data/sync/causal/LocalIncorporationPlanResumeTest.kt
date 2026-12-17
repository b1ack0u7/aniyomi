package aniyomi.data.sync.causal

import aniyomi.domain.sync.causal.EditionKey
import aniyomi.domain.sync.causal.LocalIncorporationStatus
import aniyomi.domain.sync.causal.Stack
import io.kotest.matchers.shouldBe
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource

class LocalIncorporationPlanResumeTest {
    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `history-free progress never rewrites the frozen plan`(stack: Stack) = runBlocking<Unit> {
        SyncSqliteFixture(stack).use { fixture ->
            repeat(3) { fixture.seed("/title/$it") }
            fixture.execute("UPDATE ${fixture.titleTable} SET favorite=1")
            val repository = fixture.repository()
            var job = repository.startLocalIncorporation(repository.previewLocalIncorporation { true }) { true }
            val originalPlan = fixture.scalar("SELECT plan FROM sync_incorporation_job")
            fixture.execute(
                "CREATE TEMP TRIGGER forbid_plan_replace BEFORE INSERT ON sync_incorporation_job " +
                    "BEGIN SELECT RAISE(ABORT, 'Unexpected frozen plan replacement'); END",
            )
            fixture.execute(
                "CREATE TEMP TRIGGER forbid_plan_update BEFORE UPDATE OF plan ON sync_incorporation_job " +
                    "WHEN new.status != 'COMPLETE' " +
                    "BEGIN SELECT RAISE(ABORT, 'Unexpected frozen plan rewrite'); END",
            )
            while (job.status == LocalIncorporationStatus.RUNNING) {
                job = repository.resumeLocalIncorporation(job.jobId, 1) { true }
                if (job.status == LocalIncorporationStatus.RUNNING) {
                    fixture.scalar("SELECT plan FROM sync_incorporation_job") shouldBe originalPlan
                } else {
                    val completed = Json.decodeFromString<IncorporationPlan>(
                        requireNotNull(fixture.scalar("SELECT plan FROM sync_incorporation_job")),
                    )
                    completed.snapshots shouldBe emptyList()
                }
            }
            job.completed shouldBe 3
            fixture.repository().localIncorporationJobs().single() shouldBe job
            repository.state().pendingOperationIds shouldBe emptySet()
            fixture.scalar("PRAGMA integrity_check") shouldBe "ok"
        }
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `resuming clears only committed title history and retains all imported activities`(stack: Stack) =
        runBlocking<Unit> {
            SyncSqliteFixture(stack).use { fixture ->
                repeat(4) { index ->
                    val (_, item) = fixture.seed("/title/$index", "/item/$index")
                    if (index % 2 == 0) {
                        val timestamp = 1_790_000_000_000L + index
                        if (stack == Stack.MANGA) {
                            fixture.execute(
                                "INSERT INTO history(chapter_id,last_read,time_read) VALUES($item,$timestamp,7000)",
                            )
                        } else {
                            fixture.execute("INSERT INTO anime_history(episode_id,last_seen) VALUES($item,$timestamp)")
                        }
                    }
                }
                fixture.execute("UPDATE ${fixture.titleTable} SET favorite=1")
                val repository = fixture.repository()
                var job = repository.startLocalIncorporation(repository.previewLocalIncorporation { true }) { true }
                suspend fun plan() = Json.decodeFromString<IncorporationPlan>(
                    requireNotNull(fixture.scalar("SELECT plan FROM sync_incorporation_job")),
                )
                val original = plan()
                val committed = mutableSetOf<String>()
                while (job.status == LocalIncorporationStatus.RUNNING) {
                    val unit = original.units[job.completed]
                    job = fixture.repository().resumeLocalIncorporation(job.jobId, 1) { true }
                    job.completed shouldBe committed.size + 1
                    committed += unit.id
                    val persisted = plan()
                    if (job.status == LocalIncorporationStatus.COMPLETE) {
                        persisted.snapshots shouldBe emptyList()
                    } else {
                        persisted.snapshots.size shouldBe original.snapshots.size
                        persisted.snapshots.forEach { frozen ->
                            val title = frozen.title
                            val edition = EditionKey("collection", stack, title.source, title.url)
                            val expected = original.snapshots.single { it.title.id == title.id }
                            frozen shouldBe if (edition.id in committed) {
                                expected.copy(
                                    title = expected.title.copy(
                                        items = expected.title.items.map { it.copy(history = null) },
                                    ),
                                )
                            } else {
                                expected
                            }
                        }
                    }
                }
                job.status shouldBe LocalIncorporationStatus.COMPLETE
                repository.state().history.eligibleActivities.values.map { it.occurredAtUtcMs }.toSet() shouldBe
                    setOf(1_790_000_000_000L, 1_790_000_000_002L)
                fixture.scalar("PRAGMA integrity_check") shouldBe "ok"
                fixture.scalar("PRAGMA foreign_key_check") shouldBe null
            }
        }
}
