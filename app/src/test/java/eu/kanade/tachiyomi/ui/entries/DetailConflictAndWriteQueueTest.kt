package eu.kanade.tachiyomi.ui.entries

import android.content.Context
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import aniyomi.data.sync.causal.AnimeSecondaryContentWriter
import aniyomi.data.sync.causal.MangaSecondaryContentWriter
import aniyomi.domain.sync.causal.Candidate
import aniyomi.domain.sync.causal.ContentContinuationItem
import aniyomi.domain.sync.causal.ContentContinuationRevision
import aniyomi.domain.sync.causal.ContentContinuationSnapshot
import aniyomi.domain.sync.causal.ContentSession
import aniyomi.domain.sync.causal.ContentSessionBatchTarget
import aniyomi.domain.sync.causal.ContentSessionCapture
import aniyomi.domain.sync.causal.ContentSessions
import aniyomi.domain.sync.causal.ContentSyncProvider
import aniyomi.domain.sync.causal.ContentSyncTarget
import aniyomi.domain.sync.causal.CreateCategory
import aniyomi.domain.sync.causal.CycleRef
import aniyomi.domain.sync.causal.DeclareEdition
import aniyomi.domain.sync.causal.DeclareItem
import aniyomi.domain.sync.causal.EditionKey
import aniyomi.domain.sync.causal.Field
import aniyomi.domain.sync.causal.FieldRef
import aniyomi.domain.sync.causal.ItemKey
import aniyomi.domain.sync.causal.Operation
import aniyomi.domain.sync.causal.Position
import aniyomi.domain.sync.causal.RegisterState
import aniyomi.domain.sync.causal.Reposition
import aniyomi.domain.sync.causal.SecondaryContentSnapshots
import aniyomi.domain.sync.causal.SecondaryContentWriter
import aniyomi.domain.sync.causal.SetBookmark
import aniyomi.domain.sync.causal.SetCompletion
import aniyomi.domain.sync.causal.SetFiller
import aniyomi.domain.sync.causal.Stack
import aniyomi.domain.sync.causal.StoredOperation
import aniyomi.domain.sync.causal.SyncCommand
import aniyomi.domain.sync.causal.SyncPersistence
import aniyomi.domain.sync.causal.SyncReducer
import aniyomi.domain.sync.causal.SyncScope
import aniyomi.domain.sync.causal.Value
import cafe.adriel.voyager.core.annotation.InternalVoyagerApi
import cafe.adriel.voyager.core.model.ScreenModelStore
import cafe.adriel.voyager.core.model.screenModelScope
import dev.icerock.moko.resources.StringResource
import eu.kanade.domain.base.BasePreferences
import eu.kanade.domain.items.chapter.interactor.SetReadStatus
import eu.kanade.domain.items.episode.interactor.SetSeenStatus
import eu.kanade.domain.source.anime.interactor.GetAnimeIncognitoState
import eu.kanade.domain.source.manga.interactor.GetMangaIncognitoState
import eu.kanade.domain.track.service.TrackPreferences
import eu.kanade.tachiyomi.animesource.AnimeCatalogueSource
import eu.kanade.tachiyomi.animesource.AnimeSource
import eu.kanade.tachiyomi.animesource.online.AnimeHttpSource
import eu.kanade.tachiyomi.data.download.anime.AnimeDownloadCache
import eu.kanade.tachiyomi.data.download.anime.AnimeDownloadManager
import eu.kanade.tachiyomi.data.download.manga.MangaDownloadCache
import eu.kanade.tachiyomi.data.download.manga.MangaDownloadManager
import eu.kanade.tachiyomi.network.SourceRequestCoordinator
import eu.kanade.tachiyomi.source.CatalogueSource
import eu.kanade.tachiyomi.source.MangaSource
import eu.kanade.tachiyomi.source.online.HttpSource
import eu.kanade.tachiyomi.ui.entries.anime.AnimeScreenModel
import eu.kanade.tachiyomi.ui.entries.manga.MangaScreenModel
import eu.kanade.tachiyomi.ui.player.settings.PlayerPreferences
import eu.kanade.tachiyomi.ui.reader.setting.ReaderPreferences
import eu.kanade.tachiyomi.util.system.toast
import eu.kanade.test.disposeAndJoinScreenModels
import io.kotest.matchers.shouldBe
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkStatic
import io.mockk.unmockkStatic
import io.mockk.verify
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource
import tachiyomi.core.common.i18n.stringResource
import tachiyomi.core.common.preference.InMemoryPreferenceStore
import tachiyomi.core.common.preference.InMemoryPreferenceStore.InMemoryPreference
import tachiyomi.core.common.preference.PreferenceStore
import tachiyomi.domain.category.anime.interactor.GetAnimeCategories
import tachiyomi.domain.category.manga.interactor.GetMangaCategories
import tachiyomi.domain.category.model.Category
import tachiyomi.domain.download.service.DownloadPreferences
import tachiyomi.domain.entries.anime.interactor.GetAnimeWithEpisodesAndSeasons
import tachiyomi.domain.entries.anime.model.Anime
import tachiyomi.domain.entries.anime.model.ObservedAnime
import tachiyomi.domain.entries.anime.repository.AnimeRepository
import tachiyomi.domain.entries.manga.interactor.GetMangaWithChapters
import tachiyomi.domain.entries.manga.model.Manga
import tachiyomi.domain.items.chapter.interactor.UpdateChapter
import tachiyomi.domain.items.chapter.model.Chapter
import tachiyomi.domain.items.episode.interactor.UpdateEpisode
import tachiyomi.domain.items.episode.model.Episode
import tachiyomi.domain.library.service.LibraryPreferences
import tachiyomi.domain.source.anime.model.StubAnimeSource
import tachiyomi.domain.source.anime.service.AnimeSourceManager
import tachiyomi.domain.source.manga.model.StubMangaSource
import tachiyomi.domain.source.manga.service.MangaSourceManager
import tachiyomi.i18n.aniyomi.AYMR
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.InjektScope
import uy.kohesive.injekt.api.addSingleton
import uy.kohesive.injekt.api.get
import uy.kohesive.injekt.registry.default.DefaultRegistrar
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

@OptIn(InternalVoyagerApi::class)
class DetailConflictAndWriteQueueTest {
    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `blocked continuation exposes hasSyncConflict and clears when conflict resolves`(stack: Stack) =
        withHarness(stack) { harness ->
            val scope = SyncScope("collection", "epoch", "writer")
            val edition = EditionKey(scope.collectionId, stack, 1L, "/title")
            val itemUrl = if (stack == Stack.MANGA) "/chapter" else "/episode"
            val item = ItemKey(edition.id, itemUrl)
            val cycle = CycleRef("ed-cycle", "item-cycle")
            val continueField = FieldRef(Field.CONTINUE, edition.id, cycle = CycleRef(cycle.editionCycleId, "continue"))
            val posField = FieldRef(Field.POSITION, edition.id, item.id, cycle = cycle)
            val posValue = Value.PositionValue(
                if (stack == Stack.MANGA) Position.Pages(3) else Position.Milliseconds(10_000, 60_000),
                "branch",
            )
            val resolvedState = SyncReducer.reduce(emptyList()).copy(
                editionCycles = mapOf(edition.id to cycle.editionCycleId),
                itemCycles = mapOf(item.id to cycle),
                registers = mapOf(
                    continueField to RegisterState<Value>(
                        listOf(Candidate(Value.NullableIdValue(item.id), setOf("op-1"))),
                        null,
                    ),
                    posField to RegisterState<Value>(
                        listOf(Candidate(posValue, setOf("op-2"))),
                        null,
                    ),
                ),
            )
            val blockedState = resolvedState.copy(blockedEditions = setOf(edition.id))
            val continuationItems = mapOf(item.id to listOf(ContentContinuationItem(item, 20L, "Item", 1L)))
            var snapshot = ContentContinuationSnapshot(
                scope,
                edition,
                10L,
                1L,
                blockedState,
                emptyMap(),
                continuationItems,
                catalogUnadmitted = false,
                owner = "owner",
            )
            val revisions = MutableStateFlow(
                ContentContinuationRevision(scope, 0, 0, 0, true, false, 1, null, null, null, null),
            )
            val repo = mockk<SyncPersistence>(relaxed = true)
            every { repo.scope } returns scope
            ContentSessions.provider = object : ContentSyncProvider {
                override suspend fun target(stack: Stack, editionId: Long, itemId: Long): ContentSyncTarget =
                    ContentSyncTarget(repo, edition, item.takeIf { itemId != -1L })

                override fun historyIntentOwner(stack: Stack): String = "owner"
                override fun continuationChanges(stack: Stack) = revisions
                override suspend fun captureContinuation(
                    stack: Stack,
                    editionId: Long,
                    isCurrent: () -> Boolean,
                ) = snapshot

                override suspend fun capture(
                    stack: Stack,
                    editionId: Long,
                    itemIds: List<Long>,
                    isCurrent: () -> Boolean,
                ): ContentSessionBatchTarget = ContentSessionBatchTarget(
                    repo,
                    ContentSessionCapture(
                        scope = scope,
                        edition = edition,
                        items = itemIds.associateWith { if (it == -1L) null else item },
                        state = snapshot.state,
                    ),
                )
            }

            if (stack == Stack.MANGA) {
                val model = harness.fixture.manga(harness.holder)
                val conflicted = withTimeout(5_000) {
                    model.state.first { it is MangaScreenModel.State.Success && it.hasSyncConflict }
                } as MangaScreenModel.State.Success
                conflicted.hasSyncConflict shouldBe true
                conflicted.continueTargetAvailable shouldBe false

                snapshot = snapshot.copy(state = resolvedState)
                revisions.value = revisions.value.copy(causalRevision = 1)
                val cleared = withTimeout(5_000) {
                    model.state.first {
                        it is MangaScreenModel.State.Success &&
                            !it.hasSyncConflict &&
                            it.continueTargetAvailable == true
                    }
                } as MangaScreenModel.State.Success
                cleared.hasSyncConflict shouldBe false
            } else {
                val model = harness.fixture.anime(harness.holder)
                val conflicted = withTimeout(5_000) {
                    model.state.first { it is AnimeScreenModel.State.Success && it.hasSyncConflict }
                } as AnimeScreenModel.State.Success
                conflicted.hasSyncConflict shouldBe true
                conflicted.continueTargetAvailable shouldBe false

                snapshot = snapshot.copy(state = resolvedState)
                revisions.value = revisions.value.copy(causalRevision = 1)
                val cleared = withTimeout(5_000) {
                    model.state.first {
                        it is AnimeScreenModel.State.Success &&
                            !it.hasSyncConflict &&
                            it.continueTargetAvailable == true
                    }
                } as AnimeScreenModel.State.Success
                cleared.hasSyncConflict shouldBe false
            }
        }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `same context refresh keeps readiness and bookmark waits for initial readiness and clears selection`(
        stack: Stack,
    ) = withHarness(stack) { harness ->
        val releaseInitialCapture = CompletableDeferred<Unit>()
        val initialCaptureStarted = CompletableDeferred<Unit>()
        val secondCaptureStarted = CompletableDeferred<Unit>()
        val releaseSecondCapture = CompletableDeferred<Unit>()
        var captureCount = 0

        ContentSessions.provider = object : ContentSyncProvider {
            override suspend fun target(stack: Stack, editionId: Long, itemId: Long): ContentSyncTarget? = null
            override suspend fun permitsLocalContent(stack: Stack, editionId: Long, itemId: Long): Boolean = true
            override suspend fun capture(
                stack: Stack,
                editionId: Long,
                itemIds: List<Long>,
                isCurrent: () -> Boolean,
            ): ContentSessionBatchTarget? {
                captureCount++
                if (captureCount == 1) {
                    initialCaptureStarted.complete(Unit)
                    releaseInitialCapture.await()
                } else if (captureCount == 2) {
                    secondCaptureStarted.complete(Unit)
                    releaseSecondCapture.await()
                }
                return null
            }
        }

        val bookmarkWritten = CompletableDeferred<Unit>()
        if (stack == Stack.MANGA) {
            coEvery { harness.fixture.updateChapter.await(any()) } coAnswers {
                bookmarkWritten.complete(Unit)
                true
            }
            val model = harness.fixture.manga(harness.holder)
            val shown = withTimeout(5_000) { model.state.first { it is MangaScreenModel.State.Success } }
                as MangaScreenModel.State.Success
            withTimeout(5_000) { initialCaptureStarted.await() }

            model.toggleSelection(shown.chapters.single(), true, userSelected = true, fromLongPress = true)
            (model.state.value as MangaScreenModel.State.Success).isAnySelected shouldBe true
            model.bookmarkChapters(listOf(harness.fixture.chapter), true, shown.contentSessions)
            (model.state.value as MangaScreenModel.State.Success).isAnySelected shouldBe false

            releaseInitialCapture.complete(Unit)
            withTimeout(5_000) { bookmarkWritten.await() }
            withTimeout(5_000) { while (!model.permitsContentDecision()) delay(10) }

            // Re-emitting rows for the same title keeps readiness true while the refresh capture runs.
            harness.fixture.mangaRows.value = harness.fixture.mangaRows.value.let { (title, chapters) ->
                title.copy(title = "Refreshed") to chapters.map { it.copy(name = "Chapter refreshed") }
            }
            withTimeout(5_000) { secondCaptureStarted.await() }
            model.permitsContentDecision() shouldBe true
            releaseSecondCapture.complete(Unit)
        } else {
            coEvery { harness.fixture.updateEpisode.await(any()) } coAnswers {
                bookmarkWritten.complete(Unit)
                true
            }
            val model = harness.fixture.anime(harness.holder)
            val shown = withTimeout(5_000) { model.state.first { it is AnimeScreenModel.State.Success } }
                as AnimeScreenModel.State.Success
            withTimeout(5_000) { initialCaptureStarted.await() }

            model.toggleSelection(shown.episodes.single(), true, userSelected = true, fromLongPress = true)
            (model.state.value as AnimeScreenModel.State.Success).isAnySelected shouldBe true
            model.bookmarkEpisodes(listOf(harness.fixture.episode), true, shown.contentSessions)
            (model.state.value as AnimeScreenModel.State.Success).isAnySelected shouldBe false

            releaseInitialCapture.complete(Unit)
            withTimeout(5_000) { bookmarkWritten.await() }
            withTimeout(5_000) { while (!model.permitsContentDecision()) delay(10) }

            // Verify filler mark also clears selection bar.
            val current = model.state.value as AnimeScreenModel.State.Success
            model.toggleSelection(current.episodes.single(), true, userSelected = true, fromLongPress = true)
            (model.state.value as AnimeScreenModel.State.Success).isAnySelected shouldBe true
            model.fillermarkEpisodes(listOf(harness.fixture.episode), true, current.contentSessions)
            (model.state.value as AnimeScreenModel.State.Success).isAnySelected shouldBe false

            // Re-emitting rows for the same title keeps readiness true while the refresh capture runs.
            harness.fixture.animeRows.value = harness.fixture.animeRows.value.let { (title, episodes, seasons) ->
                Triple(
                    title.copy(anime = title.anime.copy(title = "Refreshed")),
                    episodes.map { it.copy(name = "Episode refreshed") },
                    seasons,
                )
            }
            withTimeout(5_000) { secondCaptureStarted.await() }
            model.permitsContentDecision() shouldBe true
            releaseSecondCapture.complete(Unit)
        }

        verify(exactly = 0) { any<Context>().toast(any<StringResource>(), any(), any()) }
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `disposing detail screen finishes accepted write before closing sessions`(stack: Stack) =
        withHarness(stack) { harness ->
            ContentSessions.provider = null
            val writeStarted = CompletableDeferred<Unit>()
            val allowWriteToFinish = CompletableDeferred<Unit>()
            val writeCompleted = CompletableDeferred<Unit>()
            val closedDuringWrite = AtomicBoolean(false)
            val session = mockk<ContentSession>(relaxed = true)
            val closed = AtomicBoolean(false)
            every { session.isPrivate } returns false
            every { session.isCurrentContext } answers { !closed.get() }
            every { session.close() } answers { closed.set(true) }
            coEvery { session.bookmark(true) } coAnswers {
                writeStarted.complete(Unit)
                allowWriteToFinish.await()
                closedDuringWrite.set(closed.get())
                writeCompleted.complete(Unit)
                true
            }

            if (stack == Stack.MANGA) {
                val model = harness.fixture.manga(harness.holder)
                withTimeout(5_000) { while (!model.permitsContentDecision()) delay(10) }
                model.bookmarkChapters(listOf(harness.fixture.chapter), true, mapOf(20L to session))
            } else {
                val model = harness.fixture.anime(harness.holder)
                withTimeout(5_000) { while (!model.permitsContentDecision()) delay(10) }
                model.bookmarkEpisodes(listOf(harness.fixture.episode), true, mapOf(20L to session))
            }

            withTimeout(5_000) { writeStarted.await() }
            // Simulate user navigating away immediately after tapping Bookmark.
            disposeAndJoinScreenModels(harness.holder)
            allowWriteToFinish.complete(Unit)
            withTimeout(5_000) { writeCompleted.await() }

            closedDuringWrite.get() shouldBe false
            coVerify(exactly = 1) { session.bookmark(true) }
        }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `transient capture failure retries without permanently closing mutations`(stack: Stack) =
        withHarness(stack) { harness ->
            val attempts = AtomicInteger(0)
            ContentSessions.provider = object : ContentSyncProvider {
                override suspend fun target(stack: Stack, editionId: Long, itemId: Long): ContentSyncTarget? = null
                override suspend fun permitsLocalContent(stack: Stack, editionId: Long, itemId: Long): Boolean = true
                override suspend fun capture(
                    stack: Stack,
                    editionId: Long,
                    itemIds: List<Long>,
                    isCurrent: () -> Boolean,
                ): ContentSessionBatchTarget? {
                    if (attempts.incrementAndGet() == 1) {
                        throw IllegalStateException("Library selection changed since observation")
                    }
                    return null
                }
            }

            if (stack == Stack.MANGA) {
                val model = harness.fixture.manga(harness.holder)
                withTimeout(5_000) { while (!model.permitsContentDecision()) delay(10) }
                model.permitsContentDecision() shouldBe true
            } else {
                val model = harness.fixture.anime(harness.holder)
                withTimeout(5_000) { while (!model.permitsContentDecision()) delay(10) }
                model.permitsContentDecision() shouldBe true
            }

            attempts.get() shouldBe 2
            verify(exactly = 0) { any<Context>().toast(any<StringResource>(), any(), any()) }
        }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `provider swap while open re-observes sessions without closing mutations`(stack: Stack) =
        withHarness(stack) { harness ->
            ContentSessions.provider = object : ContentSyncProvider {
                override suspend fun target(stack: Stack, editionId: Long, itemId: Long): ContentSyncTarget? = null
                override suspend fun permitsLocalContent(stack: Stack, editionId: Long, itemId: Long): Boolean = true
            }

            val model = if (stack == Stack.MANGA) {
                harness.fixture.manga(harness.holder)
            } else {
                harness.fixture.anime(harness.holder)
            }
            fun ready() = when (model) {
                is MangaScreenModel -> model.permitsContentDecision()
                is AnimeScreenModel -> model.permitsContentDecision()
                else -> false
            }
            withTimeout(5_000) { while (!ready()) delay(10) }

            val swappedCaptures = AtomicInteger(0)
            ContentSessions.provider = object : ContentSyncProvider {
                override suspend fun target(stack: Stack, editionId: Long, itemId: Long): ContentSyncTarget? = null
                override suspend fun permitsLocalContent(stack: Stack, editionId: Long, itemId: Long): Boolean = true
                override suspend fun capture(
                    stack: Stack,
                    editionId: Long,
                    itemIds: List<Long>,
                    isCurrent: () -> Boolean,
                ): ContentSessionBatchTarget? {
                    swappedCaptures.incrementAndGet()
                    return null
                }
            }

            withTimeout(5_000) { while (swappedCaptures.get() == 0 || !ready()) delay(10) }
            ready() shouldBe true
            verify(exactly = 0) { any<Context>().toast(any<StringResource>(), any(), any()) }
        }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `remote continuation revision refreshes parent session without reopening`(stack: Stack) =
        withHarness(stack) { harness ->
            val scope = SyncScope("collection", "epoch", "writer")
            val revisions = MutableStateFlow(
                ContentContinuationRevision(scope, 0, 0, 0, true, false, 1, null, null, null, null),
            )
            val capturedBatches = CopyOnWriteArrayList<List<Long>>()
            ContentSessions.provider = object : ContentSyncProvider {
                override suspend fun target(stack: Stack, editionId: Long, itemId: Long): ContentSyncTarget? = null
                override suspend fun permitsLocalContent(stack: Stack, editionId: Long, itemId: Long): Boolean = true
                override fun continuationChanges(stack: Stack) = revisions
                override suspend fun capture(
                    stack: Stack,
                    editionId: Long,
                    itemIds: List<Long>,
                    isCurrent: () -> Boolean,
                ): ContentSessionBatchTarget? {
                    capturedBatches.add(itemIds)
                    return null
                }
            }

            val model = if (stack == Stack.MANGA) {
                harness.fixture.manga(harness.holder)
            } else {
                harness.fixture.anime(harness.holder)
            }
            fun ready() = when (model) {
                is MangaScreenModel -> model.permitsContentDecision()
                is AnimeScreenModel -> model.permitsContentDecision()
                else -> false
            }
            withTimeout(5_000) { while (capturedBatches.isEmpty() || !ready()) delay(10) }
            (-1L in capturedBatches[0]) shouldBe true

            revisions.value = revisions.value.copy(causalRevision = 1)
            withTimeout(5_000) { while (capturedBatches.size < 2 || !ready()) delay(10) }
            (-1L in capturedBatches[1]) shouldBe true
        }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `open public detail screen stays mutable after remote sync aligns item url`(stack: Stack) =
        withHarness(stack) { harness ->
            val scope = SyncScope("collection", "epoch", "writer")
            val edition = EditionKey(scope.collectionId, stack, 1L, "/title")
            val initialUrl = if (stack == Stack.MANGA) "/chapter" else "/episode"
            val alignedUrl = "$initialUrl/"
            var currentItem = ItemKey(edition.id, initialUrl)
            val cycle = CycleRef("ed-cycle", "item-cycle")
            fun stateFor(item: ItemKey) = SyncReducer.reduce(emptyList()).copy(
                editionCycles = mapOf(edition.id to cycle.editionCycleId),
                itemCycles = mapOf(item.id to cycle),
            )
            val revisions = MutableStateFlow(
                ContentContinuationRevision(scope, 0, 0, 0, true, false, 1, null, null, null, null),
            )
            val authored = CopyOnWriteArrayList<aniyomi.domain.sync.causal.SyncCommand>()
            val alignedCaptures = AtomicInteger(0)
            val repo = mockk<SyncPersistence>(relaxed = true)
            every { repo.scope } returns scope
            coEvery { repo.authorBatch(any(), any()) } answers {
                val commands = firstArg<List<aniyomi.domain.sync.causal.SyncCommand>>()
                authored.addAll(commands)
                emptyList()
            }
            ContentSessions.provider = object : ContentSyncProvider {
                override suspend fun target(stack: Stack, editionId: Long, itemId: Long): ContentSyncTarget =
                    ContentSyncTarget(repo, edition, currentItem.takeIf { itemId != -1L })

                override fun historyIntentOwner(stack: Stack): String = "owner"
                override fun continuationChanges(stack: Stack) = revisions
                override suspend fun capture(
                    stack: Stack,
                    editionId: Long,
                    itemIds: List<Long>,
                    isCurrent: () -> Boolean,
                ): ContentSessionBatchTarget {
                    val activeItem = currentItem
                    if (activeItem.url == alignedUrl) alignedCaptures.incrementAndGet()
                    return ContentSessionBatchTarget(
                        repo,
                        ContentSessionCapture(
                            scope = scope,
                            edition = edition,
                            items = itemIds.associateWith { if (it == -1L) null else activeItem },
                            state = stateFor(activeItem),
                        ),
                    )
                }
            }

            if (stack == Stack.MANGA) {
                val model = harness.fixture.manga(harness.holder)
                withTimeout(5_000) {
                    model.state.first {
                        it is MangaScreenModel.State.Success &&
                            it.chapters.single().contentSession != null &&
                            model.permitsContentDecision()
                    }
                }
                // Simulate remote sync aligning trailing slash and updating bookmark on the open screen.
                currentItem = ItemKey(edition.id, alignedUrl)
                val syncedChapter = harness.fixture.chapter.copy(url = alignedUrl, bookmark = true)
                harness.fixture.mangaRows.value = harness.fixture.mangaRows.value.first to listOf(syncedChapter)
                withTimeout(5_000) {
                    model.state.first {
                        alignedCaptures.get() > 0 &&
                            it is MangaScreenModel.State.Success &&
                            it.chapters.single().chapter.url == alignedUrl &&
                            it.chapters.single().contentSession?.matchesObservedItem(
                                Stack.MANGA,
                                1L,
                                "/title",
                                alignedUrl,
                            ) == true &&
                            model.permitsContentDecision()
                    }
                }
                val capturesBeforeRevision = alignedCaptures.get()
                revisions.value = revisions.value.copy(causalRevision = 1)
                val refreshed = withTimeout(5_000) {
                    model.state.first {
                        alignedCaptures.get() > capturesBeforeRevision &&
                            it is MangaScreenModel.State.Success &&
                            it.chapters.single().chapter.url == alignedUrl &&
                            it.chapters.single().contentSession?.matchesObservedItem(
                                Stack.MANGA,
                                1L,
                                "/title",
                                alignedUrl,
                            ) == true &&
                            model.permitsContentDecision()
                    }
                } as MangaScreenModel.State.Success

                model.bookmarkChapters(listOf(refreshed.chapters.single().chapter), false)
                model.markChaptersRead(listOf(refreshed.chapters.single().chapter), true)
                withTimeout(5_000) { while (authored.size < 2) delay(10) }
                model.permitsContentDecision() shouldBe true
            } else {
                val model = harness.fixture.anime(harness.holder)
                withTimeout(5_000) {
                    model.state.first {
                        it is AnimeScreenModel.State.Success &&
                            it.episodes.single().contentSession != null &&
                            model.permitsContentDecision()
                    }
                }
                // Simulate remote sync aligning trailing slash and updating bookmark on the open screen.
                currentItem = ItemKey(edition.id, alignedUrl)
                val syncedEpisode = harness.fixture.episode.copy(url = alignedUrl, bookmark = true)
                val prev = harness.fixture.animeRows.value
                harness.fixture.animeRows.value = Triple(prev.first, listOf(syncedEpisode), prev.third)
                withTimeout(5_000) {
                    model.state.first {
                        alignedCaptures.get() > 0 &&
                            it is AnimeScreenModel.State.Success &&
                            it.episodes.single().episode.url == alignedUrl &&
                            it.episodes.single().contentSession?.matchesObservedItem(
                                Stack.ANIME,
                                1L,
                                "/title",
                                alignedUrl,
                            ) == true &&
                            model.permitsContentDecision()
                    }
                }
                val capturesBeforeRevision = alignedCaptures.get()
                revisions.value = revisions.value.copy(causalRevision = 1)
                val refreshed = withTimeout(5_000) {
                    model.state.first {
                        alignedCaptures.get() > capturesBeforeRevision &&
                            it is AnimeScreenModel.State.Success &&
                            it.episodes.single().episode.url == alignedUrl &&
                            it.episodes.single().contentSession?.matchesObservedItem(
                                Stack.ANIME,
                                1L,
                                "/title",
                                alignedUrl,
                            ) == true &&
                            model.permitsContentDecision()
                    }
                } as AnimeScreenModel.State.Success

                model.bookmarkEpisodes(listOf(refreshed.episodes.single().episode), false)
                model.markEpisodesSeen(listOf(refreshed.episodes.single().episode), true)
                withTimeout(5_000) { while (authored.size < 2) delay(10) }
                model.permitsContentDecision() shouldBe true
            }
            verify(exactly = 0) { any<Context>().toast(any<StringResource>(), any(), any()) }
            verify(exactly = 0) { any<Context>().toast(any<String>(), any(), any()) }
        }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `change category commit emits zero reopen toasts when reactive collectors fire immediately`(stack: Stack) =
        withHarness(stack) { harness ->
            val scope = SyncScope("collection", "epoch", "writer")
            val edition = EditionKey(scope.collectionId, stack, 1L, "/title")
            val itemUrl = if (stack == Stack.MANGA) "/chapter" else "/episode"
            val item = ItemKey(edition.id, itemUrl)
            val categoryStableId = "cat-2"
            val category = Category(id = 2L, name = "Action", order = 0L, flags = 0L, hidden = false)
            val bindings: Map<String, Long?> = mapOf(categoryStableId to category.id)
            var currentOps = listOf(
                Operation(
                    scope.collectionId,
                    stack,
                    scope.dataEpoch,
                    scope.deviceId,
                    1L,
                    "op-ed",
                    DeclareEdition(edition, "Local title", "Source"),
                ),
                Operation(
                    scope.collectionId,
                    stack,
                    scope.dataEpoch,
                    scope.deviceId,
                    2L,
                    "op-item",
                    DeclareItem(item, "Item"),
                    context = mapOf(scope.deviceId to 1L),
                ),
                Operation(
                    scope.collectionId,
                    stack,
                    scope.dataEpoch,
                    scope.deviceId,
                    3L,
                    "op-cat",
                    CreateCategory(categoryStableId, category.name),
                    context = mapOf(scope.deviceId to 2L),
                ),
            )
            var currentState = SyncReducer.reduce(currentOps)
            val nextSequence = AtomicLong(4L)
            val revisions = MutableStateFlow(
                ContentContinuationRevision(scope, 0, 0, 0, true, false, 1, null, null, null, null),
            )
            val reactiveRefreshDuringCommit = CompletableDeferred<Unit>()
            val postCommitRefresh = CompletableDeferred<Unit>()
            val commitCompleted = CompletableDeferred<Unit>()
            val repo = mockk<SyncPersistence>(relaxed = true)
            every { repo.scope } returns scope
            every { repo.organizationStack } returns stack
            coEvery { repo.categoryBindings() } returns bindings
            coEvery { repo.state() } answers { currentState }
            coEvery { repo.reviewedBackupStates(any()) } answers {
                firstArg<Set<EditionKey>>().associate { it.id to currentState }
            }
            coEvery { repo.captureSecondaryContent(any(), any()) } coAnswers {
                val editions = firstArg<Set<EditionKey>>()
                SecondaryContentSnapshots(scope, editions.associate { it.id to currentState }, bindings, currentState)
            }
            coEvery { repo.authorOrganizationBatch(any(), any(), any(), any()) } coAnswers {
                val commands = firstArg<List<SyncCommand>>()
                val isCurrent = arg<() -> Boolean>(3)
                check(isCurrent()) { "Commit guard expired before write" }
                val authoredOps = commands.map { cmd ->
                    val seq = nextSequence.getAndIncrement()
                    Operation(
                        collectionId = scope.collectionId,
                        stack = stack,
                        dataEpoch = scope.dataEpoch,
                        deviceId = scope.deviceId,
                        sequence = seq,
                        operationId = cmd.operationId,
                        payload = cmd.payload,
                        context = mapOf(scope.deviceId to seq - 1L),
                        basis = cmd.basis,
                    )
                }
                currentOps = currentOps + authoredOps
                currentState = SyncReducer.reduce(currentOps)
                revisions.value = revisions.value.copy(causalRevision = 1)
                withTimeout(5_000) { reactiveRefreshDuringCommit.await() }
                delay(50)
                check(isCurrent()) { "Commit guard expired while reactive collectors refreshed" }
                commitCompleted.complete(Unit)
                authoredOps.map { StoredOperation.create(it) }
            }
            ContentSessions.provider = object : ContentSyncProvider {
                override suspend fun target(stack: Stack, editionId: Long, itemId: Long): ContentSyncTarget =
                    ContentSyncTarget(repo, edition, item.takeIf { itemId != -1L })

                override suspend fun organizationTarget(stack: Stack): SyncPersistence = repo
                override fun historyIntentOwner(stack: Stack): String = "owner"
                override fun continuationChanges(stack: Stack) = revisions
                override suspend fun capture(
                    stack: Stack,
                    editionId: Long,
                    itemIds: List<Long>,
                    isCurrent: () -> Boolean,
                ): ContentSessionBatchTarget {
                    val rev = revisions.value.causalRevision
                    if (rev == 1L) reactiveRefreshDuringCommit.complete(Unit)
                    if (rev >= 2L) postCommitRefresh.complete(Unit)
                    return ContentSessionBatchTarget(
                        repo,
                        ContentSessionCapture(
                            scope = scope,
                            edition = edition,
                            items = itemIds.associateWith { if (it == -1L) null else item },
                            state = currentState,
                            categoryBindings = bindings,
                        ),
                    )
                }
            }
            harness.fixture.membershipWriterFactory = {
                object : SecondaryContentWriter {
                    override suspend fun write(
                        mutations: List<aniyomi.domain.sync.causal.SecondaryContentMutation>,
                        isCurrent: () -> Boolean,
                    ) = Unit

                    override suspend fun validateMembershipParent(
                        identity: aniyomi.domain.sync.causal.SecondaryContentIdentity,
                        expectedBinding: aniyomi.domain.sync.causal.LocalMembershipParentBinding?,
                        isCurrent: () -> Boolean,
                    ) = Unit
                }
            }
            coEvery { harness.fixture.mangaCategories.await() } returns listOf(category)
            coEvery { harness.fixture.mangaCategories.await(10L) } returns emptyList()
            coEvery { harness.fixture.animeCategories.await() } returns listOf(category)
            coEvery { harness.fixture.animeCategories.await(10L) } returns emptyList()

            if (stack == Stack.MANGA) {
                val model = harness.fixture.manga(harness.holder)
                withTimeout(5_000) { while (!model.permitsContentDecision()) delay(10) }
                model.showChangeCategoryDialog()
                val shown = withTimeout(5_000) {
                    model.state.first {
                        it is MangaScreenModel.State.Success && it.dialog is MangaScreenModel.Dialog.ChangeCategory
                    }
                } as MangaScreenModel.State.Success
                val dialog = shown.dialog as MangaScreenModel.Dialog.ChangeCategory
                model.dismissDialog()
                model.moveMangaToCategoriesAndAddToLibrary(dialog.manga, listOf(category.id), dialog.decision)
                withTimeout(5_000) { commitCompleted.await() }
                revisions.value = revisions.value.copy(causalRevision = 2)
                withTimeout(5_000) { postCommitRefresh.await() }
                delay(50)
                model.permitsContentDecision() shouldBe true
            } else {
                val model = harness.fixture.anime(harness.holder)
                withTimeout(5_000) { while (!model.permitsContentDecision()) delay(10) }
                model.showChangeCategoryDialog()
                val shown = withTimeout(5_000) {
                    model.state.first {
                        it is AnimeScreenModel.State.Success && it.dialog is AnimeScreenModel.Dialog.ChangeCategory
                    }
                } as AnimeScreenModel.State.Success
                val dialog = shown.dialog as AnimeScreenModel.Dialog.ChangeCategory
                model.dismissDialog()
                model.moveAnimeToCategoriesAndAddToLibrary(dialog.anime, listOf(category.id), dialog.decision)
                withTimeout(5_000) { commitCompleted.await() }
                revisions.value = revisions.value.copy(causalRevision = 2)
                withTimeout(5_000) { postCommitRefresh.await() }
                delay(50)
                model.permitsContentDecision() shouldBe true
            }

            verify(exactly = 0) {
                any<Context>().toast(AYMR.strings.content_session_reopen_required, any(), any())
            }
            verify(exactly = 0) { any<Context>().toast(any<StringResource>(), any(), any()) }
            verify(exactly = 0) { any<Context>().toast(any<String>(), any(), any()) }
        }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `missing observed item session without sync conflict emits refresh toast instead of conflict toast`(
        stack: Stack,
    ) = withHarness(stack) { harness ->
        val scope = SyncScope("collection", "epoch", "writer")
        val edition = EditionKey(scope.collectionId, stack, 1L, "/title")
        val cleanState = SyncReducer.reduce(
            listOf(
                Operation(
                    scope.collectionId,
                    stack,
                    scope.dataEpoch,
                    scope.deviceId,
                    1L,
                    "op-ed",
                    DeclareEdition(edition, "Local title", "Source"),
                ),
            ),
        )
        val repo = mockk<SyncPersistence>(relaxed = true)
        every { repo.scope } returns scope
        coEvery { repo.reviewedBackupStates(any()) } returns mapOf(edition.id to cleanState)
        val toasted = CompletableDeferred<StringResource>()
        every { any<Context>().toast(any<StringResource>(), any(), any()) } answers {
            toasted.complete(secondArg())
            mockk()
        }
        ContentSessions.provider = object : ContentSyncProvider {
            override suspend fun target(stack: Stack, editionId: Long, itemId: Long): ContentSyncTarget? =
                if (itemId == -1L) ContentSyncTarget(repo, edition, null) else null

            override fun historyIntentOwner(stack: Stack): String = "owner"
            override suspend fun capture(
                stack: Stack,
                editionId: Long,
                itemIds: List<Long>,
                isCurrent: () -> Boolean,
            ): ContentSessionBatchTarget = ContentSessionBatchTarget(
                repo,
                ContentSessionCapture(
                    scope = scope,
                    edition = edition,
                    items = itemIds.associateWith { null },
                    state = cleanState,
                ),
            )
        }

        if (stack == Stack.MANGA) {
            val model = harness.fixture.manga(harness.holder)
            withTimeout(5_000) { while (!model.permitsContentDecision()) delay(10) }
            model.bookmarkChapters(listOf(harness.fixture.chapter), true, emptyMap())
        } else {
            val model = harness.fixture.anime(harness.holder)
            withTimeout(5_000) { while (!model.permitsContentDecision()) delay(10) }
            model.bookmarkEpisodes(listOf(harness.fixture.episode), true, emptyMap())
        }

        val resource = withTimeout(5_000) { toasted.await() }
        resource shouldBe AYMR.strings.content_session_refresh_required
        verify(exactly = 0) {
            any<Context>().toast(AYMR.strings.content_session_conflict_requires_resolution, any(), any())
        }
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `bulk detail completion and mark actions commit in a single batch transaction`(stack: Stack) =
        withHarness(stack) { harness ->
            val scope = SyncScope("collection", "epoch", "writer")
            val edition = EditionKey(scope.collectionId, stack, 1L, "/title")
            val itemPrefix = if (stack == Stack.MANGA) "/chapter" else "/episode"
            val itemIds = listOf(20L, 21L, 22L, 23L, 24L)
            val itemKeys = itemIds.associateWith { id -> ItemKey(edition.id, "$itemPrefix-$id") }
            val nextSeq = AtomicLong(1L)
            val ops = CopyOnWriteArrayList<Operation>()
            fun appendOp(
                operationId: String,
                payload: aniyomi.domain.sync.causal.Payload,
                basis: Set<String> = emptySet(),
            ): StoredOperation {
                val seq = nextSeq.getAndIncrement()
                val context = if (seq == 1L) emptyMap() else mapOf(scope.deviceId to seq - 1)
                val operation = Operation(
                    scope.collectionId,
                    stack,
                    scope.dataEpoch,
                    scope.deviceId,
                    seq,
                    operationId,
                    payload,
                    context = context,
                    basis = basis,
                )
                ops.add(operation)
                return StoredOperation.create(operation)
            }
            appendOp("op-ed", DeclareEdition(edition, "Local title", "Source"))
            itemKeys.forEach { (id, key) ->
                appendOp("op-item-$id", DeclareItem(key, "Item $id"))
            }
            val authorBatches = CopyOnWriteArrayList<List<SyncCommand>>()
            val repo = mockk<SyncPersistence>(relaxed = true)
            every { repo.scope } returns scope
            coEvery { repo.state() } answers { SyncReducer.reduce(ops) }
            coEvery { repo.reviewedBackupStates(any()) } answers {
                mapOf(edition.id to SyncReducer.reduce(ops))
            }
            coEvery { repo.authorBatch(any(), any()) } answers {
                val commands = firstArg<List<SyncCommand>>()
                val stored = commands.map { command ->
                    appendOp(command.operationId, command.payload, command.basis)
                }
                authorBatches.add(commands)
                stored
            }
            ContentSessions.provider = object : ContentSyncProvider {
                override suspend fun target(stack: Stack, editionId: Long, itemId: Long): ContentSyncTarget =
                    ContentSyncTarget(repo, edition, itemKeys[itemId])

                override fun historyIntentOwner(stack: Stack): String = "owner"
                override suspend fun capture(
                    stack: Stack,
                    editionId: Long,
                    itemIds: List<Long>,
                    isCurrent: () -> Boolean,
                ): ContentSessionBatchTarget = ContentSessionBatchTarget(
                    repo,
                    ContentSessionCapture(
                        scope = scope,
                        edition = edition,
                        items = itemIds.associateWith { id -> if (id == -1L) null else itemKeys[id] },
                        state = SyncReducer.reduce(ops),
                    ),
                )
            }

            if (stack == Stack.MANGA) {
                val model = harness.fixture.manga(harness.holder)
                val chapters = itemIds.map { id ->
                    harness.fixture.chapter.copy(id = id, url = "$itemPrefix-$id", name = "Chapter $id")
                }
                harness.fixture.mangaRows.value = harness.fixture.mangaRows.value.first to chapters
                val shown = withTimeout(5_000) {
                    model.state.first {
                        it is MangaScreenModel.State.Success &&
                            it.chapters.size == chapters.size &&
                            it.contentSessions.size == chapters.size &&
                            model.permitsContentDecision()
                    }
                } as MangaScreenModel.State.Success

                model.markChaptersRead(chapters, true, shown.contentSessions)
                withTimeout(5_000) { while (authorBatches.size < 1) delay(10) }
                authorBatches.size shouldBe 1
                authorBatches[0].size shouldBe chapters.size
                authorBatches[0].all {
                    it.payload is SetCompletion && (it.payload as SetCompletion).value
                } shouldBe true

                model.markChaptersRead(chapters, false, shown.contentSessions)
                withTimeout(5_000) { while (authorBatches.size < 2) delay(10) }
                authorBatches.size shouldBe 2
                val unreadBatch = authorBatches[1]
                unreadBatch.count { it.payload is SetCompletion && !(it.payload as SetCompletion).value } shouldBe
                    chapters.size
                val repositions = unreadBatch.filter { it.payload is Reposition }
                repositions.size shouldBe chapters.size
                for (index in 1 until repositions.size) {
                    val prevId = repositions[index - 1].operationId
                    (prevId in (repositions[index].payload as Reposition).continuationBasis) shouldBe true
                }

                model.bookmarkChapters(chapters, true, shown.contentSessions)
                withTimeout(5_000) { while (authorBatches.size < 3) delay(10) }
                authorBatches.size shouldBe 3
                authorBatches[2].size shouldBe chapters.size
                authorBatches[2].all { it.payload is SetBookmark && (it.payload as SetBookmark).value } shouldBe true
            } else {
                val model = harness.fixture.anime(harness.holder)
                val episodes = itemIds.map { id ->
                    harness.fixture.episode.copy(id = id, url = "$itemPrefix-$id", name = "Episode $id")
                }
                val prev = harness.fixture.animeRows.value
                harness.fixture.animeRows.value = Triple(prev.first, episodes, prev.third)
                val shown = withTimeout(5_000) {
                    model.state.first {
                        it is AnimeScreenModel.State.Success &&
                            it.episodes.size == episodes.size &&
                            it.contentSessions.size == episodes.size &&
                            model.permitsContentDecision()
                    }
                } as AnimeScreenModel.State.Success

                model.markEpisodesSeen(episodes, true, shown.contentSessions)
                withTimeout(5_000) { while (authorBatches.size < 1) delay(10) }
                authorBatches.size shouldBe 1
                authorBatches[0].size shouldBe episodes.size
                authorBatches[0].all {
                    it.payload is SetCompletion && (it.payload as SetCompletion).value
                } shouldBe true

                model.markEpisodesSeen(episodes, false, shown.contentSessions)
                withTimeout(5_000) { while (authorBatches.size < 2) delay(10) }
                authorBatches.size shouldBe 2
                val unseenBatch = authorBatches[1]
                unseenBatch.count { it.payload is SetCompletion && !(it.payload as SetCompletion).value } shouldBe
                    episodes.size
                val repositions = unseenBatch.filter { it.payload is Reposition }
                repositions.size shouldBe episodes.size
                for (index in 1 until repositions.size) {
                    val prevId = repositions[index - 1].operationId
                    (prevId in (repositions[index].payload as Reposition).continuationBasis) shouldBe true
                }

                model.bookmarkEpisodes(episodes, true, shown.contentSessions)
                withTimeout(5_000) { while (authorBatches.size < 3) delay(10) }
                authorBatches.size shouldBe 3
                authorBatches[2].size shouldBe episodes.size
                authorBatches[2].all { it.payload is SetBookmark && (it.payload as SetBookmark).value } shouldBe true

                model.fillermarkEpisodes(episodes, true, shown.contentSessions)
                withTimeout(5_000) { while (authorBatches.size < 4) delay(10) }
                authorBatches.size shouldBe 4
                authorBatches[3].size shouldBe episodes.size
                authorBatches[3].all { it.payload is SetFiller && (it.payload as SetFiller).value } shouldBe true
            }

            val reduced = SyncReducer.reduce(ops)
            reduced.registers.values.none { it.conflictId != null } shouldBe true
            verify(exactly = 0) { any<Context>().toast(any<StringResource>(), any(), any()) }
        }

    private class Harness(val holder: String, val fixture: Fixture)

    private fun withHarness(stack: Stack, block: suspend (Harness) -> Unit) = runBlocking<Unit> {
        val mainExecutor = Executors.newSingleThreadExecutor()
        val mainDispatcher = mainExecutor.asCoroutineDispatcher()
        Dispatchers.setMain(mainDispatcher)
        mockkStatic("eu.kanade.tachiyomi.util.system.ToastExtensionsKt")
        mockkStatic("tachiyomi.core.common.i18n.LocalizeKt")
        every { any<Context>().stringResource(any<StringResource>()) } returns "toast"
        every { any<Context>().toast(any<StringResource>(), any(), any()) } returns mockk()
        every { any<Context>().toast(any<String>(), any(), any()) } returns mockk()
        val previousInjekt = Injekt
        Injekt = InjektScope(DefaultRegistrar())
        val previous = ContentSessions.provider
        val holder = "DetailConflictAndWriteQueue-$stack-${UUID.randomUUID()}"
        var fixtureToClose: Fixture? = null
        try {
            val fixture = withContext(Dispatchers.Main) { Fixture() }
            fixtureToClose = fixture
            block(Harness(holder, fixture))
        } finally {
            try {
                withContext(NonCancellable) {
                    withContext(Dispatchers.Main) { fixtureToClose?.close() }
                    try {
                        disposeAndJoinScreenModels(holder)
                    } finally {
                        fixtureToClose?.awaitClosed()
                    }
                }
            } finally {
                ContentSessions.provider = previous
                Injekt = previousInjekt
                unmockkStatic("tachiyomi.core.common.i18n.LocalizeKt")
                unmockkStatic("eu.kanade.tachiyomi.util.system.ToastExtensionsKt")
                Dispatchers.resetMain()
                mainDispatcher.close()
                check(mainExecutor.awaitTermination(5, TimeUnit.SECONDS)) { "Test main thread did not stop" }
            }
        }
    }

    private class Fixture {
        private val modelJobs = mutableListOf<Job>()
        private val context = mockk<Context>(relaxed = true)
        private val owner = object : LifecycleOwner {
            override val lifecycle = LifecycleRegistry.createUnsafe(this).apply {
                currentState = Lifecycle.State.STARTED
            }
        }
        private val lifecycle get() = owner.lifecycle

        fun close() {
            owner.lifecycle.currentState = Lifecycle.State.DESTROYED
        }

        suspend fun awaitClosed() {
            modelJobs.forEach { it.cancelAndJoin() }
            check(modelJobs.all { it.isCompleted }) { "Detail model scope did not stop" }
        }

        private val preferences = object : PreferenceStore by InMemoryPreferenceStore() {
            override fun getStringSet(key: String, defaultValue: Set<String>) =
                InMemoryPreference(key, null, defaultValue)
        }

        init {
            Injekt.addSingleton(BasePreferences(context, preferences))
        }

        val chapter = Chapter.create().copy(id = 20, mangaId = 10, url = "/chapter", name = "Local chapter")
        val episode = Episode.create().copy(id = 20, animeId = 10, url = "/episode", name = "Local episode")
        val readStatus = mockk<SetReadStatus>(relaxed = true)
        val seenStatus = mockk<SetSeenStatus>(relaxed = true)
        val updateChapter = mockk<UpdateChapter>(relaxed = true)
        val updateEpisode = mockk<UpdateEpisode>(relaxed = true)
        val mangaCategories = mockk<GetMangaCategories>()
        val animeCategories = mockk<GetAnimeCategories>()
        var membershipWriterFactory: (() -> SecondaryContentWriter)? = null
        lateinit var mangaRows: MutableStateFlow<Pair<Manga, List<Chapter>>>
        lateinit var animeRows:
            MutableStateFlow<Triple<ObservedAnime, List<Episode>, List<aniyomi.domain.anime.SeasonAnime>>>
        private val downloadChanges = MutableSharedFlow<Unit>()
        private val trackers = mockk<eu.kanade.tachiyomi.data.track.TrackerManager>().also {
            every { it.loggedInTrackersFlow() } returns emptyFlow()
        }

        fun manga(holder: String): MangaScreenModel {
            val title = Manga.create().copy(
                id = 10,
                source = 1,
                url = "/title",
                title = "Local title",
                favorite = true,
                initialized = true,
            )
            val rows = mockk<GetMangaWithChapters>()
            coEvery { rows.awaitManga(10) } returns title
            coEvery { rows.awaitChapters(10, any()) } returns listOf(chapter)
            mangaRows = MutableStateFlow(title to listOf(chapter))
            coEvery { rows.subscribe(10, any()) } returns mangaRows
            val privacy = mockk<GetMangaIncognitoState>()
            every { privacy.await(any()) } returns false
            every { privacy.subscribe(any()) } returns emptyFlow()
            val stubSource = mockk<MangaSource>(relaxed = true)
            val sources = object : MangaSourceManager {
                override val isInitialized: StateFlow<Boolean> = MutableStateFlow(true)
                override val catalogueSources: Flow<List<CatalogueSource>> = emptyFlow()
                override fun get(sourceKey: Long): MangaSource? = stubSource.takeIf { sourceKey == 1L }
                override fun getOrStub(sourceKey: Long): MangaSource = stubSource
                override fun getOnlineSources(): List<HttpSource> = emptyList()
                override fun getCatalogueSources(): List<CatalogueSource> = emptyList()
                override fun getStubSources(): List<StubMangaSource> = emptyList()
            }
            val cache = mockk<MangaDownloadCache>()
            every { cache.changes } returns downloadChanges
            val downloads = mockk<MangaDownloadManager>()
            every { downloads.statusFlow() } returns emptyFlow()
            every { downloads.progressFlow() } returns emptyFlow()
            every { downloads.queueState } returns MutableStateFlow(emptyList())
            every { downloads.getQueuedDownloadsByChapterId() } returns emptyMap()
            every { downloads.getDownloadedChapterIds(any(), any()) } returns emptySet()
            val scanlators = mockk<eu.kanade.domain.items.chapter.interactor.GetAvailableScanlators>()
            every { scanlators.subscribe(10) } returns emptyFlow()
            coEvery { scanlators.await(10) } returns emptySet()
            val excluded = mockk<eu.kanade.domain.entries.manga.interactor.GetExcludedScanlators>()
            every { excluded.subscribe(10) } returns emptyFlow()
            coEvery { excluded.await(10) } returns emptySet()
            val requests = mockk<SourceRequestCoordinator>()
            every { requests.mangaRestriction(1) } returns null
            every { requests.observeMangaRestriction(1) } returns emptyFlow()
            val tracks = mockk<tachiyomi.domain.track.manga.interactor.GetMangaTracks>()
            every { tracks.subscribe(10) } returns emptyFlow()
            return ScreenModelStore.getOrPut<MangaScreenModel>(holder, "manga") {
                MangaScreenModel(
                    context, lifecycle, 10, false,
                    libraryPreferences = LibraryPreferences(preferences),
                    trackPreferences = TrackPreferences(preferences),
                    readerPreferences = ReaderPreferences(preferences),
                    trackerManager = trackers, trackChapter = mockk(),
                    downloadManager = downloads, downloadCache = cache,
                    getMangaAndChapters = rows, getDuplicateLibraryManga = mockk(),
                    getAvailableScanlators = scanlators, getExcludedScanlators = excluded,
                    setExcludedScanlators = mockk(), setMangaChapterFlags = mockk(),
                    setMangaDefaultChapterFlags = mockk(), setReadStatus = readStatus,
                    updateChapter = updateChapter, updateManga = mockk(), syncChaptersWithSource = mockk(),
                    getCategories = mangaCategories, getTracks = tracks, addTracks = mockk(),
                    setMangaCategories = mockk(), mangaRepository = mockk(), filterChaptersForDownload = mockk(),
                    sourcePreferences = mockk(), suggestionCoordinator = mockk(), searchFallbackEngine = mockk(),
                    sourceRequests = requests, getIncognitoState = privacy, sourceManager = sources,
                    membershipWriter = membershipWriterFactory ?: { MangaSecondaryContentWriter(Injekt.get()) },
                )
            }.also { modelJobs += requireNotNull(it.screenModelScope.coroutineContext[Job]) }
        }

        fun anime(holder: String): AnimeScreenModel {
            val title = Anime.create().copy(
                id = 10,
                source = 1,
                url = "/title",
                title = "Local title",
                favorite = true,
                initialized = true,
            )
            animeRows = MutableStateFlow(Triple(ObservedAnime(title, 1), listOf(episode), emptyList()))
            val repository = mockk<AnimeRepository>()
            coEvery { repository.getObservedAnimeById(10) } answers { animeRows.value.first }
            coEvery { repository.getAnimeById(10) } answers { animeRows.value.first.anime }
            val rows = mockk<GetAnimeWithEpisodesAndSeasons>()
            coEvery { rows.awaitEpisodes(10) } answers { animeRows.value.second }
            coEvery { rows.awaitSeasons(10) } answers { animeRows.value.third }
            coEvery { rows.subscribe(10) } returns animeRows
            val getEpisodes = mockk<tachiyomi.domain.items.episode.interactor.GetEpisodesByAnimeId>()
            coEvery { getEpisodes.await(10) } answers { animeRows.value.second }
            val privacy = mockk<GetAnimeIncognitoState>()
            every { privacy.await(any()) } returns false
            every { privacy.subscribe(any()) } returns emptyFlow()
            every { privacy.sourceOwnershipChanges } returns emptyFlow()
            val stubSource = mockk<AnimeSource>(relaxed = true)
            val sources = object : AnimeSourceManager {
                override val isInitialized: StateFlow<Boolean> = MutableStateFlow(true)
                override val catalogueSources: Flow<List<AnimeCatalogueSource>> = emptyFlow()
                override fun get(sourceKey: Long): AnimeSource? = stubSource.takeIf { sourceKey == 1L }
                override fun getOrStub(sourceKey: Long): AnimeSource = stubSource
                override fun getOnlineSources(): List<AnimeHttpSource> = emptyList()
                override fun getCatalogueSources(): List<AnimeCatalogueSource> = emptyList()
                override fun getStubSources(): List<StubAnimeSource> = emptyList()
            }
            val cache = mockk<AnimeDownloadCache>()
            every { cache.changes } returns downloadChanges
            val downloads = mockk<AnimeDownloadManager>()
            every { downloads.statusFlow() } returns emptyFlow()
            every { downloads.progressFlow() } returns emptyFlow()
            every { downloads.queueState } returns MutableStateFlow(emptyList())
            every { downloads.getQueuedDownloadsByEpisodeId() } returns emptyMap()
            every { downloads.getDownloadedEpisodeIds(any(), any()) } returns emptySet()
            val tracks = mockk<tachiyomi.domain.track.anime.interactor.GetAnimeTracks>()
            every { tracks.subscribe(10) } returns emptyFlow()
            return ScreenModelStore.getOrPut<AnimeScreenModel>(holder, "anime") {
                AnimeScreenModel(
                    context, lifecycle, 10, false,
                    downloadPreferences = DownloadPreferences(preferences),
                    libraryPreferences = LibraryPreferences(preferences),
                    trackPreferences = TrackPreferences(preferences),
                    playerPreferences = PlayerPreferences(preferences),
                    gesturePreferences = mockk(), torrentPreferences = mockk(),
                    trackerManager = trackers, trackEpisode = mockk(), sourceManager = sources,
                    downloadManager = downloads, downloadCache = cache, getAnimeAndEpisodesAndSeasons = rows,
                    getDuplicateLibraryAnime = mockk(), setAnimeEpisodeFlags = mockk(),
                    setAnimeDefaultEpisodeFlags = mockk(), setSeenStatus = seenStatus,
                    updateEpisode = updateEpisode, updateAnime = mockk(), syncEpisodesWithSource = mockk(),
                    syncSeasonsWithSource = mockk(), getCategories = animeCategories, getTracks = tracks,
                    addTracks = mockk(), setAnimeCategories = mockk(), animeRepository = repository,
                    getEpisodesByAnimeId = getEpisodes, filterEpisodesForDownload = mockk(),
                    torrentServerUtils = mockk(), sourcePreferences = mockk(), getIncognitoState = privacy,
                    suggestionCoordinator = mockk(), searchFallbackEngine = mockk(), setAnimeViewerFlags = mockk(),
                    membershipWriter = membershipWriterFactory ?: { AnimeSecondaryContentWriter(Injekt.get()) },
                )
            }.also { modelJobs += requireNotNull(it.screenModelScope.coroutineContext[Job]) }
        }
    }
}
