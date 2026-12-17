package aniyomi.data.sync.causal

import aniyomi.domain.sync.causal.ContentSession
import aniyomi.domain.sync.causal.ContentSessions
import aniyomi.domain.sync.causal.ContentSyncProvider
import aniyomi.domain.sync.causal.ContentSyncTarget
import aniyomi.domain.sync.causal.DeclareEdition
import aniyomi.domain.sync.causal.DeclareItem
import aniyomi.domain.sync.causal.EditionKey
import aniyomi.domain.sync.causal.Field
import aniyomi.domain.sync.causal.ItemKey
import aniyomi.domain.sync.causal.LocalContentMetadata
import aniyomi.domain.sync.causal.Operation
import aniyomi.domain.sync.causal.Position
import aniyomi.domain.sync.causal.ResetProgress
import aniyomi.domain.sync.causal.SetCompletion
import aniyomi.domain.sync.causal.SetFavorite
import aniyomi.domain.sync.causal.Stack
import aniyomi.domain.sync.causal.StoredOperation
import aniyomi.domain.sync.causal.SyncCommand
import aniyomi.domain.sync.causal.SyncPersistence
import aniyomi.domain.sync.causal.SyncReducer
import aniyomi.domain.sync.causal.SyncState
import io.kotest.matchers.shouldBe
import io.mockk.every
import io.mockk.mockkObject
import io.mockk.unmockkObject
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource

class ContentSessionProjectionEffectsTest {
    @AfterEach
    fun detach() {
        ContentSessions.provider = null
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `opening and accepting a title session do not add global replays to a local mutation`(
        stack: Stack,
    ) = runBlocking<Unit> {
        SyncSqliteFixture(stack).use { f ->
            val bound = f.bind()
            bound.repository.prepareReviewedBackupProjection(128) {} shouldBe true
            val replaySizes = mutableListOf<Int>()
            mockkObject(SyncReducer)
            try {
                every { SyncReducer.reduce(any(), any()) } answers {
                    replaySizes += firstArg<Collection<Operation>>().size
                    callOriginal()
                }
                val session = bound.open()
                replaySizes shouldBe emptyList()
                session.completion(true) shouldBe true
                session.permitsEffects(Field.COMPLETION, true) shouldBe true
                replaySizes shouldBe emptyList()
            } finally {
                unmockkObject(SyncReducer)
            }
        }
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `primary manual completion keeps conflicting candidate durable without authorizing completion effects`(
        stack: Stack,
    ) = runBlocking<Unit> {
        SyncSqliteFixture(stack).use { f ->
            val bound = f.bind()
            val session = bound.open()
            val cycle = bound.repository.state().itemCycles.getValue(bound.item.id)
            bound.repository.author(SetCompletion(bound.edition.id, bound.item.id, cycle, false, true))
            val before = bound.repository.outbox().size
            session.completion(true) shouldBe true
            bound.repository.outbox().size shouldBe before + 1
            session.permitsEffects shouldBe false
            session.permitsEffects(Field.COMPLETION, true) shouldBe false
            f.scalar("SELECT ${f.completionColumn} FROM ${f.itemTable}") shouldBe "0"
        }
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `primary favorite candidate cannot authorize cover removal or tracker binding before projection`(
        stack: Stack,
    ) = runBlocking<Unit> {
        SyncSqliteFixture(stack).use { f ->
            val bound = f.bind()
            val session = ContentSessions.openEdition(stack, bound.parentId, false)
            bound.repository.author(SetFavorite(bound.edition.id, false))
            val before = bound.repository.outbox().size
            session.favorite(true) shouldBe true
            bound.repository.outbox().size shouldBe before + 1
            session.permitsEffects(Field.FAVORITE, true) shouldBe false
            f.scalar("SELECT favorite FROM ${f.titleTable}") shouldBe "0"
        }
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `checkpoint preserves accepted progress while conflicting completion cannot escape through another field`(
        stack: Stack,
    ) = runBlocking<Unit> {
        SyncSqliteFixture(stack).use { f ->
            val bound = f.bind()
            val session = bound.open()
            val cycle = bound.repository.state().itemCycles.getValue(bound.item.id)
            bound.repository.author(SetCompletion(bound.edition.id, bound.item.id, cycle, false, true))
            val position = if (stack == Stack.MANGA) Position.Pages(12) else Position.Milliseconds(12)
            session.checkpoint(position, completed = true, occurredAtUtcMs = 1700000000123) shouldBe true
            session.permitsEffects(Field.COMPLETION, true) shouldBe false
            f.scalar("SELECT ${f.progressColumn} FROM ${f.itemTable}") shouldBe "12"
            f.scalar("SELECT ${f.completionColumn} FROM ${f.itemTable}") shouldBe "0"
            session.bookmark(true) shouldBe true
            session.permitsEffects(Field.BOOKMARK, true) shouldBe true
            session.permitsEffects(Field.COMPLETION, true) shouldBe false
        }
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `accepted public effects survive unrelated fields but an accepted unmark invalidates old mark callback`(
        stack: Stack,
    ) = runBlocking<Unit> {
        SyncSqliteFixture(stack).use { f ->
            val bound = f.bind()
            val session = bound.open()
            session.completion(true) shouldBe true
            session.permitsEffects(Field.COMPLETION, true) shouldBe true
            session.bookmark(true) shouldBe true
            session.permitsEffects(Field.COMPLETION, true) shouldBe true
            session.completion(false, resetPosition = true) shouldBe true
            session.permitsEffects(Field.COMPLETION, true) shouldBe false
            session.permitsEffects(Field.COMPLETION, false) shouldBe true
            f.scalar("SELECT ${f.completionColumn} FROM ${f.itemTable}") shouldBe "0"
            f.scalar("SELECT COUNT(*) FROM ${f.historyTable}") shouldBe "0"
        }
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `primary scope transition closes mutation without legacy fallback or outbox writes`(
        stack: Stack,
    ) = runBlocking<Unit> {
        SyncSqliteFixture(stack).use { f ->
            val bound = f.bind()
            val session = bound.open()
            val before = bound.repository.outbox()
            ContentSessions.provider = null
            session.resumeToken() shouldBe null
            session.completion(true) shouldBe true
            session.permitsEffects(Field.COMPLETION, true) shouldBe false
            bound.repository.outbox() shouldBe before
            f.scalar("SELECT ${f.completionColumn} FROM ${f.itemTable}") shouldBe "0"
        }
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `projection read failure after durable commit retries identical command without a second write`(
        stack: Stack,
    ) = runBlocking<Unit> {
        SyncSqliteFixture(stack).use { f ->
            val bound = f.bind()
            var committed = false
            var failRead = true
            val wrapper = object : SyncPersistence by bound.repository {
                override suspend fun authorBatch(
                    commands: List<SyncCommand>,
                    metadata: LocalContentMetadata?,
                ): List<StoredOperation> = bound.repository.authorBatch(commands, metadata).also { committed = true }

                override suspend fun reviewedBackupStates(editions: Set<EditionKey>): Map<String, SyncState> {
                    if (committed && failRead) {
                        failRead = false
                        error("projection read interrupted")
                    }
                    return bound.repository.reviewedBackupStates(editions)
                }
            }
            bound.install(wrapper)
            val session = bound.open()
            val before = bound.repository.outbox().size
            assertThrows<IllegalStateException> { session.completion(true) }
            session.permitsEffects(Field.COMPLETION, true) shouldBe false
            bound.repository.outbox().size shouldBe before + 1
            session.completion(true) shouldBe true
            session.permitsEffects(Field.COMPLETION, true) shouldBe true
            bound.repository.outbox().size shouldBe before + 1
        }
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `old cycle completion remains durable but cannot authorize effects after a concurrent reset`(
        stack: Stack,
    ) = runBlocking<Unit> {
        SyncSqliteFixture(stack).use { f ->
            val bound = f.bind()
            val session = bound.open()
            val cycle = bound.repository.state().itemCycles.getValue(bound.item.id)
            bound.repository.author(ResetProgress(bound.edition.id, bound.item.id, cycle))
            val before = bound.repository.outbox().size
            session.completion(true) shouldBe true
            bound.repository.outbox().size shouldBe before + 1
            session.permitsEffects(Field.COMPLETION, true) shouldBe false
            f.scalar("SELECT ${f.completionColumn} FROM ${f.itemTable}") shouldBe "0"
        }
    }

    private suspend fun SyncSqliteFixture.bind(): Bound {
        val (parentId, childId) = seed()
        val repository = repository()
        val edition = EditionKey("collection", stack, 1, "/title")
        val item = ItemKey(edition.id, "/item")
        repository.bindEdition(edition, parentId)
        repository.bindItem(item, childId)
        repository.author(DeclareEdition(edition, "Public title", "Fixture"))
        repository.author(DeclareItem(item, "Public item"))
        return Bound(stack, parentId, childId, repository, edition, item).also { it.install(repository) }
    }

    private data class Bound(
        val stack: Stack,
        val parentId: Long,
        val childId: Long,
        val repository: SyncPersistence,
        val edition: EditionKey,
        val item: ItemKey,
    ) {
        fun install(persistence: SyncPersistence) {
            ContentSessions.provider = ContentSyncProvider { _, _, child ->
                ContentSyncTarget(persistence, edition, item.takeIf { child != -1L })
            }
        }

        suspend fun open(): ContentSession = ContentSessions.open(stack, parentId, childId, false)
    }
}
