package aniyomi.data.sync.causal

import aniyomi.domain.sync.causal.CycleRef
import aniyomi.domain.sync.causal.DeclareEdition
import aniyomi.domain.sync.causal.DeclareItem
import aniyomi.domain.sync.causal.EditionKey
import aniyomi.domain.sync.causal.ItemKey
import aniyomi.domain.sync.causal.ProgressCycles
import aniyomi.domain.sync.causal.RecordActivity
import aniyomi.domain.sync.causal.Stack
import aniyomi.domain.sync.causal.StoredOperation
import aniyomi.domain.sync.causal.SyncPersistence
import aniyomi.domain.sync.causal.SyncScope
import io.kotest.matchers.shouldBe
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource

class HistoryOrphanClearTest {
    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `full clear removes orphan history after catalog cleanup and exact retry survives reopening`(stack: Stack) =
        runBlocking<Unit> {
            val fixture = SyncSqliteFixture(stack)
            val repository = fixture.repository()
            val setup = fixture.prepare(repository)
            fixture.cleanCatalog(setup.title)
            fixture.scalar("SELECT count(*) FROM ${fixture.titleTable}") shouldBe "0"
            fixture.scalar("SELECT count(*) FROM ${fixture.itemTable}") shouldBe "0"
            repository.state().history.eligibleActivities.size shouldBe 1
            runCatching { repository.previewHistoryClear(setup.title, null) { true } }.isFailure shouldBe true
            runCatching { repository.previewHistoryClear(setup.title, setup.child) { true } }.isFailure shouldBe true
            val preview = repository.previewHistoryClear(null, null) { true }
            preview.bindings.size shouldBe 2
            val cleared = repository.clearHistory(preview, "orphan-full-clear") { true }
            repository.state().history.eligibleActivities shouldBe emptyMap()
            fixture.assertRedacted(setup.history)
            repository.clearHistory(preview, "orphan-full-clear") { true } shouldBe cleared
            fixture.closeConnection()
            SyncSqliteFixture(stack, fixture.directory, create = false).use { reopened ->
                val current = reopened.repository()
                current.state().history.eligibleActivities shouldBe emptyMap()
                current.committedHistoryClear(preview, "orphan-full-clear") { true } shouldBe cleared
                current.clearHistory(preview, "orphan-full-clear") { true } shouldBe cleared
                reopened.assertRedacted(setup.history)
                reopened.scalar("SELECT count(*) FROM ${reopened.titleTable}") shouldBe "0"
                reopened.scalar("SELECT count(*) FROM ${reopened.itemTable}") shouldBe "0"
                reopened.scalar("SELECT count(*) FROM sync_event WHERE operation_id='orphan-full-clear'") shouldBe "1"
            }
        }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `full clear revalidates technical bindings after cleanup while narrow confirmations reject stale catalog`(
        stack: Stack,
    ) = runBlocking<Unit> {
        SyncSqliteFixture(stack).use { fixture ->
            val repository = fixture.repository()
            val setup = fixture.prepare(repository)
            val full = repository.previewHistoryClear(null, null) { true }
            val title = repository.previewHistoryClear(setup.title, null) { true }
            val child = repository.previewHistoryClear(setup.title, setup.child) { true }
            fixture.cleanCatalog(setup.title)
            runCatching { repository.clearHistory(title, "stale-title") { true } }.isFailure shouldBe true
            runCatching { repository.clearHistory(child, "stale-child") { true } }.isFailure shouldBe true
            fixture.execute("UPDATE sync_binding SET local_id=NULL WHERE entity_kind='item'")
            runCatching { repository.clearHistory(full, "changed-technical-binding") { true } }.isFailure shouldBe true
            repository.state().history.eligibleActivities.size shouldBe 1
            fixture.execute("UPDATE sync_binding SET local_id=${setup.child} WHERE entity_kind='item'")
            repository.clearHistory(full, "full-after-cleanup") { true }
            repository.state().history.eligibleActivities shouldBe emptyMap()
            fixture.assertRedacted(setup.history)
            fixture.scalar("SELECT count(*) FROM ${fixture.titleTable}") shouldBe "0"
            fixture.scalar("SELECT count(*) FROM ${fixture.itemTable}") shouldBe "0"
            fixture.scalar(
                "SELECT count(*) FROM sync_event WHERE operation_id IN " +
                    "('stale-title','stale-child','changed-technical-binding')",
            ) shouldBe "0"
        }
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `live title clears orphan child history after child reuse without recreating catalog`(stack: Stack) =
        runBlocking<Unit> {
            SyncSqliteFixture(stack).use { fixture ->
                val repository = fixture.repository()
                val setup = fixture.prepare(repository)
                val oldChild = repository.previewHistoryClear(setup.title, setup.child) { true }
                fixture.execute("DELETE FROM ${fixture.itemTable} WHERE id=${setup.child}")
                val (temporaryTitle, replacementChild) = fixture.seed("/temporary-title", "/replacement-child", 81)
                replacementChild shouldBe setup.child
                val parentColumn = if (stack == Stack.MANGA) "manga_id" else "anime_id"
                fixture.execute(
                    "UPDATE ${fixture.itemTable} SET $parentColumn=${setup.title} WHERE id=$replacementChild",
                )
                fixture.execute("DELETE FROM ${fixture.titleTable} WHERE id=$temporaryTitle")
                val edition = EditionKey("orphan-clear", stack, 81, "/cleanup-title")
                val replacement = ItemKey(edition.id, "/replacement-child")
                repository.bindItem(replacement, replacementChild)
                repository.author(DeclareItem(replacement, "Replacement catalog child"))
                val editionCycle = ProgressCycles.editionRoot("orphan-clear", stack, edition.id)
                val replacementHistory = repository.author(
                    RecordActivity(
                        "replacement-history",
                        replacement,
                        CycleRef(editionCycle, ProgressCycles.itemRoot(editionCycle, replacement.id)),
                        ORIGINAL_UTC + 1,
                        0,
                        emptySet(),
                        "Replacement title",
                        "Replacement child",
                    ),
                    operationId = "replacement-record",
                )
                repository.state().history.eligibleActivities.size shouldBe 2
                runCatching { repository.clearHistory(oldChild, "stale-old-child") { true } }.isFailure shouldBe true
                val freshChild = repository.previewHistoryClear(setup.title, replacementChild) { true }
                freshChild.target.itemId shouldBe replacement.id
                val title = repository.previewHistoryClear(setup.title, null) { true }
                title.bindings.size shouldBe 3
                fixture.execute("UPDATE ${fixture.titleTable} SET remote_url='/changed-parent' WHERE id=${setup.title}")
                runCatching { repository.previewHistoryClear(setup.title, null) { true } }.isFailure shouldBe true
                runCatching { repository.clearHistory(title, "stale-parent") { true } }.isFailure shouldBe true
                fixture.execute("UPDATE ${fixture.titleTable} SET remote_url='/cleanup-title' WHERE id=${setup.title}")
                fixture.execute(
                    "UPDATE ${fixture.itemTable} SET ${fixture.progressColumn}=43," +
                        "${fixture.completionColumn}=1,user_bookmark=1 WHERE id=$replacementChild",
                )
                fixture.execute("UPDATE ${fixture.titleTable} SET favorite=1 WHERE id=${setup.title}")
                repository.clearHistory(title, "title-with-stale-descendant") { true }
                repository.state().history.eligibleActivities shouldBe emptyMap()
                fixture.assertRedacted(setup.history)
                fixture.scalar(
                    "SELECT length(original_bytes) FROM sync_outbox WHERE operation_id='replacement-record'",
                ) shouldBe "0"
                fixture.scalar(
                    "SELECT original_hash FROM sync_event WHERE operation_id='replacement-record'",
                ) shouldBe replacementHistory.hash
                fixture.scalar("SELECT count(*) FROM ${fixture.titleTable}") shouldBe "1"
                fixture.scalar("SELECT count(*) FROM ${fixture.itemTable}") shouldBe "1"
                fixture.scalar("SELECT remote_url FROM ${fixture.itemTable}") shouldBe "/replacement-child"
                fixture.scalar("SELECT count(*) FROM ${fixture.historyTable}") shouldBe "0"
                fixture.scalar(
                    "SELECT ${fixture.progressColumn} || ':' || ${fixture.completionColumn} || ':' || user_bookmark " +
                        "FROM ${fixture.itemTable}",
                ) shouldBe "43:1:1"
                fixture.scalar("SELECT favorite FROM ${fixture.titleTable}") shouldBe "1"
                fixture.scalar(
                    "SELECT count(*) FROM sync_event WHERE operation_id IN ('stale-old-child','stale-parent')",
                ) shouldBe "0"
            }
        }

    private data class Setup(val title: Long, val child: Long, val history: StoredOperation)

    private suspend fun SyncSqliteFixture.prepare(repository: SyncPersistence): Setup {
        val (title, child) = seed("/cleanup-title", "/cleanup-child", 81)
        val edition = EditionKey("orphan-clear", stack, 81, "/cleanup-title")
        val item = ItemKey(edition.id, "/cleanup-child")
        repository.bindEdition(edition, title)
        repository.bindItem(item, child)
        repository.author(DeclareEdition(edition, "Catalog title", "Catalog source"))
        repository.author(DeclareItem(item, "Catalog child"))
        val editionCycle = ProgressCycles.editionRoot("orphan-clear", stack, edition.id)
        val history = repository.author(
            RecordActivity(
                "orphan-history",
                item,
                CycleRef(editionCycle, ProgressCycles.itemRoot(editionCycle, item.id)),
                ORIGINAL_UTC,
                0,
                emptySet(),
                "removed-history-title",
                "removed-history-child",
            ),
            operationId = "orphan-record",
        )
        return Setup(title, child, history)
    }

    private suspend fun SyncSqliteFixture.cleanCatalog(title: Long) {
        if (stack == Stack.MANGA) {
            requireNotNull(mangaHandler).await(inTransaction = true) {
                mangaQueries.deleteMangasNotInLibraryBySourceIds(listOf(81L))
            }
        } else {
            requireNotNull(animeHandler).await(inTransaction = true) {
                animeQueries.deleteAnimesNotInLibraryByAnimeIds(listOf(title))
            }
        }
    }

    private suspend fun SyncSqliteFixture.assertRedacted(history: StoredOperation) {
        val id = history.operation.operationId
        scalar("SELECT length(original_bytes) FROM sync_outbox WHERE operation_id='$id'") shouldBe "0"
        scalar("SELECT original_hash FROM sync_event WHERE operation_id='$id'") shouldBe history.hash
        val marker = requireNotNull(
            scalar("SELECT CAST(projection_bytes AS TEXT) FROM sync_event WHERE operation_id='$id'"),
        )
        listOf(ORIGINAL_UTC.toString(), "/cleanup-title", "/cleanup-child", "removed-history-title").forEach {
            marker.contains(it) shouldBe false
        }
        marker.contains("RedactedActivity") shouldBe true
        scalar("PRAGMA integrity_check") shouldBe "ok"
    }

    private fun SyncSqliteFixture.repository(): SyncPersistence {
        val scope = SyncScope("orphan-clear", "epoch", "phone")
        return if (stack == Stack.MANGA) {
            MangaSyncRepository(requireNotNull(mangaHandler), scope)
        } else {
            AnimeSyncRepository(requireNotNull(animeHandler), scope)
        }
    }

    private companion object {
        const val ORIGINAL_UTC = 998877665544L
    }
}
