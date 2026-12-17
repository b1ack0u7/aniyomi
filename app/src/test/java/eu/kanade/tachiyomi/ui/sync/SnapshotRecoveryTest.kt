package eu.kanade.tachiyomi.ui.sync

import aniyomi.domain.sync.causal.ContentPrivacyBoundary
import aniyomi.domain.sync.causal.ContentSessions
import aniyomi.domain.sync.causal.ContentSyncProvider
import aniyomi.domain.sync.causal.ContentSyncTarget
import aniyomi.domain.sync.causal.HistoryClearPreview
import aniyomi.domain.sync.causal.HistoryScope
import aniyomi.domain.sync.causal.SnapshotJob
import aniyomi.domain.sync.causal.SnapshotPhase
import aniyomi.domain.sync.causal.SnapshotPreview
import aniyomi.domain.sync.causal.Stack
import aniyomi.domain.sync.causal.SyncPersistence
import aniyomi.domain.sync.causal.SyncScope
import eu.kanade.domain.base.BasePreferences
import eu.kanade.domain.source.service.SourcePreferences
import io.kotest.matchers.shouldBe
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource
import java.io.File

class SnapshotRecoveryTest {
    @BeforeEach
    fun prepare() {
        Dispatchers.setMain(StandardTestDispatcher())
        ContentSessions.provider = null
    }

    @AfterEach
    fun cleanup() {
        ContentSessions.provider = null
        Dispatchers.resetMain()
    }

    @Test
    fun `provider null leaves both stacks unavailable without repository IO`() = runTest {
        val fixture = Fixture()
        ContentSessions.provider = null
        val model = fixture.model()
        runCurrent()
        Stack.entries.forEach { stack ->
            model.prepare(stack)
            runCurrent()
            model.state.value.stacks.getValue(stack).available shouldBe false
            coVerify(exactly = 0) { fixture.repositories.getValue(stack).snapshots() }
            coVerify(exactly = 0) { fixture.repositories.getValue(stack).prepareSnapshot(any()) }
        }
        model.onDispose()
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `activation consumes the exact review once`(stack: Stack) = runTest {
        val fixture = Fixture()
        val model = fixture.model()
        runCurrent()
        model.review(stack, fixture.jobs.getValue(stack).snapshotId)
        runCurrent()
        val review = requireNotNull(model.state.value.stacks.getValue(stack).review)
        model.activate(stack, review)
        model.activate(stack, review)
        runCurrent()
        coVerify(exactly = 1) { fixture.repositories.getValue(stack).activateSnapshot(review.preview, any()) }
        model.state.value.stacks.getValue(stack).jobs.single().phase shouldBe SnapshotPhase.ACTIVE
        model.onDispose()
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `old dialog cannot activate or dismiss new review for same snapshot`(stack: Stack) = runTest {
        val fixture = Fixture()
        val model = fixture.model()
        runCurrent()
        model.review(stack, fixture.jobs.getValue(stack).snapshotId)
        runCurrent()
        val old = requireNotNull(model.state.value.stacks.getValue(stack).review)
        model.dismiss(stack, old)
        model.review(stack, fixture.jobs.getValue(stack).snapshotId)
        runCurrent()
        val fresh = requireNotNull(model.state.value.stacks.getValue(stack).review)
        model.dismiss(stack, old)
        model.activate(stack, old)
        runCurrent()
        model.state.value.stacks.getValue(stack).review shouldBe fresh
        coVerify(exactly = 0) { fixture.repositories.getValue(stack).activateSnapshot(any(), any()) }
        model.activate(stack, fresh)
        runCurrent()
        coVerify(exactly = 1) { fixture.repositories.getValue(stack).activateSnapshot(fresh.preview, any()) }
        model.onDispose()
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `provider ABA synchronously rejects displayed activation`(stack: Stack) = runTest {
        val fixture = Fixture()
        val model = fixture.model()
        runCurrent()
        model.review(stack, fixture.jobs.getValue(stack).snapshotId)
        runCurrent()
        val old = requireNotNull(model.state.value.stacks.getValue(stack).review)
        ContentSessions.provider = null
        ContentSessions.provider = fixture.provider
        model.activate(stack, old)
        runCurrent()
        coVerify(exactly = 0) { fixture.repositories.getValue(stack).activateSnapshot(any(), any()) }
        model.state.value.stacks.getValue(stack).review shouldBe null
        model.onDispose()
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `privacy ABA rejects displayed activation without awaiting flow`(stack: Stack) = runTest {
        val fixture = Fixture()
        val model = fixture.model()
        runCurrent()
        model.review(stack, fixture.jobs.getValue(stack).snapshotId)
        runCurrent()
        val old = requireNotNull(model.state.value.stacks.getValue(stack).review)
        ContentPrivacyBoundary.change { fixture.private.value = true }
        ContentPrivacyBoundary.change { fixture.private.value = false }
        model.activate(stack, old)
        runCurrent()
        coVerify(exactly = 0) { fixture.repositories.getValue(stack).activateSnapshot(any(), any()) }
        model.onDispose()
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `source privacy prevents snapshot inventory and leaves other stack independent`(stack: Stack) = runTest {
        val fixture = Fixture()
        fixture.sourcePrivacy.getValue(stack).value = setOf("private-extension")
        val model = fixture.model()
        runCurrent()
        model.prepare(stack)
        runCurrent()
        model.state.value.stacks.getValue(stack).blocked shouldBe true
        coVerify(exactly = 0) { fixture.repositories.getValue(stack).snapshots() }
        coVerify(exactly = 0) { fixture.repositories.getValue(stack).prepareSnapshot(any()) }
        model.state.value.stacks.getValue(Stack.entries.single { it != stack }).available shouldBe true
        model.onDispose()
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `pending local deletion appearing after review prevents activation`(stack: Stack) = runTest {
        val fixture = Fixture()
        val model = fixture.model()
        runCurrent()
        model.review(stack, fixture.jobs.getValue(stack).snapshotId)
        runCurrent()
        val review = requireNotNull(model.state.value.stacks.getValue(stack).review)
        fixture.pending(stack)
        model.activate(stack, review)
        runCurrent()
        coVerify(exactly = 0) { fixture.repositories.getValue(stack).activateSnapshot(any(), any()) }
        model.refresh(stack)
        runCurrent()
        model.state.value.stacks.getValue(stack).pendingClear shouldBe true
        model.state.value.stacks.getValue(stack).available shouldBe false
        model.onDispose()
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `pending deletion blocks before reading any snapshot material`(stack: Stack) = runTest {
        val fixture = Fixture()
        fixture.pending(stack)
        val model = fixture.model()
        runCurrent()
        model.prepare(stack)
        runCurrent()
        coVerify(exactly = 0) { fixture.repositories.getValue(stack).snapshots() }
        coVerify(exactly = 0) { fixture.repositories.getValue(stack).prepareSnapshot(any()) }
        model.state.value.stacks.getValue(stack).pendingClear shouldBe true
        model.onDispose()
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `late repository completion loses activation guard after provider reassignment`(stack: Stack) = runTest {
        val fixture = Fixture()
        val gate = CompletableDeferred<Unit>()
        var permitted: Boolean? = null
        coEvery { fixture.repositories.getValue(stack).activateSnapshot(any(), any()) } coAnswers {
            val current = secondArg<() -> Boolean>()
            gate.await()
            permitted = current()
            check(current())
            fixture.jobs.getValue(stack).copy(phase = SnapshotPhase.ACTIVE)
        }
        val model = fixture.model()
        runCurrent()
        model.review(stack, fixture.jobs.getValue(stack).snapshotId)
        runCurrent()
        model.activate(stack, requireNotNull(model.state.value.stacks.getValue(stack).review))
        runCurrent()
        ContentSessions.provider = fixture.provider
        gate.complete(Unit)
        runCurrent()
        permitted shouldBe false
        model.state.value.stacks.getValue(stack).jobs.none { it.phase == SnapshotPhase.ACTIVE } shouldBe true
        model.onDispose()
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `foreign scope inventory is not displayed`(stack: Stack) = runTest {
        val fixture = Fixture()
        coEvery { fixture.repositories.getValue(stack).snapshots() } returns listOf(
            fixture.jobs.getValue(stack).copy(scope = SyncScope("other", "epoch", "phone")),
        )
        val model = fixture.model()
        runCurrent()
        model.state.value.stacks.getValue(stack).jobs shouldBe emptyList()
        model.state.value.stacks.getValue(stack).failed shouldBe true
        model.onDispose()
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `foreign stack preview is never offered for activation`(stack: Stack) = runTest {
        val fixture = Fixture()
        coEvery { fixture.repositories.getValue(stack).previewSnapshot(any(), any()) } returns
            fixture.preview(stack).copy(job = fixture.jobs.getValue(Stack.entries.single { it != stack }))
        val model = fixture.model()
        runCurrent()
        model.review(stack, fixture.jobs.getValue(stack).snapshotId)
        runCurrent()
        model.state.value.stacks.getValue(stack).review shouldBe null
        model.state.value.stacks.getValue(stack).failed shouldBe true
        coVerify(exactly = 0) { fixture.repositories.getValue(stack).activateSnapshot(any(), any()) }
        model.onDispose()
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `old prepare resume and review callbacks cannot adopt reassigned provider`(stack: Stack) = runTest {
        for (action in listOf("prepare", "resume", "review")) {
            val fixture = Fixture()
            val model = fixture.model()
            runCurrent()
            ContentSessions.provider = fixture.provider
            when (action) {
                "prepare" -> model.prepare(stack)
                "resume" -> model.resume(stack, fixture.jobs.getValue(stack).snapshotId)
                "review" -> model.review(stack, fixture.jobs.getValue(stack).snapshotId)
            }
            runCurrent()
            coVerify(exactly = 0) { fixture.repositories.getValue(stack).prepareSnapshot(any()) }
            coVerify(exactly = 0) { fixture.repositories.getValue(stack).resumeSnapshot(any(), any()) }
            coVerify(exactly = 0) { fixture.repositories.getValue(stack).previewSnapshot(any(), any()) }
            model.onDispose()
        }
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `incorporation link cannot use an equal job object from an earlier refresh`(stack: Stack) = runTest {
        val fixture = Fixture()
        fixture.jobs[stack] = fixture.jobs.getValue(stack).copy(
            phase = SnapshotPhase.ACTIVE,
            requiresIncorporation = true,
        )
        val model = fixture.model()
        runCurrent()
        val old = model.state.value.stacks.getValue(stack).jobs.single()
        fixture.jobs[stack] = old.copy()
        model.refresh(stack)
        runCurrent()
        val fresh = model.state.value.stacks.getValue(stack).jobs.single()
        (old === fresh) shouldBe false
        old shouldBe fresh
        var navigations = 0
        model.openIncorporation(stack, old) { navigations++ }
        navigations shouldBe 0
        model.openIncorporation(stack, fresh) { navigations++ }
        navigations shouldBe 1
        model.onDispose()
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `incorporation link rejects provider ABA and pending local clear`(stack: Stack) = runTest {
        val fixture = Fixture()
        fixture.jobs[stack] = fixture.jobs.getValue(stack).copy(
            phase = SnapshotPhase.ACTIVE,
            requiresIncorporation = true,
        )
        val model = fixture.model()
        runCurrent()
        val old = model.state.value.stacks.getValue(stack).jobs.single()
        var navigations = 0
        ContentSessions.provider = null
        ContentSessions.provider = fixture.provider
        model.openIncorporation(stack, old) { navigations++ }
        navigations shouldBe 0
        fixture.jobs[stack] = old.copy()
        runCurrent()
        val current = model.state.value.stacks.getValue(stack).jobs.single()
        fixture.pending(stack)
        model.openIncorporation(stack, current) { navigations++ }
        navigations shouldBe 0
        model.onDispose()
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `incorporation link rejects verified jobs without activation`(stack: Stack) = runTest {
        val fixture = Fixture()
        fixture.jobs[stack] = fixture.jobs.getValue(stack).copy(requiresIncorporation = true)
        val model = fixture.model()
        runCurrent()
        val job = model.state.value.stacks.getValue(stack).jobs.single()
        var navigations = 0
        model.openIncorporation(stack, job) { navigations++ }
        navigations shouldBe 0
        model.onDispose()
    }

    @Test
    fun `manga completion survives anime failure and reopened model retries only anime`() = runTest {
        val fixture = Fixture()
        val anime = fixture.repositories.getValue(Stack.ANIME)
        coEvery { anime.activateSnapshot(any(), any()) } throws IllegalStateException("controlled-storage-fault")
        val model = fixture.model()
        runCurrent()
        Stack.entries.forEach { stack ->
            model.review(stack, fixture.jobs.getValue(stack).snapshotId)
            runCurrent()
            model.activate(stack, requireNotNull(model.state.value.stacks.getValue(stack).review))
            runCurrent()
        }
        model.state.value.stacks.getValue(Stack.MANGA).jobs.single().phase shouldBe SnapshotPhase.ACTIVE
        model.state.value.stacks.getValue(Stack.ANIME).failed shouldBe true
        model.onDispose()
        coEvery { anime.activateSnapshot(any(), any()) } coAnswers {
            fixture.jobs[Stack.ANIME] = fixture.jobs.getValue(Stack.ANIME).copy(phase = SnapshotPhase.ACTIVE)
            fixture.jobs.getValue(Stack.ANIME)
        }
        val reopened = fixture.model()
        runCurrent()
        reopened.state.value.stacks.getValue(Stack.MANGA).jobs.single().phase shouldBe SnapshotPhase.ACTIVE
        reopened.review(Stack.ANIME, fixture.jobs.getValue(Stack.ANIME).snapshotId)
        runCurrent()
        reopened.activate(Stack.ANIME, requireNotNull(reopened.state.value.stacks.getValue(Stack.ANIME).review))
        runCurrent()
        Stack.entries.forEach {
            reopened.state.value.stacks.getValue(it).jobs.single().phase shouldBe SnapshotPhase.ACTIVE
        }
        coVerify(exactly = 1) { fixture.repositories.getValue(Stack.MANGA).activateSnapshot(any(), any()) }
        coVerify(exactly = 2) { anime.activateSnapshot(any(), any()) }
        reopened.onDispose()
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `journal failure after snapshot review fails closed without escaping the activation callback`(stack: Stack) =
        runTest {
            for (failure in listOf(
                java.io.IOException("controlled-journal-read-failure"),
                kotlinx.serialization.SerializationException("controlled-journal-decode-failure"),
            )) {
                val fixture = Fixture()
                val model = fixture.model()
                runCurrent()
                model.review(stack, fixture.jobs.getValue(stack).snapshotId)
                runCurrent()
                val review = requireNotNull(model.state.value.stacks.getValue(stack).review)
                fixture.journalFailure = failure
                runCatching { model.activate(stack, review) }.isSuccess shouldBe true
                runCurrent()
                coVerify(exactly = 0) { fixture.repositories.getValue(stack).activateSnapshot(any(), any()) }
                model.state.value.stacks.getValue(stack).available shouldBe false
                model.state.value.stacks.getValue(stack).failed shouldBe true
                model.state.value.stacks.getValue(stack).review shouldBe null
                fixture.journalFailure = null
                model.refresh(stack)
                runCurrent()
                model.state.value.stacks.getValue(stack).available shouldBe true
                model.onDispose()
            }
        }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `journal failure after catalog link observation refuses navigation and requires a fresh observation`(
        stack: Stack,
    ) =
        runTest {
            for (failure in listOf(
                java.io.IOException("controlled-journal-read-failure"),
                kotlinx.serialization.SerializationException("controlled-journal-decode-failure"),
            )) {
                val fixture = Fixture()
                fixture.jobs[stack] = fixture.jobs.getValue(stack).copy(
                    phase = SnapshotPhase.ACTIVE,
                    requiresIncorporation = true,
                )
                val model = fixture.model()
                runCurrent()
                val job = model.state.value.stacks.getValue(stack).jobs.single()
                fixture.journalFailure = failure
                var navigations = 0
                runCatching { model.openIncorporation(stack, job) { navigations++ } }.isSuccess shouldBe true
                navigations shouldBe 0
                model.state.value.stacks.getValue(stack).available shouldBe false
                model.state.value.stacks.getValue(stack).failed shouldBe true
                fixture.journalFailure = null
                fixture.jobs[stack] = job.copy()
                model.refresh(stack)
                runCurrent()
                model.openIncorporation(stack, job) { navigations++ }
                navigations shouldBe 0
                model.openIncorporation(stack, model.state.value.stacks.getValue(stack).jobs.single()) { navigations++ }
                navigations shouldBe 1
                model.onDispose()
            }
        }

    private class Fixture {
        val private = MutableStateFlow(false)
        val sourcePrivacy = Stack.entries.associateWith { MutableStateFlow(emptySet<String>()) }
        val repositories = Stack.entries.associateWith { mockk<SyncPersistence>() }
        val scope = SyncScope("controlled-collection", "epoch", "phone")
        val jobs = Stack.entries.associateWith { stack ->
            SnapshotJob(
                "snapshot-${stack.name}", scope, stack,
                mapOf(
                    "remote" to 2L,
                ),
                SnapshotPhase.VERIFIED, 1, 1, 0, "digest",
            )
        }.toMutableMap()
        private val preferences = mockk<BasePreferences>()
        private val sourcePreferences = mockk<SourcePreferences>()
        private var intents = emptyList<HistoryClearIntent>()
        var journalFailure: Exception? = null
        private val journal = object : HistoryClearJournal(File("unused-snapshot-test-journal")) {
            override fun read(): List<HistoryClearIntent> {
                journalFailure?.let { throw it }
                return intents
            }
        }
        val provider = object : ContentSyncProvider {
            override suspend fun target(stack: Stack, editionId: Long, itemId: Long): ContentSyncTarget? = null
            override suspend fun organizationTarget(stack: Stack) = repositories.getValue(stack)
            override fun historyIntentOwner(stack: Stack) = "controlled-authority-${stack.name}"
        }

        init {
            every { preferences.incognitoMode().get() } answers { private.value }
            every { preferences.incognitoMode().changes() } returns private
            every { sourcePreferences.incognitoMangaExtensions().get() } answers {
                sourcePrivacy.getValue(Stack.MANGA).value
            }
            every { sourcePreferences.incognitoMangaExtensions().changes() } returns sourcePrivacy.getValue(Stack.MANGA)
            every { sourcePreferences.incognitoAnimeExtensions().get() } answers {
                sourcePrivacy.getValue(Stack.ANIME).value
            }
            every { sourcePreferences.incognitoAnimeExtensions().changes() } returns sourcePrivacy.getValue(Stack.ANIME)
            Stack.entries.forEach { stack ->
                val repository = repositories.getValue(stack)
                every { repository.scope } returns scope
                every { repository.organizationStack } returns stack
                coEvery { repository.snapshots() } answers { listOf(jobs.getValue(stack)) }
                coEvery { repository.prepareSnapshot(any()) } answers { jobs.getValue(stack) }
                coEvery { repository.resumeSnapshot(any(), any()) } answers { jobs.getValue(stack) }
                coEvery { repository.previewSnapshot(any(), any()) } answers { preview(stack) }
                coEvery { repository.activateSnapshot(any(), any()) } coAnswers {
                    jobs[stack] = jobs.getValue(stack).copy(phase = SnapshotPhase.ACTIVE)
                    jobs.getValue(stack)
                }
            }
            ContentSessions.provider = provider
        }

        fun preview(stack: Stack) = SnapshotPreview(
            jobs.getValue(stack),
            mapOf("remote" to 3L),
            "token",
            setOf("conflict"),
            setOf("own-pending"),
        )

        fun pending(stack: Stack) {
            val preview = HistoryClearPreview(scope, stack, HistoryScope(), emptyMap(), emptyList())
            intents = listOf(
                HistoryClearIntent(
                    "local-clear",
                    mapOf(stack to HistoryClearPart(preview, "clear-operation", "controlled-authority-${stack.name}")),
                ),
            )
        }

        fun model() = SnapshotRecoveryScreenModel(preferences, sourcePreferences, journal)
    }
}
