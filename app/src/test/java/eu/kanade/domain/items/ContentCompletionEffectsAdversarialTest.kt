package eu.kanade.domain.items

import aniyomi.domain.sync.causal.ContentSession
import aniyomi.domain.sync.causal.ContentSessions
import aniyomi.domain.sync.causal.ContentSyncProvider
import aniyomi.domain.sync.causal.ContentSyncTarget
import aniyomi.domain.sync.causal.EditionKey
import aniyomi.domain.sync.causal.ItemKey
import aniyomi.domain.sync.causal.Stack
import aniyomi.domain.sync.causal.SyncCommand
import aniyomi.domain.sync.causal.SyncPersistence
import aniyomi.domain.sync.causal.SyncScope
import eu.kanade.domain.download.anime.interactor.DeleteEpisodeDownload
import eu.kanade.domain.download.manga.interactor.DeleteChapterDownload
import eu.kanade.domain.items.chapter.interactor.SetReadStatus
import eu.kanade.domain.items.episode.interactor.SetSeenStatus
import eu.kanade.domain.source.anime.interactor.GetAnimeIncognitoState
import io.kotest.matchers.shouldBe
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource
import tachiyomi.domain.download.service.DownloadPreferences
import tachiyomi.domain.entries.anime.model.Anime
import tachiyomi.domain.entries.anime.repository.AnimeRepository
import tachiyomi.domain.entries.manga.model.Manga
import tachiyomi.domain.entries.manga.repository.MangaRepository
import tachiyomi.domain.items.chapter.model.Chapter
import tachiyomi.domain.items.chapter.repository.ChapterRepository
import tachiyomi.domain.items.episode.model.Episode
import tachiyomi.domain.items.episode.repository.EpisodeRepository

class ContentCompletionEffectsAdversarialTest {
    @AfterEach
    fun detachProvider() {
        ContentSessions.provider = null
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `committed public manual effect retains its origin without reopening or reauthoring`(stack: Stack) = runTest {
        val fixture = effects(stack)
        val persistence = mockk<SyncPersistence>()
        val scope = SyncScope("collection", "epoch", "phone")
        val edition = EditionKey("collection", stack, 1, "/title")
        val item = ItemKey(edition.id, "/item")
        val projection = ContentProjectionFixture(scope, stack, edition, item)
        every { persistence.scope } returns scope
        coEvery { persistence.state() } answers { projection.state }
        coEvery { persistence.reviewedBackupStates(setOf(edition)) } answers {
            mapOf(edition.id to projection.state)
        }
        coEvery { persistence.authorBatch(any(), any()) } coAnswers {
            val committed = projection.commit(firstArg<List<SyncCommand>>())
            fixture.projectionCommitted()
            committed
        }
        var forbidTargetLookups = false
        ContentSessions.provider = ContentSyncProvider { _, _, _ ->
            check(!forbidTargetLookups) { "postcommit must not reopen enrollment" }
            ContentSyncTarget(persistence, edition, item)
        }
        val session = ContentSessions.open(stack, 7, 8, false)
        session.completion(true) shouldBe true
        val committedToken = session.resumeToken()
        forbidTargetLookups = true

        fixture.afterCommit(session)

        fixture.verifyDeletion(1)
        fixture.verifyNoLegacyWrites()
        coVerify(exactly = 1) { persistence.authorBatch(any(), any()) }
        coVerify(exactly = 0) { persistence.author(any(), any(), any(), any()) }
        session.resumeToken() shouldBe committedToken
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `handled private completion cannot become a public deletion after mode changes`(stack: Stack) = runTest {
        val fixture = effects(stack)
        ContentSessions.provider = ContentSyncProvider { _, _, _ -> error("private activity escaped to provider") }
        val session = ContentSessions.open(stack, 7, 8, true)
        session.completion(true) shouldBe true

        fixture.afterCommit(session)

        fixture.verifyDeletion(0)
        fixture.verifyNoLegacyWrites()
        session.resumeToken() shouldBe null
    }

    private fun effects(stack: Stack): Effects {
        val preferences = mockk<DownloadPreferences>()
        every { preferences.removeAfterMarkedAsRead().get() } returns true
        return when (stack) {
            Stack.MANGA -> {
                val titles = mockk<MangaRepository>()
                val items = mockk<ChapterRepository>(relaxed = true)
                val deletion = mockk<DeleteChapterDownload>(relaxed = true)
                val title = Manga.create().copy(id = 7, source = 1, url = "/title")
                val item = Chapter.create().copy(id = 8, mangaId = 7, url = "/item", read = false)
                var current = item
                coEvery { titles.getMangaById(7) } returns title
                coEvery { items.getChapterById(8) } answers { current }
                val interactor = SetReadStatus(preferences, deletion, titles, items)
                Effects(
                    afterCommit = { interactor.onCommitted(true, it, item) },
                    projectionCommitted = { current = current.copy(read = true) },
                    verifyDeletion = { count -> coVerify(exactly = count) { deletion.awaitAll(title, any()) } },
                    verifyNoLegacyWrites = { coVerify(exactly = 0) { items.updateAllChapters(any()) } },
                )
            }
            Stack.ANIME -> {
                val titles = mockk<AnimeRepository>()
                val items = mockk<EpisodeRepository>(relaxed = true)
                val deletion = mockk<DeleteEpisodeDownload>(relaxed = true)
                val privacy = mockk<GetAnimeIncognitoState>()
                every { privacy.await(any()) } throws AssertionError("captured origin must not be reclassified")
                val title = Anime.create().copy(id = 7, source = 1, url = "/title")
                val item = Episode.create().copy(id = 8, animeId = 7, url = "/item", seen = false)
                var current = item
                coEvery { titles.getAnimeById(7) } returns title
                coEvery { items.getEpisodeById(8) } answers { current }
                val interactor = SetSeenStatus(preferences, deletion, titles, items, privacy)
                Effects(
                    afterCommit = { interactor.onCommitted(true, it, item) },
                    projectionCommitted = { current = current.copy(seen = true) },
                    verifyDeletion = { count -> coVerify(exactly = count) { deletion.awaitAll(title, any()) } },
                    verifyNoLegacyWrites = { coVerify(exactly = 0) { items.updateAllEpisodes(any()) } },
                )
            }
        }
    }

    private data class Effects(
        val afterCommit: suspend (ContentSession) -> Unit,
        val projectionCommitted: () -> Unit,
        val verifyDeletion: (Int) -> Unit,
        val verifyNoLegacyWrites: () -> Unit,
    )
}
