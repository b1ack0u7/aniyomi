package eu.kanade.tachiyomi.ui.browse

import aniyomi.domain.sync.causal.ContentSessions
import aniyomi.domain.sync.causal.ContentSyncProvider
import aniyomi.domain.sync.causal.ContentSyncTarget
import aniyomi.domain.sync.causal.EditionKey
import aniyomi.domain.sync.causal.SecondaryContentIdentity
import aniyomi.domain.sync.causal.Stack
import aniyomi.domain.sync.causal.SyncPersistence
import aniyomi.domain.sync.causal.SyncReducer
import aniyomi.domain.sync.causal.SyncScope
import cafe.adriel.voyager.core.annotation.InternalVoyagerApi
import cafe.adriel.voyager.core.model.ScreenModelStore
import cafe.adriel.voyager.core.model.screenModelScope
import eu.kanade.domain.source.anime.interactor.GetAnimeIncognitoState
import eu.kanade.domain.source.manga.interactor.GetMangaIncognitoState
import eu.kanade.domain.source.service.SourcePreferences
import eu.kanade.domain.sync.BrowseLibraryAction
import eu.kanade.domain.sync.BrowseResultLifetime
import eu.kanade.domain.sync.MigrationEntry
import eu.kanade.domain.sync.NotificationContentRows
import eu.kanade.domain.sync.SecondaryContentContext
import eu.kanade.domain.sync.SecondaryContentRows
import eu.kanade.domain.sync.showIncognitoBlocked
import eu.kanade.domain.sync.showSecondaryRouteBlocked
import eu.kanade.domain.sync.showStaleViewBlocked
import eu.kanade.domain.sync.showSyncRouteBlocked
import eu.kanade.tachiyomi.animesource.AnimeCatalogueSource
import eu.kanade.tachiyomi.animesource.AnimeSource
import eu.kanade.tachiyomi.animesource.model.AnimeFilter
import eu.kanade.tachiyomi.animesource.model.AnimeFilterList
import eu.kanade.tachiyomi.source.CatalogueSource
import eu.kanade.tachiyomi.source.MangaSource
import eu.kanade.tachiyomi.source.model.Filter
import eu.kanade.tachiyomi.source.model.FilterList
import eu.kanade.tachiyomi.ui.browse.anime.source.browse.BrowseAnimeSourceScreenModel
import eu.kanade.tachiyomi.ui.browse.manga.source.browse.BrowseMangaSourceScreenModel
import eu.kanade.tachiyomi.ui.library.WeakIdentityMap
import io.kotest.matchers.shouldBe
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.mockkStatic
import io.mockk.unmockkObject
import io.mockk.unmockkStatic
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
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
import tachiyomi.domain.category.anime.interactor.GetAnimeCategories
import tachiyomi.domain.category.manga.interactor.GetMangaCategories
import tachiyomi.domain.category.model.Category
import tachiyomi.domain.entries.anime.interactor.GetDuplicateLibraryAnime
import tachiyomi.domain.entries.anime.model.Anime
import tachiyomi.domain.entries.manga.interactor.GetDuplicateLibraryManga
import tachiyomi.domain.entries.manga.model.Manga
import tachiyomi.domain.library.model.LibraryDisplayMode
import tachiyomi.domain.source.anime.service.AnimeSourceManager
import tachiyomi.domain.source.manga.service.MangaSourceManager
import java.util.UUID

@OptIn(ExperimentalCoroutinesApi::class, InternalVoyagerApi::class)
class BrowseOwnerTest {
    @BeforeEach
    fun prepare() {
        Dispatchers.setMain(UnconfinedTestDispatcher())
        ContentSessions.provider = null
        mockkStatic("eu.kanade.domain.sync.SecondaryRouteGateKt")
        every { showSecondaryRouteBlocked() } returns Unit
        every { showIncognitoBlocked() } returns Unit
        every { showSyncRouteBlocked() } returns Unit
        every { showStaleViewBlocked() } returns Unit
        mockkObject(SecondaryContentRows)
        coEvery { SecondaryContentRows.current(any(), any()) } returns true
        coEvery { SecondaryContentRows.categoryLifetimes(any()) } returns mapOf(9L to "category-life")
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
    fun `callback from replaced result cannot cancel a fresh category chooser`(stack: Stack) = runBlocking<Unit> {
        Fixture(stack).use { f ->
            val old = f.install()
            val fresh = f.install()
            f.click(fresh)
            val chooser = f.chooser()
            val owner = f.owner()
            f.click(old)
            (f.dialog === chooser) shouldBe true
            (f.owner() === owner) shouldBe true
            owner.isCurrent shouldBe true
        }
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `late chooser preparation cannot replace the newest owner with the same visible row`(
        stack: Stack,
    ) = runBlocking<Unit> {
        Fixture(stack).use { f ->
            val row = f.install()
            val entered = CompletableDeferred<Unit>()
            val resume = CompletableDeferred<Unit>()
            var checks = 0
            coEvery { SecondaryContentRows.categoryLifetimes(stack) } coAnswers {
                if (++checks == 1) {
                    entered.complete(Unit)
                    resume.await()
                }
                mapOf(9L to "category-life")
            }
            f.click(row)
            withTimeout(5000) { entered.await() }
            f.click(row)
            val chooser = f.chooser()
            val owner = f.owner()
            resume.complete(Unit)
            f.awaitWorkers()
            (f.dialog === chooser) shouldBe true
            (f.owner() === owner) shouldBe true
            owner.isCurrent shouldBe true
        }
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `dismissing an earlier chooser does not consume the newer dialog owner`(stack: Stack) = runBlocking<Unit> {
        Fixture(stack).use { f ->
            val row = f.install()
            f.click(row)
            val earlier = f.chooser()
            f.dismiss(earlier) shouldBe true
            f.click(row)
            val current = f.chooser()
            val owner = f.owner()
            f.dismiss(earlier) shouldBe false
            (f.dialog === current) shouldBe true
            (f.owner() === owner) shouldBe true
            owner.isCurrent shouldBe true
        }
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `an old filter callback cannot dismiss reset or replace a new favorite chooser`(
        stack: Stack,
    ) = runBlocking<Unit> {
        Fixture(stack, catalogue = true).use { f ->
            val row = f.install()
            val old = f.openFilter()
            f.click(row)
            val chooser = f.chooser()
            val owner = f.owner()
            f.dismiss(old) shouldBe false
            f.resetFilter(old)
            f.changeFilter(old, "stale")
            f.applyFilter(old)
            f.unownedDismiss()
            (f.dialog === chooser) shouldBe true
            (f.owner() === owner) shouldBe true
            owner.isCurrent shouldBe true
        }
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `an unowned null dismissal cannot consume a pending favorite owner before chooser publication`(
        stack: Stack,
    ) = runBlocking<Unit> {
        Fixture(stack).use { f ->
            val row = f.install()
            val entered = CompletableDeferred<Unit>()
            val resume = CompletableDeferred<Unit>()
            coEvery { SecondaryContentRows.categoryLifetimes(stack) } coAnswers {
                entered.complete(Unit)
                resume.await()
                mapOf(9L to "category-life")
            }
            f.click(row)
            withTimeout(5000) { entered.await() }
            f.dialog shouldBe null
            val owner = f.owner()
            f.dismissNull() shouldBe false
            f.unownedDismiss()
            (f.owner() === owner) shouldBe true
            resume.complete(Unit)
            f.chooser()
            owner.isCurrent shouldBe true
        }
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `filter ABA and obsolete working list callbacks cannot change the fresh filter owner`(
        stack: Stack,
    ) = runBlocking<Unit> {
        Fixture(stack, catalogue = true).use { f ->
            val old = f.openFilter()
            val fresh = f.openFilter()
            (fresh === old) shouldBe false
            f.changeFilter(old, "stale")
            f.resetFilter(old)
            f.applyFilter(old)
            f.dismiss(old) shouldBe false
            (f.dialog === fresh) shouldBe true
            f.filterText(fresh) shouldBe ""
            val obsolete = f.filterList(fresh)
            f.resetFilter(fresh)
            f.changeList(obsolete, "stale after reset")
            f.updateFilter(fresh, obsolete)
            (f.dialog === fresh) shouldBe true
            f.filterText(fresh) shouldBe ""
        }
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `working filter edits and reset keep their owner and apply preserves an isolated snapshot on reopen`(
        stack: Stack,
    ) = runBlocking<Unit> {
        Fixture(stack, catalogue = true).use { f ->
            val dialog = f.openFilter()
            f.changeFilter(dialog, "working")
            (f.dialog === dialog) shouldBe true
            f.filterText(dialog) shouldBe "working"
            f.appliedText() shouldBe ""
            f.resetFilter(dialog)
            (f.dialog === dialog) shouldBe true
            f.filterText(dialog) shouldBe ""
            f.changeFilter(dialog, "applied-query")
            val retained = f.filterList(dialog)
            f.applyFilter(dialog)
            f.dialog shouldBe null
            f.appliedText() shouldBe "applied-query"
            val reopened = f.openFilter()
            f.filterText(reopened) shouldBe "applied-query"
            f.changeList(retained, "obsolete mutable callback")
            f.updateFilter(dialog, retained)
            f.appliedText() shouldBe "applied-query"
            f.filterText(reopened) shouldBe "applied-query"
        }
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `duplicate navigation cannot adopt an ID replaced while original validation waits`(stack: Stack) =
        runBlocking<Unit> {
            Fixture(stack, private = false).use { f ->
                val row = f.install()
                f.click(row)
                val dialog = f.duplicate()
                val entered = CompletableDeferred<Unit>()
                val resume = CompletableDeferred<Unit>()
                var duplicateCurrent = true
                mockkObject(NotificationContentRows)
                coEvery { NotificationContentRows.dispatchCurrent(stack, any(), any()) } coAnswers {
                    secondArg<List<SecondaryContentIdentity>>().toSet() shouldBe
                        setOf(f.originalIdentity, f.duplicateIdentity)
                    duplicateCurrent && thirdArg<() -> Boolean>().invoke()
                }
                coEvery { SecondaryContentRows.current(stack, listOf(f.duplicateIdentity)) } coAnswers {
                    duplicateCurrent
                }
                coEvery { SecondaryContentRows.current(stack, listOf(f.originalIdentity)) } coAnswers {
                    entered.complete(Unit)
                    resume.await()
                    true
                }
                var opened = 0
                f.openDuplicate(dialog) { opened++ }
                withTimeout(5000) { entered.await() }
                duplicateCurrent = false
                resume.complete(Unit)
                f.awaitWorkers()
                opened shouldBe 0
            }
        }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `add anyway cannot open a chooser from a duplicate replaced during original validation`(stack: Stack) =
        runBlocking<Unit> {
            Fixture(stack, private = false).use { f ->
                val row = f.install()
                f.click(row)
                val dialog = f.duplicate()
                val entered = CompletableDeferred<Unit>()
                val resume = CompletableDeferred<Unit>()
                var duplicateCurrent = true
                mockkObject(NotificationContentRows)
                coEvery { NotificationContentRows.dispatchCurrent(stack, any(), any()) } coAnswers {
                    secondArg<List<SecondaryContentIdentity>>().toSet() shouldBe
                        setOf(f.originalIdentity, f.duplicateIdentity)
                    duplicateCurrent && thirdArg<() -> Boolean>().invoke()
                }
                coEvery { SecondaryContentRows.current(stack, listOf(f.duplicateIdentity)) } coAnswers {
                    duplicateCurrent
                }
                coEvery { SecondaryContentRows.current(stack, listOf(f.originalIdentity)) } coAnswers {
                    entered.complete(Unit)
                    resume.await()
                    true
                }
                f.confirmDuplicate(dialog)
                withTimeout(5000) { entered.await() }
                duplicateCurrent = false
                resume.complete(Unit)
                f.awaitWorkers()
                f.hasChooser() shouldBe false
            }
        }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `a fresh duplicate opens exactly once after the final combined physical guard`(stack: Stack) =
        runBlocking<Unit> {
            Fixture(stack, private = false).use { f ->
                val row = f.install()
                f.click(row)
                val dialog = f.duplicate()
                val old = f.owner()
                var guards = 0
                mockkObject(NotificationContentRows)
                coEvery { NotificationContentRows.dispatchCurrent(stack, any(), any()) } coAnswers {
                    secondArg<List<SecondaryContentIdentity>>().toSet() shouldBe
                        setOf(f.originalIdentity, f.duplicateIdentity)
                    thirdArg<() -> Boolean>().invoke() shouldBe true
                    guards++
                    true
                }
                var opened = 0
                f.openDuplicate(dialog) { opened++ }
                f.awaitWorkers()
                opened shouldBe 1
                guards shouldBe 1
                old.isCurrent shouldBe false
                f.dialog shouldBe null
                f.openDuplicate(dialog) { opened++ }
                f.confirmDuplicate(dialog)
                f.awaitWorkers()
                opened shouldBe 1
                guards shouldBe 1
                f.hasChooser() shouldBe false
            }
        }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `add anyway transfers to a new original owner without rebasing and old warnings cannot affect it`(
        stack: Stack,
    ) = runBlocking<Unit> {
        val repository = mockk<SyncPersistence>()
        val edition = EditionKey("collection", stack, 1, "/title")
        var publicState = SyncReducer.reduce(emptyList())
        every { repository.scope } returns SyncScope("collection", "epoch", "device")
        coEvery { repository.state() } coAnswers { publicState }
        coEvery { repository.categoryBindings() } returns emptyMap()
        ContentSessions.provider = ContentSyncProvider { requested, parent, _ ->
            requested shouldBe stack
            if (parent == 7L) ContentSyncTarget(repository, edition) else null
        }
        Fixture(stack, private = false).use { f ->
            val row = f.install()
            f.click(row)
            val warning = f.duplicate()
            val old = f.owner()
            publicState = publicState.copy(blockedEditions = setOf(edition.id))
            var duplicateCurrent = true
            var guards = 0
            mockkObject(NotificationContentRows)
            coEvery { NotificationContentRows.dispatchCurrent(stack, any(), any()) } coAnswers {
                secondArg<List<SecondaryContentIdentity>>().toSet() shouldBe
                    setOf(f.originalIdentity, f.duplicateIdentity)
                guards++
                duplicateCurrent && thirdArg<() -> Boolean>().invoke()
            }
            coEvery { SecondaryContentRows.current(stack, listOf(f.duplicateIdentity)) } coAnswers {
                duplicateCurrent
            }
            f.confirmDuplicate(warning)
            val chooser = f.chooser()
            f.awaitWorkers()
            val current = f.owner()
            (current === old) shouldBe false
            old.isCurrent shouldBe false
            current.isCurrent shouldBe true
            (current.context === old.context) shouldBe true
            (current.selection === old.selection) shouldBe true
            (current.categories === old.categories) shouldBe true
            (current.references === old.references) shouldBe true
            current.defaultCategory shouldBe old.defaultCategory
            current.identity shouldBe old.identity
            guards shouldBe 1
            coVerify(exactly = 1) { repository.state() }
            duplicateCurrent = false
            var opened = 0
            f.confirmDuplicate(warning)
            f.openDuplicate(warning) { opened++ }
            f.dismiss(warning) shouldBe false
            f.awaitWorkers()
            opened shouldBe 0
            (f.dialog === chooser) shouldBe true
            (f.owner() === current) shouldBe true
            current.isCurrent shouldBe true
            guards shouldBe 1
            coVerify(exactly = 1) { repository.state() }
        }
    }

    private class Fixture(val stack: Stack, catalogue: Boolean = false, private: Boolean = true) : AutoCloseable {
        private val holder = "BrowseOwner2b17-${UUID.randomUUID()}"
        private val category = Category(9, "Public category", 1, 41, false)
        private val manga: BrowseMangaSourceScreenModel?
        private val anime: BrowseAnimeSourceScreenModel?
        private val model: Any get() = manga ?: requireNotNull(anime)
        private val scope get() = manga?.screenModelScope ?: requireNotNull(anime).screenModelScope
        private val results get() = field<BrowseResultLifetime>("results")
        private val context get() = field<SecondaryContentContext>("contentContext")
        private val identity = SecondaryContentIdentity(
            7,
            1,
            "/title",
            editionGeneration = 3,
            editionBindings = emptySet<String>().takeUnless { private },
        )
        val originalIdentity get() = identity
        val duplicateIdentity = SecondaryContentIdentity(
            9,
            2,
            "/duplicate",
            editionGeneration = 30,
            editionBindings = emptySet(),
        )
        private val duplicateManga = Manga.create().copy(
            id = 9,
            source = 2,
            url = "/duplicate",
            favorite = true,
            title = "Duplicate",
        )
        private val duplicateAnime = Anime.create().copy(
            id = 9,
            source = 2,
            url = "/duplicate",
            favorite = true,
            title = "Duplicate",
        )
        private val workers = mutableListOf<Job>()
        val incognitoMode = MutableStateFlow(private)

        init {
            val sourcePreferences = mockk<SourcePreferences>(relaxed = true)
            every { sourcePreferences.sourceDisplayMode().get() } returns LibraryDisplayMode.default
            every { sourcePreferences.sourceDisplayMode().changes() } returns
                MutableStateFlow(LibraryDisplayMode.default)
            every { sourcePreferences.hideInMangaLibraryItems().get() } returns false
            every { sourcePreferences.hideInAnimeLibraryItems().get() } returns false
            val mode = incognitoMode
            if (stack == Stack.MANGA) {
                val manager = mockk<MangaSourceManager>()
                if (catalogue) {
                    val source = mockk<CatalogueSource> { every { id } returns 1 }
                    every { source.getFilterList() } answers { FilterList(object : Filter.Text("Keyword") {}) }
                    every { manager.getOrStub(1) } returns source
                } else {
                    every { manager.getOrStub(1) } returns mockk<MangaSource> { every { id } returns 1 }
                }
                val privacy = mockk<GetMangaIncognitoState>()
                every { privacy.await(any()) } answers { mode.value }
                every { privacy.subscribe(any()) } returns mode
                val categories = mockk<GetMangaCategories>()
                every { categories.subscribe() } returns MutableStateFlow(listOf(category))
                val duplicates = mockk<GetDuplicateLibraryManga>()
                coEvery { duplicates.await(any()) } returns listOf(duplicateManga)
                coEvery { SecondaryContentRows.observeMangaDuplicate(any()) } returns
                    (duplicateManga to duplicateIdentity)
                manga = ScreenModelStore.getOrPut<BrowseMangaSourceScreenModel>(holder, "manga") {
                    BrowseMangaSourceScreenModel(
                        1, null, manager, sourcePreferences, libraryPreferences = mockk(),
                        getRemoteManga = mockk(), getDuplicateLibraryManga = duplicates, getCategories = categories,
                        getManga = mockk(), networkToLocalManga = mockk(), addTracks = mockk(),
                        getIncognitoState = privacy,
                    )
                }
                anime = null
            } else {
                val manager = mockk<AnimeSourceManager>()
                if (catalogue) {
                    val source = mockk<AnimeCatalogueSource> { every { id } returns 1 }
                    every { source.getFilterList() } answers {
                        AnimeFilterList(object : AnimeFilter.Text("Keyword") {})
                    }
                    every { manager.getOrStub(1) } returns source
                } else {
                    every { manager.getOrStub(1) } returns mockk<AnimeSource> { every { id } returns 1 }
                }
                val privacy = mockk<GetAnimeIncognitoState>()
                every { privacy.await(any()) } answers { mode.value }
                every { privacy.subscribe(any()) } returns mode
                val categories = mockk<GetAnimeCategories>()
                every { categories.subscribe() } returns MutableStateFlow(listOf(category))
                val duplicates = mockk<GetDuplicateLibraryAnime>()
                coEvery { duplicates.await(any()) } returns listOf(duplicateAnime)
                coEvery { SecondaryContentRows.observeAnimeDuplicate(any()) } returns
                    (duplicateAnime to duplicateIdentity)
                anime = ScreenModelStore.getOrPut<BrowseAnimeSourceScreenModel>(holder, "anime") {
                    BrowseAnimeSourceScreenModel(
                        1, null, manager, sourcePreferences, libraryPreferences = mockk(),
                        getRemoteAnime = mockk(), getDuplicateAnimelibAnime = duplicates, getCategories = categories,
                        getAnime = mockk(), networkToLocalAnime = mockk(), addTracks = mockk(),
                        getIncognitoState = privacy,
                    )
                }
                manga = null
            }
        }

        @Suppress("UNCHECKED_CAST")
        private fun <T> field(name: String): T = model.javaClass.getDeclaredField(name).let {
            it.isAccessible = true
            it.get(model) as T
        }

        suspend fun install(): Any {
            val lease = results.replace()
            context.observe(listOf(identity)) shouldBe true
            val action = BrowseLibraryAction(
                context, requireNotNull(context.capture(listOf(identity))), stack, listOf(category),
                mapOf(9L to "category-life"), emptySet(), false, null, -1, { lease.isCurrent },
            )
            val row: Any = if (stack == Stack.MANGA) {
                Manga.create().copy(id = 7, source = 1, url = "/title")
            } else {
                Anime.create().copy(id = 7, source = 1, url = "/title")
            }
            field<WeakIdentityMap<Any, BrowseLibraryAction>>("observations")[row] = action
            field<WeakIdentityMap<Any, BrowseResultLifetime.Lease>>("leases")[row] = lease
            return row
        }

        fun click(row: Any) {
            val before = scope.coroutineContext.job.children.toSet()
            if (manga != null) {
                manga.favoriteClicked(row as Manga)
            } else {
                requireNotNull(anime).favoriteClicked(row as Anime)
            }
            workers += scope.coroutineContext.job.children.filter { it !in before }.toList()
        }

        val dialog: Any? get() = manga?.state?.value?.dialog ?: anime?.state?.value?.dialog
        fun owner(): BrowseLibraryAction = manga?.state?.value?.libraryOwner
            ?: requireNotNull(anime).state.value.libraryOwner!!

        suspend fun chooser(): Any = withTimeout(5000) {
            if (manga != null) {
                manga.state.first { it.dialog is BrowseMangaSourceScreenModel.Dialog.ChangeMangaCategory }.dialog!!
            } else {
                requireNotNull(anime).state.first {
                    it.dialog is BrowseAnimeSourceScreenModel.Dialog.ChangeAnimeCategory
                }.dialog!!
            }
        }

        fun dismiss(dialog: Any): Boolean = if (manga != null) {
            manga.dismissDialog(dialog as BrowseMangaSourceScreenModel.Dialog)
        } else {
            requireNotNull(anime).dismissDialog(dialog as BrowseAnimeSourceScreenModel.Dialog)
        }

        suspend fun duplicate(): Any = withTimeout(5000) {
            val found = if (manga != null) {
                manga.state.first { it.dialog is BrowseMangaSourceScreenModel.Dialog.AddDuplicateManga }.dialog!!
            } else {
                requireNotNull(anime).state.first {
                    it.dialog is BrowseAnimeSourceScreenModel.Dialog.AddDuplicateAnime
                }.dialog!!
            }
            workers.clear()
            found
        }

        fun confirmDuplicate(dialog: Any) {
            val before = scope.coroutineContext.job.children.toSet()
            if (manga != null) {
                manga.confirmDuplicate(dialog as BrowseMangaSourceScreenModel.Dialog.AddDuplicateManga)
            } else {
                requireNotNull(anime).confirmDuplicate(dialog as BrowseAnimeSourceScreenModel.Dialog.AddDuplicateAnime)
            }
            workers += scope.coroutineContext.job.children.filter { it !in before }.toList()
        }

        fun openDuplicate(dialog: Any, open: () -> Unit) {
            val before = scope.coroutineContext.job.children.toSet()
            if (manga != null) {
                manga.openDuplicate(dialog as BrowseMangaSourceScreenModel.Dialog.AddDuplicateManga, open)
            } else {
                requireNotNull(anime).openDuplicate(
                    dialog as BrowseAnimeSourceScreenModel.Dialog.AddDuplicateAnime,
                    open,
                )
            }
            workers += scope.coroutineContext.job.children.filter { it !in before }.toList()
        }

        fun hasChooser(): Boolean = if (manga != null) {
            dialog is BrowseMangaSourceScreenModel.Dialog.ChangeMangaCategory
        } else {
            dialog is BrowseAnimeSourceScreenModel.Dialog.ChangeAnimeCategory
        }

        fun openFilter(): Any {
            if (manga != null) manga.openFilterSheet() else requireNotNull(anime).openFilterSheet()
            return requireNotNull(dialog)
        }

        fun filterList(dialog: Any): Any = if (manga != null) {
            (dialog as BrowseMangaSourceScreenModel.Dialog.Filter).filters
        } else {
            (dialog as BrowseAnimeSourceScreenModel.Dialog.Filter).filters
        }

        fun filterText(dialog: Any): String = listText(filterList(dialog))

        private fun listText(filters: Any): String = if (manga != null) {
            ((filters as FilterList).first() as Filter.Text).state
        } else {
            ((filters as AnimeFilterList).first() as AnimeFilter.Text).state
        }

        fun changeList(filters: Any, value: String) {
            if (manga != null) {
                ((filters as FilterList).first() as Filter.Text).state = value
            } else {
                ((filters as AnimeFilterList).first() as AnimeFilter.Text).state = value
            }
        }

        fun changeFilter(dialog: Any, value: String) {
            val filters = filterList(dialog)
            changeList(filters, value)
            updateFilter(dialog, filters)
        }

        fun updateFilter(dialog: Any, filters: Any) {
            if (manga != null) {
                manga.setFilters(dialog as BrowseMangaSourceScreenModel.Dialog.Filter, filters as FilterList)
            } else {
                requireNotNull(anime).setFilters(
                    dialog as BrowseAnimeSourceScreenModel.Dialog.Filter,
                    filters as AnimeFilterList,
                )
            }
        }

        fun resetFilter(dialog: Any) {
            if (manga != null) {
                manga.resetFilters(dialog as BrowseMangaSourceScreenModel.Dialog.Filter)
            } else {
                requireNotNull(anime).resetFilters(dialog as BrowseAnimeSourceScreenModel.Dialog.Filter)
            }
        }

        fun applyFilter(dialog: Any) {
            if (manga != null) {
                manga.applyFilters(dialog as BrowseMangaSourceScreenModel.Dialog.Filter)
            } else {
                requireNotNull(anime).applyFilters(dialog as BrowseAnimeSourceScreenModel.Dialog.Filter)
            }
        }

        fun appliedText(): String = listText(
            manga?.state?.value?.listing?.filters ?: requireNotNull(anime).state.value.listing.filters,
        )

        fun unownedDismiss() {
            if (manga != null) manga.setDialog(null) else requireNotNull(anime).setDialog(null)
        }

        fun dismissNull(): Boolean = manga?.dismissDialog(null) ?: requireNotNull(anime).dismissDialog(null)

        suspend fun installMigrationPair(rowCurrent: () -> Boolean = { true }): Pair<Any, Any> {
            val lease = results.replace()
            context.observe(listOf(duplicateIdentity)) shouldBe true
            val originSelection = requireNotNull(context.capture(listOf(duplicateIdentity)))
            context.observe(listOf(identity)) shouldBe true
            val destinationSelection = requireNotNull(context.capture(listOf(identity)))
            val action = BrowseLibraryAction(
                context, destinationSelection, stack, listOf(category),
                mapOf(9L to "category-life"), emptySet(), false, null, -1,
                { lease.isCurrent && rowCurrent() },
            )
            val old: Any = if (stack == Stack.MANGA) duplicateManga else duplicateAnime
            val new: Any = if (stack == Stack.MANGA) {
                Manga.create().copy(id = 7, source = 1, url = "/title")
            } else {
                Anime.create().copy(id = 7, source = 1, url = "/title")
            }
            field<WeakIdentityMap<Any, SecondaryContentContext.Selection>>("migrationOrigins")[old] = originSelection
            field<WeakIdentityMap<Any, BrowseLibraryAction>>("observations")[new] = action
            field<WeakIdentityMap<Any, BrowseResultLifetime.Lease>>("leases")[new] = lease
            return old to new
        }

        fun showMigration(old: Any, new: Any) {
            val before = scope.coroutineContext.job.children.toSet()
            if (manga != null) {
                manga.showMigration(old as Manga, new as Manga)
            } else {
                requireNotNull(anime).showMigration(old as Anime, new as Anime)
            }
            workers += scope.coroutineContext.job.children.filter { it !in before }.toList()
        }

        suspend fun awaitMigrationDialog(): Pair<Any, MigrationEntry> = withTimeout(5000) {
            if (manga != null) {
                val dlg = manga.state.first { it.dialog is BrowseMangaSourceScreenModel.Dialog.Migrate }.dialog
                    as BrowseMangaSourceScreenModel.Dialog.Migrate
                dlg to requireNotNull(dlg.entry)
            } else {
                val dlg = requireNotNull(anime).state.first {
                    it.dialog is BrowseAnimeSourceScreenModel.Dialog.Migrate
                }.dialog as BrowseAnimeSourceScreenModel.Dialog.Migrate
                dlg to requireNotNull(dlg.entry)
            }
        }

        fun search(query: String) {
            if (manga != null) manga.search(query) else requireNotNull(anime).search(query)
        }

        suspend fun awaitWorkers() {
            withTimeout(5000) {
                workers.forEach { it.join() }
            }
        }

        override fun close() {
            ScreenModelStore.onDisposeNavigator(holder)
        }
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `showMigration keeps entry current and valid when destination row re-emits during catalog refresh`(
        stack: Stack,
    ) = runBlocking<Unit> {
        mockkObject(NotificationContentRows)
        coEvery { NotificationContentRows.dispatchCurrent(any(), any(), any()) } returns true
        Fixture(stack, private = false).use { f ->
            var rowCurrent = true
            val (old, new) = f.installMigrationPair { rowCurrent }
            f.showMigration(old, new)
            val (_, entry) = f.awaitMigrationDialog()
            entry.current() shouldBe true
            entry.validate() shouldBe true

            // Simulate getManga/getAnime.subscribe re-emitting after refreshMigrationCatalog updates SQLite.
            rowCurrent = false
            entry.current() shouldBe true
            entry.validate() shouldBe true
            entry.ownerCurrent() shouldBe true
        }
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `showMigration ignores click on stale destination row`(stack: Stack) = runBlocking<Unit> {
        mockkObject(NotificationContentRows)
        coEvery { NotificationContentRows.dispatchCurrent(any(), any(), any()) } returns true
        Fixture(stack, private = false).use { f ->
            var rowCurrent = true
            val (old, new) = f.installMigrationPair { rowCurrent }
            rowCurrent = false
            f.showMigration(old, new)
            f.awaitWorkers()
            f.dialog shouldBe null
        }
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `showMigration blocks stale dialog when search invalidates results during dispatchCurrent`(
        stack: Stack,
    ) = runBlocking<Unit> {
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        mockkObject(NotificationContentRows)
        coEvery { NotificationContentRows.dispatchCurrent(any(), any(), any()) } coAnswers {
            entered.complete(Unit)
            release.await()
            val isCurrent = thirdArg<() -> Boolean>()
            isCurrent()
        }
        Fixture(stack, private = false).use { f ->
            val (old, new) = f.installMigrationPair()
            f.showMigration(old, new)
            withTimeout(5000) { entered.await() }
            f.search("different query")
            release.complete(Unit)
            f.awaitWorkers()
            f.dialog shouldBe null
        }
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `showMigration invalidates entry on incognito toggle, search, dismiss, dispose, and ABA row change`(
        stack: Stack,
    ) = runBlocking<Unit> {
        mockkObject(NotificationContentRows)
        coEvery { NotificationContentRows.dispatchCurrent(any(), any(), any()) } returns true

        Fixture(stack, private = false).use { f ->
            val (old, new) = f.installMigrationPair()
            f.showMigration(old, new)
            val (_, entry) = f.awaitMigrationDialog()
            f.incognitoMode.value = true
            entry.current() shouldBe false
        }

        Fixture(stack, private = false).use { f ->
            val (old, new) = f.installMigrationPair()
            f.showMigration(old, new)
            val (_, entry) = f.awaitMigrationDialog()
            f.search("next")
            entry.current() shouldBe false
        }

        Fixture(stack, private = false).use { f ->
            val (old, new) = f.installMigrationPair()
            f.showMigration(old, new)
            val (dlg, entry) = f.awaitMigrationDialog()
            f.dismiss(dlg)
            entry.current() shouldBe false
        }

        Fixture(stack, private = false).use { f ->
            val (old, new) = f.installMigrationPair()
            f.showMigration(old, new)
            val (_, entry) = f.awaitMigrationDialog()
            coEvery { SecondaryContentRows.current(any(), any()) } returns false
            entry.validate() shouldBe false
            coEvery { SecondaryContentRows.current(any(), any()) } returns true
        }

        var disposedEntry: MigrationEntry? = null
        Fixture(stack, private = false).use { f ->
            val (old, new) = f.installMigrationPair()
            f.showMigration(old, new)
            val (_, entry) = f.awaitMigrationDialog()
            disposedEntry = entry
        }
        requireNotNull(disposedEntry).current() shouldBe false
    }
}
