package eu.kanade.domain.items

import aniyomi.domain.sync.causal.ContentSession
import aniyomi.domain.sync.causal.ContentSessions
import aniyomi.domain.sync.causal.ContentSyncProvider
import aniyomi.domain.sync.causal.ContentSyncTarget
import aniyomi.domain.sync.causal.EditionKey
import aniyomi.domain.sync.causal.Field
import aniyomi.domain.sync.causal.ItemKey
import aniyomi.domain.sync.causal.Stack
import aniyomi.domain.sync.causal.SyncCommand
import aniyomi.domain.sync.causal.SyncPersistence
import aniyomi.domain.sync.causal.SyncScope
import aniyomi.domain.sync.causal.Value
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
import tachiyomi.domain.items.chapter.model.ChapterUpdate
import tachiyomi.domain.items.chapter.repository.ChapterRepository
import tachiyomi.domain.items.episode.model.Episode
import tachiyomi.domain.items.episode.model.EpisodeUpdate
import tachiyomi.domain.items.episode.repository.EpisodeRepository

class CommittedManualEffectsTest {
    @AfterEach
    fun detachProvider() {
        ContentSessions.provider = null
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `scoped public completion deletes once without a second state write or outbox command`(stack: Stack) = runTest {
        val f = Fixture(stack)
        val session = f.session()
        session.completion(true) shouldBe true
        f.forbidTargetLookups = true

        f.afterCommit(session)

        f.verifyDeletion(1)
        f.verifyNoLegacyWrites()
        coVerify(exactly = 1) { f.sync.authorBatch(any(), any()) }
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `private captured origin cannot delete even when a later provider is public`(stack: Stack) = runTest {
        val f = Fixture(stack)
        val session = ContentSessions.open(stack, 7, 8, private = true)
        session.completion(true) shouldBe true
        f.session()

        f.afterCommit(session)

        f.verifyDeletion(0)
        f.verifyNoLegacyWrites()
        coVerify(exactly = 0) { f.sync.authorBatch(any(), any()) }
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `closed captured session cannot run delayed deletion`(stack: Stack) = runTest {
        val f = Fixture(stack)
        val session = f.session()
        session.completion(true)
        session.close()

        f.afterCommit(session)

        f.verifyDeletion(0)
        f.verifyNoLegacyWrites()
        coVerify(exactly = 1) { f.sync.authorBatch(any(), any()) }
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `unmark and already completed snapshots never request deletion`(stack: Stack) = runTest {
        val f = Fixture(stack)
        val session = f.session()
        session.completion(false)

        f.afterCommit(session, value = false)
        f.afterCommit(session, previousCompleted = true)

        f.verifyDeletion(0)
        f.verifyNoLegacyWrites()
        coVerify(exactly = 1) { f.sync.authorBatch(any(), any()) }
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `disabled remove preference preserves files after a committed public mark`(stack: Stack) = runTest {
        val f = Fixture(stack, remove = false)
        val session = f.session()
        session.completion(true)

        f.afterCommit(session)

        f.verifyDeletion(0)
        f.verifyNoLegacyWrites()
        coVerify(exactly = 1) { f.sync.authorBatch(any(), any()) }
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `legacy public marking keeps one database update and one deletion`(stack: Stack) = runTest {
        val f = Fixture(stack)
        ContentSessions.provider = null

        if (stack == Stack.MANGA) {
            f.read.await(true, f.chapter) shouldBe SetReadStatus.Result.Success
            coVerify(exactly = 1) { f.chapters.updateAllChapters(any()) }
        } else {
            f.seen.await(true, f.episode, privateSession = false) shouldBe SetSeenStatus.Result.Success
            coVerify(exactly = 1) { f.episodes.updateAllEpisodes(any()) }
        }
        f.verifyDeletion(1)
        coVerify(exactly = 0) { f.sync.authorBatch(any(), any()) }
    }

    private class Fixture(val stack: Stack, remove: Boolean = true) {
        var forbidTargetLookups = false
        val sync = mockk<SyncPersistence>(relaxed = true)
        val chapters = mockk<ChapterRepository>(relaxed = true)
        val episodes = mockk<EpisodeRepository>(relaxed = true)
        private val preferences = mockk<DownloadPreferences>()
        private val mangaRepository = mockk<MangaRepository>()
        private val animeRepository = mockk<AnimeRepository>()
        private val mangaDeletion = mockk<DeleteChapterDownload>(relaxed = true)
        private val animeDeletion = mockk<DeleteEpisodeDownload>(relaxed = true)
        private val privacy = mockk<GetAnimeIncognitoState>()
        val chapter = Chapter.create().copy(id = 8, mangaId = 7, url = "/item")
        val episode = Episode.create().copy(id = 8, animeId = 7, url = "/item")
        private var currentChapter = chapter
        private var currentEpisode = episode
        val read = SetReadStatus(preferences, mangaDeletion, mangaRepository, chapters) { false }
        val seen = SetSeenStatus(preferences, animeDeletion, animeRepository, episodes, privacy)

        init {
            every { preferences.removeAfterMarkedAsRead().get() } returns remove
            every { privacy.await(any()) } returns false
            val scope = SyncScope("effects", "epoch", "device")
            val edition = EditionKey("effects", stack, 123, "/title")
            val projection = ContentProjectionFixture(scope, stack, edition, ItemKey(edition.id, "/item"))
            every { sync.scope } returns scope
            coEvery { sync.state() } answers { projection.state }
            coEvery { sync.reviewedBackupStates(setOf(edition)) } answers {
                mapOf(edition.id to projection.state)
            }
            coEvery { sync.authorBatch(any(), any()) } coAnswers {
                val committed = projection.commit(firstArg<List<SyncCommand>>())
                val completed = projection.state.registers.entries.singleOrNull {
                    it.key.kind == Field.COMPLETION
                }?.value?.value as? Value.BooleanValue
                completed?.let {
                    currentChapter = currentChapter.copy(read = it.value)
                    currentEpisode = currentEpisode.copy(seen = it.value)
                }
                committed
            }
            coEvery { mangaRepository.getMangaById(7) } returns
                Manga.create().copy(id = 7, source = 123, url = "/title")
            coEvery { animeRepository.getAnimeById(7) } returns
                Anime.create().copy(id = 7, source = 123, url = "/title")
            coEvery { chapters.getChapterById(8) } answers { currentChapter }
            coEvery { episodes.getEpisodeById(8) } answers { currentEpisode }
            coEvery { chapters.updateAllChapters(any()) } coAnswers {
                firstArg<List<ChapterUpdate>>().forEach { update ->
                    check(update.id == currentChapter.id)
                    currentChapter = currentChapter.copy(
                        read = update.read ?: currentChapter.read,
                        lastPageRead = update.lastPageRead ?: currentChapter.lastPageRead,
                    )
                }
            }
            coEvery { episodes.updateAllEpisodes(any()) } coAnswers {
                firstArg<List<EpisodeUpdate>>().forEach { update ->
                    check(update.id == currentEpisode.id)
                    currentEpisode = currentEpisode.copy(
                        seen = update.seen ?: currentEpisode.seen,
                        lastSecondSeen = update.lastSecondSeen ?: currentEpisode.lastSecondSeen,
                    )
                }
            }
        }

        suspend fun session(): ContentSession {
            val edition = EditionKey("effects", stack, 123, "/title")
            val item = ItemKey(edition.id, "/item")
            ContentSessions.provider = ContentSyncProvider { _, _, _ ->
                check(!forbidTargetLookups) { "postcommit must not reopen a session" }
                ContentSyncTarget(sync, edition, item)
            }
            return ContentSessions.open(stack, 7, 8, private = false)
        }

        suspend fun afterCommit(session: ContentSession, value: Boolean = true, previousCompleted: Boolean = false) {
            if (stack == Stack.MANGA) {
                read.onCommitted(value, session, chapter.copy(read = previousCompleted))
            } else {
                seen.onCommitted(value, session, episode.copy(seen = previousCompleted))
            }
        }

        fun verifyDeletion(count: Int) {
            if (stack == Stack.MANGA) {
                coVerify(exactly = count) { mangaDeletion.awaitAll(any(), any()) }
                coVerify(exactly = 0) { animeDeletion.awaitAll(any(), any()) }
            } else {
                coVerify(exactly = count) { animeDeletion.awaitAll(any(), any()) }
                coVerify(exactly = 0) { mangaDeletion.awaitAll(any(), any()) }
            }
        }

        fun verifyNoLegacyWrites() {
            coVerify(exactly = 0) { chapters.updateAllChapters(any()) }
            coVerify(exactly = 0) { chapters.updateChapter(any()) }
            coVerify(exactly = 0) { episodes.updateAllEpisodes(any()) }
            coVerify(exactly = 0) { episodes.updateEpisode(any()) }
        }
    }
}
