package eu.kanade.tachiyomi.ui.sync

import aniyomi.domain.sync.causal.BackupImportConstraint
import aniyomi.domain.sync.causal.BackupImportConstraintException
import aniyomi.domain.sync.causal.BackupImportHistory
import aniyomi.domain.sync.causal.BackupImportPreview
import aniyomi.domain.sync.causal.BackupImportSource
import aniyomi.domain.sync.causal.ContentPrivacyBoundary
import aniyomi.domain.sync.causal.ContentSessions
import aniyomi.domain.sync.causal.ContentSyncProvider
import aniyomi.domain.sync.causal.ContentSyncTarget
import aniyomi.domain.sync.causal.LocalIncorporationJob
import aniyomi.domain.sync.causal.LocalIncorporationPreview
import aniyomi.domain.sync.causal.LocalIncorporationStatus
import aniyomi.domain.sync.causal.Stack
import aniyomi.domain.sync.causal.SyncPersistence
import aniyomi.domain.sync.causal.SyncScope
import eu.kanade.domain.base.BasePreferences
import eu.kanade.domain.source.service.SourcePreferences
import eu.kanade.tachiyomi.data.backup.importer.DecodedBackupImport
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

class BackupImportScreenModelTest {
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
        coVerify(exactly = 0) { fixture.repositories.getValue(stack).startBackupImport(any(), any(), any()) }
        model.readFile { fixture.decoded }
        runCurrent()
        model.preview(stack)
        runCurrent()
        val decision = requireNotNull(model.state.value.stacks.getValue(stack).preview)
        decision.preview.entries shouldBe emptyList()
        model.confirm(stack, decision)
        model.confirm(stack, decision)
        runCurrent()
        coVerify(exactly = 1) {
            fixture.repositories.getValue(stack).startBackupImport(decision.preview, emptySet(), any())
        }
        coVerify(exactly = 1) {
            fixture.repositories.getValue(stack).resumeBackupImport("job-${stack.name}", 8, any())
        }
        model.state.value.stacks.getValue(stack).jobs.single().status shouldBe LocalIncorporationStatus.COMPLETE
        model.state.value.stacks.getValue(stack).busy shouldBe false
        model.onDispose()
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `provider ABA invalidates a displayed decision`(stack: Stack) = runTest {
        val fixture = Fixture()
        val model = fixture.model()
        runCurrent()
        model.readFile { fixture.decoded }
        runCurrent()
        model.preview(stack)
        runCurrent()
        val decision = requireNotNull(model.state.value.stacks.getValue(stack).preview)
        ContentSessions.provider = null
        ContentSessions.provider = fixture.provider
        model.confirm(stack, decision)
        runCurrent()
        coVerify(exactly = 0) { fixture.repositories.getValue(stack).startBackupImport(any(), any(), any()) }
        model.state.value.stacks.getValue(stack).preview shouldBe null
        model.onDispose()
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `privacy ABA invalidates confirmation even when flow conflates`(stack: Stack) = runTest {
        val fixture = Fixture()
        val model = fixture.model()
        runCurrent()
        model.readFile { fixture.decoded }
        runCurrent()
        model.preview(stack)
        runCurrent()
        val decision = requireNotNull(model.state.value.stacks.getValue(stack).preview)
        ContentPrivacyBoundary.change { fixture.private.value = true }
        ContentPrivacyBoundary.change { fixture.private.value = false }
        model.confirm(stack, decision)
        runCurrent()
        coVerify(exactly = 0) { fixture.repositories.getValue(stack).startBackupImport(any(), any(), any()) }
        model.onDispose()
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `private extensions do not block backup import preview`(stack: Stack) = runTest {
        val fixture = Fixture()
        fixture.sourcePrivacy.getValue(stack).value = setOf("private.extension")
        val model = fixture.model()
        runCurrent()
        model.readFile { fixture.decoded }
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
        coEvery { fixture.repositories.getValue(stack).startBackupImport(any(), any(), any()) } throws
            IllegalStateException("inventory changed")
        val model = fixture.model()
        runCurrent()
        model.readFile { fixture.decoded }
        runCurrent()
        model.preview(stack)
        runCurrent()
        val decision = requireNotNull(model.state.value.stacks.getValue(stack).preview)
        model.confirm(stack, decision)
        runCurrent()
        model.state.value.stacks.getValue(stack).failed shouldBe true
        model.state.value.stacks.getValue(stack).preview shouldBe null
        coVerify(exactly = 0) { fixture.repositories.getValue(stack).resumeBackupImport(any(), any(), any()) }
        model.confirm(stack, decision)
        runCurrent()
        coVerify(exactly = 1) { fixture.repositories.getValue(stack).startBackupImport(any(), any(), any()) }
        model.onDispose()
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `late preview from an invalidated context cannot be shown`(stack: Stack) = runTest {
        val fixture = Fixture()
        val pending = CompletableDeferred<BackupImportPreview>()
        coEvery { fixture.repositories.getValue(stack).previewBackupImport(any(), any()) } coAnswers { pending.await() }
        val model = fixture.model()
        runCurrent()
        model.readFile { fixture.decoded }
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
        coEvery { fixture.repositories.getValue(stack).previewBackupImport(any(), any()) } returns
            fixture.previews.getValue(stack).copy(scope = SyncScope("other", "epoch", "device"))
        val model = fixture.model()
        runCurrent()
        model.readFile { fixture.decoded }
        runCurrent()
        model.preview(stack)
        runCurrent()
        model.state.value.stacks.getValue(stack).preview shouldBe null
        model.state.value.stacks.getValue(stack).failed shouldBe true
        coVerify(exactly = 0) { fixture.repositories.getValue(stack).startBackupImport(any(), any(), any()) }
        model.onDispose()
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `in flight confirmation loses durable authority after privacy transition`(stack: Stack) = runTest {
        val fixture = Fixture()
        val pending = CompletableDeferred<Unit>()
        var permittedAtCommit: Boolean? = null
        coEvery { fixture.repositories.getValue(stack).startBackupImport(any(), any(), any()) } coAnswers {
            val isCurrent = thirdArg<() -> Boolean>()
            pending.await()
            permittedAtCommit = isCurrent()
            check(isCurrent())
            fixture.jobs.getValue(stack)
        }
        val model = fixture.model()
        runCurrent()
        model.readFile { fixture.decoded }
        runCurrent()
        model.preview(stack)
        runCurrent()
        model.confirm(stack, requireNotNull(model.state.value.stacks.getValue(stack).preview))
        runCurrent()
        ContentPrivacyBoundary.change { fixture.private.value = true }
        pending.complete(Unit)
        runCurrent()
        permittedAtCommit shouldBe false
        coVerify(exactly = 0) { fixture.repositories.getValue(stack).resumeBackupImport(any(), any(), any()) }
        model.onDispose()
    }

    @Test
    fun `one stack can finish while another retains resumable work`(): Unit = runTest {
        val fixture = Fixture()
        val anime = fixture.repositories.getValue(Stack.ANIME)
        coEvery { anime.resumeBackupImport(any(), any(), any()) } throws IllegalStateException("partial failure")
        val model = fixture.model()
        runCurrent()
        Stack.entries.forEach { stack ->
            model.readFile { fixture.decoded }
            runCurrent()
            model.preview(stack)
            runCurrent()
            model.confirm(stack, requireNotNull(model.state.value.stacks.getValue(stack).preview))
            runCurrent()
        }
        model.state.value.stacks.getValue(Stack.MANGA).jobs.single().status shouldBe LocalIncorporationStatus.COMPLETE
        model.state.value.stacks.getValue(Stack.ANIME).jobs.single().status shouldBe LocalIncorporationStatus.RUNNING
        model.state.value.stacks.getValue(Stack.ANIME).failed shouldBe true
        model.onDispose()

        coEvery { anime.backupImportJobs() } returns listOf(fixture.jobs.getValue(Stack.ANIME))
        coEvery { anime.resumeBackupImport(any(), any(), any()) } returns
            fixture.jobs.getValue(Stack.ANIME).copy(completed = 1, status = LocalIncorporationStatus.COMPLETE)
        val reopened = fixture.model()
        runCurrent()
        reopened.resume(Stack.ANIME, reopened.state.value.stacks.getValue(Stack.ANIME).jobs.single())
        runCurrent()
        reopened.state.value.stacks.getValue(Stack.ANIME).jobs.single().status shouldBe
            LocalIncorporationStatus.COMPLETE
        coVerify(exactly = 1) { anime.startBackupImport(any(), any(), any()) }
        reopened.onDispose()
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `recovery is opt in and forwards only explicitly selected original dates`(stack: Stack) = runTest {
        val fixture = Fixture()
        val model = fixture.model()
        runCurrent()
        model.readFile { fixture.decoded }
        runCurrent()
        model.preview(stack)
        runCurrent()
        val decision = requireNotNull(model.state.value.stacks.getValue(stack).preview)
        model.confirm(stack, decision, setOf("deleted"))
        runCurrent()
        coVerify(exactly = 1) {
            fixture.repositories.getValue(stack).startBackupImport(decision.preview, setOf("deleted"), any())
        }
        model.onDispose()
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `changing file options discards old source and its consent`(stack: Stack) = runTest {
        val fixture = Fixture()
        val model = fixture.model()
        runCurrent()
        model.readFile { fixture.decoded }
        runCurrent()
        model.preview(stack)
        runCurrent()
        val decision = requireNotNull(model.state.value.stacks.getValue(stack).preview)
        model.clearFile()
        model.confirm(stack, decision, setOf("deleted"))
        runCurrent()
        model.state.value.fileId shouldBe null
        model.state.value.stacks.getValue(stack).source shouldBe null
        coVerify(exactly = 0) { fixture.repositories.getValue(stack).startBackupImport(any(), any(), any()) }
        model.onDispose()
    }

    @Test
    fun `late file decode cannot repopulate public preview after private transition`() = runTest {
        val fixture = Fixture()
        val pending = CompletableDeferred<DecodedBackupImport>()
        val model = fixture.model()
        runCurrent()
        model.readFile { pending.await() }
        runCurrent()
        ContentPrivacyBoundary.change { fixture.private.value = true }
        runCurrent()
        pending.complete(fixture.decoded)
        runCurrent()
        model.state.value.fileId shouldBe null
        model.state.value.stacks.values.all { it.source == null && it.preview == null } shouldBe true
        model.onDispose()
    }

    @Test
    fun `decode failures clear previous source without starting durable work`() = runTest {
        val fixture = Fixture()
        val model = fixture.model()
        runCurrent()
        model.readFile { fixture.decoded }
        runCurrent()
        model.readFile { error("invalid protobuf") }
        runCurrent()
        model.state.value.readFailed shouldBe true
        model.state.value.fileId shouldBe null
        model.state.value.stacks.values.all { it.source == null } shouldBe true
        fixture.repositories.values.forEach { repository ->
            coVerify(exactly = 0) { repository.startBackupImport(any(), any(), any()) }
        }
        model.onDispose()
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `file category constraints are actionable and a new choice clears the failed consent`(stack: Stack) = runTest {
        val fixture = Fixture()
        val repository = fixture.repositories.getValue(stack)
        coEvery { repository.previewBackupImport(any(), any()) } throws
            BackupImportConstraintException(BackupImportConstraint.FILE_CATEGORIES)
        val model = fixture.model()
        runCurrent()
        model.readFile { fixture.decoded }
        runCurrent()
        model.preview(stack)
        runCurrent()
        model.state.value.stacks.getValue(stack).constraint shouldBe BackupImportConstraint.FILE_CATEGORIES
        model.state.value.stacks.getValue(stack).preview shouldBe null
        coVerify(exactly = 0) { repository.startBackupImport(any(), any(), any()) }
        model.clearFile()
        model.state.value.stacks.getValue(stack).constraint shouldBe null
        coEvery { repository.previewBackupImport(any(), any()) } returns fixture.previews.getValue(stack)
        model.readFile { fixture.decoded }
        runCurrent()
        model.preview(stack)
        runCurrent()
        model.state.value.stacks.getValue(stack).failed shouldBe false
        model.state.value.stacks.getValue(stack).preview?.preview shouldBe fixture.previews.getValue(stack)
        model.onDispose()
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `a preview from another file cannot receive consent under the selected file hash`(stack: Stack) = runTest {
        val fixture = Fixture()
        val preview = fixture.previews.getValue(stack)
        coEvery { fixture.repositories.getValue(stack).previewBackupImport(any(), any()) } returns
            preview.copy(source = preview.source.copy(importSourceId = "b".repeat(64)))
        val model = fixture.model()
        runCurrent()
        model.readFile { fixture.decoded }
        runCurrent()
        model.preview(stack)
        runCurrent()
        model.state.value.stacks.getValue(stack).preview shouldBe null
        model.state.value.stacks.getValue(stack).failed shouldBe true
        coVerify(exactly = 0) { fixture.repositories.getValue(stack).startBackupImport(any(), any(), any()) }
        model.onDispose()
    }

    private class Fixture {
        val private = MutableStateFlow(false)
        val sourcePrivacy = Stack.entries.associateWith { MutableStateFlow(emptySet<String>()) }
        val repositories = Stack.entries.associateWith { mockk<SyncPersistence>() }
        private val scope = SyncScope("collection", "epoch", "device")
        val sources = Stack.entries.associateWith { stack ->
            BackupImportSource("a".repeat(64), stack, emptyList(), emptyList())
        }
        val decoded =
            DecodedBackupImport("a".repeat(64), false, sources.getValue(Stack.MANGA), sources.getValue(Stack.ANIME))
        val previews = Stack.entries.associateWith { stack ->
            BackupImportPreview(
                sources.getValue(stack), scope, stack, "fixed", emptyList(), emptyList(), emptyList(), emptyList(),
                listOf(BackupImportHistory("deleted", "Title", "Item", 123456L, setOf("barrier"))),
                LocalIncorporationPreview(scope, stack, "local", emptyList(), emptyList(), emptyList(), 0, emptyMap()),
            )
        }
        val jobs = Stack.entries.associateWith { stack ->
            LocalIncorporationJob("job-${stack.name}", scope, stack, 0, 1, LocalIncorporationStatus.RUNNING)
        }
        private val preferences = mockk<BasePreferences>()
        private val sourcePreferences = mockk<SourcePreferences>()
        val provider = object : ContentSyncProvider {
            override suspend fun target(stack: Stack, editionId: Long, itemId: Long): ContentSyncTarget? = null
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
                coEvery { repository.backupImportJobs() } returns emptyList()
                coEvery { repository.previewBackupImport(any(), any()) } returns previews.getValue(stack)
                coEvery { repository.startBackupImport(any(), any(), any()) } returns jobs.getValue(stack)
                coEvery { repository.resumeBackupImport(any(), any(), any()) } returns
                    jobs.getValue(stack).copy(completed = 1, status = LocalIncorporationStatus.COMPLETE)
            }
            ContentSessions.provider = provider
        }

        fun model() = BackupImportScreenModel(preferences, sourcePreferences, StandardTestDispatcher())
    }
}
