package eu.kanade.tachiyomi.data.library

import android.content.Context
import androidx.work.CoroutineWorker
import androidx.work.Data
import androidx.work.ForegroundInfo
import androidx.work.ListenableWorker
import androidx.work.OneTimeWorkRequest
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import aniyomi.domain.sync.causal.CategoryReferenceSafety
import aniyomi.domain.sync.causal.ContentSessions
import aniyomi.domain.sync.causal.Stack
import dev.icerock.moko.resources.StringResource
import eu.kanade.domain.base.BasePreferences
import eu.kanade.domain.source.anime.interactor.GetAnimeIncognitoState
import eu.kanade.domain.source.manga.interactor.GetMangaIncognitoState
import eu.kanade.domain.sync.LocalCategoryReferences
import eu.kanade.tachiyomi.animesource.model.AnimeUpdateStrategy
import eu.kanade.tachiyomi.data.download.anime.AnimeDownloadManager
import eu.kanade.tachiyomi.data.download.manga.MangaDownloadManager
import eu.kanade.tachiyomi.data.library.anime.AnimeLibraryUpdateJob
import eu.kanade.tachiyomi.data.library.anime.AnimeLibraryUpdateNotifier
import eu.kanade.tachiyomi.data.library.manga.MangaLibraryUpdateJob
import eu.kanade.tachiyomi.data.library.manga.MangaLibraryUpdateNotifier
import eu.kanade.tachiyomi.network.SourceRequestCoordinator
import eu.kanade.tachiyomi.source.model.UpdateStrategy
import eu.kanade.tachiyomi.util.system.isRunning
import eu.kanade.tachiyomi.util.system.toast
import eu.kanade.tachiyomi.util.system.workManager
import io.kotest.matchers.shouldBe
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.mockkStatic
import io.mockk.spyk
import io.mockk.unmockkObject
import io.mockk.unmockkStatic
import io.mockk.verify
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.Arguments
import org.junit.jupiter.params.provider.EnumSource
import org.junit.jupiter.params.provider.MethodSource
import tachiyomi.domain.category.anime.interactor.GetAnimeCategories
import tachiyomi.domain.category.manga.interactor.GetMangaCategories
import tachiyomi.domain.category.model.Category
import tachiyomi.domain.entries.anime.interactor.AnimeFetchInterval
import tachiyomi.domain.entries.anime.interactor.GetLibraryAnime
import tachiyomi.domain.entries.anime.model.Anime
import tachiyomi.domain.entries.manga.interactor.GetLibraryManga
import tachiyomi.domain.entries.manga.interactor.MangaFetchInterval
import tachiyomi.domain.entries.manga.model.Manga
import tachiyomi.domain.items.season.interactor.GetAnimeSeasonsByParentId
import tachiyomi.domain.library.anime.LibraryAnime
import tachiyomi.domain.library.manga.LibraryManga
import tachiyomi.domain.library.service.LibraryPreferences
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.InjektScope
import uy.kohesive.injekt.api.addFactory
import uy.kohesive.injekt.api.addSingleton
import uy.kohesive.injekt.registry.default.DefaultRegistrar
import java.lang.reflect.InvocationTargetException
import java.util.stream.Stream
import kotlin.coroutines.Continuation
import kotlin.coroutines.intrinsics.suspendCoroutineUninterceptedOrReturn

class CategoryUpdateWorkerTest {
    private val previousInjekt = Injekt

    @BeforeEach
    fun prepare() {
        Injekt = InjektScope(DefaultRegistrar())
        ContentSessions.provider = null
        Stack.entries.forEach(CategoryReferenceSafety::invalidate)
        mockkObject(LocalCategoryReferences)
        mockkStatic("eu.kanade.tachiyomi.util.system.WorkManagerExtensionsKt")
        mockkStatic("eu.kanade.tachiyomi.util.system.ToastExtensionsKt")
    }

    @AfterEach
    fun cleanup() {
        unmockkObject(LocalCategoryReferences)
        unmockkStatic("eu.kanade.tachiyomi.util.system.WorkManagerExtensionsKt")
        unmockkStatic("eu.kanade.tachiyomi.util.system.ToastExtensionsKt")
        ContentSessions.provider = null
        Stack.entries.forEach(CategoryReferenceSafety::invalidate)
        Injekt = previousInjekt
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `legacy positive work expires visibly before refresh manager construction or source challenges`(stack: Stack) =
        runBlocking<Unit> {
            val f = Fixture(stack)
            f.data = Data.Builder().putLong(f.key, 7).build()
            f.run() shouldBe ListenableWorker.Result.failure()
            f.assertExpiredBeforeEffects()
            coVerify(exactly = 0) { LocalCategoryReferences.refresh(any()) }
        }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `a request for the other worker never falls through to the global update branch`(stack: Stack) =
        runBlocking<Unit> {
            val f = Fixture(stack)
            val other = if (stack == Stack.MANGA) Stack.ANIME else Stack.MANGA
            f.data = requireNotNull(CategoryUpdateOrigin.observe(other, listOf(f.original)) { false }.seal(f.original))
                .attachTo(Data.EMPTY)
            f.run() shouldBe ListenableWorker.Result.failure()
            f.assertExpiredBeforeEffects()
            coVerify(exactly = 0) { LocalCategoryReferences.refresh(any()) }
        }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `a request from an earlier process expires before touching preferences or queues`(stack: Stack) =
        runBlocking<Unit> {
            val f = Fixture(stack)
            f.data = Data.Builder().putAll(f.data).putString("category_reference_process", "older-process").build()
            f.run() shouldBe ListenableWorker.Result.failure()
            f.assertExpiredBeforeEffects()
            coVerify(exactly = 0) { LocalCategoryReferences.refresh(any()) }
        }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `reused row identity cannot initialize the manager or resume a source even when current prefs are safe`(
        stack: Stack,
    ) = runBlocking<Unit> {
        val f = Fixture(stack)
        f.current = f.original.copy(referenceIdentity = "replacement")
        f.run() shouldBe ListenableWorker.Result.failure()
        f.assertExpiredBeforeEffects()
        coVerify(exactly = 1) { LocalCategoryReferences.refresh(stack) }
        f.categoryReads shouldBe 1
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `reference revision changed during category lookup cannot be renewed by a newer successful refresh`(
        stack: Stack,
    ) = runBlocking<Unit> {
        val f = Fixture(stack)
        f.afterCategory = {
            CategoryReferenceSafety.invalidate(stack)
            CategoryReferenceSafety.publishAllowed(stack, CategoryReferenceSafety.generation(stack))
        }
        f.run() shouldBe ListenableWorker.Result.failure()
        f.assertPendingBeforeEffects()
        f.categoryReads shouldBe 1
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `a fresh request uses current members of the same renamed category without constructing a downloader`(
        stack: Stack,
    ) = runBlocking<Unit> {
        val f = Fixture(stack)
        f.current = f.original.copy(name = "Renamed", order = 9, flags = 42, hidden = true)
        f.memberIds = listOf(51, 52, 99)
        f.prepareQueue()
        f.selectedIds() shouldBe setOf(51L, 52L)
        f.categoryReads shouldBe 1
        f.libraryReads shouldBe 1
        f.managerInitializations shouldBe 0
        verify(exactly = 1) { f.sources.resumeChallenges(f.type) }
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `positive enqueue stores the observed proof without resuming challenges or refreshing permissions`(
        stack: Stack,
    ) {
        val f = Fixture(stack)
        val origin = CategoryUpdateOrigin.observe(stack, listOf(f.original)) { false }
        val requests = mutableListOf<OneTimeWorkRequest>()
        val manager = mockk<WorkManager>()
        every { f.context.workManager } returns manager
        every { manager.isRunning(any()) } returns false
        every { manager.enqueueUniqueWork(any(), any(), capture(requests)) } returns mockk()
        every { f.context.toast(any<StringResource>(), any(), any()) } returns mockk()
        val started = if (stack == Stack.MANGA) {
            MangaLibraryUpdateJob.startNow(f.context, f.original, origin)
        } else {
            AnimeLibraryUpdateJob.startNow(f.context, f.original, origin)
        }
        started shouldBe true
        requests.size shouldBe 1
        val persisted = requests.single().workSpec.input
        requireNotNull(CategoryUpdateRequest.fromData(persisted, stack, 7)).matches(f.original) shouldBe true
        verify(exactly = 0) { f.sources.resumeChallenges(any()) }
        coVerify(exactly = 0) { LocalCategoryReferences.refresh(any()) }
        f.managerInitializations shouldBe 0
        val replacement = f.original.copy(referenceIdentity = "replacement")
        val oldCallback = if (stack == Stack.MANGA) {
            MangaLibraryUpdateJob.startNow(f.context, replacement, origin)
        } else {
            AnimeLibraryUpdateJob.startNow(f.context, replacement, origin)
        }
        oldCallback shouldBe false
        requests.size shouldBe 1
        verify(exactly = 0) { f.sources.resumeChallenges(any()) }
        verify(exactly = 0) { f.context.toast(any<StringResource>(), any(), any()) }
        val expiredResult = if (stack == Stack.MANGA) {
            MangaLibraryUpdateJob.startNowResult(f.context, replacement, origin) ==
                MangaLibraryUpdateJob.StartResult.CategoryExpired
        } else {
            AnimeLibraryUpdateJob.startNowResult(f.context, replacement, origin) ==
                AnimeLibraryUpdateJob.StartResult.CategoryExpired
        }
        expiredResult shouldBe true
        every { manager.isRunning(any()) } returns true
        val runningResult = if (stack == Stack.MANGA) {
            MangaLibraryUpdateJob.startNowResult(f.context, f.original, origin) ==
                MangaLibraryUpdateJob.StartResult.AlreadyRunning
        } else {
            AnimeLibraryUpdateJob.startNowResult(f.context, f.original, origin) ==
                AnimeLibraryUpdateJob.StartResult.AlreadyRunning
        }
        runningResult shouldBe true
        verify(exactly = 0) { f.context.toast(any<StringResource>(), any(), any()) }
    }

    @ParameterizedTest
    @MethodSource("globalTargets")
    fun `pending reference gate never reports zero or global work as a successful empty run`(
        stack: Stack,
        categoryId: Long,
    ) = runBlocking<Unit> {
        val f = Fixture(stack)
        f.globalTarget(categoryId)
        coEvery { LocalCategoryReferences.refresh(stack) } returns false
        f.run() shouldBe ListenableWorker.Result.failure()
        f.assertPendingBeforeEffects()
        f.categoryReads shouldBe 0
    }

    @ParameterizedTest
    @MethodSource("globalTargets")
    fun `a missing permission after a successful bridge reply remains visibly pending`(
        stack: Stack,
        categoryId: Long,
    ) = runBlocking<Unit> {
        val f = Fixture(stack)
        f.globalTarget(categoryId)
        CategoryReferenceSafety.invalidate(stack)
        coEvery { LocalCategoryReferences.refresh(stack) } returns true
        f.run() shouldBe ListenableWorker.Result.failure()
        f.assertPendingBeforeEffects()
        f.categoryReads shouldBe 0
    }

    @ParameterizedTest
    @MethodSource("globalTargets")
    fun `new permission after library lookup cannot turn an older zero or global request into success`(
        stack: Stack,
        categoryId: Long,
    ) = runBlocking<Unit> {
        val f = Fixture(stack)
        f.globalTarget(categoryId)
        f.memberIds = listOf(51, 52)
        f.afterLibrary = {
            CategoryReferenceSafety.invalidate(stack)
            CategoryReferenceSafety.publishAllowed(stack, CategoryReferenceSafety.generation(stack))
        }
        f.run() shouldBe ListenableWorker.Result.failure()
        f.assertPendingBeforeEffects(expectedLibraryReads = 1)
        f.categoryReads shouldBe 0
    }

    @ParameterizedTest
    @MethodSource("globalTargets")
    fun `valid zero and global requests preserve their selection without requiring a personal category proof`(
        stack: Stack,
        categoryId: Long,
    ) = runBlocking<Unit> {
        val f = Fixture(stack)
        f.globalTarget(categoryId)
        f.memberIds = listOf(51, 52, 99)
        f.memberCategories = { if (it == 51L) listOf(0) else listOf(7) }
        f.prepareQueue(categoryId)
        f.selectedIds() shouldBe if (categoryId == 0L) setOf(51L) else setOf(51L, 52L, 99L)
        f.categoryReads shouldBe 0
        f.managerInitializations shouldBe 0
        verify(exactly = 1) { f.sources.resumeChallenges(f.type) }
    }

    @ParameterizedTest
    @MethodSource("globalTargets")
    fun `an actually empty valid catalogue still records a successful check`(
        stack: Stack,
        categoryId: Long,
    ) = runBlocking<Unit> {
        val f = Fixture(stack)
        f.globalTarget(categoryId)
        f.run() shouldBe ListenableWorker.Result.success()
        f.libraryReads shouldBe 1
        f.managerInitializations shouldBe 0
        f.verifyPendingNotices(0)
        if (stack == Stack.MANGA) {
            verify(exactly = 1) { f.preferences.mangaLastUpdatedTimestamp() }
        } else {
            verify(exactly = 1) { f.preferences.animeLastUpdatedTimestamp() }
        }
    }

    @ParameterizedTest
    @MethodSource("globalTargets")
    fun `manual zero or global enqueue cannot reset challenges before the pending gate is checked`(
        stack: Stack,
        categoryId: Long,
    ) {
        val f = Fixture(stack)
        val requests = mutableListOf<OneTimeWorkRequest>()
        val manager = mockk<WorkManager>()
        every { f.context.workManager } returns manager
        every { manager.isRunning(any()) } returns false
        every { manager.enqueueUniqueWork(any(), any(), capture(requests)) } returns mockk()
        val category = if (categoryId == 0L) Category(0, "", -1, 0, false) else null
        val started = if (stack == Stack.MANGA) {
            MangaLibraryUpdateJob.startNow(f.context, category)
        } else {
            AnimeLibraryUpdateJob.startNow(f.context, category)
        }
        started shouldBe true
        requests.size shouldBe 1
        CategoryUpdateRequest.readCategoryId(requests.single().workSpec.input, stack) shouldBe categoryId
        verify(exactly = 0) { f.sources.resumeChallenges(any()) }
        coVerify(exactly = 0) { LocalCategoryReferences.refresh(any()) }
        f.managerInitializations shouldBe 0
    }

    companion object {
        @JvmStatic
        fun globalTargets(): Stream<Arguments> = Stack.entries.flatMap { stack ->
            listOf(Arguments.of(stack, 0L), Arguments.of(stack, -1L))
        }.stream()
    }

    private class Fixture(val stack: Stack) {
        val original = Category(7, "Same", 0, 9, false, "observed-lifetime")
        var current = original
        var data = requireNotNull(CategoryUpdateOrigin.observe(stack, listOf(original)) { false }.seal(original))
            .attachTo(Data.EMPTY)
        val key = if (stack == Stack.MANGA) "category" else "animeCategory"
        val type = if (stack == Stack.MANGA) LibraryUpdateType.MANGA else LibraryUpdateType.ANIME
        val context = mockk<Context>()
        val sources = mockk<SourceRequestCoordinator>(relaxed = true)
        val preferences = mockk<LibraryPreferences>(relaxed = true)
        private val base = mockk<BasePreferences>()
        private val mangaCategories = mockk<GetMangaCategories>()
        private val animeCategories = mockk<GetAnimeCategories>()
        private val mangaLibrary = mockk<GetLibraryManga>()
        private val animeLibrary = mockk<GetLibraryAnime>()
        private val mangaNotifier = mockk<MangaLibraryUpdateNotifier>(relaxed = true)
        private val animeNotifier = mockk<AnimeLibraryUpdateNotifier>(relaxed = true)
        var categoryReads = 0
        var libraryReads = 0
        var managerInitializations = 0
        var memberIds = emptyList<Long>()
        var memberCategories: (Long) -> List<Long> = { if (it == 99L) listOf(8) else listOf(7) }
        var afterLibrary: () -> Unit = {}
        var afterCategory: () -> Unit = {}
        private val worker: CoroutineWorker
        private val workerClass = if (stack == Stack.MANGA) {
            MangaLibraryUpdateJob::class.java
        } else {
            AnimeLibraryUpdateJob::class.java
        }

        init {
            every { base.incognitoMode().get() } returns false
            every { preferences.autoUpdateItemRestrictions().get() } returns emptySet()
            every { preferences.mangaUpdateCategories().get() } returns emptySet()
            every { preferences.mangaUpdateCategoriesExclude().get() } returns emptySet()
            every { preferences.animeUpdateCategories().get() } returns emptySet()
            every { preferences.animeUpdateCategoriesExclude().get() } returns emptySet()
            every { preferences.updateSeasonOnLibraryUpdate().get() } returns false
            Injekt.addSingleton(mockk<GetAnimeSeasonsByParentId>())
            Injekt.addSingleton(base)
            Injekt.addSingleton(preferences)
            Injekt.addSingleton(sources)
            Injekt.addSingleton(mangaCategories)
            Injekt.addSingleton(animeCategories)
            Injekt.addSingleton(mangaLibrary)
            Injekt.addSingleton(animeLibrary)
            val mangaIncognito = mockk<GetMangaIncognitoState>()
            val animeIncognito = mockk<GetAnimeIncognitoState>()
            every { mangaIncognito.await(any()) } returns false
            every { animeIncognito.await(any()) } returns false
            Injekt.addSingleton(mangaIncognito)
            Injekt.addSingleton(animeIncognito)
            Injekt.addFactory<MangaDownloadManager> {
                managerInitializations++
                mockk(relaxed = true)
            }
            Injekt.addFactory<AnimeDownloadManager> {
                managerInitializations++
                mockk(relaxed = true)
            }
            val mangaInterval = mockk<MangaFetchInterval>()
            val animeInterval = mockk<AnimeFetchInterval>()
            every { mangaInterval.getWindow(any()) } returns (0L to Long.MAX_VALUE)
            every { animeInterval.getWindow(any()) } returns (0L to Long.MAX_VALUE)
            Injekt.addSingleton(mangaInterval)
            Injekt.addSingleton(animeInterval)
            coEvery { LocalCategoryReferences.refresh(stack) } coAnswers {
                CategoryReferenceSafety.publishAllowed(stack, CategoryReferenceSafety.generation(stack))
                true
            }
            coEvery { mangaCategories.awaitOne(7) } coAnswers {
                categoryReads++
                afterCategory()
                current
            }
            coEvery { animeCategories.awaitOne(7) } coAnswers {
                categoryReads++
                afterCategory()
                current
            }
            coEvery { mangaLibrary.await() } coAnswers {
                libraryReads++
                afterLibrary()
                memberIds.map { id ->
                    LibraryManga(
                        Manga.create().copy(
                            id = id,
                            title = "Member$id",
                            favorite = true,
                            updateStrategy = UpdateStrategy.ALWAYS_UPDATE,
                        ),
                        memberCategories(id),
                        1,
                        0,
                        0,
                        0,
                        0,
                        0,
                    )
                }
            }
            coEvery { animeLibrary.await() } coAnswers {
                libraryReads++
                afterLibrary()
                memberIds.map { id ->
                    LibraryAnime(
                        Anime.create().copy(
                            id = id,
                            title = "Member$id",
                            favorite = true,
                            updateStrategy = AnimeUpdateStrategy.ALWAYS_UPDATE,
                        ),
                        memberCategories(id), 1, 0, 0, 0, 0, 0, 0,
                    )
                }
            }
            val parameters = mockk<WorkerParameters>()
            every { parameters.inputData } answers { data }
            every { parameters.tags } returns setOf(
                if (stack == Stack.MANGA) "LibraryUpdate-manual" else "AnimeLibraryUpdate-manual",
            )
            worker = if (stack == Stack.MANGA) {
                spyk(MangaLibraryUpdateJob(context, parameters))
            } else {
                spyk(AnimeLibraryUpdateJob(context, parameters))
            }
            coEvery { worker.getForegroundInfo() } returns mockk<ForegroundInfo>()
            coEvery { worker.setForeground(any()) } returns Unit
            workerClass.getDeclaredField("notifier\$delegate").apply { isAccessible = true }.set(
                worker,
                if (stack == Stack.MANGA) lazyOf(mangaNotifier) else lazyOf(animeNotifier),
            )
        }

        suspend fun run(): Any? = invoke("updateLibrary")

        fun globalTarget(categoryId: Long) {
            data = Data.Builder().putLong(key, categoryId).build()
        }

        suspend fun prepareQueue(categoryId: Long = 7L) {
            invoke(if (stack == Stack.MANGA) "addMangaToQueue" else "addAnimeToQueue", categoryId)
        }

        fun selectedIds(): Set<Long> {
            val field = workerClass.getDeclaredField(if (stack == Stack.MANGA) "mangaToUpdate" else "animeToUpdate")
                .apply { isAccessible = true }
            val selected = field.get(worker) as List<*>
            return selected.map {
                if (it is LibraryManga) it.id else (it as LibraryAnime).id
            }.toSet()
        }

        fun assertExpiredBeforeEffects() {
            managerInitializations shouldBe 0
            libraryReads shouldBe 0
            selectedIds() shouldBe emptySet()
            verify(exactly = 0) { sources.resumeChallenges(any()) }
            verify(exactly = 0) { preferences.mangaLastUpdatedTimestamp() }
            verify(exactly = 0) { preferences.animeLastUpdatedTimestamp() }
            if (stack == Stack.MANGA) {
                verify(exactly = 1) { mangaNotifier.showCategoryRequestExpired() }
            } else {
                verify(exactly = 1) { animeNotifier.showCategoryRequestExpired() }
            }
        }

        fun verifyPendingNotices(count: Int) {
            if (stack == Stack.MANGA) {
                verify(exactly = count) { mangaNotifier.showCategoryReferencesPending() }
            } else {
                verify(exactly = count) { animeNotifier.showCategoryReferencesPending() }
            }
        }

        fun assertPendingBeforeEffects(expectedLibraryReads: Int = 0) {
            listOf("downloadManager", "sourceRequests", "retries").forEach { name ->
                val field = workerClass.getDeclaredField(name + "\$delegate").apply { isAccessible = true }
                (field.get(worker) as Lazy<*>).isInitialized() shouldBe false
            }
            managerInitializations shouldBe 0
            libraryReads shouldBe expectedLibraryReads
            selectedIds() shouldBe emptySet()
            verify(exactly = 0) { sources.resumeChallenges(any()) }
            verify(exactly = 0) { preferences.mangaLastUpdatedTimestamp() }
            verify(exactly = 0) { preferences.animeLastUpdatedTimestamp() }
            verifyPendingNotices(1)
            if (stack == Stack.MANGA) {
                verify(exactly = 0) { mangaNotifier.showCategoryRequestExpired() }
            } else {
                verify(exactly = 0) { animeNotifier.showCategoryRequestExpired() }
            }
        }

        private suspend fun invoke(name: String, vararg arguments: Any): Any? =
            suspendCoroutineUninterceptedOrReturn { continuation ->
                val types = arguments.map { if (it is Long) java.lang.Long.TYPE else it.javaClass } +
                    Continuation::class.java
                val method = workerClass.getDeclaredMethod(name, *types.toTypedArray()).apply { isAccessible = true }
                try {
                    method.invoke(worker, *arguments, continuation)
                } catch (error: InvocationTargetException) {
                    throw error.targetException
                }
            }
    }
}
