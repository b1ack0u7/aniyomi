package eu.kanade.domain.items

import aniyomi.domain.sync.causal.ContentPrivacyBoundary
import aniyomi.domain.sync.causal.ContentSessions
import aniyomi.domain.sync.causal.ContentSyncProvider
import aniyomi.domain.sync.causal.ContentSyncTarget
import aniyomi.domain.sync.causal.EditionKey
import aniyomi.domain.sync.causal.Field
import aniyomi.domain.sync.causal.ItemKey
import aniyomi.domain.sync.causal.SecondaryContentBatch
import aniyomi.domain.sync.causal.SecondaryContentIdentity
import aniyomi.domain.sync.causal.SecondaryContentMutation
import aniyomi.domain.sync.causal.SecondaryContentSession
import aniyomi.domain.sync.causal.SecondaryContentWriter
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

class SecondaryStatusDecisionTest {
    @AfterEach
    fun detach() {
        ContentSessions.provider = null
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `private central mark has no persistence or deletion even with public flag and configured removal`(
        stack: Stack,
    ) = runTest {
        val f = Fixture(stack)
        f.private = true
        f.mark() shouldBe true
        f.verifyWrites(0)
        f.verifyDeletion(0)
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `uncaptured scoped mark is rejected without consulting a late provider or producing effects`(
        stack: Stack,
    ) = runTest {
        val f = Fixture(stack)
        ContentSessions.provider = ContentSyncProvider { _, _, _ -> error("callback adopted late scope") }
        f.mark() shouldBe false
        f.verifyWrites(0)
        f.verifyDeletion(0)
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `captured public batch commits once and duplicate does not repeat configured deletion`(stack: Stack) = runTest {
        val f = Fixture(stack)
        val decision = f.batch()
        f.mark(decision) shouldBe true
        f.mark(decision) shouldBe true
        f.verifyWrites(1)
        f.verifyDeletion(1)
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `repository rollback prevents configured postcommit deletion`(stack: Stack) = runTest {
        val f = Fixture(stack)
        val decision = f.batch()
        f.failWrite()
        f.mark(decision) shouldBe false
        f.verifyWrites(1)
        f.verifyDeletion(0)
        decision.permitsEffects shouldBe false
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `reused child identity cannot authorize local fallback or deletion`(stack: Stack) = runTest {
        val f = Fixture(stack)
        val decision = f.batch()
        f.replaceItem()
        f.mark(decision) shouldBe false
        f.verifyWrites(0)
        f.verifyDeletion(0)
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `privacy epoch change rejects a captured public decision before writer and effects`(stack: Stack) = runTest {
        val f = Fixture(stack)
        val decision = f.batch()
        ContentPrivacyBoundary.change { Unit }
        f.mark(decision) shouldBe false
        f.verifyWrites(0)
        f.verifyDeletion(0)
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `postcommit deletion receives completed snapshots so excluded category policy can retain files`(
        stack: Stack,
    ) = runTest {
        val f = Fixture(stack)
        f.mark(f.batch()) shouldBe true
        f.verifyCompletedDeletion()
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `scoped list completion preserves configured deletion strictly after commit with no legacy write`(
        stack: Stack,
    ) = runTest {
        val f = Fixture(stack)
        val decision = f.scopedBatch()
        f.mark(decision) shouldBe true
        f.verifyWrites(0)
        f.verifyDeletion(1)
        f.verifyCompletedDeletion()
        f.commitCount shouldBe 1
        f.mark(decision) shouldBe true
        f.verifyDeletion(1)
        f.commitCount shouldBe 1
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `scoped transaction failure cannot fall back to legacy or delete configured downloads`(
        stack: Stack,
    ) = runTest {
        val f = Fixture(stack)
        val decision = f.scopedBatch(fail = true)
        f.mark(decision) shouldBe false
        f.verifyWrites(0)
        f.verifyDeletion(0)
        f.commitCount shouldBe 0
        decision.permitsEffects shouldBe false
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `context invalidation during awaited postcommit parent lookup suppresses the deletion sink`(
        stack: Stack,
    ) = runTest {
        val f = Fixture(stack)
        val decision = f.batch()
        f.expireDuringEffectLookup()
        f.mark(decision) shouldBe true
        f.verifyWrites(1)
        f.verifyDeletion(0)
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `parent overload cannot adopt a privacy roundtrip while awaiting its child selection`(stack: Stack) = runTest {
        val f = Fixture(stack)
        f.changeContextDuringSelection(privacy = true)
        f.markParent() shouldBe false
        f.verifyWrites(0)
        f.verifyDeletion(0)
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `parent overload cannot adopt a provider roundtrip while awaiting its child selection`(stack: Stack) = runTest {
        val f = Fixture(stack)
        f.changeContextDuringSelection(privacy = false)
        f.markParent() shouldBe false
        f.verifyWrites(0)
        f.verifyDeletion(0)
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `replacement after completion commit suppresses deletion of the reused child`(stack: Stack) = runTest {
        val f = Fixture(stack)
        f.changeChildDuringEffectLookup(replace = true)
        f.mark(f.batch()) shouldBe true
        f.verifyWrites(1)
        f.verifyDeletion(0)
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `public unmark after completion commit suppresses the delayed deletion`(stack: Stack) = runTest {
        val f = Fixture(stack)
        f.changeChildDuringEffectLookup(replace = false)
        f.mark(f.batch()) shouldBe true
        f.verifyWrites(1)
        f.verifyDeletion(0)
    }

    private class Fixture(private val stack: Stack) {
        var private = false
        var commitCount = 0
        private val preferences = mockk<DownloadPreferences>()
        private val mangaDeletion = mockk<DeleteChapterDownload>(relaxed = true)
        private val animeDeletion = mockk<DeleteEpisodeDownload>(relaxed = true)
        private val mangaRepository = mockk<MangaRepository>()
        private val animeRepository = mockk<AnimeRepository>()
        private val chapters = mockk<ChapterRepository>(relaxed = true)
        private val episodes = mockk<EpisodeRepository>(relaxed = true)
        private val privacy = mockk<GetAnimeIncognitoState>()
        private val chapter = Chapter.create().copy(id = 8, mangaId = 7, url = "/item")
        private val episode = Episode.create().copy(id = 8, animeId = 7, url = "/item")
        private var currentChapter = chapter
        private var currentEpisode = episode
        private val writer = SecondaryContentWriter { mutations, current ->
            check(current())
            if (stack == Stack.MANGA) {
                chapters.updateAllChapters(
                    mutations.map {
                        ChapterUpdate(id = it.identity.itemId, read = it.completion)
                    },
                )
            } else {
                episodes.updateAllEpisodes(
                    mutations.map {
                        EpisodeUpdate(id = it.identity.itemId, seen = it.completion)
                    },
                )
            }
        }
        private val read = SetReadStatus(
            preferences,
            mangaDeletion,
            mangaRepository,
            chapters,
            secondaryWriter = { writer },
            getIncognitoState = { private },
        )
        private val seen = SetSeenStatus(
            preferences,
            animeDeletion,
            animeRepository,
            episodes,
            privacy,
            secondaryWriter = { writer },
        )

        init {
            every { preferences.removeAfterMarkedAsRead().get() } returns true
            every { privacy.await(any()) } answers { private }
            coEvery { mangaRepository.getMangaById(7) } returns Manga.create().copy(id = 7, source = 1, url = "/title")
            coEvery { animeRepository.getAnimeById(7) } returns Anime.create().copy(id = 7, source = 1, url = "/title")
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

        suspend fun batch(): SecondaryContentBatch {
            val identity = SecondaryContentIdentity(7, 1, "/title", 8, "/item")
            val view = SecondaryContentSession(stack)
            view.observe(listOf(identity))
            return view.prepare(listOf(SecondaryContentMutation(identity, completion = true)))
        }

        suspend fun scopedBatch(fail: Boolean = false): SecondaryContentBatch {
            val repository = mockk<SyncPersistence>()
            val edition = EditionKey("secondary-status", stack, 1, "/title")
            val item = ItemKey(edition.id, "/item")
            val scope = SyncScope("secondary-status", "epoch", "phone")
            val projection = ContentProjectionFixture(scope, stack, edition, item)
            every { repository.scope } returns scope
            coEvery { repository.state() } answers { projection.state }
            coEvery { repository.categoryBindings() } returns emptyMap()
            coEvery { repository.authorBatch(any(), any()) } coAnswers {
                if (fail) error("transaction rollback")
                commitCount++
                val committed = projection.commit(firstArg<List<SyncCommand>>())
                val completed = projection.state.registers.entries.singleOrNull {
                    it.key.kind == Field.COMPLETION && it.key.itemId == item.id
                }?.value?.value as? Value.BooleanValue
                completed?.let {
                    currentChapter = currentChapter.copy(read = it.value)
                    currentEpisode = currentEpisode.copy(seen = it.value)
                }
                committed
            }
            coEvery { mangaDeletion.awaitAll(any(), any()) } coAnswers { check(commitCount > 0) }
            coEvery { animeDeletion.awaitAll(any(), any()) } coAnswers { check(commitCount > 0) }
            ContentSessions.provider = ContentSyncProvider { _, _, _ -> ContentSyncTarget(repository, edition, item) }
            return batch()
        }

        suspend fun mark(decision: SecondaryContentBatch? = null): Boolean = if (stack == Stack.MANGA) {
            read.await(true, chapter, privateSession = false, decision = decision) == SetReadStatus.Result.Success
        } else {
            seen.await(true, episode, privateSession = false, decision = decision) == SetSeenStatus.Result.Success
        }

        suspend fun markParent(): Boolean = if (stack == Stack.MANGA) {
            read.await(7, true) == SetReadStatus.Result.Success
        } else {
            seen.await(7, true) == SetSeenStatus.Result.Success
        }

        fun changeContextDuringSelection(privacy: Boolean) {
            fun transition() {
                if (privacy) {
                    ContentPrivacyBoundary.change { Unit }
                } else {
                    ContentSessions.provider = ContentSyncProvider { _, _, _ -> error("late provider adopted") }
                    ContentSessions.provider = null
                }
            }
            coEvery { chapters.getChapterByMangaId(7, any()) } coAnswers {
                transition()
                listOf(chapter)
            }
            coEvery { episodes.getEpisodeByAnimeId(7) } coAnswers {
                transition()
                listOf(episode)
            }
        }

        fun expireDuringEffectLookup() {
            var reads = 0
            coEvery { mangaRepository.getMangaById(7) } coAnswers {
                if (++reads == 2) ContentPrivacyBoundary.invalidate()
                Manga.create().copy(id = 7, source = 1, url = "/title")
            }
            coEvery { animeRepository.getAnimeById(7) } coAnswers {
                if (++reads == 2) ContentPrivacyBoundary.invalidate()
                Anime.create().copy(id = 7, source = 1, url = "/title")
            }
        }

        fun changeChildDuringEffectLookup(replace: Boolean) {
            var reads = 0
            fun updateCurrentChild() {
                if (++reads != 2) return
                if (replace) {
                    currentChapter = currentChapter.copy(url = "/replacement")
                    currentEpisode = currentEpisode.copy(url = "/replacement")
                } else {
                    currentChapter = currentChapter.copy(read = false)
                    currentEpisode = currentEpisode.copy(seen = false)
                }
            }
            coEvery { mangaRepository.getMangaById(7) } coAnswers {
                updateCurrentChild()
                Manga.create().copy(id = 7, source = 1, url = "/title")
            }
            coEvery { animeRepository.getAnimeById(7) } coAnswers {
                updateCurrentChild()
                Anime.create().copy(id = 7, source = 1, url = "/title")
            }
        }

        fun failWrite() {
            coEvery { chapters.updateAllChapters(any()) } throws IllegalStateException("rollback")
            coEvery { episodes.updateAllEpisodes(any()) } throws IllegalStateException("rollback")
        }

        fun replaceItem() {
            coEvery { chapters.getChapterById(8) } returns chapter.copy(url = "/replacement")
            coEvery { episodes.getEpisodeById(8) } returns episode.copy(url = "/replacement")
        }

        fun verifyWrites(count: Int) {
            coVerify(exactly = if (stack == Stack.MANGA) count else 0) { chapters.updateAllChapters(any()) }
            coVerify(exactly = if (stack == Stack.ANIME) count else 0) { episodes.updateAllEpisodes(any()) }
        }

        fun verifyCompletedDeletion() {
            if (stack == Stack.MANGA) {
                coVerify(exactly = 1) {
                    mangaDeletion.awaitAll(any(), chapter.copy(read = true))
                }
            } else {
                coVerify(exactly = 1) {
                    animeDeletion.awaitAll(any(), episode.copy(seen = true))
                }
            }
        }

        fun verifyDeletion(count: Int) {
            coVerify(exactly = if (stack == Stack.MANGA) count else 0) { mangaDeletion.awaitAll(any(), any()) }
            coVerify(exactly = if (stack == Stack.ANIME) count else 0) { animeDeletion.awaitAll(any(), any()) }
        }
    }
}
