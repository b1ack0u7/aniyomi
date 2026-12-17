package aniyomi.data.sync.causal

import aniyomi.domain.sync.causal.ContentSessions
import aniyomi.domain.sync.causal.ContentSyncProvider
import aniyomi.domain.sync.causal.DeclareItem
import aniyomi.domain.sync.causal.HistoryDeletionDecision
import aniyomi.domain.sync.causal.HistoryScope
import aniyomi.domain.sync.causal.ItemKey
import aniyomi.domain.sync.causal.Stack
import io.kotest.matchers.shouldBe
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource
import tachiyomi.data.items.chapter.ChapterRepositoryImpl
import tachiyomi.data.items.episode.EpisodeRepositoryImpl
import tachiyomi.domain.history.model.HistoryEntryIdentity
import tachiyomi.domain.items.chapter.model.Chapter
import tachiyomi.domain.items.episode.model.Episode

class HistoryTitleOrphanTest {
    @AfterEach
    fun detach() {
        ContentSessions.provider = null
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `live title and fresh child stay deletable while another historical child has no catalog row`(stack: Stack) =
        runBlocking<Unit> {
            ControlledPrivacyAuthority().use { authority ->
                SyncSqliteFixture(stack).use { fixture ->
                    val repository = fixture.controlledRepository(authority)
                    val keys = fixture.prepare(repository)
                    val old = repository.author(keys.activity("old-child-activity"), operationId = "old-child-record")
                    repository.author(keys.advance(81), operationId = "old-child-progress")
                    val title = requireNotNull(fixture.scalar("SELECT id FROM ${fixture.titleTable}")).toLong()
                    val oldChild = requireNotNull(fixture.scalar("SELECT id FROM ${fixture.itemTable}")).toLong()
                    val oldPreview = repository.previewHistoryClear(title, oldChild) { true }
                    fixture.execute("DELETE FROM ${fixture.itemTable} WHERE id=$oldChild")
                    val child = if (stack == Stack.MANGA) {
                        ChapterRepositoryImpl(requireNotNull(fixture.mangaHandler)).addAllChapters(
                            listOf(Chapter.create().copy(mangaId = title, url = "/replacement-child", name = "Item")),
                        ).single().id
                    } else {
                        EpisodeRepositoryImpl(requireNotNull(fixture.animeHandler)).addAllEpisodes(
                            listOf(Episode.create().copy(animeId = title, url = "/replacement-child", name = "Item")),
                        ).single().id
                    }
                    child shouldBe oldChild
                    val item = ItemKey(keys.edition.id, "/replacement-child")
                    repository.bindItem(item, child)
                    repository.author(DeclareItem(item, "Item"), operationId = "declare-replacement")
                    val freshKeys = PrivacyKeys(stack, keys.edition, item)
                    val fresh = repository.author(
                        freshKeys.activity("fresh-child-activity"),
                        operationId = "fresh-child-record",
                    )
                    repository.author(freshKeys.advance(5), operationId = "fresh-child-progress")
                    val registers = repository.state().registers
                    repository.state().history.eligibleActivities.keys shouldBe
                        setOf("old-child-activity", "fresh-child-activity")
                    runCatching {
                        repository.clearHistory(oldPreview, "must-not-use-old-child") { true }
                    }.isFailure shouldBe true
                    ContentSessions.provider = object : ContentSyncProvider {
                        override suspend fun target(stack: Stack, editionId: Long, itemId: Long) = null
                        override suspend fun organizationTarget(stack: Stack) = repository
                        override fun historyIntentOwner(stack: Stack) = "same-title-owner"
                    }
                    val oldIdentity = HistoryEntryIdentity(1, "/title", "/item")
                    val freshIdentity = oldIdentity.copy(itemUrl = "/replacement-child")
                    runCatching {
                        HistoryDeletionDecision.captureObserved(stack, title, child, oldIdentity)
                    }.isFailure shouldBe true
                    val childDecision = HistoryDeletionDecision.captureObserved(stack, title, child, freshIdentity)
                    childDecision.durable shouldBe true
                    childDecision.preview?.target shouldBe HistoryScope(keys.edition.id, item.id)
                    val titleDecision = HistoryDeletionDecision.captureObserved(stack, title, null, freshIdentity)
                    titleDecision.durable shouldBe true
                    titleDecision.confirm { false } shouldBe true
                    repository.state().history.eligibleActivities shouldBe emptyMap()
                    repository.state().registers shouldBe registers
                    fixture.scalar("SELECT count(*) FROM ${fixture.titleTable}") shouldBe "1"
                    fixture.scalar("SELECT count(*) FROM ${fixture.itemTable}") shouldBe "1"
                    fixture.scalar("SELECT remote_url FROM ${fixture.itemTable}") shouldBe "/replacement-child"
                    fixture.scalar("SELECT ${fixture.progressColumn} FROM ${fixture.itemTable}") shouldBe "5"
                    repository.privacyHeld().map { it.hash }.toSet() shouldBe setOf(old.hash, fresh.hash)
                    fixture.scalar(
                        "SELECT sum(length(original_bytes)) FROM sync_outbox " +
                            "WHERE operation_id IN ('old-child-record','fresh-child-record')",
                    ) shouldBe "0"
                    val currentTitlePreview = repository.previewHistoryClear(title, null) { true }
                    fixture.execute("UPDATE ${fixture.titleTable} SET remote_url='/different-parent' WHERE id=$title")
                    runCatching { repository.previewHistoryClear(title, null) { true } }.isFailure shouldBe true
                    runCatching {
                        repository.clearHistory(currentTitlePreview, "must-not-use-stale-parent") { true }
                    }.isFailure shouldBe true
                }
            }
        }
}
