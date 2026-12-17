package aniyomi.data.sync.causal

import aniyomi.domain.sync.causal.DeclareEdition
import aniyomi.domain.sync.causal.EditionKey
import aniyomi.domain.sync.causal.Stack
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.shouldBe
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource
import tachiyomi.data.history.anime.AnimeHistoryRepositoryImpl
import tachiyomi.data.history.manga.MangaHistoryRepositoryImpl
import tachiyomi.data.items.chapter.ChapterRepositoryImpl
import tachiyomi.data.items.episode.EpisodeRepositoryImpl
import tachiyomi.domain.items.chapter.model.Chapter
import tachiyomi.domain.items.episode.model.Episode

class DetachedCatalogPersonalStateTest {
    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `local personal state and history survive catalog retirement and a process restart`(stack: Stack) =
        runBlocking<Unit> {
            SyncSqliteFixture(stack).use { original ->
                val (title, child) = original.seed()
                original.preparePersonalState(child)
                original.replaceCatalog(title, child, "/another")
                original.scalar("SELECT COUNT(*) FROM catalog_personal_state") shouldBe "1"
                original.scalar("SELECT COUNT(*) FROM ${original.historyTable}") shouldBe "0"
                original.closeConnection()
                SyncSqliteFixture(stack, original.directory, create = false).use { reopened ->
                    reopened.replaceCatalog(title, null, "/item")
                    reopened.rows(
                        "SELECT ${reopened.completionColumn},user_bookmark,${reopened.progressColumn} " +
                            "FROM ${reopened.itemTable} WHERE remote_url='/item'",
                        3,
                    ) shouldBe listOf(listOf("1", "1", "51"))
                    reopened.scalar("SELECT COUNT(*) FROM ${reopened.historyTable}") shouldBe "1"
                    reopened.scalar("SELECT COUNT(*) FROM catalog_personal_state") shouldBe "0"
                    reopened.scalar("SELECT COUNT(*) FROM sync_outbox") shouldBe "0"
                }
            }
        }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `clearing history while an item is absent does not resurrect its activity on return`(stack: Stack) =
        runBlocking<Unit> {
            SyncSqliteFixture(stack).use { fixture ->
                val (title, child) = fixture.seed()
                fixture.preparePersonalState(child)
                fixture.replaceCatalog(title, child, "/another")
                if (stack == Stack.MANGA) {
                    MangaHistoryRepositoryImpl(requireNotNull(fixture.mangaHandler)).deleteAllMangaHistory() shouldBe
                        true
                } else {
                    AnimeHistoryRepositoryImpl(requireNotNull(fixture.animeHandler)).deleteAllAnimeHistory() shouldBe
                        true
                }
                fixture.replaceCatalog(title, null, "/item")
                fixture.scalar("SELECT COUNT(*) FROM ${fixture.historyTable}") shouldBe "0"
                fixture.scalar("SELECT ${fixture.progressColumn} FROM ${fixture.itemTable} WHERE remote_url='/item'")
                    .shouldBe("51")
            }
        }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `a new profile cannot inherit detached local state without incorporation`(stack: Stack) = runBlocking<Unit> {
        SyncSqliteFixture(stack).use { fixture ->
            val (title, child) = fixture.seed()
            fixture.preparePersonalState(child)
            fixture.replaceCatalog(title, child, "/another")
            val repository = fixture.repository()
            val edition = EditionKey(repository.scope.collectionId, stack, 1, "/title")
            repository.author(DeclareEdition(edition, "Title", "Source"))
            repository.bindEdition(edition, title)
            fixture.replaceCatalog(title, null, "/item")
            fixture.scalar("SELECT ${fixture.progressColumn} FROM ${fixture.itemTable} WHERE remote_url='/item'")
                .shouldBe("0")
            fixture.scalar("SELECT COUNT(*) FROM ${fixture.historyTable}") shouldBe "0"
            fixture.scalar("SELECT COUNT(*) FROM catalog_personal_state WHERE collection_id=''") shouldBe "1"
        }
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `failed replacement rolls back catalog retirement and detached state together`(
        stack: Stack,
    ) = runBlocking<Unit> {
        SyncSqliteFixture(stack).use { fixture ->
            val (title, child) = fixture.seed()
            fixture.preparePersonalState(child)
            shouldThrow<Exception> { fixture.replaceCatalog(title + 999, child, "/invalid") }
            fixture.scalar("SELECT ${fixture.progressColumn} FROM ${fixture.itemTable} WHERE id=$child") shouldBe "51"
            fixture.scalar("SELECT COUNT(*) FROM ${fixture.historyTable}") shouldBe "1"
            fixture.scalar("SELECT COUNT(*) FROM catalog_personal_state") shouldBe "0"
        }
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `title history clearing erases activity retained outside the current catalog`(
        stack: Stack,
    ) = runBlocking<Unit> {
        SyncSqliteFixture(stack).use { fixture ->
            val (title, child) = fixture.seed()
            fixture.preparePersonalState(child)
            fixture.replaceCatalog(title, child, "/another")
            if (stack == Stack.MANGA) {
                MangaHistoryRepositoryImpl(requireNotNull(fixture.mangaHandler)).clearLegacyHistory(
                    title,
                    null,
                    null,
                    true,
                ) { true } shouldBe true
            } else {
                AnimeHistoryRepositoryImpl(requireNotNull(fixture.animeHandler)).clearLegacyHistory(
                    title,
                    null,
                    null,
                    true,
                ) { true } shouldBe true
            }
            fixture.replaceCatalog(title, null, "/item")
            fixture.scalar("SELECT COUNT(*) FROM ${fixture.historyTable}") shouldBe "0"
            fixture.scalar("SELECT ${fixture.progressColumn} FROM ${fixture.itemTable} WHERE remote_url='/item'")
                .shouldBe("51")
        }
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `catalog retirement cannot detach content owned by conflicting profiles`(stack: Stack) = runBlocking<Unit> {
        SyncSqliteFixture(stack).use { fixture ->
            val (title, child) = fixture.seed()
            fixture.preparePersonalState(child)
            for (scope in listOf("first", "second")) {
                val scopeId = fixture.scopeRowId(scope, "epoch")
                fixture.execute(
                    "INSERT INTO sync_binding(scope_rowid,entity_kind,stable_id,local_id," +
                        "source_id,url_fingerprint) VALUES($scopeId,'edition','$scope',$title,1,'title')",
                )
            }
            shouldThrow<IllegalStateException> { fixture.replaceCatalog(title, child, "/another") }
            fixture.scalar("SELECT ${fixture.progressColumn} FROM ${fixture.itemTable} WHERE id=$child") shouldBe "51"
            fixture.scalar("SELECT COUNT(*) FROM catalog_personal_state") shouldBe "0"
            fixture.scalar("SELECT COUNT(*) FROM sync_binding WHERE local_id IS NOT NULL") shouldBe "2"
        }
    }

    private suspend fun SyncSqliteFixture.preparePersonalState(child: Long) {
        execute("UPDATE $itemTable SET $completionColumn=1,user_bookmark=1,$progressColumn=51 WHERE id=$child")
        if (stack == Stack.MANGA) {
            execute("INSERT INTO history(chapter_id,last_read,time_read) VALUES($child,123456,78)")
        } else {
            execute("UPDATE episode SET user_fillermark=1 WHERE id=$child")
            execute("INSERT INTO anime_history(episode_id,last_seen) VALUES($child,123456)")
        }
    }

    private suspend fun SyncSqliteFixture.replaceCatalog(title: Long, removed: Long?, url: String) {
        if (stack == Stack.MANGA) {
            ChapterRepositoryImpl(requireNotNull(mangaHandler)).syncChapters(
                listOf(Chapter.create().copy(mangaId = title, url = url, name = "Item")),
                emptyList(),
                listOfNotNull(removed),
            )
        } else {
            EpisodeRepositoryImpl(requireNotNull(animeHandler)).syncEpisodes(
                listOf(Episode.create().copy(animeId = title, url = url, name = "Item")),
                emptyList(),
                listOfNotNull(removed),
            )
        }
    }
}
