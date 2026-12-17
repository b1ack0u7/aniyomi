package aniyomi.data.sync.causal

import aniyomi.domain.sync.causal.HistoryScope
import aniyomi.domain.sync.causal.Stack
import io.kotest.matchers.shouldBe
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource

class HistoryOrphanTest {
    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `whole scope clear suppresses orphan history after real cache deletion without rebuilding a catalog`(
        stack: Stack,
    ) = runBlocking<Unit> {
        ControlledPrivacyAuthority().use { authority ->
            SyncSqliteFixture(stack).use { fixture ->
                val repository = fixture.controlledRepository(authority)
                val keys = fixture.prepare(repository)
                val activity = repository.author(keys.activity("orphan-activity"), operationId = "orphan-record")
                repository.author(keys.advance(81), operationId = "orphan-progress")
                val registers = repository.state().registers
                val title = requireNotNull(fixture.scalar("SELECT id FROM ${fixture.titleTable}")).toLong()
                val child = requireNotNull(fixture.scalar("SELECT id FROM ${fixture.itemTable}")).toLong()
                withContext(fixture.dispatcher) {
                    if (stack == Stack.MANGA) {
                        requireNotNull(fixture.manga).mangaQueries.deleteMangasNotInLibraryBySourceIds(listOf(1L))
                    } else {
                        requireNotNull(fixture.anime).animeQueries.deleteAnimesNotInLibraryByAnimeIds(listOf(title))
                    }
                }
                fixture.scalar("SELECT count(*) FROM ${fixture.titleTable}") shouldBe "0"
                fixture.scalar("SELECT count(*) FROM ${fixture.itemTable}") shouldBe "0"
                repository.state().history.eligibleActivities.keys shouldBe setOf("orphan-activity")
                repository.state().history.eligibleActivities.getValue("orphan-activity").occurredAtUtcMs shouldBe
                    12345L
                runCatching { repository.previewHistoryClear(title, null) { true } }.isFailure shouldBe true
                runCatching { repository.previewHistoryClear(title, child) { true } }.isFailure shouldBe true
                val preview = repository.previewHistoryClear(null, null) { true }
                preview.target shouldBe HistoryScope()
                val clear = repository.clearHistory(preview, "clear-orphan-scope") { true }
                repository.state().history.eligibleActivities shouldBe emptyMap()
                repository.state().registers shouldBe registers
                fixture.scalar("SELECT count(*) FROM ${fixture.titleTable}") shouldBe "0"
                fixture.scalar("SELECT count(*) FROM ${fixture.itemTable}") shouldBe "0"
                repository.outbox().any { it.operation.operationId == "orphan-record" } shouldBe false
                repository.privacyHeld().single().hash shouldBe activity.hash
                fixture.scalar(
                    "SELECT length(original_bytes) FROM sync_outbox WHERE operation_id='orphan-record'",
                ) shouldBe "0"
                fixture.scalar(
                    "SELECT count(*) FROM sync_event WHERE operation_id='orphan-record' " +
                        "AND CAST(projection_bytes AS TEXT) LIKE '%Secret activity%'",
                ) shouldBe "0"
                repository.clearHistory(preview, "clear-orphan-scope") { true } shouldBe clear
                repository.preparePrivacyControls().single().bytes().toString(Charsets.UTF_8)
                    .contains("Secret activity") shouldBe false
            }
        }
    }
}
