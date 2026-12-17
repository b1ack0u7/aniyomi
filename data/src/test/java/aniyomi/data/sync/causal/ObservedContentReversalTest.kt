package aniyomi.data.sync.causal

import aniyomi.domain.sync.causal.ContentSessionBatchTarget
import aniyomi.domain.sync.causal.ContentSessions
import aniyomi.domain.sync.causal.ContentSyncProvider
import aniyomi.domain.sync.causal.ContentSyncTarget
import aniyomi.domain.sync.causal.CycleRef
import aniyomi.domain.sync.causal.DeclareEdition
import aniyomi.domain.sync.causal.DeclareItem
import aniyomi.domain.sync.causal.EditionKey
import aniyomi.domain.sync.causal.Field
import aniyomi.domain.sync.causal.FieldRef
import aniyomi.domain.sync.causal.ItemKey
import aniyomi.domain.sync.causal.ProgressCycles
import aniyomi.domain.sync.causal.SetBookmark
import aniyomi.domain.sync.causal.SetCompletion
import aniyomi.domain.sync.causal.SimulatedReplica
import aniyomi.domain.sync.causal.Stack
import aniyomi.domain.sync.causal.SyncPersistence
import aniyomi.domain.sync.causal.Value
import io.kotest.matchers.shouldBe
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource

class ObservedContentReversalTest {
    @AfterEach
    fun detach() {
        ContentSessions.provider = null
    }

    private suspend fun SyncSqliteFixture.connected(): Bound {
        val (title, child) = seed()
        val repository = repository()
        val edition = EditionKey(repository.scope.collectionId, stack, 1, "/title")
        val item = ItemKey(edition.id, "/item")
        val root = ProgressCycles.editionRoot(edition.collectionId, stack, edition.id)
        val cycle = CycleRef(root, ProgressCycles.itemRoot(root, item.id))
        repository.author(DeclareEdition(edition, "Title", "Source"))
        repository.bindEdition(edition, title)
        repository.author(DeclareItem(item, "Item"))
        repository.bindItem(item, child)
        repository.author(SetBookmark(edition.id, item.id, false))
        repository.author(SetCompletion(edition.id, item.id, cycle, false, true))
        ContentSessions.provider = object : ContentSyncProvider {
            override suspend fun target(stack: Stack, editionId: Long, itemId: Long) =
                ContentSyncTarget(repository, edition, if (itemId == -1L) null else item)

            override suspend fun capture(
                stack: Stack,
                editionId: Long,
                itemIds: List<Long>,
                isCurrent: () -> Boolean,
            ): ContentSessionBatchTarget = ContentSessionBatchTarget(
                repository,
                repository.captureContentSessions(editionId, itemIds, isCurrent)!!,
            )
        }
        val remote = SimulatedReplica(edition.collectionId, stack, repository.scope.dataEpoch, "tablet")
        repository.outbox().forEach(remote::receive)
        return Bound(repository, title, child, edition, item, cycle, remote)
    }

    private data class Bound(
        val repository: SyncPersistence,
        val title: Long,
        val child: Long,
        val edition: EditionKey,
        val item: ItemKey,
        val cycle: CycleRef,
        val remote: SimulatedReplica,
    ) {
        val bookmark = FieldRef(Field.BOOKMARK, edition.id, item.id)
        val completion = FieldRef(Field.COMPLETION, edition.id, item.id, cycle = cycle)

        suspend fun open() = requireNotNull(
            ContentSessions.openBatch(edition.stack, title, listOf(child), false)[child],
        )

        suspend fun remoteMarks(value: Boolean) {
            for ((field, payload) in listOf(
                bookmark to SetBookmark(edition.id, item.id, value),
                completion to SetCompletion(edition.id, item.id, cycle, value, true),
            )) {
                repository.receive(remote.author(payload, remote.state.registers.getValue(field).provenance).bytes())
            }
        }
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `newly displayed remote true can be reversed without changing the old view basis`(stack: Stack) =
        runBlocking<Unit> {
            SyncSqliteFixture(stack).use { fixture ->
                val f = fixture.connected()
                val oldView = f.open()
                val oldToken = oldView.resumeToken()
                oldView.observedValues!!.bookmark shouldBe false
                oldView.observedValues!!.completion shouldBe false
                f.remoteMarks(true)
                val view = f.open()
                view.observedValues!!.bookmark shouldBe true
                view.observedValues!!.completion shouldBe true
                oldView.observedValues!!.bookmark shouldBe false
                oldView.observedValues!!.completion shouldBe false
                oldView.resumeToken() shouldBe oldToken
                val observed = f.repository.state()
                view.bookmark(false) shouldBe true
                view.completion(false, resetPosition = true) shouldBe true
                val result = f.repository.state()
                for (field in listOf(f.bookmark, f.completion)) {
                    result.registers.getValue(field).value shouldBe Value.BooleanValue(false)
                    result.registers.getValue(field).conflictId shouldBe null
                    val written = f.repository.outbox().last {
                        when (it.operation.payload) {
                            is SetBookmark -> field == f.bookmark
                            is SetCompletion -> field == f.completion
                            else -> false
                        }
                    }
                    written.operation.basis shouldBe observed.registers.getValue(field).provenance
                }
                fixture.scalar("SELECT user_bookmark FROM ${fixture.itemTable}") shouldBe "0"
                fixture.scalar("SELECT ${fixture.completionColumn} FROM ${fixture.itemTable}") shouldBe "0"
            }
        }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `a remote change after display remains outside the action basis`(stack: Stack) = runBlocking<Unit> {
        SyncSqliteFixture(stack).use { fixture ->
            val f = fixture.connected()
            f.remoteMarks(true)
            val view = f.open()
            val observed = f.repository.state()
            f.remoteMarks(false)
            view.observedValues!!.bookmark shouldBe true
            view.observedValues!!.completion shouldBe true
            view.bookmark(true) shouldBe true
            view.completion(true, resetPosition = false) shouldBe true
            val state = f.repository.state()
            for (field in listOf(f.bookmark, f.completion)) {
                state.registers.getValue(field).value shouldBe null
                state.registers.getValue(field).candidates.map { it.value }.toSet() shouldBe
                    setOf(Value.BooleanValue(true), Value.BooleanValue(false))
                val written = f.repository.outbox().last {
                    when (it.operation.payload) {
                        is SetBookmark -> field == f.bookmark
                        is SetCompletion -> field == f.completion
                        else -> false
                    }
                }
                written.operation.basis shouldBe observed.registers.getValue(field).provenance
            }
        }
    }
}
