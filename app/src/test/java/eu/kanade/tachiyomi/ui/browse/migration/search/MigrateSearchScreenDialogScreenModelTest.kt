package eu.kanade.tachiyomi.ui.browse.migration.search

import aniyomi.domain.sync.causal.ContentSessions
import aniyomi.domain.sync.causal.SecondaryContentIdentity
import aniyomi.domain.sync.causal.Stack
import cafe.adriel.voyager.core.annotation.InternalVoyagerApi
import cafe.adriel.voyager.core.model.ScreenModelStore
import cafe.adriel.voyager.core.model.screenModelScope
import eu.kanade.domain.source.anime.interactor.GetAnimeIncognitoState
import eu.kanade.domain.source.manga.interactor.GetMangaIncognitoState
import eu.kanade.domain.sync.MigrationEntry
import eu.kanade.domain.sync.NotificationContentRows
import eu.kanade.domain.sync.SecondaryContentRows
import eu.kanade.domain.sync.showIncognitoBlocked
import eu.kanade.domain.sync.showSecondaryRouteBlocked
import eu.kanade.domain.sync.showStaleViewBlocked
import eu.kanade.domain.sync.showSyncRouteBlocked
import eu.kanade.tachiyomi.ui.browse.anime.migration.search.AnimeMigrateSearchScreenDialogScreenModel
import eu.kanade.tachiyomi.ui.browse.manga.migration.search.MangaMigrateSearchScreenDialogScreenModel
import eu.kanade.test.disposeAndJoinScreenModels
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.mockkStatic
import io.mockk.unmockkObject
import io.mockk.unmockkStatic
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.job
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withTimeout
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource
import tachiyomi.domain.entries.anime.interactor.GetAnime
import tachiyomi.domain.entries.anime.model.Anime
import tachiyomi.domain.entries.manga.interactor.GetManga
import tachiyomi.domain.entries.manga.model.Manga
import java.util.UUID

@OptIn(ExperimentalCoroutinesApi::class, InternalVoyagerApi::class)
class MigrateSearchScreenDialogScreenModelTest {

    @BeforeEach
    fun prepare() {
        Dispatchers.setMain(UnconfinedTestDispatcher())
        ContentSessions.provider = null
        mockkStatic("eu.kanade.domain.sync.SecondaryRouteGateKt")
        every { showSecondaryRouteBlocked() } returns Unit
        every { showIncognitoBlocked() } returns Unit
        every { showSyncRouteBlocked() } returns Unit
        every { showStaleViewBlocked() } returns Unit
        mockkObject(SecondaryContentRows, NotificationContentRows)
        coEvery { SecondaryContentRows.current(any(), any()) } returns true
        coEvery {
            SecondaryContentRows.identity(any(), any(), any(), any(), any(), any())
        } answers {
            SecondaryContentIdentity(
                editionId = secondArg(),
                sourceId = thirdArg(),
                url = arg(3),
                editionGeneration = secondArg<Long>() * 10L,
                editionBindings = emptySet(),
            )
        }
        coEvery { NotificationContentRows.dispatchCurrent(any(), any(), any()) } answers {
            thirdArg<() -> Boolean>().invoke()
        }
    }

    @AfterEach
    fun cleanup() {
        ContentSessions.provider = null
        unmockkObject(SecondaryContentRows, NotificationContentRows)
        unmockkStatic("eu.kanade.domain.sync.SecondaryRouteGateKt")
        Dispatchers.resetMain()
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `global migration search produces owned entries and opens a second dialog after dismissing the first`(
        stack: Stack,
    ) = runBlocking<Unit> {
        Fixture(stack).use { f ->
            val rawFirst = f.destination(id = 2L, source = 20L, url = "/dest-1")
            val rawSecond = f.destination(id = 3L, source = 30L, url = "/dest-2")

            val shownFirst = f.observeDestination(rawFirst)
            val shownSecond = f.observeDestination(rawSecond)
            (shownFirst !== rawFirst) shouldBe true
            (shownSecond !== rawSecond) shouldBe true

            f.showMigration(shownFirst)
            f.awaitWorkers()
            val firstDialog = requireNotNull(f.dialog)
            val firstEntry = f.entry(firstDialog)
            firstEntry.source.editionId shouldBe 1L
            firstEntry.source.sourceId shouldBe 10L
            firstEntry.destination.editionId shouldBe 2L
            firstEntry.destination.sourceId shouldBe 20L
            firstEntry.current() shouldBe true
            firstEntry.ownerCurrent() shouldBe true
            firstEntry.validate() shouldBe true

            f.dismiss(firstDialog)
            f.dialog shouldBe null
            firstEntry.current() shouldBe false
            firstEntry.ownerCurrent() shouldBe false

            f.showMigration(shownSecond)
            f.awaitWorkers()
            val secondDialog = requireNotNull(f.dialog)
            val secondEntry = f.entry(secondDialog)
            secondEntry.id shouldNotBe firstEntry.id
            secondEntry.source.editionId shouldBe 1L
            secondEntry.destination.editionId shouldBe 3L
            secondEntry.destination.sourceId shouldBe 30L
            secondEntry.current() shouldBe true
            secondEntry.ownerCurrent() shouldBe true
            secondEntry.validate() shouldBe true

            // Stale dismiss for the first dialog must not clear the second dialog.
            f.dismiss(firstDialog)
            (f.dialog === secondDialog) shouldBe true
            secondEntry.current() shouldBe true

            f.dispose()
            secondEntry.current() shouldBe false
        }
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `unobserved search result instance cannot open migration dialog`(stack: Stack) = runBlocking<Unit> {
        Fixture(stack).use { f ->
            val rawDestination = f.destination(id = 2L, source = 20L, url = "/dest-1")
            f.observeDestination(rawDestination)

            f.showMigration(rawDestination)
            f.awaitWorkers()
            f.dialog shouldBe null
        }
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `private destination or private origin does not open migration dialog`(stack: Stack) = runBlocking<Unit> {
        Fixture(stack, privateSources = setOf(20L)).use { f ->
            val shown = f.observeDestination(f.destination(id = 2L, source = 20L, url = "/dest-private"))
            f.showMigration(shown)
            f.awaitWorkers()
            f.dialog shouldBe null
        }

        Fixture(stack, privateSources = setOf(10L)).use { f ->
            val shown = f.observeDestination(f.destination(id = 2L, source = 20L, url = "/dest-public"))
            f.showMigration(shown)
            f.awaitWorkers()
            f.dialog shouldBe null
        }
    }

    private class Fixture(
        private val stack: Stack,
        privateSources: Set<Long> = emptySet(),
    ) : AutoCloseable {
        private val holder = "MigrateSearchDialog-${UUID.randomUUID()}"
        private val originManga = Manga.create().copy(id = 1L, source = 10L, url = "/old", title = "Old")
        private val originAnime = Anime.create().copy(id = 1L, source = 10L, url = "/old", title = "Old")
        private val workers = mutableListOf<Job>()
        private val manga: MangaMigrateSearchScreenDialogScreenModel?
        private val anime: AnimeMigrateSearchScreenDialogScreenModel?
        private val scope get() = manga?.screenModelScope ?: requireNotNull(anime).screenModelScope

        init {
            if (stack == Stack.MANGA) {
                val getManga = mockk<GetManga>()
                coEvery { getManga.await(1L) } returns originManga
                val privacy = mockk<GetMangaIncognitoState>()
                every { privacy.await(any()) } answers { firstArg<Long?>() in privateSources }
                every { privacy.subscribe(any()) } answers { MutableStateFlow(firstArg<Long?>() in privateSources) }
                manga = ScreenModelStore.getOrPut<MangaMigrateSearchScreenDialogScreenModel>(holder, "manga") {
                    MangaMigrateSearchScreenDialogScreenModel(
                        mangaId = 1L,
                        getManga = getManga,
                        getIncognitoState = privacy,
                    )
                }
                anime = null
            } else {
                val getAnime = mockk<GetAnime>()
                coEvery { getAnime.await(1L) } returns originAnime
                val privacy = mockk<GetAnimeIncognitoState>()
                every { privacy.await(any()) } answers { firstArg<Long?>() in privateSources }
                every { privacy.subscribe(any()) } answers { MutableStateFlow(firstArg<Long?>() in privateSources) }
                anime = ScreenModelStore.getOrPut<AnimeMigrateSearchScreenDialogScreenModel>(holder, "anime") {
                    AnimeMigrateSearchScreenDialogScreenModel(
                        animeId = 1L,
                        getAnime = getAnime,
                        getIncognitoState = privacy,
                    )
                }
                manga = null
            }
        }

        val dialog: Any?
            get() = if (manga != null) manga.state.value.dialog else requireNotNull(anime).state.value.dialog

        fun destination(id: Long, source: Long, url: String): Any = if (stack == Stack.MANGA) {
            Manga.create().copy(id = id, source = source, url = url, title = "Dest $id")
        } else {
            Anime.create().copy(id = id, source = source, url = url, title = "Dest $id")
        }

        suspend fun observeDestination(row: Any): Any = if (manga != null) {
            manga.observeDestination(row as Manga)
        } else {
            requireNotNull(anime).observeDestination(row as Anime)
        }

        fun showMigration(row: Any) {
            val before = scope.coroutineContext.job.children.toSet()
            if (manga != null) {
                manga.showMigration(row as Manga)
            } else {
                requireNotNull(anime).showMigration(row as Anime)
            }
            workers += scope.coroutineContext.job.children.filter { it !in before }.toList()
        }

        fun dismiss(dialog: Any) {
            if (manga != null) {
                manga.dismissDialog(dialog as MangaMigrateSearchScreenDialogScreenModel.Dialog)
            } else {
                requireNotNull(anime).dismissDialog(dialog as AnimeMigrateSearchScreenDialogScreenModel.Dialog)
            }
        }

        fun entry(dialog: Any): MigrationEntry = if (manga != null) {
            (dialog as MangaMigrateSearchScreenDialogScreenModel.Dialog.Migrate).entry
        } else {
            (dialog as AnimeMigrateSearchScreenDialogScreenModel.Dialog.Migrate).entry
        }

        suspend fun awaitWorkers() {
            withTimeout(5000) {
                workers.forEach { it.join() }
            }
        }

        fun dispose() {
            runBlocking { disposeAndJoinScreenModels(holder) }
        }

        override fun close() {
            dispose()
        }
    }
}
