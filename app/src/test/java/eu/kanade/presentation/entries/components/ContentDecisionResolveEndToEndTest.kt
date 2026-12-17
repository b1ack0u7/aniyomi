package eu.kanade.presentation.entries.components

import android.content.Context
import aniyomi.data.sync.causal.AnimeSyncRepository
import aniyomi.data.sync.causal.LibrarySyncBindings
import aniyomi.data.sync.causal.MangaSyncRepository
import aniyomi.domain.sync.causal.ContentSessions
import aniyomi.domain.sync.causal.CycleRef
import aniyomi.domain.sync.causal.DeclareEdition
import aniyomi.domain.sync.causal.DeclareItem
import aniyomi.domain.sync.causal.EditionKey
import aniyomi.domain.sync.causal.Field
import aniyomi.domain.sync.causal.FieldRef
import aniyomi.domain.sync.causal.ImportDecision
import aniyomi.domain.sync.causal.ItemKey
import aniyomi.domain.sync.causal.Operation
import aniyomi.domain.sync.causal.Origin
import aniyomi.domain.sync.causal.Position
import aniyomi.domain.sync.causal.ProgressCycles
import aniyomi.domain.sync.causal.ResolveConflict
import aniyomi.domain.sync.causal.SetBookmark
import aniyomi.domain.sync.causal.Stack
import aniyomi.domain.sync.causal.StoredOperation
import aniyomi.domain.sync.causal.SyncPersistence
import aniyomi.domain.sync.causal.SyncScope
import aniyomi.domain.sync.causal.Value
import aniyomi.domain.sync.causal.identityHash
import dev.icerock.moko.resources.StringResource
import eu.kanade.domain.sync.ContentContinuation
import eu.kanade.domain.sync.ContentContinuationSelection
import eu.kanade.domain.sync.LibrarySyncProvider
import eu.kanade.tachiyomi.data.backup.models.BackupAnime
import eu.kanade.tachiyomi.data.backup.models.BackupChapter
import eu.kanade.tachiyomi.data.backup.models.BackupEpisode
import eu.kanade.tachiyomi.data.backup.models.BackupManga
import eu.kanade.tachiyomi.data.backup.restore.restorers.DuplicateBackupRestoreTest
import eu.kanade.tachiyomi.util.system.toast
import io.kotest.matchers.shouldBe
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkStatic
import io.mockk.unmockkStatic
import io.mockk.verify
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import logcat.LogPriority
import logcat.LogcatLogger
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource
import tachiyomi.core.common.i18n.stringResource

class ContentDecisionResolveEndToEndTest {
    private val originalProvider = ContentSessions.provider

    @AfterEach
    fun cleanup() {
        LogcatLogger.uninstall()
        ContentSessions.provider = originalProvider
        unmockkStatic("eu.kanade.tachiyomi.util.system.ToastExtensionsKt")
        unmockkStatic("tachiyomi.core.common.i18n.LocalizeKt")
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `controls open and confirm resolves multi ImportDecision CONTINUE conflict end to end`(
        stack: Stack,
    ) = runBlocking<Unit> {
        val scope = SyncScope("collection", "epoch", "writer-local")
        val loggedErrors = mutableListOf<String>()
        LogcatLogger.uninstall()
        LogcatLogger.install(
            object : LogcatLogger {
                override fun log(priority: LogPriority, tag: String, message: String) {
                    if (priority >= LogPriority.WARN) loggedErrors += "[$priority/$tag] $message"
                }
            },
        )
        val context = mockk<Context>(relaxed = true)
        mockkStatic("eu.kanade.tachiyomi.util.system.ToastExtensionsKt")
        mockkStatic("tachiyomi.core.common.i18n.LocalizeKt")
        every { context.stringResource(any<StringResource>()) } returns "unavailable"
        every { context.toast(any<String>(), any(), any()) } returns mockk()
        every { context.toast(any<StringResource>(), any(), any()) } returns mockk()

        DuplicateBackupRestoreTest.MangaFixture().use { mangaFixture ->
            DuplicateBackupRestoreTest.AnimeFixture().use { animeFixture ->
                val bindings = LibrarySyncBindings(mangaFixture.handler, animeFixture.handler)
                val parentId: Long
                val boundChildren: List<ContentDecisionChoice>
                val allChildren: List<ContentDecisionChoice>
                val repository: SyncPersistence

                if (stack == Stack.MANGA) {
                    mangaFixture.restorer.restore(
                        BackupManga(
                            source = 7L,
                            url = "/title",
                            title = "Conflicted Title",
                            favorite = true,
                            chapters = listOf(
                                BackupChapter("/ch-1", "Chapter 1"),
                                BackupChapter("/ch-2", "Chapter 2"),
                                BackupChapter("/ch-3", "Chapter 3"),
                                BackupChapter("/ch-4", "Chapter 4"),
                            ),
                        ),
                        emptyList(),
                    )
                    val title = mangaFixture.titles.getMangaByUrlAndSourceId("/title", 7L)!!
                    val chapters = mangaFixture.chapters.getChapterByMangaId(title.id).sortedBy { it.url }
                    parentId = title.id
                    allChildren = chapters.map { ContentDecisionChoice(it.id, it.name, it.url) }
                    boundChildren = allChildren.take(3)
                    repository = MangaSyncRepository(mangaFixture.handler, scope)
                } else {
                    animeFixture.restorer.restore(
                        BackupAnime(
                            source = 7L,
                            url = "/title",
                            title = "Conflicted Title",
                            favorite = true,
                            episodes = listOf(
                                BackupEpisode("/ep-1", "Episode 1"),
                                BackupEpisode("/ep-2", "Episode 2"),
                                BackupEpisode("/ep-3", "Episode 3"),
                                BackupEpisode("/ep-4", "Episode 4"),
                            ),
                        ),
                        emptyList(),
                        parentId = null,
                    )
                    val title = animeFixture.titles.getAnimeByUrlAndSourceId("/title", 7L)!!
                    val episodes = animeFixture.episodes.getEpisodeByAnimeId(title.id).sortedBy { it.url }
                    parentId = title.id
                    allChildren = episodes.map { ContentDecisionChoice(it.id, it.name, it.url) }
                    boundChildren = allChildren.take(3)
                    repository = AnimeSyncRepository(animeFixture.handler, scope)
                }

                val edition = EditionKey(scope.collectionId, stack, 7L, "/title")
                val itemKeys = boundChildren.map { ItemKey(edition.id, it.url) }
                repository.bindEdition(edition, parentId)
                boundChildren.zip(itemKeys).forEach { (choice, key) -> repository.bindItem(key, choice.id) }

                // Deliver remote multi-ImportDecision(CONTINUE) ops from another writer while local writer is at seq 0.
                val remoteWriter = "writer-remote"
                val importSource = identityHash("test-import-source", stack.name)
                var remoteSeq = 0L
                suspend fun deliverRemote(payload: aniyomi.domain.sync.causal.Payload, origin: Origin) {
                    val ctx = if (remoteSeq == 0L) emptyMap() else mapOf(remoteWriter to remoteSeq)
                    remoteSeq++
                    val op = Operation(
                        collectionId = scope.collectionId,
                        stack = stack,
                        dataEpoch = scope.dataEpoch,
                        deviceId = remoteWriter,
                        sequence = remoteSeq,
                        operationId = "remote-$remoteSeq",
                        payload = payload,
                        context = ctx,
                        basis = emptySet(),
                        origin = origin,
                    )
                    repository.receive(StoredOperation.create(op).bytes())
                }

                deliverRemote(DeclareEdition(edition, "Conflicted Title", "Source"), Origin.IMPORT)
                boundChildren.zip(itemKeys).forEach { (choice, key) ->
                    deliverRemote(DeclareItem(key, choice.name), Origin.IMPORT)
                }

                val declaredState = repository.state()
                val editionCycle = declaredState.editionCycles.getValue(edition.id)
                val continueField = FieldRef(Field.CONTINUE, edition.id, cycle = CycleRef(editionCycle, "continue"))
                itemKeys.forEachIndexed { index, key ->
                    val itemCycle = declaredState.itemCycles.getValue(key.id)
                    val posDecision = "pos-$index"
                    val position = if (stack == Stack.MANGA) {
                        Position.Pages(index.toLong() + 2L)
                    } else {
                        Position.Milliseconds((index.toLong() + 1L) * 60_000L, 1_200_000L)
                    }
                    deliverRemote(
                        ImportDecision(
                            importSourceId = importSource,
                            decisionId = posDecision,
                            previewBasis = emptySet(),
                            field = FieldRef(Field.POSITION, edition.id, key.id, cycle = itemCycle),
                            choice = Value.PositionValue(
                                position,
                                ProgressCycles.importBranch(importSource, posDecision),
                            ),
                        ),
                        Origin.IMPORT,
                    )
                    deliverRemote(
                        ImportDecision(
                            importSourceId = importSource,
                            decisionId = "continue-$index",
                            previewBasis = emptySet(),
                            field = continueField,
                            choice = Value.NullableIdValue(key.id),
                        ),
                        Origin.IMPORT,
                    )
                }

                while (!repository.prepareReviewedBackupProjection(128) {}) Unit

                val conflictedState = repository.state()
                (edition.id in conflictedState.blockedEditions) shouldBe true
                val continueRegister = conflictedState.registers.getValue(continueField)
                (continueRegister.conflictId != null) shouldBe true
                continueRegister.candidates.size shouldBe 3

                ContentSessions.provider = LibrarySyncProvider("owner", bindings, mapOf(stack to repository)) { true }

                val beforeContinuation = ContentContinuation.select(stack, parentId, false) { true }
                beforeContinuation shouldBe ContentContinuationSelection.Blocked

                val uiScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
                var savedDraft: String? = null
                val observation = ContentDecisionObservation(
                    scope = scope,
                    ownerHash = "owner-hash",
                    sourceId = 7L,
                    editionUrl = "/title",
                    editionGeneration = 1L,
                    editionCycle = editionCycle,
                    items = allChildren.associate { child ->
                        child.url to ContentDecisionItemObservation(1L, null)
                    },
                )
                val controls = ContentDecisionControls(
                    context = context,
                    scope = uiScope,
                    stack = stack,
                    editionId = parentId,
                    visibleContent = { ContentDecisionPresentation("Conflicted Title", 7L, "/title", allChildren) },
                    readDraft = { savedDraft },
                    writeDraft = { savedDraft = it },
                    readyNow = { true },
                    observeDraft = { _, guard ->
                        check(guard())
                        observation
                    },
                    current = { true },
                )
                try {
                    controls.resolve("Conflicted Title", 7L, "/title", allChildren)
                    withTimeout(5_000) {
                        while (!controls.canProceed) delay(10)
                    }

                    controls.open()
                    withTimeout(5_000) {
                        while (controls.decision == null || controls.busy) delay(10)
                    }

                    val preview = requireNotNull(controls.decision).preview
                    val labels = continuationLabels(preview)
                    labels.size shouldBe 3
                    val chosenValue = Value.NullableIdValue(itemKeys.first().id)
                    controls.selectedField = continueField
                    controls.selectedValue = chosenValue

                    controls.confirm()
                    withTimeout(5_000) {
                        while (controls.mode != null || controls.busy) delay(10)
                    }

                    controls.decision shouldBe null
                    loggedErrors shouldBe emptyList()
                    verify(exactly = 0) { context.toast(any<String>(), any(), any()) }
                    verify(exactly = 0) { context.toast(any<StringResource>(), any(), any()) }

                    val resolvedState = repository.state()
                    (edition.id in resolvedState.blockedEditions) shouldBe false
                    val resolvedRegister = resolvedState.registers.getValue(continueField)
                    resolvedRegister.conflictId shouldBe null
                    resolvedRegister.value shouldBe chosenValue
                    repository.outbox().any { it.operation.payload is ResolveConflict } shouldBe true

                    val afterContinuation = ContentContinuation.select(stack, parentId, false) { true }
                    (afterContinuation is ContentContinuationSelection.Target) shouldBe true
                    (afterContinuation as ContentContinuationSelection.Target).localId shouldBe boundChildren.first().id
                } finally {
                    controls.dispose()
                    uiScope.cancel()
                }
            }
        }
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `resolveAllByOrigin skips ambiguous scopes and resolves remaining scopes without null decision flash`(
        stack: Stack,
    ) = runBlocking<Unit> {
        val scope = SyncScope("collection", "epoch", "writer-local")
        val loggedErrors = mutableListOf<String>()
        LogcatLogger.uninstall()
        LogcatLogger.install(
            object : LogcatLogger {
                override fun log(priority: LogPriority, tag: String, message: String) {
                    if (priority >= LogPriority.WARN) loggedErrors += "[$priority/$tag] $message"
                }
            },
        )
        val context = mockk<Context>(relaxed = true)
        mockkStatic("eu.kanade.tachiyomi.util.system.ToastExtensionsKt")
        mockkStatic("tachiyomi.core.common.i18n.LocalizeKt")
        every { context.stringResource(any<StringResource>()) } returns "unavailable"
        every { context.toast(any<String>(), any(), any()) } returns mockk()
        every { context.toast(any<StringResource>(), any(), any()) } returns mockk()

        DuplicateBackupRestoreTest.MangaFixture().use { mangaFixture ->
            DuplicateBackupRestoreTest.AnimeFixture().use { animeFixture ->
                val bindings = LibrarySyncBindings(mangaFixture.handler, animeFixture.handler)
                val parentId: Long
                val boundChildren: List<ContentDecisionChoice>
                val repository: SyncPersistence

                if (stack == Stack.MANGA) {
                    mangaFixture.restorer.restore(
                        BackupManga(
                            source = 7L,
                            url = "/title",
                            title = "Bulk Title",
                            favorite = true,
                            chapters = listOf(
                                BackupChapter("/ch-1", "Chapter 1"),
                                BackupChapter("/ch-2", "Chapter 2"),
                                BackupChapter("/ch-3", "Chapter 3"),
                            ),
                        ),
                        emptyList(),
                    )
                    val title = mangaFixture.titles.getMangaByUrlAndSourceId("/title", 7L)!!
                    val chapters = mangaFixture.chapters.getChapterByMangaId(title.id).sortedBy { it.url }
                    parentId = title.id
                    boundChildren = chapters.map { ContentDecisionChoice(it.id, it.name, it.url) }
                    repository = MangaSyncRepository(mangaFixture.handler, scope)
                } else {
                    animeFixture.restorer.restore(
                        BackupAnime(
                            source = 7L,
                            url = "/title",
                            title = "Bulk Title",
                            favorite = true,
                            episodes = listOf(
                                BackupEpisode("/ep-1", "Episode 1"),
                                BackupEpisode("/ep-2", "Episode 2"),
                                BackupEpisode("/ep-3", "Episode 3"),
                            ),
                        ),
                        emptyList(),
                        parentId = null,
                    )
                    val title = animeFixture.titles.getAnimeByUrlAndSourceId("/title", 7L)!!
                    val episodes = animeFixture.episodes.getEpisodeByAnimeId(title.id).sortedBy { it.url }
                    parentId = title.id
                    boundChildren = episodes.map { ContentDecisionChoice(it.id, it.name, it.url) }
                    repository = AnimeSyncRepository(animeFixture.handler, scope)
                }

                val edition = EditionKey(scope.collectionId, stack, 7L, "/title")
                val itemKeys = boundChildren.map { ItemKey(edition.id, it.url) }
                repository.bindEdition(edition, parentId)
                boundChildren.zip(itemKeys).forEach { (choice, key) -> repository.bindItem(key, choice.id) }

                val remoteWriter = "writer-remote"
                val importSource = identityHash("test-import-source-bulk", stack.name)
                var remoteSeq = 0L
                suspend fun deliverRemote(payload: aniyomi.domain.sync.causal.Payload, origin: Origin) {
                    val ctx = if (remoteSeq == 0L) emptyMap() else mapOf(remoteWriter to remoteSeq)
                    remoteSeq++
                    val op = Operation(
                        collectionId = scope.collectionId,
                        stack = stack,
                        dataEpoch = scope.dataEpoch,
                        deviceId = remoteWriter,
                        sequence = remoteSeq,
                        operationId = "remote-$remoteSeq",
                        payload = payload,
                        context = ctx,
                        basis = emptySet(),
                        origin = origin,
                    )
                    repository.receive(StoredOperation.create(op).bytes())
                }

                deliverRemote(DeclareEdition(edition, "Bulk Title", "Source"), Origin.IMPORT)
                boundChildren.zip(itemKeys).forEach { (choice, key) ->
                    deliverRemote(DeclareItem(key, choice.name), Origin.IMPORT)
                }

                // Author local bookmark updates first while edition is unblocked.
                repository.author(SetBookmark(edition.id, itemKeys[1].id, true), origin = Origin.LOCAL_PUBLIC)
                repository.author(SetBookmark(edition.id, itemKeys[2].id, true), origin = Origin.LOCAL_PUBLIC)

                // Item 0: ambiguous import-vs-import bookmark conflict (neither local nor remote)
                val bookmark0 = FieldRef(Field.BOOKMARK, edition.id, itemKeys[0].id)
                deliverRemote(
                    ImportDecision(importSource, "bm-0-a", emptySet(), bookmark0, Value.BooleanValue(true)),
                    Origin.IMPORT,
                )
                deliverRemote(
                    ImportDecision(importSource, "bm-0-b", emptySet(), bookmark0, Value.BooleanValue(false)),
                    Origin.IMPORT,
                )

                // Item 1 & Item 2: concurrent remote bookmark updates -> clear local vs remote conflicts
                deliverRemote(SetBookmark(edition.id, itemKeys[1].id, false), Origin.LOCAL_PUBLIC)
                deliverRemote(SetBookmark(edition.id, itemKeys[2].id, false), Origin.LOCAL_PUBLIC)

                while (!repository.prepareReviewedBackupProjection(128) {}) Unit

                ContentSessions.provider = LibrarySyncProvider("owner", bindings, mapOf(stack to repository)) { true }

                val uiScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
                val controls = ContentDecisionControls(
                    context = context,
                    scope = uiScope,
                    stack = stack,
                    editionId = parentId,
                    current = { true },
                )
                try {
                    controls.resolve("Bulk Title", 7L, "/title", boundChildren)
                    withTimeout(5_000) {
                        while (controls.probingConflicts || controls.conflictedScopes == null) delay(10)
                    }
                    controls.conflictedScopes?.size shouldBe 3
                    controls.selectedItem shouldBe boundChildren[0].id

                    controls.open()
                    withTimeout(5_000) {
                        while (controls.decision == null || controls.busy) delay(10)
                    }

                    val initialPreview = requireNotNull(controls.decision).preview
                    countResolvableByOrigin(initialPreview, boundChildren, preferLocal = true) shouldBe 2
                    countResolvableByOrigin(initialPreview, boundChildren, preferLocal = false) shouldBe 2

                    var sawNullDecisionDuringBulk = false
                    controls.resolveAllByOrigin(preferLocal = true)
                    withTimeout(5_000) {
                        while (controls.busy || controls.bulkResolving) {
                            if (controls.decision == null) sawNullDecisionDuringBulk = true
                            delay(5)
                        }
                    }

                    sawNullDecisionDuringBulk shouldBe false
                    controls.resolvedCount shouldBe 2
                    (controls.decision != null) shouldBe true
                    controls.conflictedScopes?.size shouldBe 1
                    controls.conflictedScopes?.single()?.item?.id shouldBe boundChildren[0].id
                    loggedErrors shouldBe emptyList()

                    val finalState = repository.state()
                    (finalState.registers.getValue(bookmark0).conflictId != null) shouldBe true
                    val bm1 = finalState.registers.getValue(FieldRef(Field.BOOKMARK, edition.id, itemKeys[1].id))
                    val bm2 = finalState.registers.getValue(FieldRef(Field.BOOKMARK, edition.id, itemKeys[2].id))
                    bm1.conflictId shouldBe null
                    bm1.value shouldBe Value.BooleanValue(true)
                    bm2.conflictId shouldBe null
                    bm2.value shouldBe Value.BooleanValue(true)
                } finally {
                    controls.dispose()
                    uiScope.cancel()
                }
            }
        }
    }
}
