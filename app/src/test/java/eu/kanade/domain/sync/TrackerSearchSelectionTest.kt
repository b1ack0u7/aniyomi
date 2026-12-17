package eu.kanade.domain.sync

import aniyomi.domain.sync.causal.ContentSessions
import aniyomi.domain.sync.causal.SecondaryContentIdentity
import aniyomi.domain.sync.causal.Stack
import aniyomi.domain.sync.causal.TrackerIncomingLocal
import aniyomi.domain.sync.causal.TrackerIncomingObservation
import cafe.adriel.voyager.core.annotation.InternalVoyagerApi
import cafe.adriel.voyager.core.model.ScreenModel
import cafe.adriel.voyager.core.model.ScreenModelStore
import cafe.adriel.voyager.core.model.StateScreenModel
import cafe.adriel.voyager.core.model.screenModelScope
import eu.kanade.domain.track.anime.interactor.AddAnimeTracks
import eu.kanade.domain.track.manga.interactor.AddMangaTracks
import eu.kanade.tachiyomi.data.track.AnimeTracker
import eu.kanade.tachiyomi.data.track.BaseTracker
import eu.kanade.tachiyomi.data.track.MangaTracker
import eu.kanade.tachiyomi.data.track.model.AnimeTrackSearch
import eu.kanade.tachiyomi.data.track.model.MangaTrackSearch
import io.kotest.matchers.shouldBe
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.unmockkObject
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.job
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withTimeout
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.InjektScope
import uy.kohesive.injekt.api.addSingleton
import uy.kohesive.injekt.registry.default.DefaultRegistrar
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

@OptIn(ExperimentalCoroutinesApi::class, InternalVoyagerApi::class)
class TrackerSearchSelectionTest {
    private val originalInjekt = Injekt
    private val binds = AtomicInteger()
    private val submittedPrivate = AtomicBoolean()
    private val submittedParent = AtomicLong(-1)
    private val requestParent = AtomicLong(-1)
    private val observedParent = AtomicLong(-1)
    private val searches = AtomicInteger()
    private val tracker = mockk<BaseTracker>(moreInterfaces = arrayOf(MangaTracker::class, AnimeTracker::class))
    private val mangaService = mockk<MangaTracker>()
    private val animeService = mockk<AnimeTracker>()
    private val results = mutableMapOf<String, List<Any>>()

    @BeforeEach
    fun prepare() {
        Dispatchers.setMain(UnconfinedTestDispatcher())
        ContentSessions.provider = null
        Injekt = InjektScope(DefaultRegistrar())
        val manga = mockk<AddMangaTracks>()
        val anime = mockk<AddAnimeTracks>()
        coEvery { manga.bindObserved(any(), any(), any(), any()) } answers {
            val command = secondArg<eu.kanade.tachiyomi.data.database.models.manga.MangaTrack>()
            submittedPrivate.set(command.private)
            submittedParent.set(command.manga_id)
            requestParent.set(thirdArg())
            observedParent.set(arg<TrackerIncomingObservation>(3).local.parent.editionId)
            binds.incrementAndGet()
            Unit
        }
        coEvery { anime.bindObserved(any(), any(), any(), any()) } answers {
            val command = secondArg<eu.kanade.tachiyomi.data.database.models.anime.AnimeTrack>()
            submittedPrivate.set(command.private)
            submittedParent.set(command.anime_id)
            requestParent.set(thirdArg())
            observedParent.set(arg<TrackerIncomingObservation>(3).local.parent.editionId)
            binds.incrementAndGet()
            Unit
        }
        Injekt.addSingleton(manga)
        Injekt.addSingleton(anime)
        every { tracker.id } returns 7
        every { tracker.supportsPrivateTracking } returns false
        every { tracker.mangaService } returns mangaService
        every { tracker.animeService } returns animeService
        coEvery { mangaService.searchManga(any()) } answers {
            searches.incrementAndGet()
            results.getValue(firstArg()).map { it as MangaTrackSearch }
        }
        coEvery { animeService.searchAnime(any()) } answers {
            searches.incrementAndGet()
            results.getValue(firstArg()).map { it as AnimeTrackSearch }
        }
        mockkObject(TrackerIncomingEntry.Companion, TrackerIncomingInbox)
        every { TrackerIncomingEntry.resolve("current-entry") } returns mockk(relaxed = true) {
            every { isCurrent } returns true
        }
        every { TrackerIncomingEntry.resolve("expired-entry") } returns null
        coEvery { TrackerIncomingInbox.observe(any(), any(), any(), any(), any()) } answers {
            val parent = secondArg<Long>()
            val captured = TrackerIncomingLocal(
                firstArg(),
                "Controlled target",
                SecondaryContentIdentity(
                    parent,
                    1,
                    "/controlled/title",
                    editionGeneration = 1,
                    editionBindings = emptySet(),
                ),
                7,
                null,
                null,
                emptyList(),
            )
            mockk<TrackerIncomingObservation>(relaxed = true) {
                every { isCurrent } returns true
                every { local } returns captured
            }
        }
        coEvery { TrackerIncomingInbox.validate(any()) } returns Unit
        coEvery { TrackerIncomingInbox.claim(any()) } returns Unit
        every { TrackerIncomingInbox.discard(any()) } returns Unit
    }

    @AfterEach
    fun cleanup() {
        unmockkObject(TrackerIncomingEntry.Companion, TrackerIncomingInbox)
        ContentSessions.provider = null
        Injekt = originalInjekt
        Dispatchers.resetMain()
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `old equal-valued search result cannot select or register against the newer query`(stack: Stack) =
        runBlocking<Unit> {
            val old = result(stack)
            val fresh = result(stack)
            originalParent(old) shouldBe 0L
            originalParent(fresh) shouldBe 0L
            (old == fresh) shouldBe true
            (old === fresh) shouldBe false
            results["old"] = listOf(old)
            results["fresh"] = listOf(fresh)
            Fixture(stack, "current-entry").use { f ->
                f.search("old")
                f.awaitResult(old)
                val oldOwner = f.resultOwner()
                f.search("fresh")
                f.awaitResult(fresh, oldOwner)
                val currentOwner = f.resultOwner()
                (currentOwner === oldOwner) shouldBe false
                f.select(old, oldOwner)
                f.selected() shouldBe null
                f.register(old, oldOwner) shouldBe false
                f.select(old, currentOwner)
                f.register(old, currentOwner) shouldBe false
                f.finishWorkers()
                binds.get() shouldBe 0
                f.select(fresh, currentOwner)
                f.register(fresh, currentOwner) shouldBe true
                f.finishWorkers()
                binds.get() shouldBe 1
                submittedPrivate.get() shouldBe true
                assertObservedParentHandoff()
                originalParent(old) shouldBe 0L
                originalParent(fresh) shouldBe 0L
                remotePrivacy(fresh) shouldBe false
                searches.get() shouldBe 2
            }
        }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `same DTO reused by a newer query does not authorize a callback from the older result owner`(stack: Stack) =
        runBlocking<Unit> {
            val shared = result(stack)
            originalParent(shared) shouldBe 0L
            results["old"] = listOf(shared)
            results["fresh"] = listOf(shared)
            Fixture(stack, "current-entry").use { f ->
                f.search("old")
                f.awaitResult(shared)
                val oldOwner = f.resultOwner()
                f.search("fresh")
                f.awaitResult(shared, oldOwner)
                val currentOwner = f.resultOwner()
                (currentOwner === oldOwner) shouldBe false
                f.select(shared, oldOwner)
                f.selected() shouldBe null
                f.register(shared, oldOwner) shouldBe false
                f.finishWorkers()
                binds.get() shouldBe 0
                remotePrivacy(shared) shouldBe false
                f.select(shared, currentOwner)
                f.register(shared, currentOwner) shouldBe true
                f.finishWorkers()
                binds.get() shouldBe 1
                submittedPrivate.get() shouldBe true
                assertObservedParentHandoff()
                originalParent(shared) shouldBe 0L
                remotePrivacy(shared) shouldBe false
            }
        }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `expired entry publishes a failure instead of leaving the search spinner pending`(stack: Stack) =
        runBlocking<Unit> {
            Fixture(stack, "expired-entry").use { f ->
                f.search("blocked")
                f.finishWorkers()
                f.queryResult()?.isFailure shouldBe true
                binds.get() shouldBe 0
                searches.get() shouldBe 0
            }
        }

    private fun assertObservedParentHandoff() {
        observedParent.get() shouldBe 11L
        requestParent.get() shouldBe observedParent.get()
        submittedParent.get() shouldBe observedParent.get()
    }

    private fun originalParent(row: Any) = when (row) {
        is MangaTrackSearch -> row.manga_id
        is AnimeTrackSearch -> row.anime_id
        else -> error("Unexpected controlled result")
    }

    private fun remotePrivacy(row: Any) = when (row) {
        is MangaTrackSearch -> row.private
        is AnimeTrackSearch -> row.private
        else -> error("Unexpected controlled result")
    }

    private fun result(stack: Stack): Any = if (stack == Stack.MANGA) {
        MangaTrackSearch.create(7).apply {
            remote_id = 81
            title = "Controlled search title"
            tracking_url = "/controlled/81"
        }
    } else {
        AnimeTrackSearch.create(7).apply {
            remote_id = 81
            title = "Controlled search title"
            tracking_url = "/controlled/81"
        }
    }

    private inner class Fixture(stack: Stack, token: String) : AutoCloseable {
        private val holder = "TrackerSearch2b18-${UUID.randomUUID()}"
        private val modelClass = Class.forName(
            "eu.kanade.tachiyomi.ui.entries.${stack.name.lowercase()}.track.TrackServiceSearchScreen\$Model",
        )
        private val model = ScreenModelStore.getOrPut<ScreenModel>(holder, "search") {
            val constructor = modelClass.declaredConstructors.single { it.parameterTypes.size == 5 }
            constructor.isAccessible = true
            constructor.newInstance(11L, token, null, "", tracker) as ScreenModel
        }
        private val state get() = (model as StateScreenModel<*>).state
        private val scope get() = model.screenModelScope

        fun search(query: String) = invoke("trackingSearch", query)
        fun select(row: Any, owner: Any?) = invoke("updateSelection", row, owner)
        fun register(row: Any, owner: Any?): Boolean = invoke("registerTracking", row, owner, true) as Boolean

        private fun invoke(name: String, vararg arguments: Any?): Any? {
            val method = modelClass.declaredMethods.single { it.name == name }
            method.isAccessible = true
            return method.invoke(model, *arguments)
        }

        @Suppress("UNCHECKED_CAST")
        fun queryResult(): Result<List<Any>>? = state.value.let { value ->
            value!!.javaClass.getDeclaredField("queryResult").let { field ->
                field.isAccessible = true
                field.get(value) as Result<List<Any>>?
            }
        }

        fun resultOwner(): Any? = field("resultOwner")
        fun selected(): Any? = field("selected")

        private fun field(name: String): Any? = state.value.let { value ->
            value!!.javaClass.getDeclaredField(name).let { field ->
                field.isAccessible = true
                field.get(value)
            }
        }

        suspend fun awaitResult(row: Any, previousOwner: Any? = null) {
            withTimeout(5000) {
                state.first {
                    resultOwner() !== previousOwner && queryResult()?.getOrNull()?.any { it === row } == true
                }
            }
            finishWorkers()
        }

        suspend fun finishWorkers() {
            withTimeout(5000) { scope.coroutineContext.job.children.toList().joinAll() }
        }

        override fun close() {
            ScreenModelStore.onDisposeNavigator(holder)
        }
    }
}
