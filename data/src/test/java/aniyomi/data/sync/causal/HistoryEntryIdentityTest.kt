package aniyomi.data.sync.causal

import aniyomi.domain.sync.causal.ItemKey
import aniyomi.domain.sync.causal.Stack
import io.kotest.matchers.shouldBe
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource
import org.junit.jupiter.params.provider.EnumSource
import tachiyomi.data.history.anime.AnimeHistoryRepositoryImpl
import tachiyomi.data.history.manga.MangaHistoryRepositoryImpl
import tachiyomi.domain.history.model.HistoryEntryIdentity

class HistoryEntryIdentityTest {
    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `history list and latest query retain source and exact title child urls in observed dto`(stack: Stack) =
        runBlocking<Unit> {
            SyncSqliteFixture(stack).use { fixture ->
                val (title, child) = fixture.seed("/observed-title", "/observed-child", 81)
                fixture.insertHistory(child, 123456789)
                val listed = fixture.readHistory(false)
                val latest = fixture.readHistory(true)
                listed shouldBe latest
                listed.editionId shouldBe title
                listed.itemId shouldBe child
                listed.identity shouldBe HistoryEntryIdentity(81, "/observed-title", "/observed-child")
            }
        }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `legacy clear blocks unproven file history even after reset rows are removed`(stack: Stack) =
        runBlocking<Unit> {
            SyncSqliteFixture(stack).use { fixture ->
                val (_, child) = fixture.seed("/observed-title", "/observed-child", 81)
                fixture.insertHistory(child, 123456789)
                val snapshot = fixture.readHistory(latest = true)
                fixture.clearObserved(snapshot) shouldBe true
                fixture.execute("DELETE FROM ${fixture.historyTable}")

                fixture.restoreHistoryBlocked(snapshot.identity) shouldBe true
                fixture.restoreHistoryBlocked(snapshot.identity.copy(itemUrl = "/other-child")) shouldBe false
                fixture.clearObserved(snapshot, titleOnly = true) shouldBe true
                fixture.restoreHistoryBlocked(snapshot.identity.copy(itemUrl = "/other-child")) shouldBe true
                fixture.restoreHistoryBlocked(snapshot.identity.copy(sourceId = 82)) shouldBe false

                fixture.clearAll() shouldBe true
                fixture.restoreHistoryBlocked(snapshot.identity.copy(sourceId = 82)) shouldBe true
                fixture.scalar("SELECT count(*) FROM ${fixture.historyTable}") shouldBe "0"
            }
        }

    @ParameterizedTest
    @CsvSource("MANGA,parent", "ANIME,parent", "MANGA,child", "ANIME,child")
    fun `legacy observed deletion rejects reused local identities without resetting replacement history`(
        stack: Stack,
        replacement: String,
    ) = runBlocking<Unit> {
        SyncSqliteFixture(stack).use { fixture ->
            val (title, child) = fixture.seed("/observed-title", "/observed-child", 81)
            fixture.insertHistory(child, 123456789)
            val old = fixture.readHistory(false)
            val (newTitle, newChild) = if (replacement == "parent") {
                fixture.execute("DELETE FROM ${fixture.titleTable} WHERE id=$title")
                fixture.seed("/replacement-title", "/replacement-child", 82)
            } else {
                fixture.execute("DELETE FROM ${fixture.itemTable} WHERE id=$child")
                val (temporaryTitle, replacementChild) = fixture.seed("/temporary-title", "/replacement-child", 81)
                val parentColumn = if (stack == Stack.MANGA) "manga_id" else "anime_id"
                fixture.execute("UPDATE ${fixture.itemTable} SET $parentColumn=$title WHERE id=$replacementChild")
                fixture.execute("DELETE FROM ${fixture.titleTable} WHERE id=$temporaryTitle")
                title to replacementChild
            }
            newTitle shouldBe old.editionId
            newChild shouldBe old.itemId
            fixture.insertHistory(newChild, 987654321)
            val fresh = fixture.readHistory(true)
            fresh.historyId shouldBe old.historyId
            runCatching { fixture.clearObserved(old) }.isFailure shouldBe true
            fixture.readHistory(true) shouldBe fresh
            if (replacement == "parent") {
                runCatching { fixture.clearObserved(old, titleOnly = true) }.isFailure shouldBe true
                fixture.readHistory(true) shouldBe fresh
            }
            fixture.clearObserved(fresh) shouldBe true
            fixture.scalar("SELECT count(*) FROM ${fixture.historyTable}") shouldBe "1"
            val timestamp = if (stack == Stack.MANGA) "last_read" else "last_seen"
            fixture.scalar("SELECT $timestamp FROM ${fixture.historyTable}") shouldBe "0"
            fixture.scalar("PRAGMA integrity_check") shouldBe "ok"
        }
    }

    private data class Snapshot(
        val historyId: Long,
        val editionId: Long,
        val itemId: Long,
        val identity: HistoryEntryIdentity,
    )

    private suspend fun SyncSqliteFixture.readHistory(latest: Boolean): Snapshot = if (stack == Stack.MANGA) {
        val repository = MangaHistoryRepositoryImpl(requireNotNull(mangaHandler))
        val row = if (latest) {
            requireNotNull(repository.getLastMangaHistory())
        } else {
            repository.getMangaHistory("").first().single()
        }
        row.coverData.sourceId shouldBe requireNotNull(row.identity).sourceId
        Snapshot(row.id, row.mangaId, row.chapterId, requireNotNull(row.identity))
    } else {
        val repository = AnimeHistoryRepositoryImpl(requireNotNull(animeHandler))
        val row = if (latest) {
            requireNotNull(repository.getLastAnimeHistory())
        } else {
            repository.getAnimeHistory("").first().single()
        }
        row.coverData.sourceId shouldBe requireNotNull(row.identity).sourceId
        Snapshot(row.id, row.animeId, row.episodeId, requireNotNull(row.identity))
    }

    private suspend fun SyncSqliteFixture.clearObserved(snapshot: Snapshot, titleOnly: Boolean = false): Boolean =
        if (stack == Stack.MANGA) {
            MangaHistoryRepositoryImpl(requireNotNull(mangaHandler)).clearLegacyHistory(
                snapshot.editionId,
                if (titleOnly) null else snapshot.historyId,
                if (titleOnly) null else snapshot.itemId,
                false,
                if (titleOnly) snapshot.identity.copy(itemUrl = null) else snapshot.identity,
            ) { true }
        } else {
            AnimeHistoryRepositoryImpl(requireNotNull(animeHandler)).clearLegacyHistory(
                snapshot.editionId,
                if (titleOnly) null else snapshot.historyId,
                if (titleOnly) null else snapshot.itemId,
                false,
                if (titleOnly) snapshot.identity.copy(itemUrl = null) else snapshot.identity,
            ) { true }
        }

    private suspend fun SyncSqliteFixture.insertHistory(item: Long, timestamp: Long) {
        if (stack == Stack.MANGA) {
            execute("INSERT INTO history(chapter_id,last_read,time_read) VALUES($item,$timestamp,0)")
        } else {
            execute("INSERT INTO anime_history(episode_id,last_seen) VALUES($item,$timestamp)")
        }
    }

    private suspend fun SyncSqliteFixture.restoreHistoryBlocked(identity: HistoryEntryIdentity): Boolean {
        val edition = ItemKey("fingerprint", identity.editionUrl).urlHash
        val item = ItemKey("fingerprint", checkNotNull(identity.itemUrl)).urlHash
        return if (stack == Stack.MANGA) {
            requireNotNull(mangaHandler).awaitOne {
                historyQueries.legacyRestoreHistoryBlocked(identity.sourceId, edition, item)
            }
        } else {
            requireNotNull(animeHandler).awaitOne {
                anime_historyQueries.legacyRestoreHistoryBlocked(identity.sourceId, edition, item)
            }
        }
    }

    private suspend fun SyncSqliteFixture.clearAll(): Boolean =
        if (stack == Stack.MANGA) {
            MangaHistoryRepositoryImpl(requireNotNull(mangaHandler)).clearLegacyHistory(null, null, null, true) { true }
        } else {
            AnimeHistoryRepositoryImpl(requireNotNull(animeHandler)).clearLegacyHistory(null, null, null, true) { true }
        }
}
