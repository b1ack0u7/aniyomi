package aniyomi.data.sync.causal

import aniyomi.domain.sync.causal.DeclareEdition
import aniyomi.domain.sync.causal.DeclareItem
import aniyomi.domain.sync.causal.EditionKey
import aniyomi.domain.sync.causal.ImportDecision
import aniyomi.domain.sync.causal.ItemKey
import aniyomi.domain.sync.causal.Origin
import aniyomi.domain.sync.causal.SetBookmark
import aniyomi.domain.sync.causal.Stack
import io.kotest.matchers.shouldBe
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource
import tachiyomi.data.items.chapter.ChapterRepositoryImpl
import tachiyomi.data.items.episode.EpisodeRepositoryImpl
import tachiyomi.domain.items.chapter.model.Chapter
import tachiyomi.domain.items.episode.model.Episode

class DetachedCatalogExportBatchTest {
    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `multi title detached export uses indexed states and shares a single cold fallback`(stack: Stack) =
        runBlocking<Unit> {
            val queries = mutableListOf<String>()
            SyncSqliteFixture(stack, observeQuery = queries::add).use { fixture ->
                val repository = fixture.repository()
                val expected = (1..3).map { number ->
                    val (parent, child) = fixture.seed(url = "/title-$number", itemUrl = "/missing-$number")
                    val edition = EditionKey(repository.scope.collectionId, stack, 1, "/title-$number")
                    val item = ItemKey(edition.id, "/missing-$number")
                    repository.bindEdition(edition, parent)
                    repository.author(DeclareEdition(edition, "Title $number", "Source"))
                    repository.bindItem(item, child)
                    repository.author(DeclareItem(item, "Missing $number"))
                    val keys = PrivacyKeys(stack, edition, item)
                    repository.author(keys.advance(number * 10L))
                    repository.author(SetBookmark(edition.id, item.id, true))
                    repository.author(
                        ImportDecision(
                            "a".repeat(64),
                            "export-history-$number",
                            emptySet(),
                            activity = keys.activity("export-activity-$number"),
                        ),
                        origin = Origin.IMPORT,
                    )
                    val activeUrl = "/active-$number"
                    val activeId = if (stack == Stack.MANGA) {
                        ChapterRepositoryImpl(requireNotNull(fixture.mangaHandler)).syncChapters(
                            listOf(
                                Chapter.create().copy(
                                    mangaId = parent,
                                    url = activeUrl,
                                    name = "Active",
                                    scanlator = "Hidden",
                                ),
                            ),
                            emptyList(),
                            listOf(child),
                        ).single().id
                    } else {
                        EpisodeRepositoryImpl(requireNotNull(fixture.animeHandler)).syncEpisodes(
                            listOf(Episode.create().copy(animeId = parent, url = activeUrl, name = "Active")),
                            emptyList(),
                            listOf(child),
                        ).single().id
                    }
                    val active = ItemKey(edition.id, activeUrl)
                    repository.author(DeclareItem(active, "Active"))
                    repository.bindItem(active, activeId)
                    repository.author(SetBookmark(edition.id, active.id, true))
                    if (stack == Stack.MANGA) {
                        fixture.execute("INSERT INTO excluded_scanlator(manga_id,scanlator) VALUES($parent,'Hidden')")
                    }
                    DetachedCatalogContent(parent, item.url, "Missing $number", false, true, number * 10L, false, 12345)
                }
                repository.state().rejected shouldBe emptyMap()
                while (!repository.prepareReviewedBackupProjection(128) {}) { }
                val parents = expected.map { it.editionLocalId }
                queries.clear()
                val indexed = fixture.export(parents).sortedBy { it.editionLocalId }
                indexed shouldBe expected
                fullReplays(queries) shouldBe 0
                queries.count { "SELECT device_id FROM sync_scope" in it } shouldBe 1

                fixture.execute("DELETE FROM sync_review_projection_migration")
                queries.clear()
                fixture.export(parents).sortedBy { it.editionLocalId } shouldBe indexed
                fullReplays(queries) shouldBe 1
            }
        }

    private suspend fun SyncSqliteFixture.export(parents: List<Long>): List<DetachedCatalogContent> = when (stack) {
        Stack.MANGA -> requireNotNull(mangaHandler).await(inTransaction = true) {
            detachedCausalCatalogContent(parents)
        }
        Stack.ANIME -> requireNotNull(animeHandler).await(inTransaction = true) {
            detachedCausalCatalogContent(parents)
        }
    }

    private fun fullReplays(queries: List<String>) = queries.count {
        "FROM sync_event" in it && "ORDER BY writer_rowid" in it
    }
}
