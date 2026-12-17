package aniyomi.data.sync.causal

import aniyomi.domain.sync.causal.Advance
import aniyomi.domain.sync.causal.AliasItem
import aniyomi.domain.sync.causal.ContentContinuationRevision
import aniyomi.domain.sync.causal.DeclareEdition
import aniyomi.domain.sync.causal.DeclareItem
import aniyomi.domain.sync.causal.EditionKey
import aniyomi.domain.sync.causal.Field
import aniyomi.domain.sync.causal.ItemKey
import aniyomi.domain.sync.causal.Position
import aniyomi.domain.sync.causal.ProgressCycles
import aniyomi.domain.sync.causal.ResolveConflict
import aniyomi.domain.sync.causal.SelectContinue
import aniyomi.domain.sync.causal.SimulatedReplica
import aniyomi.domain.sync.causal.Stack
import aniyomi.domain.sync.causal.SyncPersistence
import aniyomi.domain.sync.causal.SyncScope
import aniyomi.domain.sync.causal.Value
import io.kotest.matchers.shouldBe
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource
import tachiyomi.data.items.chapter.ChapterRepositoryImpl
import tachiyomi.data.items.episode.EpisodeRepositoryImpl
import tachiyomi.domain.items.chapter.model.Chapter
import tachiyomi.domain.items.episode.model.Episode

class ContentContinuationCaptureTest {
    private val scope = SyncScope("collection", "epoch", "local")

    private fun SyncSqliteFixture.repository(): SyncPersistence = when (stack) {
        Stack.MANGA -> MangaSyncRepository(requireNotNull(mangaHandler), scope)
        Stack.ANIME -> AnimeSyncRepository(requireNotNull(animeHandler), scope)
    }

    private suspend fun SyncSqliteFixture.secondChild(title: Long): Long = when (stack) {
        Stack.MANGA -> ChapterRepositoryImpl(requireNotNull(mangaHandler)).addAllChapters(
            listOf(Chapter.create().copy(mangaId = title, url = "/other", name = "Second")),
        ).single().id
        Stack.ANIME -> EpisodeRepositoryImpl(requireNotNull(animeHandler)).addAllEpisodes(
            listOf(Episode.create().copy(animeId = title, url = "/other", name = "Second")),
        ).single().id
    }

    private suspend fun SyncSqliteFixture.protocolRows() = listOf(
        "sync_scope",
        "sync_event",
        "sync_outbox",
        "sync_binding",
        "sync_checkpoint",
    ).associateWith { scalar("SELECT COUNT(*) FROM $it") }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `unadmitted native catalogue has a read-only continuation observation without declaration authority`(
        stack: Stack,
    ) =
        runBlocking<Unit> {
            SyncSqliteFixture(stack).use { fixture ->
                val (title, child) = fixture.seed()
                val repository = fixture.repository()
                while (!repository.prepareReviewedBackupProjection(128) {}) { }
                val before = fixture.protocolRows()
                val state = repository.state()
                val captured = requireNotNull(repository.captureContinuation(title) { true })
                captured.catalogUnadmitted shouldBe true
                captured.edition shouldBe EditionKey(scope.collectionId, stack, 1, "/title")
                captured.state.editionCycles shouldBe emptyMap()
                captured.continuationItems shouldBe emptyMap()
                fixture.protocolRows() shouldBe before
                repository.state() shouldBe state
                fixture.scalar("SELECT ${fixture.progressColumn} FROM ${fixture.itemTable} WHERE id=$child")
                    .shouldBe("0")
                runCatching {
                    repository.captureContentDecision(captured.edition, title, null, null) { true }
                }.isFailure shouldBe true
                fixture.protocolRows() shouldBe before
            }
        }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `received personal continuation resolves physical child without binding or native materialization`(
        stack: Stack,
    ) =
        runBlocking<Unit> {
            SyncSqliteFixture(stack).use { fixture ->
                val (title, child) = fixture.seed()
                val repository = fixture.repository()
                val edition = EditionKey(scope.collectionId, stack, 1, "/title")
                repository.author(DeclareEdition(edition, "Title", "Source"))
                repository.bindEdition(edition, title)
                val remote = SimulatedReplica(scope.collectionId, stack, scope.dataEpoch, "remote")
                repository.outbox().forEach(remote::receive)
                val item = ItemKey(edition.id, "/item")
                repository.receive(remote.author(DeclareItem(item, "Item")).bytes())
                val cycle = repository.state().itemCycles.getValue(item.id)
                val position = if (stack == Stack.MANGA) Position.Pages(9) else Position.Milliseconds(90000)
                repository.receive(
                    remote.author(
                        Advance(edition.id, item.id, cycle, position, ProgressCycles.forwardBranch(cycle), emptySet()),
                    ).bytes(),
                )
                while (!repository.prepareReviewedBackupProjection(128) {}) { }
                val before = fixture.protocolRows()
                val outbox = repository.outbox()
                val nativeSql = "SELECT ${fixture.progressColumn}, ${fixture.completionColumn}, " +
                    "user_bookmark, version, last_modified_at FROM ${fixture.itemTable} WHERE id=$child"
                val native = fixture.rows(nativeSql, 5)
                fixture.scalar("SELECT ${fixture.progressColumn} FROM ${fixture.itemTable} WHERE id=$child")
                    .shouldBe("0")
                val captured = requireNotNull(repository.captureContinuation(title) { true })
                captured.continuationItems.getValue(item.id).single().localId shouldBe child
                val actual = captured.state.registers.entries.single { it.key.kind == Field.POSITION }.value.value
                (actual as Value.PositionValue).position shouldBe position
                fixture.scalar("SELECT COUNT(*) FROM sync_binding WHERE entity_kind='item'") shouldBe "0"
                fixture.protocolRows() shouldBe before
                repository.outbox() shouldBe outbox
                fixture.rows(nativeSql, 5) shouldBe native
            }
        }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `pending local advances and aliased physical identities appear in the current read-only cut`(stack: Stack) =
        runBlocking<Unit> {
            SyncSqliteFixture(stack).use { fixture ->
                val (title, child) = fixture.seed()
                val repository = fixture.repository()
                val edition = EditionKey(scope.collectionId, stack, 1, "/title")
                val item = ItemKey(edition.id, "/item")
                val alias = ItemKey(edition.id, "/redirected-item")
                repository.author(DeclareEdition(edition, "Title", "Source"))
                repository.bindEdition(edition, title)
                repository.author(DeclareItem(item, "Item"))
                repository.bindItem(item, child)
                repository.author(DeclareItem(alias, "Alias"))
                repository.author(AliasItem(item, alias, "verified-same-child"))
                val state = repository.state()
                val canonical = state.itemAliases[item.id] ?: item.id
                val cycle = state.itemCycles.getValue(canonical)
                val position = if (stack == Stack.MANGA) Position.Pages(12) else Position.Milliseconds(120000)
                repository.author(
                    Advance(edition.id, item.id, cycle, position, ProgressCycles.forwardBranch(cycle), emptySet()),
                )
                while (!repository.prepareReviewedBackupProjection(128) {}) { }
                val before = fixture.protocolRows()
                val pending = repository.outbox()
                val captured = requireNotNull(repository.captureContinuation(title) { true })
                captured.continuationItems.getValue(canonical).single().localId shouldBe child
                captured.fullCollection shouldBe true
                val actual = captured.state.registers.entries.single {
                    it.key.kind == Field.POSITION && it.key.itemId == canonical && it.key.cycle == cycle
                }.value.value
                (actual as Value.PositionValue).position shouldBe position
                repository.outbox() shouldBe pending
                fixture.protocolRows() shouldBe before
            }
        }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `unprepared index and causally pending delivery stay guarded without a legacy or full replay`(stack: Stack) =
        runBlocking<Unit> {
            val queries = mutableListOf<String>()
            SyncSqliteFixture(stack, observeQuery = queries::add).use { fixture ->
                val (title, _) = fixture.seed()
                val repository = fixture.repository()
                val before = fixture.protocolRows()
                queries.clear()
                repository.captureContinuation(title) { true } shouldBe null
                queries.none { "FROM sync_event" in it && "sync_review_projection_event" !in it } shouldBe true
                fixture.protocolRows() shouldBe before
                val edition = EditionKey(scope.collectionId, stack, 1, "/title")
                repository.author(DeclareEdition(edition, "Title", "Source"))
                repository.bindEdition(edition, title)
                val remote = SimulatedReplica(scope.collectionId, stack, scope.dataEpoch, "remote")
                repository.outbox().forEach(remote::receive)
                val item = ItemKey(edition.id, "/missing-declaration")
                remote.author(DeclareItem(item, "Missing"))
                val cycle = remote.state.itemCycles.getValue(item.id)
                val position = if (stack == Stack.MANGA) Position.Pages(5) else Position.Milliseconds(5000)
                repository.receive(
                    remote.author(
                        Advance(edition.id, item.id, cycle, position, ProgressCycles.forwardBranch(cycle), emptySet()),
                    ).bytes(),
                )
                while (!repository.prepareReviewedBackupProjection(128) {}) { }
                val pendingRows = fixture.protocolRows()
                queries.clear()
                repository.captureContinuation(title) { true } shouldBe null
                queries.none { "FROM sync_event" in it && "sync_review_projection_event" !in it } shouldBe true
                fixture.protocolRows() shouldBe pendingRows
            }
        }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `readiness and continuation-only conflict resolution emit without any native row change`(stack: Stack) =
        runBlocking<Unit> {
            SyncSqliteFixture(stack).use { fixture ->
                val (title, child) = fixture.seed()
                val repository = fixture.repository()
                val changes = Channel<ContentContinuationRevision>(Channel.UNLIMITED)
                val observer = launch { repository.continuationChanges().collect { changes.send(it) } }
                try {
                    val initial = withTimeout(5000) { changes.receive() }
                    initial.migrationComplete shouldBe false
                    repository.captureContinuation(title) { true } shouldBe null
                    val parentColumns = fixture.rows("PRAGMA table_info(${stack.name.lowercase()})", 6).size
                    val parentSql = "SELECT * FROM ${stack.name.lowercase()} WHERE id=$title"
                    val originalParent = fixture.rows(parentSql, parentColumns)
                    val originalNative = fixture.rows(
                        "SELECT ${fixture.progressColumn}, ${fixture.completionColumn}, " +
                            "user_bookmark, version, last_modified_at FROM ${fixture.itemTable} WHERE id=$child",
                        5,
                    )
                    while (!repository.prepareReviewedBackupProjection(128) {}) { }
                    withTimeout(5000) {
                        changes.receiveAsFlow().first { it.migrationComplete }
                    }.migrationComplete shouldBe true
                    requireNotNull(repository.captureContinuation(title) { true }).catalogUnadmitted shouldBe true
                    fixture.rows(
                        "SELECT ${fixture.progressColumn}, ${fixture.completionColumn}, " +
                            "user_bookmark, version, last_modified_at FROM ${fixture.itemTable} WHERE id=$child",
                        5,
                    ) shouldBe originalNative
                    fixture.rows(parentSql, parentColumns) shouldBe originalParent
                    val secondChild = fixture.secondChild(title)
                    val edition = EditionKey(scope.collectionId, stack, 1, "/title")
                    val first = ItemKey(edition.id, "/item")
                    val second = ItemKey(edition.id, "/other")
                    repository.author(DeclareEdition(edition, "Title", "Source"))
                    repository.bindEdition(edition, title)
                    repository.author(DeclareItem(first, "First"))
                    repository.bindItem(first, child)
                    repository.author(DeclareItem(second, "Second"))
                    repository.bindItem(second, secondChild)
                    val firstPosition = if (stack == Stack.MANGA) Position.Pages(4) else Position.Milliseconds(4000)
                    val initialCycle = repository.state().itemCycles.getValue(first.id)
                    repository.author(
                        Advance(
                            edition.id,
                            first.id,
                            initialCycle,
                            firstPosition,
                            ProgressCycles.forwardBranch(initialCycle),
                            emptySet(),
                        ),
                    )
                    val parentColumn = if (stack == Stack.MANGA) "manga_id" else "anime_id"
                    val nativeSql = "SELECT id, ${fixture.progressColumn}, ${fixture.completionColumn}, " +
                        "user_bookmark, version, last_modified_at FROM ${fixture.itemTable} " +
                        "WHERE $parentColumn=$title ORDER BY id"
                    val nativeAfterPreparation = fixture.rows(nativeSql, 6)
                    val parentAfterPreparation = fixture.rows(parentSql, parentColumns)
                    val common = repository.state()
                    val left = SimulatedReplica(scope.collectionId, stack, scope.dataEpoch, "left")
                    val right = SimulatedReplica(scope.collectionId, stack, scope.dataEpoch, "right")
                    repository.outbox().forEach {
                        left.receive(it)
                        right.receive(it)
                    }
                    val firstCycle = common.itemCycles.getValue(first.id)
                    val secondCycle = common.itemCycles.getValue(second.id)
                    val basis = common.registers.entries.single { it.key.kind == Field.CONTINUE }.value.provenance
                    repository.receive(left.author(SelectContinue(edition.id, first.id, firstCycle), basis).bytes())
                    repository.receive(right.author(SelectContinue(edition.id, second.id, secondCycle), basis).bytes())
                    val conflictState = repository.state()
                    val (field, register) = conflictState.registers.entries.single { it.key.kind == Field.CONTINUE }
                    val conflict = requireNotNull(register.conflictId)
                    val revisionSql = "SELECT revision FROM sync_incorporation_revision " +
                        "WHERE collection_id='collection' AND data_epoch='epoch'"
                    val conflictRevision = requireNotNull(fixture.scalar(revisionSql)).toLong()
                    val beforeResolution = withTimeout(5000) {
                        changes.receiveAsFlow().first { it.causalRevision == conflictRevision }
                    }
                    repository.author(
                        ResolveConflict(field, conflict, Value.NullableIdValue(first.id)),
                        register.provenance,
                    )
                    val resolvedRevision = requireNotNull(fixture.scalar(revisionSql)).toLong()
                    val afterResolution = withTimeout(5000) {
                        changes.receiveAsFlow().first { it.causalRevision == resolvedRevision }
                    }
                    (afterResolution.causalRevision > beforeResolution.causalRevision) shouldBe true
                    repository.state().registers.getValue(field).conflictId shouldBe null
                    val captured = requireNotNull(repository.captureContinuation(title) { true })
                    captured.continuationItems.getValue(first.id).single().localId shouldBe child
                    fixture.rows(nativeSql, 6) shouldBe nativeAfterPreparation
                    fixture.rows(parentSql, parentColumns) shouldBe parentAfterPreparation
                } finally {
                    observer.cancelAndJoin()
                    changes.close()
                }
            }
        }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `restricted source zero cannot be exposed through the public continuation capture`(stack: Stack) =
        runBlocking<Unit> {
            SyncSqliteFixture(stack).use { fixture ->
                val (title, _) = fixture.seed(source = 0)
                val repository = fixture.repository()
                while (!repository.prepareReviewedBackupProjection(128) {}) { }
                val before = fixture.protocolRows()
                repository.captureContinuation(title) { true } shouldBe null
                fixture.protocolRows() shouldBe before
            }
        }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `foreign physical owner and expired capture cannot become a valid catalogue observation`(stack: Stack) =
        runBlocking<Unit> {
            SyncSqliteFixture(stack).use { fixture ->
                val (title, _) = fixture.seed()
                val repository = fixture.repository()
                val foreign = EditionKey("foreign", stack, 1, "/title")
                val foreignScope = fixture.scopeRowId("foreign", "epoch")
                fixture.execute(
                    "INSERT INTO sync_binding(scope_rowid,entity_kind,stable_id,local_id,source_id," +
                        "parent_stable_id,url_fingerprint) VALUES(" +
                        "$foreignScope,'edition','${foreign.id}',$title,1," +
                        "NULL,'${ItemKey(foreign.id, foreign.url).urlHash}')",
                )
                val before = fixture.protocolRows()
                repository.captureContinuation(title) { true } shouldBe null
                runCatching { repository.captureContinuation(title) { false } }.isFailure shouldBe true
                fixture.protocolRows() shouldBe before
            }
        }
}
