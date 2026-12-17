package aniyomi.data.sync.causal

import aniyomi.domain.sync.causal.CreateCategory
import aniyomi.domain.sync.causal.CycleRef
import aniyomi.domain.sync.causal.DeclareEdition
import aniyomi.domain.sync.causal.EditCategory
import aniyomi.domain.sync.causal.EditionKey
import aniyomi.domain.sync.causal.Field
import aniyomi.domain.sync.causal.FieldRef
import aniyomi.domain.sync.causal.Operation
import aniyomi.domain.sync.causal.OrganizationEdition
import aniyomi.domain.sync.causal.ResetProgress
import aniyomi.domain.sync.causal.ResolveConflict
import aniyomi.domain.sync.causal.SetFavorite
import aniyomi.domain.sync.causal.SetSeasonParent
import aniyomi.domain.sync.causal.SimulatedReplica
import aniyomi.domain.sync.causal.Stack
import aniyomi.domain.sync.causal.StoredOperation
import aniyomi.domain.sync.causal.SyncCommand
import aniyomi.domain.sync.causal.SyncPersistence
import aniyomi.domain.sync.causal.Value
import io.kotest.matchers.shouldBe
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource
import org.junit.jupiter.params.provider.ValueSource

class DecisionReceiptBoundaryTest {
    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `unapplied receipts do not prevent a valid content reset`(stack: Stack) = runBlocking<Unit> {
        SyncSqliteFixture(stack).use { fixture ->
            val repository = fixture.repository()
            val local = fixture.seed().first
            val edition = EditionKey("collection", stack, 1, "/title")
            repository.bindEdition(edition, local)
            repository.author(DeclareEdition(edition, "Title", "Source"))
            receiveUnapplied(repository, stack)
            val preview = repository.captureContentDecision(edition, local, null, null) { true }
            val cycle = preview.state.editionCycles.getValue(edition.id)
            repository.authorContentDecision(
                preview,
                SyncCommand(ResetProgress(edition.id, base = CycleRef(cycle, "title")), emptySet(), "reset"),
            ) { true }
            (repository.state().editionCycles.getValue(edition.id) != cycle) shouldBe true
            repository.state().rejected.keys shouldBe preview.state.rejected.keys
            repository.state().pendingOperationIds shouldBe preview.state.pendingOperationIds
        }
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `forged pending receipt cannot make a later applied decision part of the old preview`(stack: Stack) =
        runBlocking<Unit> {
            SyncSqliteFixture(stack).use { fixture ->
                val repository = fixture.repository()
                val local = fixture.seed().first
                val edition = EditionKey("collection", stack, 1, "/title")
                repository.bindEdition(edition, local)
                val declaration = repository.author(DeclareEdition(edition, "Title", "Source"))
                receiveUnapplied(repository, stack)
                val preview = repository.captureContentDecision(edition, local, null, null) { true }
                val peer = SimulatedReplica("collection", stack, "epoch", "late-peer")
                peer.receive(declaration)
                val later = peer.author(SetFavorite(edition.id, true))
                repository.receive(later.bytes())
                val forged = preview.copy(
                    state = repository.state().copy(
                        pendingOperationIds = preview.state.pendingOperationIds + later.operation.operationId,
                    ),
                )
                val state = repository.state()
                val outbox = repository.outbox()
                val cycle = preview.state.editionCycles.getValue(edition.id)
                runCatching {
                    repository.authorContentDecision(
                        forged,
                        SyncCommand(ResetProgress(edition.id, base = CycleRef(cycle, "title")), emptySet(), "forged"),
                    ) { true }
                }.isFailure shouldBe true
                repository.state() shouldBe state
                repository.outbox() shouldBe outbox
            }
        }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `an observed pending receipt becoming applied requires a new preview`(stack: Stack) = runBlocking<Unit> {
        SyncSqliteFixture(stack).use { fixture ->
            val repository = fixture.repository()
            val local = fixture.seed().first
            val edition = EditionKey("collection", stack, 1, "/title")
            repository.bindEdition(edition, local)
            repository.author(DeclareEdition(edition, "Title", "Source"))
            receiveUnapplied(repository, stack)
            val preview = repository.captureContentDecision(edition, local, null, null) { true }
            val dependency = StoredOperation.create(
                Operation(
                    "collection",
                    stack,
                    "epoch",
                    "missing-peer",
                    1,
                    "missing-dependency",
                    DeclareEdition(EditionKey("collection", stack, 3, "/dependency"), "Dependency", "Source"),
                ),
            )
            repository.receive(dependency.bytes())
            ("pending-receipt" in repository.state().appliedOperationIds) shouldBe true
            val state = repository.state()
            val outbox = repository.outbox()
            val cycle = preview.state.editionCycles.getValue(edition.id)
            runCatching {
                repository.authorContentDecision(
                    preview,
                    SyncCommand(ResetProgress(edition.id, base = CycleRef(cycle, "title")), emptySet(), "stale"),
                ) { true }
            }.isFailure shouldBe true
            repository.state() shouldBe state
            repository.outbox() shouldBe outbox
        }
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `unapplied receipts do not prevent a valid category conflict choice`(stack: Stack) = runBlocking<Unit> {
        SyncSqliteFixture(stack).use { fixture ->
            val repository = fixture.repository()
            fixture.seedCategory(10, "Initial")
            repository.bindCategory("category", 10)
            val create = repository.author(CreateCategory("category", "Initial"))
            val peer = SimulatedReplica("collection", stack, "epoch", "peer")
            peer.receive(create)
            repository.author(EditCategory("category", "Mine"), setOf(create.operation.operationId))
            repository.receive(
                peer.author(EditCategory("category", "Theirs"), setOf(create.operation.operationId)).bytes(),
            )
            receiveUnapplied(repository, stack)
            val field = FieldRef(Field.CATEGORY_NAME, categoryId = "category")
            val preview = repository.previewOrganizationConflict(field) { true }
            repository.resolveOrganizationConflict(
                preview,
                SyncCommand(
                    ResolveConflict(field, preview.conflictId, Value.TextValue("Mine")),
                    preview.basis,
                    "category-choice",
                ),
            ) { true }
            repository.state().organization.registers.getValue(field).value shouldBe Value.TextValue("Mine")
            repository.state().rejected.keys shouldBe preview.state.rejected.keys
            repository.state().pendingOperationIds shouldBe preview.state.pendingOperationIds
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = [false, true])
    fun `unapplied receipts do not prevent a valid season cycle removal`(beforePreview: Boolean) = runBlocking<Unit> {
        SyncSqliteFixture(Stack.ANIME).use { fixture ->
            val repository = fixture.repository()
            val editions = listOf("/a", "/b").map { url ->
                val local = fixture.seed(url).first
                val key = EditionKey("collection", Stack.ANIME, 1, url)
                repository.bindEdition(key, local)
                OrganizationEdition(key, local)
            }
            val peer = SimulatedReplica("collection", Stack.ANIME, "epoch", "peer")
            editions.forEach { peer.receive(repository.author(DeclareEdition(it.key, "Title", "Source"))) }
            val a = editions[0].key
            val b = editions[1].key
            repository.author(SetSeasonParent(a.id, b.id, "1"))
            repository.receive(peer.author(SetSeasonParent(b.id, a.id, "2")).bytes())
            if (beforePreview) receiveUnapplied(repository, Stack.ANIME)
            val preview = repository.previewSeasonCycle(a.id, editions) { true }
            if (!beforePreview) receiveUnapplied(repository, Stack.ANIME)
            repository.breakSeasonCycle(
                preview,
                SyncCommand(SetSeasonParent(a.id, null, "1"), preview.basis, "break-cycle"),
            ) { true }
            repository.state().organization.seasonCycles shouldBe emptySet()
            repository.state().rejected.keys shouldBe setOf("rejected-receipt")
            repository.state().pendingOperationIds shouldBe setOf("pending-receipt")
            repository.outbox().last().operation.context shouldBe preview.context
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = [false, true])
    fun `unapplied receipts do not prevent a valid season conflict choice`(beforePreview: Boolean) = runBlocking<Unit> {
        SyncSqliteFixture(Stack.ANIME).use { fixture ->
            val repository = fixture.repository()
            val editions = listOf("/child", "/a", "/b").map { url ->
                val local = fixture.seed(url).first
                val key = EditionKey("collection", Stack.ANIME, 1, url)
                repository.bindEdition(key, local)
                OrganizationEdition(key, local)
            }
            val peer = SimulatedReplica("collection", Stack.ANIME, "epoch", "peer")
            editions.forEach { peer.receive(repository.author(DeclareEdition(it.key, "Title", "Source"))) }
            val child = editions[0].key
            val a = editions[1].key
            val b = editions[2].key
            repository.author(SetSeasonParent(child.id, a.id, "1"))
            repository.receive(peer.author(SetSeasonParent(child.id, b.id, "2")).bytes())
            if (beforePreview) receiveUnapplied(repository, Stack.ANIME)
            val field = FieldRef(Field.SEASON_PARENT, child.id)
            val preview = repository.previewSeasonConflict(field, editions) { true }
            if (!beforePreview) receiveUnapplied(repository, Stack.ANIME)
            repository.resolveSeasonConflict(
                preview,
                SyncCommand(
                    ResolveConflict(field, preview.conflictId, Value.SeasonParentValue(a.id, "1")),
                    preview.basis,
                    "season-choice",
                ),
            ) { true }
            repository.state().organization.registers.getValue(field).value shouldBe Value.SeasonParentValue(a.id, "1")
            repository.state().rejected.keys shouldBe setOf("rejected-receipt")
            repository.state().pendingOperationIds shouldBe setOf("pending-receipt")
            repository.outbox().last().operation.context shouldBe preview.context
        }
    }

    private suspend fun receiveUnapplied(repository: SyncPersistence, stack: Stack) {
        val rejected = StoredOperation.create(
            Operation(
                "collection",
                stack,
                "epoch",
                "bad-peer",
                1,
                "rejected-receipt",
                ResolveConflict(FieldRef(Field.CATEGORY_ORDER), "unknown-conflict", Value.IdsValue(emptyList())),
                basis = setOf("unobserved-basis"),
            ),
        )
        repository.receive(rejected.bytes())
        repository.state().rejected.keys shouldBe setOf("rejected-receipt")
        val pending = StoredOperation.create(
            Operation(
                "collection",
                stack,
                "epoch",
                "pending-peer",
                1,
                "pending-receipt",
                DeclareEdition(EditionKey("collection", stack, 2, "/pending"), "Pending", "Source"),
                mapOf("missing-peer" to 1L),
            ),
        )
        repository.receive(pending.bytes())
        repository.state().pendingOperationIds shouldBe setOf("pending-receipt")
        repository.checkpoints().keys.any { it in setOf("bad-peer", "pending-peer") } shouldBe false
    }
}
