package aniyomi.data.sync.causal

import aniyomi.domain.sync.causal.AliasEdition
import aniyomi.domain.sync.causal.AliasItem
import aniyomi.domain.sync.causal.CycleRef
import aniyomi.domain.sync.causal.DeclareEdition
import aniyomi.domain.sync.causal.DeclareItem
import aniyomi.domain.sync.causal.EditionKey
import aniyomi.domain.sync.causal.ItemKey
import aniyomi.domain.sync.causal.ProgressCycles
import aniyomi.domain.sync.causal.RecordActivity
import aniyomi.domain.sync.causal.SimulatedReplica
import aniyomi.domain.sync.causal.Stack
import aniyomi.domain.sync.causal.SyncPersistence
import aniyomi.domain.sync.causal.SyncScope
import io.kotest.matchers.shouldBe
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource

class HistoryAliasAnchorTest {
    @ParameterizedTest
    @CsvSource("MANGA,child", "ANIME,child", "MANGA,title", "ANIME,title")
    fun `known alias live representative permits logical clear after selected catalog cache disappears`(
        stack: Stack,
        target: String,
    ) = runBlocking<Unit> {
        SyncSqliteFixture(stack).use { fixture ->
            val repository = fixture.repository()
            val (titleA, childA) = fixture.seed("/anchor-a", "/anchor-item-a", 81)
            val (temporaryTitle, childB) = fixture.seed("/anchor-b", "/anchor-item-b", 81)
            val titleB = if (target == "child") {
                val parentColumn = if (stack == Stack.MANGA) "manga_id" else "anime_id"
                fixture.execute("UPDATE ${fixture.itemTable} SET $parentColumn=$titleA WHERE id=$childB")
                fixture.execute("DELETE FROM ${fixture.titleTable} WHERE id=$temporaryTitle")
                titleA
            } else {
                fixture.execute("UPDATE ${fixture.titleTable} SET favorite=1 WHERE id=$temporaryTitle")
                temporaryTitle
            }
            val editionA = EditionKey("alias-anchor", stack, 81, "/anchor-a")
            val editionB = if (target == "child") editionA else EditionKey("alias-anchor", stack, 81, "/anchor-b")
            val itemA = ItemKey(editionA.id, "/anchor-item-a")
            val itemB = ItemKey(editionB.id, "/anchor-item-b")
            repository.bindEdition(editionA, titleA)
            repository.author(DeclareEdition(editionA, "Catalog A", "Source A"))
            if (target == "title") {
                repository.bindEdition(editionB, titleB)
                repository.author(DeclareEdition(editionB, "Catalog B", "Source B"))
            }
            repository.bindItem(itemA, childA)
            repository.bindItem(itemB, childB)
            repository.author(DeclareItem(itemA, "Catalog child A"))
            repository.author(DeclareItem(itemB, "Catalog child B"))
            repository.record(editionA, itemA, "history-a", 111222333)
            repository.record(editionB, itemB, "history-b", 444555666)
            val remote = SimulatedReplica("alias-anchor", stack, "epoch", "controlled-alias-device")
            repository.outbox().forEach(remote::receive)
            val alias = if (target == "child") {
                remote.author(AliasItem(itemA, itemB, "controlled-same-logical-child"))
            } else {
                remote.author(AliasEdition(editionA, editionB, "controlled-same-logical-title"))
            }
            repository.receive(alias.bytes())
            val observed = repository.previewHistoryClear(titleA, if (target == "child") childA else null) { true }
            if (target == "child") {
                if (stack == Stack.MANGA) {
                    requireNotNull(fixture.mangaHandler).await(inTransaction = true) {
                        chapterQueries.removeChaptersWithIds(listOf(childA))
                    }
                } else {
                    requireNotNull(fixture.animeHandler).await(inTransaction = true) {
                        episodeQueries.removeEpisodesWithIds(listOf(childA))
                    }
                }
            } else if (stack == Stack.MANGA) {
                requireNotNull(fixture.mangaHandler).await(inTransaction = true) {
                    mangaQueries.deleteMangasNotInLibraryBySourceIds(listOf(81L))
                }
            } else {
                requireNotNull(fixture.animeHandler).await(inTransaction = true) {
                    animeQueries.deleteAnimesNotInLibraryByAnimeIds(listOf(titleA))
                }
            }
            repository.state().history.eligibleActivities.size shouldBe 2
            val freshChild = repository.previewHistoryClear(titleB, childB) { true }
            val freshTitle = repository.previewHistoryClear(titleB, null) { true }
            (if (target == "child") freshChild.target else freshTitle.target) shouldBe observed.target
            val table = if (target == "child") fixture.itemTable else fixture.titleTable
            val id = if (target == "child") childB else titleB
            val originalUrl = if (target == "child") "/anchor-item-b" else "/anchor-b"
            fixture.execute("UPDATE $table SET remote_url='/unrelated-reused-cache' WHERE id=$id")
            runCatching { repository.clearHistory(observed, "no-live-alias-anchor") { true } }.isFailure shouldBe true
            fixture.scalar("SELECT count(*) FROM ${fixture.historyTable}") shouldBe "1"
            fixture.execute("UPDATE $table SET remote_url='$originalUrl' WHERE id=$id")
            fixture.execute(
                "UPDATE ${fixture.itemTable} SET ${fixture.progressColumn}=57," +
                    "${fixture.completionColumn}=1,user_bookmark=1 WHERE id=$childB",
            )
            if (target == "child") fixture.insertUnrelatedChildAt(childA, titleA)
            val cleared = repository.clearHistory(observed, "known-alias-clear") { true }
            repository.state().history.eligibleActivities shouldBe emptyMap()
            repository.clearHistory(observed, "known-alias-clear") { true } shouldBe cleared
            fixture.scalar("SELECT count(*) FROM ${fixture.titleTable}") shouldBe "1"
            fixture.scalar("SELECT count(*) FROM ${fixture.itemTable}") shouldBe if (target == "child") "2" else "1"
            fixture.scalar("SELECT remote_url FROM ${fixture.itemTable} WHERE id=$childB") shouldBe "/anchor-item-b"
            fixture.scalar("SELECT count(*) FROM ${fixture.historyTable}") shouldBe if (target == "child") "1" else "0"
            fixture.scalar(
                "SELECT count(*) FROM sync_outbox WHERE suppressed=1 AND length(original_bytes)>0",
            ) shouldBe "0"
            fixture.scalar("SELECT count(*) FROM sync_event WHERE operation_id='no-live-alias-anchor'") shouldBe "0"
            fixture.scalar(
                "SELECT ${fixture.progressColumn} || ':' || ${fixture.completionColumn} || ':' || user_bookmark " +
                    "FROM ${fixture.itemTable} WHERE id=$childB",
            ) shouldBe "57:1:1"
            if (target == "child") {
                val timestamp = if (stack == Stack.MANGA) "last_read" else "last_seen"
                fixture.scalar("SELECT $timestamp FROM ${fixture.historyTable}") shouldBe "111222333"
                fixture.scalar(
                    "SELECT ${fixture.progressColumn} || ':' || ${fixture.completionColumn} || ':' || user_bookmark " +
                        "FROM ${fixture.itemTable} WHERE id=$childA",
                ) shouldBe "113:0:1"
                fixture.scalar(
                    "SELECT count(*) FROM ${fixture.itemTable} WHERE remote_url='/anchor-item-a'",
                ) shouldBe "0"
                repository.clearHistory(
                    repository.previewHistoryClear(titleB, null) { true },
                    "title-after-child",
                ) { true }
                fixture.scalar("SELECT count(*) FROM ${fixture.historyTable}") shouldBe "0"
                fixture.scalar(
                    "SELECT ${fixture.progressColumn} FROM ${fixture.itemTable} WHERE id=$childA",
                ) shouldBe "113"
            }
            fixture.scalar("PRAGMA integrity_check") shouldBe "ok"
        }
    }

    private suspend fun SyncSqliteFixture.insertUnrelatedChildAt(id: Long, parent: Long) {
        if (stack == Stack.MANGA) {
            execute(
                "INSERT INTO chapter(id,manga_id,remote_url,remote_name,user_read,user_bookmark," +
                    "user_last_page_read,remote_chapter_number,remote_source_order," +
                    "state_date_fetch,remote_date_upload) " +
                    "VALUES($id,$parent,'/unrelated-x','Unrelated X',0,1,113,-1,0,0,0)",
            )
            execute("INSERT INTO history(chapter_id,last_read,time_read) VALUES($id,111222333,0)")
        } else {
            execute(
                "INSERT INTO episode(id,anime_id,remote_url,remote_name,user_seen,user_bookmark," +
                    "user_last_second_seen," +
                    "remote_total_seconds,remote_episode_number,remote_source_order,state_date_fetch," +
                    "remote_date_upload,user_fillermark) " +
                    "VALUES($id,$parent,'/unrelated-x','Unrelated X',0,1,113,0,-1,0,0,0,0)",
            )
            execute("INSERT INTO anime_history(episode_id,last_seen) VALUES($id,111222333)")
        }
    }

    private suspend fun SyncPersistence.record(edition: EditionKey, item: ItemKey, activity: String, utc: Long) {
        val titleCycle = ProgressCycles.editionRoot(scope.collectionId, edition.stack, edition.id)
        author(
            RecordActivity(
                activity,
                item,
                CycleRef(titleCycle, ProgressCycles.itemRoot(titleCycle, item.id)),
                utc,
                0,
                emptySet(),
                "Historical title",
                "Historical child",
            ),
            operationId = activity,
        )
    }

    private fun SyncSqliteFixture.repository(): SyncPersistence {
        val scope = SyncScope("alias-anchor", "epoch", "phone")
        return if (stack == Stack.MANGA) {
            MangaSyncRepository(requireNotNull(mangaHandler), scope)
        } else {
            AnimeSyncRepository(requireNotNull(animeHandler), scope)
        }
    }
}
