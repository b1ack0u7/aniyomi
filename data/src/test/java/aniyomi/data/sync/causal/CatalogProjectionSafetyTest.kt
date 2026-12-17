package aniyomi.data.sync.causal

import aniyomi.domain.sync.causal.DeclareEdition
import aniyomi.domain.sync.causal.DeclareItem
import aniyomi.domain.sync.causal.EditionKey
import aniyomi.domain.sync.causal.ItemKey
import aniyomi.domain.sync.causal.SetCompletion
import aniyomi.domain.sync.causal.SimulatedReplica
import aniyomi.domain.sync.causal.Stack
import aniyomi.domain.sync.causal.SyncPersistence
import io.kotest.matchers.shouldBe
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource
import tachiyomi.data.items.chapter.ChapterRepositoryImpl
import tachiyomi.data.items.episode.EpisodeRepositoryImpl
import tachiyomi.domain.items.chapter.model.Chapter
import tachiyomi.domain.items.episode.model.Episode

class CatalogProjectionSafetyTest {
    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `a dirty parent hydrates independently without scanning or changing another pending title`(stack: Stack) =
        runBlocking<Unit> {
            val queries = mutableListOf<String>()
            SyncSqliteFixture(stack, observeQuery = queries::add).use { fixture ->
                val repository = fixture.repository()
                val first = fixture.seed(url = "/first", itemUrl = "/placeholder")
                val second = fixture.seed(url = "/second", itemUrl = "/placeholder")
                fixture.enroll(repository, first.first, "/first")
                fixture.enroll(repository, second.first, "/second")
                val remote = SimulatedReplica("collection", stack, "epoch", "other")
                repository.outbox().forEach(remote::receive)
                for ((ids, url) in listOf(first to "/first", second to "/second")) {
                    val edition = EditionKey(repository.scope.collectionId, stack, 1, url)
                    val item = ItemKey(edition.id, "/child")
                    repository.receive(remote.author(DeclareItem(item, "Child")).bytes())
                    val cycle = repository.state().itemCycles.getValue(item.id)
                    repository.receive(remote.author(SetCompletion(edition.id, item.id, cycle, true, true)).bytes())
                    fixture.arrive(ids.first, ids.second)
                }
                while (!repository.prepareReviewedBackupProjection(128) {}) { }
                queries.clear()
                val parentColumn = if (stack == Stack.MANGA) "manga_id" else "anime_id"
                repository.reconcileCatalogProjection(setOf(first.first)) { true }
                fixture.scalar(
                    "SELECT ${fixture.completionColumn} FROM ${fixture.itemTable} " +
                        "WHERE $parentColumn=${first.first}",
                ) shouldBe "1"
                fixture.scalar(
                    "SELECT ${fixture.completionColumn} FROM ${fixture.itemTable} " +
                        "WHERE $parentColumn=${second.first}",
                ) shouldBe "0"
                queries.count {
                    "projection_bytes" in it && "FROM sync_event" in it && "sync_review_projection_event" !in it
                } shouldBe 0
                repository.reconcileCatalogProjection(setOf(second.first)) { true }
                fixture.scalar(
                    "SELECT ${fixture.completionColumn} FROM ${fixture.itemTable} " +
                        "WHERE $parentColumn=${second.first}",
                ) shouldBe "1"
            }
        }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `an ambiguous parent owner cannot receive an orphan projection`(stack: Stack) = runBlocking<Unit> {
        SyncSqliteFixture(stack).use { fixture ->
            val repository = fixture.repository()
            val (title, placeholder) = fixture.seed()
            val edition = fixture.enroll(repository, title, "/title")
            val item = ItemKey(edition.id, "/child")
            val remote = SimulatedReplica("collection", stack, "epoch", "other")
            repository.outbox().forEach(remote::receive)
            repository.receive(remote.author(DeclareItem(item, "Child")).bytes())
            val cycle = repository.state().itemCycles.getValue(item.id)
            repository.receive(remote.author(SetCompletion(edition.id, item.id, cycle, true, true)).bytes())
            fixture.arrive(title, placeholder)
            val foreign = EditionKey("foreign", stack, 1, "/title")
            val foreignScope = fixture.scopeRowId("foreign", "epoch")
            fixture.execute(
                "INSERT INTO sync_binding(scope_rowid,entity_kind,stable_id,local_id,source_id," +
                    "parent_stable_id,url_fingerprint) VALUES($foreignScope,'edition','${foreign.id}',$title,1," +
                    "NULL,'${ItemKey(foreign.id, foreign.url).urlHash}')",
            )
            runCatching { repository.reconcileCatalogProjection(setOf(title)) { true } }.isFailure shouldBe true
            fixture.scalar("SELECT ${fixture.completionColumn} FROM ${fixture.itemTable}") shouldBe "0"
            fixture.scalar("SELECT COUNT(*) FROM sync_binding WHERE entity_kind='item'") shouldBe "0"
        }
    }

    private suspend fun SyncSqliteFixture.enroll(repository: SyncPersistence, title: Long, url: String): EditionKey {
        val key = EditionKey(repository.scope.collectionId, stack, 1, url)
        repository.author(DeclareEdition(key, "Title", "Source"))
        repository.bindEdition(key, title)
        return key
    }

    private suspend fun SyncSqliteFixture.arrive(title: Long, placeholder: Long) {
        if (stack == Stack.MANGA) {
            ChapterRepositoryImpl(mangaHandler!!).syncChapters(
                listOf(Chapter.create().copy(mangaId = title, url = "/child", name = "Child")),
                emptyList(),
                listOf(placeholder),
            )
        } else {
            EpisodeRepositoryImpl(animeHandler!!).syncEpisodes(
                listOf(Episode.create().copy(animeId = title, url = "/child", name = "Child")),
                emptyList(),
                listOf(placeholder),
            )
        }
    }
}
