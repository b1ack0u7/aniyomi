package eu.kanade.tachiyomi.ui.sync

import aniyomi.domain.sync.causal.ClearHistory
import aniyomi.domain.sync.causal.ContentSessions
import aniyomi.domain.sync.causal.ContentSyncProvider
import aniyomi.domain.sync.causal.HistoryClearPreview
import aniyomi.domain.sync.causal.HistoryScope
import aniyomi.domain.sync.causal.Operation
import aniyomi.domain.sync.causal.Stack
import aniyomi.domain.sync.causal.StoredOperation
import aniyomi.domain.sync.causal.SyncPersistence
import aniyomi.domain.sync.causal.SyncScope
import eu.kanade.domain.base.BasePreferences
import eu.kanade.domain.source.service.SourcePreferences
import io.kotest.matchers.shouldBe
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource
import java.nio.file.Path

class HistoryCoordinatorTest {
    @TempDir
    lateinit var directory: Path

    @BeforeEach
    fun prepare() {
        Dispatchers.setMain(StandardTestDispatcher())
        ContentSessions.provider = null
    }

    @AfterEach
    fun detach() {
        ContentSessions.provider = null
        Dispatchers.resetMain()
    }

    @Test
    fun `journal failure before confirmation prevents both independent database writes`() = runTest {
        val fixture = Fixture()
        val blockedParent = directory.resolve("regular-file").toFile().apply { writeText("occupied") }
        val journal = HistoryClearJournal(blockedParent.resolve("journal.json"))
        val model = fixture.model(journal)
        runCurrent()
        model.preview()
        runCurrent()
        model.confirm(requireNotNull(model.state.value.preview))
        runCurrent()
        model.state.value.failed shouldBe true
        fixture.committed.values.all { it.isEmpty() } shouldBe true
        fixture.repositories.values.forEach { coVerify(exactly = 0) { it.clearHistory(any(), any(), any()) } }
        model.onDispose()
    }

    @Test
    fun `death after manga commit retains anime intent and retries the exact manga operation identity`() = runTest {
        val fixture = Fixture()
        fixture.dieAfterCommit = Stack.MANGA
        val journal = HistoryClearJournal(directory.resolve("journal.json").toFile())
        val first = fixture.model(journal)
        runCurrent()
        first.preview()
        runCurrent()
        first.confirm(requireNotNull(first.state.value.preview))
        runCurrent()
        val persisted = journal.read().single()
        persisted.parts.keys shouldBe Stack.entries.toSet()
        persisted.parts.values.all { it.state == HistoryClearLocalState.PENDING } shouldBe true
        fixture.committed.getValue(Stack.MANGA).size shouldBe 1
        fixture.committed.getValue(Stack.ANIME).size shouldBe 0
        first.onDispose()
        val reopened = fixture.model(HistoryClearJournal(directory.resolve("journal.json").toFile()))
        runCurrent()
        reopened.review(persisted.id, Stack.MANGA)
        runCurrent()
        reopened.resume(requireNotNull(reopened.state.value.review))
        runCurrent()
        fixture.committed.getValue(Stack.MANGA).keys shouldBe setOf(persisted.parts.getValue(Stack.MANGA).operationId)
        journal.read().single().parts.getValue(Stack.MANGA).state shouldBe HistoryClearLocalState.LOCAL_COMMITTED
        journal.read().single().parts.getValue(Stack.ANIME).state shouldBe HistoryClearLocalState.PENDING
        reopened.review(persisted.id, Stack.ANIME)
        runCurrent()
        reopened.resume(requireNotNull(reopened.state.value.review))
        runCurrent()
        fixture.committed.getValue(Stack.ANIME).keys shouldBe setOf(persisted.parts.getValue(Stack.ANIME).operationId)
        journal.read().single().parts.values.all { it.state == HistoryClearLocalState.LOCAL_COMMITTED } shouldBe true
        reopened.onDispose()
    }

    @Test
    fun `anime failure preserves manga success and resuming anime never authors manga twice`() = runTest {
        val fixture = Fixture()
        fixture.failBeforeCommit = Stack.ANIME
        val journal = HistoryClearJournal(directory.resolve("partial.json").toFile())
        val model = fixture.model(journal)
        runCurrent()
        model.preview()
        runCurrent()
        model.confirm(requireNotNull(model.state.value.preview))
        runCurrent()
        val persisted = journal.read().single()
        persisted.parts.getValue(Stack.MANGA).state shouldBe HistoryClearLocalState.LOCAL_COMMITTED
        persisted.parts.getValue(Stack.ANIME).state shouldBe HistoryClearLocalState.REVIEW_REQUIRED
        fixture.failBeforeCommit = null
        model.review(persisted.id, Stack.ANIME)
        runCurrent()
        model.resume(requireNotNull(model.state.value.review))
        runCurrent()
        fixture.committed.values.map { it.size } shouldBe listOf(1, 1)
        coVerify(exactly = 1) { fixture.repositories.getValue(Stack.MANGA).clearHistory(any(), any(), any()) }
        journal.read().single().parts.values.all { it.state == HistoryClearLocalState.LOCAL_COMMITTED } shouldBe true
        model.onDispose()
    }

    @Test
    fun `fresh review can resume only the uncommitted anime part after its observed stream changes`() = runTest {
        val fixture = Fixture()
        fixture.failBeforeCommit = Stack.ANIME
        val journal = HistoryClearJournal(directory.resolve("changed-context.json").toFile())
        val first = fixture.model(journal)
        runCurrent()
        first.preview()
        runCurrent()
        first.confirm(requireNotNull(first.state.value.preview))
        runCurrent()
        val persisted = journal.read().single()
        first.onDispose()
        fixture.failBeforeCommit = null
        fixture.contexts[Stack.ANIME] = mapOf("same-device" to 9L)
        val second = fixture.model(journal)
        runCurrent()
        second.review(persisted.id, Stack.ANIME)
        runCurrent()
        second.resume(requireNotNull(second.state.value.review))
        runCurrent()
        journal.read().single().parts.getValue(Stack.ANIME).state shouldBe HistoryClearLocalState.LOCAL_COMMITTED
        fixture.committed.getValue(Stack.ANIME).size shouldBe 1
        coVerify(exactly = 1) { fixture.repositories.getValue(Stack.MANGA).clearHistory(any(), any(), any()) }
        second.onDispose()
    }

    @Test
    fun `provider cannot label an anime repository commit as a manga success`() = runTest {
        val fixture = Fixture()
        every { fixture.repositories.getValue(Stack.MANGA).organizationStack } returns Stack.ANIME
        val journal = HistoryClearJournal(directory.resolve("wrong-stack.json").toFile())
        val model = fixture.model(journal)
        runCurrent()
        model.preview()
        runCurrent()
        model.state.value.preview shouldBe null
        model.state.value.failed shouldBe true
        model.confirm(emptyMap())
        runCurrent()
        journal.read() shouldBe emptyList()
        fixture.committed.values.all { it.isEmpty() } shouldBe true
        fixture.repositories.values.forEach { coVerify(exactly = 0) { it.clearHistory(any(), any(), any()) } }
        model.onDispose()
    }

    @Test
    fun `matching scope strings under another owner cannot resume the previous owners intent`() = runTest {
        val fixture = Fixture()
        fixture.failBeforeCommit = Stack.ANIME
        val journal = HistoryClearJournal(directory.resolve("owners.json").toFile())
        val first = fixture.model(journal)
        runCurrent()
        first.preview()
        runCurrent()
        first.confirm(requireNotNull(first.state.value.preview))
        runCurrent()
        val persisted = journal.read().single()
        first.onDispose()
        fixture.failBeforeCommit = null
        fixture.owner = "unrelated-account-and-authority"
        ContentSessions.provider = fixture.provider
        val second = fixture.model(journal)
        runCurrent()
        second.review(persisted.id, Stack.ANIME)
        runCurrent()
        second.state.value.review shouldBe null
        runCurrent()
        fixture.committed.getValue(Stack.ANIME).isEmpty() shouldBe true
        journal.read().single().parts.getValue(Stack.MANGA).state shouldBe HistoryClearLocalState.LOCAL_COMMITTED
        journal.read().single().parts.getValue(Stack.ANIME).state shouldBe HistoryClearLocalState.REVIEW_REQUIRED
        second.onDispose()
    }

    @ParameterizedTest
    @CsvSource("MANGA,false", "MANGA,true", "ANIME,false", "ANIME,true")
    fun `journal failure after a known database commit never downgrades success`(
        affected: Stack,
        afterWrite: Boolean,
    ) = runTest {
        val fixture = Fixture()
        val file = directory.resolve("known-success.json").toFile()
        var failOnce = true
        val journal = object : HistoryClearJournal(file) {
            override fun write(intents: List<HistoryClearIntent>) {
                val targetCommitted = intents.any {
                    it.parts[affected]?.state == HistoryClearLocalState.LOCAL_COMMITTED
                }
                if (failOnce && targetCommitted) {
                    failOnce = false
                    if (afterWrite) super.write(intents)
                    error("independent coordinator storage failure after database confirmation")
                }
                super.write(intents)
            }
        }
        val model = fixture.model(journal)
        runCurrent()
        model.preview()
        runCurrent()
        model.confirm(requireNotNull(model.state.value.preview))
        runCurrent()
        model.state.value.failed shouldBe true
        model.state.value.intents.single().parts.getValue(affected).state shouldBe
            HistoryClearLocalState.LOCAL_COMMITTED
        val persisted = journal.read().single()
        persisted.parts.getValue(affected).state shouldBe if (afterWrite) {
            HistoryClearLocalState.LOCAL_COMMITTED
        } else {
            HistoryClearLocalState.PENDING
        }
        fixture.committed.getValue(affected).size shouldBe 1
        if (affected == Stack.MANGA) fixture.committed.getValue(Stack.ANIME).size shouldBe 0
        model.refresh()
        runCurrent()
        model.state.value.intents.single().parts.getValue(affected).state shouldBe
            HistoryClearLocalState.LOCAL_COMMITTED
        coVerify(exactly = 1) { fixture.repositories.getValue(affected).clearHistory(any(), any(), any()) }
        model.onDispose()
        val reopened = fixture.model(HistoryClearJournal(file))
        runCurrent()
        for (stack in Stack.entries) {
            if (journal.read().single().parts.getValue(stack).state != HistoryClearLocalState.LOCAL_COMMITTED) {
                reopened.review(persisted.id, stack)
                runCurrent()
                reopened.resume(requireNotNull(reopened.state.value.review))
                runCurrent()
            }
        }
        fixture.committed.values.map { it.size } shouldBe listOf(1, 1)
        journal.read().single().parts.values.all { it.state == HistoryClearLocalState.LOCAL_COMMITTED } shouldBe true
        reopened.onDispose()
    }

    @Test
    fun `cancelled both preview callback cannot authorize the next preview`() = runTest {
        val fixture = Fixture()
        val journal = HistoryClearJournal(directory.resolve("preview-ownership.json").toFile())
        val model = fixture.model(journal)
        runCurrent()
        model.preview()
        runCurrent()
        val old = requireNotNull(model.state.value.preview)
        model.dismissPreview(old)
        model.preview()
        runCurrent()
        val fresh = requireNotNull(model.state.value.preview)
        (old === fresh) shouldBe false
        model.confirm(old)
        model.dismissPreview(old)
        runCurrent()
        (model.state.value.preview === fresh) shouldBe true
        journal.read() shouldBe emptyList()
        fixture.committed.values.all { it.isEmpty() } shouldBe true
        model.confirm(fresh)
        runCurrent()
        fixture.committed.values.map { it.size } shouldBe listOf(1, 1)
        journal.read().size shouldBe 1
        model.onDispose()
    }

    @Test
    fun `cancelled review callback cannot consume fresh consent for the same pending stack`() = runTest {
        val fixture = Fixture()
        fixture.failBeforeCommit = Stack.ANIME
        val journal = HistoryClearJournal(directory.resolve("review-ownership.json").toFile())
        val model = fixture.model(journal)
        runCurrent()
        model.preview()
        runCurrent()
        model.confirm(requireNotNull(model.state.value.preview))
        runCurrent()
        fixture.failBeforeCommit = null
        val id = journal.read().single().id
        model.review(id, Stack.ANIME)
        runCurrent()
        val old = requireNotNull(model.state.value.review)
        model.dismissReview(old)
        model.review(id, Stack.ANIME)
        runCurrent()
        val fresh = requireNotNull(model.state.value.review)
        (old === fresh) shouldBe false
        model.resume(old)
        model.dismissReview(old)
        runCurrent()
        (model.state.value.review === fresh) shouldBe true
        fixture.committed.getValue(Stack.ANIME).isEmpty() shouldBe true
        coVerify(exactly = 1) { fixture.repositories.getValue(Stack.ANIME).clearHistory(any(), any(), any()) }
        model.resume(fresh)
        runCurrent()
        fixture.committed.values.map { it.size } shouldBe listOf(1, 1)
        coVerify(exactly = 1) { fixture.repositories.getValue(Stack.MANGA).clearHistory(any(), any(), any()) }
        journal.read().single().parts.values.all { it.state == HistoryClearLocalState.LOCAL_COMMITTED } shouldBe true
        model.onDispose()
    }

    @Test
    fun `refresh marks locally committed stack confirmed only after outbox and controls clear`() = runTest {
        val fixture = Fixture()
        var mangaOutboxPending = true
        for ((stack, repository) in fixture.repositories) {
            coEvery { repository.outbox() } answers {
                if (stack == Stack.MANGA && mangaOutboxPending) {
                    fixture.committed.getValue(stack).values.toList()
                } else {
                    emptyList()
                }
            }
            coEvery { repository.privacyHeld() } returns emptyList()
            coEvery { repository.privacyControls() } returns emptyList()
            coEvery { repository.privacyReceipts() } returns emptyList()
        }
        val journal = HistoryClearJournal(directory.resolve("confirmed.json").toFile())
        val model = fixture.model(journal)
        runCurrent()
        model.preview()
        runCurrent()
        model.confirm(requireNotNull(model.state.value.preview))
        runCurrent()

        val intentId = journal.read().single().id
        model.state.value.confirmedParts shouldBe setOf(intentId to Stack.ANIME)

        mangaOutboxPending = false
        model.refresh()
        runCurrent()
        model.state.value.confirmedParts shouldBe setOf(intentId to Stack.MANGA, intentId to Stack.ANIME)
        model.state.value.hasConfirmedIntents shouldBe true
        model.pruneConfirmed()
        runCurrent()
        model.state.value.intents shouldBe emptyList()
        model.state.value.confirmedParts shouldBe emptySet()
        model.state.value.hasConfirmedIntents shouldBe false
        journal.read() shouldBe emptyList()
        model.onDispose()
    }

    @Test
    fun `single incorporated stack can preview and confirm without requiring both stacks`() = runTest {
        val fixture = Fixture()
        fixture.incorporatedStacks.remove(Stack.MANGA)
        val journal = HistoryClearJournal(directory.resolve("single-stack.json").toFile())
        val model = fixture.model(journal)
        runCurrent()
        model.state.value.availableStacks shouldBe setOf(Stack.ANIME)
        model.preview()
        runCurrent()
        val preview = requireNotNull(model.state.value.preview)
        preview.keys shouldBe setOf(Stack.ANIME)
        model.confirm(preview)
        runCurrent()
        val persisted = journal.read().single()
        persisted.parts.keys shouldBe setOf(Stack.ANIME)
        persisted.parts.getValue(Stack.ANIME).state shouldBe HistoryClearLocalState.LOCAL_COMMITTED
        fixture.committed.getValue(Stack.ANIME).size shouldBe 1
        fixture.committed.getValue(Stack.MANGA).size shouldBe 0
        model.onDispose()
    }

    private class Fixture {
        private val preferences = mockk<BasePreferences>()
        private val sourcePreferences = mockk<SourcePreferences>()
        val repositories = Stack.entries.associateWith { mockk<SyncPersistence>() }
        val committed = Stack.entries.associateWith { mutableMapOf<String, StoredOperation>() }
        val contexts = Stack.entries.associateWith { emptyMap<String, Long>() }.toMutableMap()
        var failBeforeCommit: Stack? = null
        var dieAfterCommit: Stack? = null
        var owner = "stable-account-authority-and-database"
        val incorporatedStacks = Stack.entries.toMutableSet()
        val provider = object : ContentSyncProvider {
            override suspend fun target(stack: Stack, editionId: Long, itemId: Long) = null
            override suspend fun organizationTarget(stack: Stack) =
                repositories.getValue(stack).takeIf { stack in incorporatedStacks }
            override fun permitsLegacyHistory(stack: Stack) = stack !in incorporatedStacks
            override fun historyIntentOwner(stack: Stack) = owner
        }

        init {
            every { preferences.incognitoMode().get() } returns false
            every { sourcePreferences.incognitoMangaExtensions().get() } returns emptySet()
            every { sourcePreferences.incognitoAnimeExtensions().get() } returns emptySet()
            for ((stack, repository) in repositories) {
                val scope = SyncScope("same-collection", "same-epoch", "same-device")
                every { repository.scope } returns scope
                every { repository.organizationStack } returns stack
                coEvery { repository.previewHistoryClear(null, null, any()) } answers {
                    check(thirdArg<() -> Boolean>()())
                    HistoryClearPreview(scope, stack, HistoryScope(), contexts.getValue(stack), emptyList())
                }
                coEvery { repository.committedHistoryClear(any(), any(), any()) } answers {
                    check(thirdArg<() -> Boolean>()())
                    committed.getValue(stack)[secondArg<String>()]
                }
                coEvery { repository.clearHistory(any(), any(), any()) } answers {
                    check(thirdArg<() -> Boolean>()())
                    check(failBeforeCommit != stack) { "independent pre-commit failure" }
                    val id = secondArg<String>()
                    val stored = committed.getValue(stack).getOrPut(id) {
                        check(firstArg<HistoryClearPreview>().context == contexts.getValue(stack)) { "stale context" }
                        StoredOperation.create(
                            Operation(
                                scope.collectionId,
                                stack,
                                scope.dataEpoch,
                                scope.deviceId,
                                (contexts.getValue(stack)[scope.deviceId] ?: 0L) + 1,
                                id,
                                ClearHistory(HistoryScope()),
                                context = contexts.getValue(stack),
                            ),
                        )
                    }
                    if (dieAfterCommit == stack) {
                        dieAfterCommit = null
                        throw CancellationException("independent death after commit before coordinator write")
                    }
                    stored
                }
            }
            ContentSessions.provider = provider
        }

        fun model(journal: HistoryClearJournal) =
            HistoryClearScreenModel(preferences, sourcePreferences, StandardTestDispatcher(), journal)
    }
}
