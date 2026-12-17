package eu.kanade.domain.sync

import aniyomi.domain.sync.causal.CategoryMembershipDecision
import aniyomi.domain.sync.causal.ContentPrivacyBoundary
import aniyomi.domain.sync.causal.ContentSessions
import aniyomi.domain.sync.causal.HistoryDeletionDecision
import aniyomi.domain.sync.causal.LocalMembershipSnapshot
import aniyomi.domain.sync.causal.SecondaryContentIdentity
import aniyomi.domain.sync.causal.SecondaryContentMutation
import aniyomi.domain.sync.causal.SecondaryContentWriter
import aniyomi.domain.sync.causal.Stack
import eu.kanade.domain.base.BasePreferences
import eu.kanade.domain.source.anime.interactor.GetAnimeIncognitoState
import eu.kanade.domain.source.service.SourcePreferences
import eu.kanade.tachiyomi.extension.anime.AnimeExtensionManager
import eu.kanade.tachiyomi.ui.entries.anime.AnimeContentOverlay
import eu.kanade.tachiyomi.ui.entries.manga.MangaContentOverlay
import io.kotest.matchers.shouldBe
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.unmockkObject
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import tachiyomi.core.common.preference.Preference
import tachiyomi.domain.entries.anime.model.Anime
import tachiyomi.domain.entries.manga.model.Manga
import tachiyomi.domain.items.chapter.model.Chapter
import tachiyomi.domain.items.episode.model.Episode

class IncognitoDomainIsolationTest {
    @AfterEach
    fun tearDown() {
        ContentSessions.provider = null
    }

    @Test
    fun `private category membership commits durably while blocking tracker favorite effects`() = runTest {
        val identity = SecondaryContentIdentity(editionId = 7L, sourceId = 101L, url = "/manga/7")
        val written = mutableListOf<SecondaryContentMutation>()
        val writer = object : SecondaryContentWriter {
            override suspend fun write(mutations: List<SecondaryContentMutation>, isCurrent: () -> Boolean) {
                written += mutations
            }

            override suspend fun observeMemberships(
                identity: SecondaryContentIdentity,
                isCurrent: () -> Boolean,
            ): LocalMembershipSnapshot = LocalMembershipSnapshot(
                identity = identity,
                parentPreviouslyBound = false,
                boundCategoryIds = emptySet(),
                categoryIds = setOf(4L, 8L),
            )
        }

        val privateDecision = CategoryMembershipDecision(
            stack = Stack.MANGA,
            identity = identity,
            isPrivate = true,
            current = { true },
        )
        privateDecision.observe(writer)
        privateDecision.commit(setOf(4L), writer, favorite = true) shouldBe true
        privateDecision.permitsFavoriteEffects shouldBe false
        written.size shouldBe 1
        written.single().favorite shouldBe true
        written.single().memberships shouldBe setOf(4L)

        val publicDecision = CategoryMembershipDecision(
            stack = Stack.MANGA,
            identity = identity,
            isPrivate = false,
            current = { true },
        )
        publicDecision.observe(writer)
        publicDecision.commit(setOf(8L), writer, favorite = true) shouldBe true
        publicDecision.permitsFavoriteEffects shouldBe true
    }

    @Test
    fun `history deletion decision remains valid during incognito and expires only on privacy boundary change`() =
        runTest {
            val decision = HistoryDeletionDecision.capture(
                stack = Stack.MANGA,
                privateNow = { true },
            )
            decision.isCurrent(privateNow = { true }) shouldBe true

            ContentPrivacyBoundary.change { }
            decision.isCurrent(privateNow = { true }) shouldBe false
        }

    @Test
    fun `durable organization mutations never close active manga or anime private progress sessions`() {
        val mangaSession = PrivateProgressSession(
            stack = Stack.MANGA,
            titleId = 10L,
            sourceId = 55L,
            titleUrl = "/manga/10",
            privateNow = { true },
        )
        val mangaOverlay = MangaContentOverlay { mangaSession }
        val manga = Manga.create().copy(id = 10L, source = 55L, url = "/manga/10", favorite = false)
        val chapter = Chapter.create().copy(id = 100L, mangaId = 10L, url = "/ch/1", lastPageRead = 2)
        mangaOverlay.apply(manga)
        mangaOverlay.apply(chapter)
        val chapterCycle = mangaSession.cycle(PrivateProgressSession.Item(100L, 10L, "/ch/1"))
        mangaSession.checkpoint(chapterCycle, position = 18L, completed = true) shouldBe true
        mangaOverlay.bookmark(100L, true)

        mangaOverlay.apply(manga.copy(favorite = true, title = "Favorited"))
        mangaSession.isCurrent shouldBe true
        mangaOverlay.isClosed shouldBe false
        mangaOverlay.apply(chapter) shouldBe chapter.copy(lastPageRead = 18L, read = true, bookmark = true)

        val animeSession = PrivateProgressSession(
            stack = Stack.ANIME,
            titleId = 20L,
            sourceId = 66L,
            titleUrl = "/anime/20",
            privateNow = { true },
        )
        val animeOverlay = AnimeContentOverlay { animeSession }
        val anime = Anime.create().copy(id = 20L, source = 66L, url = "/anime/20", favorite = false)
        val episode = Episode.create().copy(id = 200L, animeId = 20L, url = "/ep/1", lastSecondSeen = 100L)
        animeOverlay.apply(anime)
        animeOverlay.apply(episode)
        val episodeCycle = animeSession.cycle(PrivateProgressSession.Item(200L, 20L, "/ep/1"))
        animeSession.checkpoint(episodeCycle, position = 4200L, completed = true) shouldBe true
        animeOverlay.bookmark(200L, true)
        animeOverlay.filler(200L, true)

        animeOverlay.apply(anime.copy(favorite = true, seasonFlags = Anime.SEASON_SHOW_UNSEEN, parentId = 99L))
        animeSession.isCurrent shouldBe true
        animeOverlay.isClosed shouldBe false
        animeOverlay.apply(episode) shouldBe episode.copy(
            lastSecondSeen = 4200L,
            seen = true,
            bookmark = true,
            fillermark = true,
        )
    }

    @Test
    fun `anime season defaults stay permitted under global and extension incognito`() {
        val globalIncognito = mockk<Preference<Boolean>> { every { get() } returns true }
        val incognitoExtensions = mockk<Preference<Set<String>>> { every { get() } returns setOf("ext.private") }
        val basePreferences = mockk<BasePreferences> { every { incognitoMode() } returns globalIncognito }
        val sourcePreferences = mockk<SourcePreferences> {
            every { incognitoAnimeExtensions() } returns incognitoExtensions
        }
        val extensionManager = mockk<AnimeExtensionManager> {
            every { getExtensionPackage(404L) } returns "ext.private"
        }
        val getAnimeIncognitoState = GetAnimeIncognitoState(basePreferences, sourcePreferences, extensionManager)

        getAnimeIncognitoState.await(404L) shouldBe true
        getAnimeIncognitoState.permitsSeasonDefaults(404L) shouldBe true

        every { globalIncognito.get() } returns false
        getAnimeIncognitoState.await(404L) shouldBe true
        getAnimeIncognitoState.permitsSeasonDefaults(404L) shouldBe true
    }

    @Test
    fun `overlay and PrivateProgressSession survive cross-stack boundary changes, isChanging, and validateSelected`() =
        runTest {
            val session = PrivateProgressSession(
                stack = Stack.MANGA,
                titleId = 10L,
                sourceId = 55L,
                titleUrl = "/manga/10",
                privateNow = { true },
            )
            val overlay = MangaContentOverlay { session }
            val manga = Manga.create().copy(id = 10L, source = 55L, url = "/manga/10", favorite = false)
            val chapter = Chapter.create().copy(id = 100L, mangaId = 10L, url = "/ch/1", lastPageRead = 2)
            val item = PrivateProgressSession.Item(100L, 10L, "/ch/1")
            overlay.apply(manga)
            overlay.apply(chapter)
            val cycle = session.cycle(item)
            session.checkpoint(cycle, position = 24L, completed = true) shouldBe true

            var validatedDuringChange = true
            ContentPrivacyBoundary.change {
                overlay.apply(manga.copy(favorite = true))
                validatedDuringChange = runBlocking { session.validateSelected(item) }
            }

            validatedDuringChange shouldBe false
            session.isClosed shouldBe false
            session.isCurrent shouldBe true
            overlay.isClosed shouldBe false
            session.validateSelected(item) shouldBe true

            overlay.apply(manga.copy(favorite = true, title = "Updated after cross-stack sync"))
            session.isCurrent shouldBe true
            overlay.isClosed shouldBe false
            overlay.apply(chapter) shouldBe chapter.copy(lastPageRead = 24L, read = true)
            session.close()
        }

    @Test
    fun `SecondaryContentContext PrivateProgressSession survives true-to-true toggle and closes on true-to-false`() =
        runTest {
            mockkObject(SecondaryContentRows)
            try {
                coEvery { SecondaryContentRows.current(any(), any()) } returns true
                var globalIncognito = true
                var extensionIncognito = true
                val globalFlow = MutableStateFlow(true)
                val sourceFlow = MutableStateFlow(true)
                val context = SecondaryContentContext(
                    stack = Stack.ANIME,
                    scope = backgroundScope,
                    privateNow = { sourceId ->
                        if (sourceId == null) globalIncognito else globalIncognito || extensionIncognito
                    },
                    privateChanges = { sourceId -> if (sourceId == null) globalFlow else sourceFlow },
                    onBlocked = {},
                )
                val parent = SecondaryContentIdentity(20L, 66L, "/anime/20")
                val child = SecondaryContentIdentity(20L, 66L, "/anime/20", itemId = 200L, itemUrl = "/ep/1")
                context.observe(listOf(parent, child)) shouldBe true
                val selection = requireNotNull(context.capture(listOf(parent, child)))
                val progress = requireNotNull(context.progress(selection, parent))
                val item = PrivateProgressSession.Item(200L, 20L, "/ep/1")
                val cycle = progress.cycle(item)
                progress.checkpoint(cycle, position = 1234L, completed = true) shouldBe true

                // Turning global incognito off while extension stays incognito (effective true -> true)
                ContentPrivacyBoundary.change {
                    globalIncognito = false
                    globalFlow.value = false
                }
                runCurrent()

                progress.isClosed shouldBe false
                progress.isCurrent shouldBe true
                progress.validateSelected(item) shouldBe true
                progress.project(item, 0L, false) shouldBe PrivateProgressSession.Progress(1234L, true)

                // Turning extension incognito off (effective true -> false) closes the session permanently
                ContentPrivacyBoundary.change {
                    extensionIncognito = false
                    sourceFlow.value = false
                }
                runCurrent()

                progress.isClosed shouldBe true
                progress.isCurrent shouldBe false
                context.close()
            } finally {
                unmockkObject(SecondaryContentRows)
            }
        }
}
