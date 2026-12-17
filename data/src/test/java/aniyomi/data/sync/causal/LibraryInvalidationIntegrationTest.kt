package aniyomi.data.sync.causal

import aniyomi.domain.sync.causal.Stack
import io.kotest.matchers.shouldBe
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource
import tachiyomi.data.entries.anime.AnimeRepositoryImpl
import tachiyomi.data.entries.manga.MangaRepositoryImpl
import tachiyomi.domain.entries.anime.model.Anime
import tachiyomi.domain.entries.manga.model.Manga

class LibraryInvalidationIntegrationTest {
    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `library invalidations do not materialize the aggregate and each read executes it once`(stack: Stack) =
        runBlocking<Unit> {
            val queries = mutableListOf<String>()
            SyncSqliteFixture(stack, observeQuery = queries::add).use { fixture ->
                val manga = fixture.mangaHandler?.let(::MangaRepositoryImpl)
                val anime = fixture.animeHandler?.let(::AnimeRepositoryImpl)
                val changes = when (stack) {
                    Stack.MANGA -> requireNotNull(manga).getLibraryMangaChanges()
                    Stack.ANIME -> requireNotNull(anime).getLibraryAnimeChanges()
                }
                val listening = CompletableDeferred<Unit>()
                queries.clear()
                val notifications = async(start = CoroutineStart.UNDISPATCHED) {
                    changes.onEach { listening.complete(Unit) }.take(2).toList()
                }
                withTimeout(5000) { listening.await() }
                when (stack) {
                    Stack.MANGA -> requireNotNull(manga).insertManga(
                        Manga.create().copy(source = 1, url = "/title", title = "Title", favorite = true),
                    )
                    Stack.ANIME -> requireNotNull(anime).insertAnime(
                        Anime.create().copy(source = 1, url = "/title", title = "Title", favorite = true),
                    )
                }
                withTimeout(5000) { notifications.await() }.size shouldBe 2
                fun aggregateReads() = queries.count { "FROM libraryView" in it || "FROM animelibView" in it }
                aggregateReads() shouldBe 0
                val size = when (stack) {
                    Stack.MANGA -> requireNotNull(manga).getLibraryManga().size
                    Stack.ANIME -> requireNotNull(anime).getLibraryAnime().size
                }
                size shouldBe 1
                aggregateReads() shouldBe 1
            }
        }
}
