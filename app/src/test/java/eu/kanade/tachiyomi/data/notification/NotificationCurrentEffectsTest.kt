package eu.kanade.tachiyomi.data.notification

import aniyomi.domain.sync.causal.ContentPrivacyBoundary
import aniyomi.domain.sync.causal.ContentSessions
import aniyomi.domain.sync.causal.SecondaryContentIdentity
import aniyomi.domain.sync.causal.SecondaryContentMutation
import aniyomi.domain.sync.causal.SecondaryContentWriter
import aniyomi.domain.sync.causal.Stack
import eu.kanade.domain.sync.NotificationContentRows
import eu.kanade.domain.sync.NotificationMutationOrigins
import eu.kanade.domain.sync.SecondaryContentRows
import eu.kanade.tachiyomi.animesource.AnimeSource
import eu.kanade.tachiyomi.data.download.anime.AnimeDownloadManager
import eu.kanade.tachiyomi.data.download.manga.MangaDownloadManager
import eu.kanade.tachiyomi.source.MangaSource
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.unmockkObject
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource
import tachiyomi.domain.download.service.DownloadPreferences
import tachiyomi.domain.entries.anime.interactor.GetAnime
import tachiyomi.domain.entries.anime.model.Anime
import tachiyomi.domain.entries.manga.interactor.GetManga
import tachiyomi.domain.entries.manga.model.Manga
import tachiyomi.domain.items.chapter.interactor.GetChapter
import tachiyomi.domain.items.chapter.model.Chapter
import tachiyomi.domain.items.chapter.model.ChapterUpdate
import tachiyomi.domain.items.chapter.repository.ChapterRepository
import tachiyomi.domain.items.episode.interactor.GetEpisode
import tachiyomi.domain.items.episode.model.Episode
import tachiyomi.domain.items.episode.model.EpisodeUpdate
import tachiyomi.domain.items.episode.repository.EpisodeRepository
import tachiyomi.domain.source.anime.service.AnimeSourceManager
import tachiyomi.domain.source.manga.service.MangaSourceManager
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.InjektScope
import uy.kohesive.injekt.api.addSingleton
import uy.kohesive.injekt.api.get
import uy.kohesive.injekt.registry.default.DefaultRegistrar

class NotificationCurrentEffectsTest {
    private val originalInjekt = Injekt
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    @AfterEach
    fun restore() {
        scope.cancel()
        unmockkObject(SecondaryContentRows, NotificationContentRows)
        Injekt = originalInjekt
        ContentSessions.provider = null
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `notification effects use current marks position metadata and parent after completion commit`(stack: Stack) =
        runBlocking<Unit> { exercise(stack, stillCompleted = true, invalidateDuringReload = false) }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `notification effects skip a concurrently unmarked item`(stack: Stack) =
        runBlocking<Unit> { exercise(stack, stillCompleted = false, invalidateDuringReload = false) }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `notification effects stop when privacy changes during the postcommit item reload`(stack: Stack) =
        runBlocking<Unit> { exercise(stack, stillCompleted = true, invalidateDuringReload = true) }

    private suspend fun exercise(stack: Stack, stillCompleted: Boolean, invalidateDuringReload: Boolean) {
        ContentSessions.provider = null
        Injekt = InjektScope(DefaultRegistrar())
        mockkObject(SecondaryContentRows, NotificationContentRows)
        coEvery { NotificationContentRows.eligible(any(), any()) } returns true
        coEvery { SecondaryContentRows.current(any(), any()) } coAnswers {
            secondArg<List<SecondaryContentIdentity>>() shouldBe listOf(
                SecondaryContentIdentity(7, 1, "/title", 8, "/item", 1, 2, emptySet(), emptySet()),
            )
            true
        }
        val preferences = mockk<DownloadPreferences>()
        every { preferences.removeAfterMarkedAsRead().get() } returns true
        Injekt.addSingleton(preferences)
        val mode = MutableStateFlow(false)
        val actionName = if (stack == Stack.MANGA) "ACTION_MARK_AS_READ" else "ACTION_MARK_AS_SEEN"
        val action = NotificationReceiver::class.java.getDeclaredField(actionName)
            .apply { isAccessible = true }.get(null) as String
        val identity = SecondaryContentIdentity(7, 1, "/title", 8, "/item", 1, 2, emptySet(), emptySet())
        val writer = object : SecondaryContentWriter {
            override suspend fun write(mutations: List<SecondaryContentMutation>, isCurrent: () -> Boolean) {
                isCurrent() shouldBe true
                mutations shouldBe listOf(
                    SecondaryContentMutation(
                        identity,
                        completion = true,
                        observedNotificationSelection = listOf(identity),
                    ),
                )
                when (stack) {
                    Stack.MANGA -> Injekt.get<ChapterRepository>().updateAllChapters(
                        listOf(ChapterUpdate(8, read = true)),
                    )
                    Stack.ANIME -> Injekt.get<EpisodeRepository>().updateAllEpisodes(
                        listOf(EpisodeUpdate(8, seen = true)),
                    )
                }
            }
        }
        val token = NotificationMutationOrigins.actions.captureContent(
            stack, 7, 1, "/title", { false }, mode, scope, listOf(identity), action,
            legacyWriter = { writer },
        ).shouldNotBeNull()
        val watchers = scope.coroutineContext[Job]!!.children.toList()
        val expectedEffects = stillCompleted && !invalidateDuringReload
        var committed = false
        var effects = 0

        if (stack == Stack.MANGA) {
            val oldParent = Manga.create().copy(id = 7, source = 1, url = "/title", title = "Old title")
            val currentParent = oldParent.copy(title = "Current title", favorite = false)
            val old = Chapter.create().copy(id = 8, mangaId = 7, url = "/item", lastPageRead = 10)
            val latest = old.copy(read = stillCompleted, bookmark = true, lastPageRead = 70, version = 99)
            val getParent = mockk<GetManga>()
            val getItem = mockk<GetChapter>()
            val repository = mockk<ChapterRepository>()
            val source = mockk<MangaSource>()
            val sources = mockk<MangaSourceManager>()
            val downloads = mockk<MangaDownloadManager>()
            coEvery { getParent.await(7) } answers { if (committed) currentParent else oldParent }
            coEvery { getItem.await("/item", 7) } returns old
            coEvery { getItem.await(8) } answers {
                if (committed && invalidateDuringReload) ContentPrivacyBoundary.change { Unit }
                if (committed) latest else latest.copy(read = false)
            }
            coEvery { repository.updateAllChapters(any()) } answers {
                firstArg<List<ChapterUpdate>>() shouldBe listOf(ChapterUpdate(id = 8, read = true))
                committed = true
                Unit
            }
            every { sources.get(1) } returns source
            every { downloads.deleteChapters(any(), any(), source, any(), any()) } answers {
                arg<() -> Boolean>(3).invoke() shouldBe true
                runBlocking { arg<suspend () -> Boolean>(4).invoke() } shouldBe true
                firstArg<List<Chapter>>() shouldBe listOf(latest)
                secondArg<Manga>() shouldBe currentParent
                effects++
                Job().apply { complete() }
            }
            Injekt.addSingleton(getParent)
            Injekt.addSingleton(getItem)
            Injekt.addSingleton(repository)
            Injekt.addSingleton(sources)
            Injekt.addSingleton(downloads)
            invoke("markAsRead", token)
            withTimeout(5000) { watchers.joinAll() }
            coVerify(exactly = 1) { repository.updateAllChapters(any()) }
        } else {
            val oldParent = Anime.create().copy(id = 7, source = 1, url = "/title", title = "Old title")
            val currentParent = oldParent.copy(title = "Current title", favorite = false)
            val old = Episode.create().copy(id = 8, animeId = 7, url = "/item", lastSecondSeen = 10)
            val latest = old.copy(
                seen = stillCompleted,
                bookmark = true,
                fillermark = true,
                lastSecondSeen = 70,
                totalSeconds = 100,
                version = 99,
            )
            val getParent = mockk<GetAnime>()
            val getItem = mockk<GetEpisode>()
            val repository = mockk<EpisodeRepository>()
            val source = mockk<AnimeSource>()
            val sources = mockk<AnimeSourceManager>()
            val downloads = mockk<AnimeDownloadManager>()
            coEvery { getParent.await(7) } answers { if (committed) currentParent else oldParent }
            coEvery { getItem.await("/item", 7) } returns old
            coEvery { getItem.await(8) } answers {
                if (committed && invalidateDuringReload) ContentPrivacyBoundary.change { Unit }
                if (committed) latest else latest.copy(seen = false)
            }
            coEvery { repository.updateAllEpisodes(any()) } answers {
                firstArg<List<EpisodeUpdate>>() shouldBe listOf(EpisodeUpdate(id = 8, seen = true))
                committed = true
                Unit
            }
            every { sources.get(1) } returns source
            every { downloads.deleteEpisodes(any(), any(), source, any(), any()) } answers {
                arg<() -> Boolean>(3).invoke() shouldBe true
                runBlocking { arg<suspend () -> Boolean>(4).invoke() } shouldBe true
                firstArg<List<Episode>>() shouldBe listOf(latest)
                secondArg<Anime>() shouldBe currentParent
                effects++
                Job().apply { complete() }
            }
            Injekt.addSingleton(getParent)
            Injekt.addSingleton(getItem)
            Injekt.addSingleton(repository)
            Injekt.addSingleton(sources)
            Injekt.addSingleton(downloads)
            invoke("markAsSeen", token)
            withTimeout(5000) { watchers.joinAll() }
            coVerify(exactly = 1) { repository.updateAllEpisodes(any()) }
        }
        committed shouldBe true
        effects shouldBe if (expectedEffects) 1 else 0
    }

    private fun invoke(method: String, token: String) {
        val receiver = NotificationReceiver()
        receiver.javaClass.getDeclaredMethod(method, String::class.java, Array<String>::class.java, Long::class.java)
            .apply { isAccessible = true }
            .invoke(receiver, token, arrayOf("/item"), 7L)
    }
}
