package aniyomi.data.sync.causal

import aniyomi.domain.sync.causal.SecondaryContentIdentity
import aniyomi.domain.sync.causal.SecondaryContentMutation
import aniyomi.domain.sync.causal.Stack
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource
import tachiyomi.data.history.anime.AnimeHistoryRepositoryImpl
import tachiyomi.data.history.manga.MangaHistoryRepositoryImpl

class HistoryLibraryObservationTest {
    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `history emits physical parent proof before callback and identical replacement has a different life`(
        stack: Stack,
    ) =
        runBlocking<Unit> {
            SyncSqliteFixture(stack).use { fixture ->
                val (title, child) = fixture.seed("/same", "/child", 81)
                fixture.history(child)
                val old = fixture.observation(false)
                old shouldBe fixture.observation(true)
                old.editionId shouldBe title
                old.sourceId shouldBe 81
                old.url shouldBe "/same"
                old.itemId shouldBe -1
                old.editionGeneration shouldNotBe null
                old.editionBindings shouldBe emptySet()
                fixture.execute("DELETE FROM ${fixture.titleTable} WHERE id=$title")
                val (replacement, replacementChild) = fixture.seed("/same", "/child", 81)
                replacement shouldBe title
                fixture.history(replacementChild)
                val fresh = fixture.observation(false)
                fresh.editionId shouldBe old.editionId
                fresh.sourceId shouldBe old.sourceId
                fresh.url shouldBe old.url
                fresh.editionGeneration shouldNotBe old.editionGeneration
                old.editionBindings shouldBe emptySet()
                fixture.scalar("SELECT count(*) FROM sync_outbox") shouldBe "0"
                fixture.scalar("PRAGMA integrity_check") shouldBe "ok"
            }
        }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `history parent proof retains exact binding snapshot when current binding changes`(stack: Stack) =
        runBlocking<Unit> {
            SyncSqliteFixture(stack).use { fixture ->
                val (title, child) = fixture.seed("/same", "/child", 81)
                fixture.history(child)
                val old = fixture.observation(false)
                val scopeId = fixture.scopeRowId("collection", "epoch")
                fixture.execute(
                    "INSERT INTO sync_binding VALUES($scopeId,'edition','stable',$title,81,NULL,'hash')",
                )
                val bound = fixture.observation(false)
                bound.editionGeneration shouldBe old.editionGeneration
                requireNotNull(bound.editionBindings).size shouldBe 1
                old.editionBindings shouldBe emptySet()
                bound shouldBe fixture.observation(true)
                fixture.execute("DELETE FROM sync_binding")
                fixture.observation(false) shouldBe old
                requireNotNull(bound.editionBindings).size shouldBe 1
                fixture.scalar("SELECT count(*) FROM sync_outbox") shouldBe "0"
            }
        }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `legacy combined confirmation rejects changed category inventory inside its transaction`(stack: Stack) =
        runBlocking<Unit> {
            SyncSqliteFixture(stack).use { fixture ->
                val (title, child) = fixture.seed("/same", "/child", 81)
                fixture.history(child)
                val mutation = SecondaryContentMutation(
                    fixture.observation(false),
                    favorite = true,
                    memberships = emptySet(),
                    observedCategoryLifetimes = fixture.categoryProof(),
                    observedCategories = emptyList(),
                )
                fixture.seedCategory(9, "Appeared while waiting", flags = 41, hidden = true)
                fixture.initializePublicConnection()
                val before = fixture.durableBytes()
                assertThrows<IllegalArgumentException> {
                    if (stack == Stack.MANGA) {
                        MangaSecondaryContentWriter(requireNotNull(fixture.mangaHandler)).write(listOf(mutation)) {
                            true
                        }
                    } else {
                        AnimeSecondaryContentWriter(requireNotNull(fixture.animeHandler)).write(listOf(mutation)) {
                            true
                        }
                    }
                }
                fixture.durableBytes() shouldBe before
                fixture.scalar("SELECT favorite FROM ${fixture.titleTable} WHERE id=$title") shouldBe "0"
                fixture.scalar("SELECT count(*) FROM sync_outbox") shouldBe "0"
                fixture.scalar("SELECT count(*) FROM ${fixture.historyTable}") shouldBe "1"
            }
        }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `legacy combined favorite with empty membership is atomic and preserves existing history`(stack: Stack) =
        runBlocking<Unit> {
            SyncSqliteFixture(stack).use { fixture ->
                val (title, child) = fixture.seed("/same", "/child", 81)
                fixture.history(child)
                val mutation = SecondaryContentMutation(
                    fixture.observation(false),
                    favorite = true,
                    memberships = emptySet(),
                    observedCategoryLifetimes = fixture.categoryProof(),
                    observedCategories = emptyList(),
                )
                if (stack == Stack.MANGA) {
                    MangaSecondaryContentWriter(requireNotNull(fixture.mangaHandler)).write(listOf(mutation)) { true }
                } else {
                    AnimeSecondaryContentWriter(requireNotNull(fixture.animeHandler)).write(listOf(mutation)) { true }
                }
                fixture.scalar("SELECT favorite FROM ${fixture.titleTable} WHERE id=$title") shouldBe "1"
                fixture.scalar("SELECT count(*) FROM ${fixture.membershipTable}") shouldBe "0"
                fixture.scalar("SELECT count(*) FROM sync_outbox") shouldBe "0"
                fixture.scalar("SELECT count(*) FROM ${fixture.historyTable}") shouldBe "1"
            }
        }

    private suspend fun SyncSqliteFixture.history(child: Long) {
        if (stack == Stack.MANGA) {
            execute("INSERT INTO history(chapter_id,last_read,time_read) VALUES($child,123456789,0)")
        } else {
            execute("INSERT INTO anime_history(episode_id,last_seen) VALUES($child,123456789)")
        }
    }

    private suspend fun SyncSqliteFixture.observation(latest: Boolean): SecondaryContentIdentity =
        if (stack == Stack.MANGA) {
            val repository = MangaHistoryRepositoryImpl(requireNotNull(mangaHandler))
            requireNotNull(
                if (latest) {
                    repository.getLastMangaHistory()?.contentIdentity
                } else {
                    repository.getMangaHistory("").first().single().contentIdentity
                },
            )
        } else {
            val repository = AnimeHistoryRepositoryImpl(requireNotNull(animeHandler))
            requireNotNull(
                if (latest) {
                    repository.getLastAnimeHistory()?.contentIdentity
                } else {
                    repository.getAnimeHistory("").first().single().contentIdentity
                },
            )
        }
    private fun SyncSqliteFixture.durableBytes() = directory.toFile().listFiles().orEmpty()
        .filter { it.name.endsWith(".db") || it.name.endsWith("-wal") }
        .associate { it.name to it.readBytes().toList() }
    private suspend fun SyncSqliteFixture.categoryProof(): Map<Long, String> = if (stack == Stack.MANGA) {
        requireNotNull(mangaHandler).await(inTransaction = true) { secondaryCategoryLifetimes() }
    } else {
        requireNotNull(animeHandler).await(inTransaction = true) { secondaryCategoryLifetimes() }
    }
    private suspend fun SyncSqliteFixture.initializePublicConnection() {
        if (stack == Stack.MANGA) {
            requireNotNull(mangaHandler).await(inTransaction = true) {
                categoryQueries.getCategory(0).executeAsOne()
            }
        } else {
            requireNotNull(animeHandler).await(inTransaction = true) {
                categoryQueries.getCategory(0).executeAsOne()
            }
        }
    }
}
