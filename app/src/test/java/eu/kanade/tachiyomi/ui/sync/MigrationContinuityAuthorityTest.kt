package eu.kanade.tachiyomi.ui.sync

import aniyomi.domain.sync.causal.ContentPrivacyBoundary
import aniyomi.domain.sync.causal.ContentSessions
import aniyomi.domain.sync.causal.MigrationContinuityManifest
import aniyomi.domain.sync.causal.MigrationLocator
import aniyomi.domain.sync.causal.MigrationPersistence
import aniyomi.domain.sync.causal.MigrationPositionReview
import aniyomi.domain.sync.causal.MigrationTransferPersistence
import aniyomi.domain.sync.causal.Stack
import cafe.adriel.voyager.core.annotation.InternalVoyagerApi
import cafe.adriel.voyager.core.model.ScreenModelStore
import eu.kanade.domain.base.BasePreferences
import eu.kanade.domain.source.service.SourcePreferences
import eu.kanade.test.disposeAndJoinScreenModels
import io.kotest.matchers.shouldBe
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource
import java.util.UUID

@OptIn(InternalVoyagerApi::class)
class MigrationContinuityAuthorityTest {
    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `an old progress review cannot reappear after privacy changes while loading`(stack: Stack) = runBlocking<Unit> {
        Dispatchers.setMain(UnconfinedTestDispatcher())
        ContentSessions.provider = null
        val privacy = MutableStateFlow(false)
        val preferences = mockk<BasePreferences>()
        every { preferences.incognitoMode().get() } answers { privacy.value }
        every { preferences.incognitoMode().changes() } returns privacy
        val sources = mockk<SourcePreferences>()
        every { sources.incognitoMangaExtensions().get() } returns emptySet()
        every { sources.incognitoAnimeExtensions().get() } returns emptySet()
        every { sources.incognitoMangaExtensions().changes() } returns MutableStateFlow(emptySet())
        every { sources.incognitoAnimeExtensions().changes() } returns MutableStateFlow(emptySet())
        val migration = MigrationContinuityManifest(
            migrationId = "migration",
            scopeIdentity = "local",
            source = MigrationLocator(1, "/old"),
            destination = MigrationLocator(2, "/new"),
            replacesSource = true,
            pairs = emptyList(),
        )
        val repository = mockk<MigrationPersistence>(
            moreInterfaces = arrayOf(MigrationTransferPersistence::class),
        )
        val empty = mockk<MigrationPersistence>()
        coEvery { repository.pendingMigrationContinuity() } returns listOf(migration)
        coEvery { empty.pendingMigrationContinuity() } returns emptyList()
        val gate = CompletableDeferred<Unit>()
        val started = CompletableDeferred<Unit>()
        coEvery { repository.previewMigrationPositionReview(any(), any()) } coAnswers {
            started.complete(Unit)
            withContext(NonCancellable) { gate.await() }
            MigrationPositionReview(
                "migration",
                MigrationLocator(1, "/old", "/chapter"),
                MigrationLocator(2, "/new", "/chapter"),
                5,
                0,
                "source",
                "destination",
            )
        }
        val holder = "migration-authority-${UUID.randomUUID()}"
        try {
            val model = ScreenModelStore.getOrPut(holder, "model") {
                MigrationContinuityScreenModel(
                    preferences,
                    sources,
                    legacyRepository = { if (it == stack) repository else empty },
                    titleLookup = { _, _, url -> url },
                )
            }
            val entry = withTimeout(5000) { model.visibleState.first { it.entries.isNotEmpty() }.entries.single() }
            val request = model.review(entry, "/chapter", false)
            withTimeout(5000) { started.await() }
            ContentPrivacyBoundary.change { privacy.value = true }
            withTimeout(5000) { model.visibleState.first { !entry.isCurrent() && it.entries.isNotEmpty() } }
            model.visibleState.value.hiddenStacks shouldBe emptySet()
            gate.complete(Unit)
            withTimeout(5000) { request.join() }
            model.visibleState.value.dialog shouldBe null
            model.resolve(true)
            coVerify(exactly = 0) { repository.resolveMigrationPositionReview(any(), any(), any()) }
            withTimeout(5000) { model.retry(entry).join() }
            coVerify(exactly = 0) {
                (repository as MigrationTransferPersistence).retryRejectedMigrationTransfer(any(), any())
            }
        } finally {
            gate.complete(Unit)
            disposeAndJoinScreenModels(holder)
            ContentSessions.provider = null
            Dispatchers.resetMain()
        }
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `stopFollowing and retry wake stack sync without setting failed or throwing on default wakeup`(
        stack: Stack,
    ) = runBlocking<Unit> {
        Dispatchers.setMain(UnconfinedTestDispatcher())
        ContentSessions.provider = null
        val preferences = mockk<BasePreferences>()
        every { preferences.incognitoMode().get() } returns false
        every { preferences.incognitoMode().changes() } returns MutableStateFlow(false)
        val sources = mockk<SourcePreferences>()
        every { sources.incognitoMangaExtensions().get() } returns emptySet()
        every { sources.incognitoAnimeExtensions().get() } returns emptySet()
        every { sources.incognitoMangaExtensions().changes() } returns MutableStateFlow(emptySet())
        every { sources.incognitoAnimeExtensions().changes() } returns MutableStateFlow(emptySet())

        val activeMigration = MigrationContinuityManifest(
            migrationId = "migration",
            scopeIdentity = "local",
            source = MigrationLocator(1, "/old"),
            destination = MigrationLocator(2, "/new"),
            replacesSource = true,
            pairs = emptyList(),
            collectionId = "collection-1",
            serverRejection = "rejected",
        )
        val stoppedMigration = activeMigration.copy(followingDisabled = true)
        var stopped = false
        val repository = mockk<MigrationPersistence>(
            moreInterfaces = arrayOf(MigrationTransferPersistence::class),
        )
        val empty = mockk<MigrationPersistence>()
        coEvery { repository.pendingMigrationContinuity() } answers {
            listOf(if (stopped) stoppedMigration else activeMigration)
        }
        coEvery { repository.stopFollowingMigration("migration", any()) } answers {
            stopped = true
        }
        coEvery {
            (repository as MigrationTransferPersistence).retryRejectedMigrationTransfer("migration", any())
        } returns Unit
        coEvery { empty.pendingMigrationContinuity() } returns emptyList()

        val holder = "migration-sync-wakeup-${UUID.randomUUID()}"
        try {
            val requested = mutableListOf<Stack>()
            val stopSynced = CompletableDeferred<Stack>()
            val model = ScreenModelStore.getOrPut(holder, "custom") {
                MigrationContinuityScreenModel(
                    preferences,
                    sources,
                    legacyRepository = { if (it == stack) repository else empty },
                    requestSync = { targetStack ->
                        requested += targetStack
                        if (stopped && !stopSynced.isCompleted) stopSynced.complete(targetStack)
                    },
                    titleLookup = { _, _, url -> url },
                )
            }
            val entry = withTimeout(5000) { model.visibleState.first { it.entries.isNotEmpty() }.entries.single() }
            withTimeout(5000) { model.retry(entry).join() }
            model.visibleState.value.failed shouldBe false
            requested shouldBe listOf(stack)

            val refreshed = withTimeout(5000) { model.visibleState.first { it.entries.isNotEmpty() }.entries.single() }
            model.confirmStop(refreshed)
            model.visibleState.value.stopEntry shouldBe refreshed
            model.stopFollowing()
            model.visibleState.value.stopEntry shouldBe null
            withTimeout(5000) {
                model.visibleState.first { it.entries.singleOrNull()?.manifest?.followingDisabled == true }
            }
            withTimeout(5000) { stopSynced.await() } shouldBe stack
            model.visibleState.value.failed shouldBe false
            requested shouldBe listOf(stack, stack)

            // Post-commit sync wakeup exception must not flip failed = true.
            stopped = false
            val throwingStopSynced = CompletableDeferred<Unit>()
            val throwingModel = ScreenModelStore.getOrPut(holder, "throwing-wakeup") {
                MigrationContinuityScreenModel(
                    preferences,
                    sources,
                    legacyRepository = { if (it == stack) repository else empty },
                    requestSync = {
                        if (stopped && !throwingStopSynced.isCompleted) throwingStopSynced.complete(Unit)
                        error("sync runtime unavailable")
                    },
                    titleLookup = { _, _, url -> url },
                )
            }
            val throwingEntry = withTimeout(5000) {
                throwingModel.visibleState.first { it.entries.isNotEmpty() }.entries.single()
            }
            withTimeout(5000) { throwingModel.retry(throwingEntry).join() }
            throwingModel.visibleState.value.failed shouldBe false
            val throwingEntry2 = withTimeout(5000) {
                throwingModel.visibleState.first { it.entries.isNotEmpty() }.entries.single()
            }
            throwingModel.confirmStop(throwingEntry2)
            throwingModel.stopFollowing()
            withTimeout(5000) {
                throwingModel.visibleState.first { it.entries.singleOrNull()?.manifest?.followingDisabled == true }
            }
            withTimeout(5000) { throwingStopSynced.await() }
            throwingModel.visibleState.value.failed shouldBe false

            // Default requestSync lambda must not throw InjektionException when runtime is absent.
            stopped = false
            val defaultModel = ScreenModelStore.getOrPut(holder, "default-wakeup") {
                MigrationContinuityScreenModel(
                    preferences,
                    sources,
                    legacyRepository = { if (it == stack) repository else empty },
                    titleLookup = { _, _, url -> url },
                )
            }
            val defaultEntry = withTimeout(5000) {
                defaultModel.visibleState.first { it.entries.isNotEmpty() }.entries.single()
            }
            withTimeout(5000) { defaultModel.retry(defaultEntry).join() }
            defaultModel.visibleState.value.failed shouldBe false
            val defaultEntry2 = withTimeout(5000) {
                defaultModel.visibleState.first { it.entries.isNotEmpty() }.entries.single()
            }
            defaultModel.confirmStop(defaultEntry2)
            defaultModel.stopFollowing()
            withTimeout(5000) {
                defaultModel.visibleState.first { it.entries.singleOrNull()?.manifest?.followingDisabled == true }
            }
            defaultModel.visibleState.value.failed shouldBe false
        } finally {
            disposeAndJoinScreenModels(holder)
            ContentSessions.provider = null
            Dispatchers.resetMain()
        }
    }
}
