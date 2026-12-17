package eu.kanade.tachiyomi.data.notification

import aniyomi.domain.sync.causal.ContentSessions
import aniyomi.domain.sync.causal.SecondaryContentIdentity
import aniyomi.domain.sync.causal.SecondaryContentMutation
import aniyomi.domain.sync.causal.SecondaryContentWriter
import aniyomi.domain.sync.causal.Stack
import eu.kanade.domain.sync.NotificationContentRows
import eu.kanade.domain.sync.NotificationMutationOrigins
import eu.kanade.domain.sync.SecondaryContentRows
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.unmockkObject
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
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

class NotificationSnapshotTest {
    private val originalInjekt = Injekt
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    @AfterEach
    fun restore() {
        scope.cancel()
        unmockkObject(SecondaryContentRows, NotificationContentRows)
        Injekt = originalInjekt
        ContentSessions.provider = null
    }

    private fun setup() {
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
        every { preferences.removeAfterMarkedAsRead().get() } returns false
        Injekt.addSingleton(preferences)
    }

    private suspend fun origin(stack: Stack, action: String): String {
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
        return NotificationMutationOrigins.actions.captureContent(
            stack, 7, 1, "/title", { false }, MutableStateFlow(false), scope, listOf(identity), action,
            legacyWriter = { writer },
        ).shouldNotBeNull()
    }

    private fun invoke(receiver: NotificationReceiver, method: String, token: String) {
        receiver.javaClass.getDeclaredMethod(method, String::class.java, Array<String>::class.java, Long::class.java)
            .apply { isAccessible = true }
            .invoke(receiver, token, arrayOf("/item"), 7L)
    }

    private fun action(name: String): String = NotificationReceiver::class.java.getDeclaredField(name)
        .apply { isAccessible = true }.get(null) as String

    @Test
    fun `manga notification completion cannot overwrite newer progress bookmark or catalogue snapshot`() =
        runBlocking<Unit> {
            setup()
            val parent = Manga.create().copy(id = 7, source = 1, url = "/title")
            val old = Chapter.create().copy(id = 8, mangaId = 7, url = "/item", lastPageRead = 10)
            val current = old.copy(lastPageRead = 70, bookmark = true, name = "New metadata", version = 90)
            val getParent = mockk<GetManga>()
            val getItem = mockk<GetChapter>()
            val repository = mockk<ChapterRepository>()
            val written = CompletableDeferred<List<ChapterUpdate>>()
            coEvery { getParent.await(7) } returns parent
            coEvery { getItem.await("/item", 7) } returns old
            coEvery { getItem.await(8) } returns current
            coEvery { repository.updateAllChapters(any()) } coAnswers {
                written.complete(firstArg())
                Unit
            }
            Injekt.addSingleton(getParent)
            Injekt.addSingleton(getItem)
            Injekt.addSingleton(repository)
            Injekt.addSingleton<MangaSourceManager>(mockk())
            invoke(NotificationReceiver(), "markAsRead", origin(Stack.MANGA, action("ACTION_MARK_AS_READ")))
            withTimeout(5000) { written.await() } shouldBe listOf(ChapterUpdate(id = 8, read = true))
        }

    @Test
    fun `anime notification completion cannot overwrite newer position duration marks or catalogue snapshot`() =
        runBlocking<Unit> {
            setup()
            val parent = Anime.create().copy(id = 7, source = 1, url = "/title")
            val old = Episode.create().copy(id = 8, animeId = 7, url = "/item", lastSecondSeen = 10)
            val current = old.copy(
                lastSecondSeen = 70,
                totalSeconds = 100,
                bookmark = true,
                fillermark = true,
                version = 90,
            )
            val getParent = mockk<GetAnime>()
            val getItem = mockk<GetEpisode>()
            val repository = mockk<EpisodeRepository>()
            val written = CompletableDeferred<List<EpisodeUpdate>>()
            coEvery { getParent.await(7) } returns parent
            coEvery { getItem.await("/item", 7) } returns old
            coEvery { getItem.await(8) } returns current
            coEvery { repository.updateAllEpisodes(any()) } coAnswers {
                written.complete(firstArg())
                Unit
            }
            Injekt.addSingleton(getParent)
            Injekt.addSingleton(getItem)
            Injekt.addSingleton(repository)
            Injekt.addSingleton<AnimeSourceManager>(mockk())
            invoke(NotificationReceiver(), "markAsSeen", origin(Stack.ANIME, action("ACTION_MARK_AS_SEEN")))
            withTimeout(5000) { written.await() } shouldBe listOf(EpisodeUpdate(id = 8, seen = true))
        }
}
