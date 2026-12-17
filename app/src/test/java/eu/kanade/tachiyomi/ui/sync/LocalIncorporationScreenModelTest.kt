package eu.kanade.tachiyomi.ui.sync

import aniyomi.domain.sync.causal.ContentPrivacyBoundary
import aniyomi.domain.sync.causal.ContentSessions
import aniyomi.domain.sync.causal.ContentSyncProvider
import aniyomi.domain.sync.causal.ContentSyncTarget
import aniyomi.domain.sync.causal.EditionKey
import aniyomi.domain.sync.causal.IncorporationEntry
import aniyomi.domain.sync.causal.LocalIncorporationJob
import aniyomi.domain.sync.causal.LocalIncorporationPreview
import aniyomi.domain.sync.causal.LocalIncorporationStatus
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

class LocalIncorporationScreenModelTest {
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

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `first device requires displayed preview and consumes confirmation once`(stack: Stack) = runTest {
        val fixture = Fixture()
        val model = fixture.model()
        runCurrent()
        coVerify(exactly = 0) { fixture.repositories.getValue(stack).startLocalIncorporation(any(), any()) }
        model.preview(stack)
        runCurrent()
        val decision = requireNotNull(model.state.value.stacks.getValue(stack).preview)
        decision.preview.entries shouldBe emptyList()
        model.confirm(stack, decision)
        model.confirm(stack, decision)
        runCurrent()
        coVerify(exactly = 1) { fixture.repositories.getValue(stack).startLocalIncorporation(decision.preview, any()) }
        coVerify(exactly = 1) {
            fixture.repositories.getValue(stack).resumeLocalIncorporation("job-${stack.name}", 1, any())
        }
        model.state.value.stacks.getValue(stack).jobs.single().status shouldBe LocalIncorporationStatus.COMPLETE
        model.state.value.stacks.getValue(stack).busy shouldBe false
        model.onDispose()
    }

    @Test
    fun `combined confirmation starts each displayed library independently once`() = runTest {
        val fixture = Fixture()
        val model = fixture.model()
        runCurrent()
        Stack.entries.forEach(model::preview)
        runCurrent()
        val decisions = model.state.value.stacks.mapValues { requireNotNull(it.value.preview) }

        model.confirm(decisions)
        model.confirm(decisions)
        runCurrent()

        decisions.forEach { (stack, decision) ->
            coVerify(exactly = 1) {
                fixture.repositories.getValue(stack).startLocalIncorporation(decision.preview, any())
            }
            model.state.value.stacks.getValue(stack).jobs.single().status shouldBe LocalIncorporationStatus.COMPLETE
        }
        model.onDispose()
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `provider ABA invalidates a displayed decision`(stack: Stack) = runTest {
        val fixture = Fixture()
        val model = fixture.model()
        runCurrent()
        model.preview(stack)
        runCurrent()
        val decision = requireNotNull(model.state.value.stacks.getValue(stack).preview)
        ContentSessions.provider = null
        ContentSessions.provider = fixture.provider
        model.confirm(stack, decision)
        runCurrent()
        coVerify(exactly = 0) { fixture.repositories.getValue(stack).startLocalIncorporation(any(), any()) }
        model.state.value.stacks.getValue(stack).preview shouldBe null
        model.onDispose()
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `privacy ABA invalidates confirmation even when flow conflates`(stack: Stack) = runTest {
        val fixture = Fixture()
        val model = fixture.model()
        runCurrent()
        model.preview(stack)
        runCurrent()
        val decision = requireNotNull(model.state.value.stacks.getValue(stack).preview)
        ContentPrivacyBoundary.change { fixture.private.value = true }
        ContentPrivacyBoundary.change { fixture.private.value = false }
        model.confirm(stack, decision)
        runCurrent()
        coVerify(exactly = 0) { fixture.repositories.getValue(stack).startLocalIncorporation(any(), any()) }
        model.onDispose()
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `private extensions do not block local incorporation preview`(stack: Stack) = runTest {
        val fixture = Fixture()
        fixture.sourcePrivacy.getValue(stack).value = setOf("private.extension")
        val model = fixture.model()
        runCurrent()
        model.preview(stack)
        runCurrent()
        model.state.value.stacks.getValue(stack).privacyBlocked shouldBe false
        model.state.value.stacks.getValue(stack).hasIncognitoExtensions shouldBe true
        model.state.value.stacks.getValue(stack).available shouldBe true
        requireNotNull(model.state.value.stacks.getValue(stack).preview).preview.stack shouldBe stack
        val other = Stack.entries.single { it != stack }
        model.state.value.stacks.getValue(other).available shouldBe true
        model.state.value.stacks.getValue(other).hasIncognitoExtensions shouldBe false
        model.onDispose()
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `stale preview failure cannot start a batch and requires another preview`(stack: Stack) = runTest {
        val fixture = Fixture()
        coEvery { fixture.repositories.getValue(stack).startLocalIncorporation(any(), any()) } throws
            IllegalStateException("inventory changed")
        val model = fixture.model()
        runCurrent()
        model.preview(stack)
        runCurrent()
        val decision = requireNotNull(model.state.value.stacks.getValue(stack).preview)
        model.confirm(stack, decision)
        runCurrent()
        model.state.value.stacks.getValue(stack).failed shouldBe true
        model.state.value.stacks.getValue(stack).preview shouldBe null
        coVerify(exactly = 0) { fixture.repositories.getValue(stack).resumeLocalIncorporation(any(), any(), any()) }
        model.confirm(stack, decision)
        runCurrent()
        coVerify(exactly = 1) { fixture.repositories.getValue(stack).startLocalIncorporation(any(), any()) }
        model.onDispose()
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `late preview from an invalidated context cannot be shown`(stack: Stack) = runTest {
        val fixture = Fixture()
        val pending = CompletableDeferred<LocalIncorporationPreview>()
        coEvery { fixture.repositories.getValue(stack).previewLocalIncorporation(any()) } coAnswers { pending.await() }
        val model = fixture.model()
        runCurrent()
        model.preview(stack)
        runCurrent()
        ContentSessions.provider = null
        runCurrent()
        pending.complete(fixture.previews.getValue(stack))
        runCurrent()
        model.state.value.stacks.getValue(stack).preview shouldBe null
        model.state.value.stacks.getValue(stack).available shouldBe false
        model.onDispose()
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `scope from another library is never offered for confirmation`(stack: Stack) = runTest {
        val fixture = Fixture()
        coEvery { fixture.repositories.getValue(stack).previewLocalIncorporation(any()) } returns
            fixture.previews.getValue(stack).copy(scope = SyncScope("other", "epoch", "device"))
        val model = fixture.model()
        runCurrent()
        model.preview(stack)
        runCurrent()
        model.state.value.stacks.getValue(stack).preview shouldBe null
        model.state.value.stacks.getValue(stack).failed shouldBe true
        coVerify(exactly = 0) { fixture.repositories.getValue(stack).startLocalIncorporation(any(), any()) }
        model.onDispose()
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `in flight confirmation loses durable authority after privacy transition`(stack: Stack) = runTest {
        val fixture = Fixture()
        val pending = CompletableDeferred<Unit>()
        var permittedAtCommit: Boolean? = null
        coEvery { fixture.repositories.getValue(stack).startLocalIncorporation(any(), any()) } coAnswers {
            val isCurrent = secondArg<() -> Boolean>()
            pending.await()
            permittedAtCommit = isCurrent()
            check(isCurrent())
            fixture.jobs.getValue(stack)
        }
        val model = fixture.model()
        runCurrent()
        model.preview(stack)
        runCurrent()
        model.confirm(stack, requireNotNull(model.state.value.stacks.getValue(stack).preview))
        runCurrent()
        ContentPrivacyBoundary.change { fixture.private.value = true }
        pending.complete(Unit)
        runCurrent()
        permittedAtCommit shouldBe false
        coVerify(exactly = 0) { fixture.repositories.getValue(stack).resumeLocalIncorporation(any(), any(), any()) }
        model.onDispose()
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `incorporated nonfavorite entries stay navigable independently of library filters`(stack: Stack) = runTest {
        val fixture = Fixture()
        val edition = EditionKey(fixture.scope.collectionId, stack, 789, "/retained")
        val entry = IncorporationEntry(
            edition.id, "Removed favorite", 789, "/retained", 42, true, emptyList(),
            details = listOf("Favorite: false"), incorporated = true,
        )
        val repository = fixture.repositories.getValue(stack)
        fixture.targets[stack to 42L] = ContentSyncTarget(repository, edition)
        coEvery { repository.localIncorporationJobs() } returns listOf(
            fixture.jobs.getValue(stack).copy(completed = 1, status = LocalIncorporationStatus.COMPLETE),
        )
        coEvery { repository.previewLocalIncorporation(any()) } returns
            fixture.previews.getValue(stack).copy(entries = listOf(entry))
        val model = fixture.model()
        runCurrent()
        model.state.value.stacks.getValue(stack).entries shouldBe listOf(entry)
        var opened: Long? = null
        model.openEntry(stack, entry) { opened = it }
        runCurrent()
        opened shouldBe 42L
        coVerify(exactly = 1) { repository.previewLocalIncorporation(any()) }
        coVerify(exactly = 0) { repository.startLocalIncorporation(any(), any()) }
        model.onDispose()
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `navigation revalidates identity and rejects a reused local row`(stack: Stack) = runTest {
        val fixture = Fixture()
        val edition = EditionKey(fixture.scope.collectionId, stack, 789, "/retained")
        val entry =
            IncorporationEntry(edition.id, "Retained", 789, "/retained", 42, true, emptyList(), incorporated = true)
        val repository = fixture.repositories.getValue(stack)
        fixture.targets[stack to 42L] = ContentSyncTarget(repository, edition)
        coEvery { repository.localIncorporationJobs() } returns listOf(
            fixture.jobs.getValue(stack).copy(completed = 1, status = LocalIncorporationStatus.COMPLETE),
        )
        coEvery { repository.previewLocalIncorporation(any()) } returns
            fixture.previews.getValue(stack).copy(entries = listOf(entry))
        val model = fixture.model()
        runCurrent()
        fixture.targets[stack to 42L] = ContentSyncTarget(
            repository,
            EditionKey(fixture.scope.collectionId, stack, 789, "/other"),
        )
        var opened: Long? = null
        model.openEntry(stack, entry) { opened = it }
        runCurrent()
        opened shouldBe null
        model.state.value.stacks.getValue(stack).failed shouldBe true
        coVerify(exactly = 1) { repository.previewLocalIncorporation(any()) }
        model.onDispose()
    }

    @Test
    fun `one stack can finish while another retains resumable work`(): Unit = runTest {
        val fixture = Fixture()
        val anime = fixture.repositories.getValue(Stack.ANIME)
        coEvery { anime.resumeLocalIncorporation(any(), any(), any()) } throws IllegalStateException("partial failure")
        val model = fixture.model()
        runCurrent()
        Stack.entries.forEach { stack ->
            model.preview(stack)
            runCurrent()
            model.confirm(stack, requireNotNull(model.state.value.stacks.getValue(stack).preview))
            runCurrent()
        }
        model.state.value.stacks.getValue(Stack.MANGA).jobs.single().status shouldBe LocalIncorporationStatus.COMPLETE
        model.state.value.stacks.getValue(Stack.ANIME).jobs.single().status shouldBe LocalIncorporationStatus.RUNNING
        model.state.value.stacks.getValue(Stack.ANIME).failed shouldBe true
        model.onDispose()

        coEvery { anime.localIncorporationJobs() } returns listOf(fixture.jobs.getValue(Stack.ANIME))
        coEvery { anime.resumeLocalIncorporation(any(), any(), any()) } returns
            fixture.jobs.getValue(Stack.ANIME).copy(completed = 1, status = LocalIncorporationStatus.COMPLETE)
        val reopened = fixture.model()
        runCurrent()
        reopened.resume(Stack.ANIME, reopened.state.value.stacks.getValue(Stack.ANIME).jobs.single())
        runCurrent()
        reopened.state.value.stacks.getValue(Stack.ANIME).jobs.single().status shouldBe
            LocalIncorporationStatus.COMPLETE
        coVerify(exactly = 1) { anime.startLocalIncorporation(any(), any()) }
        reopened.onDispose()
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `running job is available to resume without an automatic full preview`(stack: Stack) = runTest {
        val fixture = Fixture()
        val repository = fixture.repositories.getValue(stack)
        val job = fixture.jobs.getValue(stack)
        coEvery { repository.localIncorporationJobs() } returns listOf(job)
        val model = fixture.model()
        runCurrent()
        val observed = model.state.value.stacks.getValue(stack)
        observed.available shouldBe true
        observed.busy shouldBe false
        observed.failed shouldBe false
        observed.jobs shouldBe listOf(job)
        observed.entries shouldBe emptyList()
        coVerify(exactly = 0) { repository.previewLocalIncorporation(any()) }
        model.preview(stack)
        runCurrent()
        requireNotNull(model.state.value.stacks.getValue(stack).preview).preview shouldBe
            fixture.previews.getValue(stack)
        coVerify(exactly = 1) { repository.previewLocalIncorporation(any()) }
        model.onDispose()
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `refresh hides old navigation entries when resumable work appears`(stack: Stack) = runTest {
        val fixture = Fixture()
        val repository = fixture.repositories.getValue(stack)
        val job = fixture.jobs.getValue(stack)
        val entry = IncorporationEntry("stable", "Title", 42, "/title", 1, true, emptyList(), incorporated = true)
        coEvery { repository.localIncorporationJobs() } returns listOf(
            job.copy(completed = 1, status = LocalIncorporationStatus.COMPLETE),
        )
        coEvery { repository.previewLocalIncorporation(any()) } returns
            fixture.previews.getValue(stack).copy(entries = listOf(entry))
        val model = fixture.model()
        runCurrent()
        model.state.value.stacks.getValue(stack).entries shouldBe listOf(entry)
        coEvery { repository.localIncorporationJobs() } returns listOf(job)
        model.refresh(stack)
        runCurrent()
        model.state.value.stacks.getValue(stack).jobs shouldBe listOf(job)
        model.state.value.stacks.getValue(stack).entries shouldBe emptyList()
        model.state.value.stacks.getValue(stack).busy shouldBe false
        coVerify(exactly = 1) { repository.previewLocalIncorporation(any()) }
        model.onDispose()
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `targetStack limits init refresh to the observed stack`(stack: Stack) = runTest {
        val fixture = Fixture()
        val other = Stack.entries.single { it != stack }
        val model = fixture.model(targetStack = stack)
        runCurrent()
        coVerify(exactly = 1) { fixture.repositories.getValue(stack).localIncorporationJobs() }
        coVerify(exactly = 0) { fixture.repositories.getValue(other).localIncorporationJobs() }
        model.onDispose()
    }

    private class Fixture {
        val private = MutableStateFlow(false)
        val sourcePrivacy = Stack.entries.associateWith { MutableStateFlow(emptySet<String>()) }
        val repositories = Stack.entries.associateWith { mockk<SyncPersistence>() }
        val scope = SyncScope("collection", "epoch", "device")
        val targets = mutableMapOf<Pair<Stack, Long>, ContentSyncTarget?>()
        val previews = Stack.entries.associateWith { stack ->
            LocalIncorporationPreview(scope, stack, "fixed", emptyList(), emptyList(), emptyList(), 0, emptyMap())
        }
        val jobs = Stack.entries.associateWith { stack ->
            LocalIncorporationJob("job-${stack.name}", scope, stack, 0, 1, LocalIncorporationStatus.RUNNING)
        }
        private val preferences = mockk<BasePreferences>()
        private val sourcePreferences = mockk<SourcePreferences>()
        val provider = object : ContentSyncProvider {
            override suspend fun target(stack: Stack, editionId: Long, itemId: Long): ContentSyncTarget? =
                targets[stack to editionId]
            override suspend fun organizationTarget(stack: Stack): SyncPersistence = repositories.getValue(stack)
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
                coEvery { repository.localIncorporationJobs() } returns emptyList()
                coEvery { repository.previewLocalIncorporation(any()) } returns previews.getValue(stack)
                coEvery { repository.startLocalIncorporation(any(), any()) } returns jobs.getValue(stack)
                coEvery { repository.resumeLocalIncorporation(any(), any(), any()) } returns
                    jobs.getValue(stack).copy(completed = 1, status = LocalIncorporationStatus.COMPLETE)
            }
            ContentSessions.provider = provider
        }

        fun model(targetStack: Stack? = null) =
            LocalIncorporationScreenModel(preferences, sourcePreferences, targetStack)
    }
}
