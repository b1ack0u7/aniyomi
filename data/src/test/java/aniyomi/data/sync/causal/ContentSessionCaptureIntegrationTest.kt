package aniyomi.data.sync.causal

import aniyomi.domain.sync.causal.ContentSessionBatchTarget
import aniyomi.domain.sync.causal.ContentSessions
import aniyomi.domain.sync.causal.ContentSyncProvider
import aniyomi.domain.sync.causal.ContentSyncTarget
import aniyomi.domain.sync.causal.DeclareEdition
import aniyomi.domain.sync.causal.DeclareItem
import aniyomi.domain.sync.causal.EditionKey
import aniyomi.domain.sync.causal.Field
import aniyomi.domain.sync.causal.ImportDecision
import aniyomi.domain.sync.causal.ItemKey
import aniyomi.domain.sync.causal.LocalIncorporationStatus
import aniyomi.domain.sync.causal.Stack
import aniyomi.domain.sync.causal.SyncPersistence
import io.kotest.matchers.shouldBe
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource

class ContentSessionCaptureIntegrationTest {
    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `bounded capture crosses SQLite parameter limit and rejects foreign ambiguous bindings`(stack: Stack) =
        runBlocking<Unit> {
            SyncSqliteFixture(stack).use { fixture ->
                val (repository, title, first) = fixture.bound()
                val edition = EditionKey(repository.scope.collectionId, stack, 1, "/title")
                val ids = mutableListOf(first)
                val table = fixture.itemTable
                val mainScope = fixture.scopeRowId("collection", "epoch")
                repeat(901) { index ->
                    fixture.execute("CREATE TABLE capture_item AS SELECT * FROM $table WHERE id=$first")
                    fixture.execute("UPDATE capture_item SET id=${index + 1000}, remote_url='/batch-$index'")
                    fixture.execute("INSERT INTO $table SELECT * FROM capture_item")
                    fixture.execute("DROP TABLE capture_item")
                    val id = index + 1000L
                    val item = ItemKey(edition.id, "/batch-$index")
                    fixture.execute(
                        "INSERT INTO sync_binding VALUES ($mainScope,'item','${item.id}'," +
                            "$id,NULL,'${edition.id}','${item.urlHash}')",
                    )
                    ids += id
                }
                val capture = requireNotNull(repository.captureContentSessions(title, ids + first + -1L) { true })
                capture.items.keys.toList() shouldBe ids + -1L
                capture.items.values.count { it != null } shouldBe ids.size
                val foreignScope = fixture.scopeRowId("foreign", "epoch")
                fixture.execute(
                    "INSERT INTO sync_binding VALUES ($foreignScope,'item','foreign'," +
                        "${ids.last()},NULL,'foreign','fingerprint')",
                )
                assertThrows<IllegalStateException> {
                    repository.captureContentSessions(title, ids) { true }
                }
            }
        }

    private suspend fun SyncSqliteFixture.bound(): Triple<SyncPersistence, Long, Long> {
        val (title, child) = seed()
        val repository = repository()
        val edition = EditionKey(repository.scope.collectionId, stack, 1, "/title")
        val item = ItemKey(edition.id, "/item")
        repository.author(DeclareEdition(edition, "Title", "Source"))
        repository.bindEdition(edition, title)
        repository.author(DeclareItem(item, "Item"))
        repository.bindItem(item, child)
        return Triple(repository, title, child)
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `capture preserves one shared edition view with cold and ready projection indexes`(stack: Stack) =
        runBlocking<Unit> {
            SyncSqliteFixture(stack).use { fixture ->
                val (repository, title, child) = fixture.bound()
                val edition = EditionKey(repository.scope.collectionId, stack, 1, "/title")
                val item = ItemKey(edition.id, "/item")
                val expected = repository.state()
                repeat(2) { pass ->
                    if (pass == 1) {
                        while (!repository.prepareReviewedBackupProjection(128) {}) {
                            // Complete the bounded projection migration before the indexed capture.
                        }
                    }
                    val captured = requireNotNull(
                        repository.captureContentSessions(title, listOf(-1, child, child, 999999)) { true },
                    )
                    captured.scope shouldBe repository.scope
                    captured.edition shouldBe edition
                    captured.items shouldBe mapOf(-1L to null, child to item, 999999L to null)
                    captured.state shouldBe expected
                }
            }
        }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `invalid child bindings remain isolated while parent mismatch rejects the whole capture`(stack: Stack) =
        runBlocking<Unit> {
            SyncSqliteFixture(stack).use { fixture ->
                val (repository, title, child) = fixture.bound()
                fixture.execute("UPDATE sync_binding SET url_fingerprint='changed' WHERE entity_kind='item'")
                val childMismatch = requireNotNull(repository.captureContentSessions(title, listOf(child)) { true })
                childMismatch.edition shouldBe EditionKey(repository.scope.collectionId, stack, 1, "/title")
                childMismatch.items shouldBe mapOf(child to null)
                childMismatch.state shouldBe repository.state()
                val foreignEpoch = fixture.scopeRowId(repository.scope.collectionId, "foreign")
                fixture.execute("UPDATE sync_binding SET scope_rowid=$foreignEpoch WHERE entity_kind='edition'")
                val parentMismatch = requireNotNull(repository.captureContentSessions(title, listOf(child)) { true })
                parentMismatch.edition shouldBe null
                parentMismatch.items shouldBe mapOf(child to null)
                parentMismatch.state shouldBe null
            }
        }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `capture rejects expired owner before access and after causal snapshot within the transaction`(stack: Stack) =
        runBlocking<Unit> {
            SyncSqliteFixture(stack).use { fixture ->
                val (repository, title, child) = fixture.bound()
                assertThrows<IllegalStateException> {
                    repository.captureContentSessions(title, listOf(child)) { false }
                }
                var guards = 0
                assertThrows<IllegalStateException> {
                    repository.captureContentSessions(title, listOf(child)) { ++guards < 4 }
                }
                guards shouldBe 4
                requireNotNull(repository.captureContentSessions(title, listOf(child)) { true }).items[child] shouldBe
                    ItemKey(EditionKey(repository.scope.collectionId, stack, 1, "/title").id, "/item")
            }
        }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `real local incorporation edits apply equally through legacy and captured sessions`(stack: Stack) =
        runBlocking<Unit> {
            for (mode in listOf("legacy", "captured-cold", "captured-ready")) {
                SyncSqliteFixture(stack).use { fixture ->
                    val (title, child) = fixture.seed(source = 1018)
                    fixture.execute("UPDATE ${fixture.titleTable} SET favorite=1")
                    val repository = fixture.repository()
                    val preview = repository.previewLocalIncorporation { true }
                    var job = repository.startLocalIncorporation(preview) { true }
                    while (job.status == LocalIncorporationStatus.RUNNING) {
                        job = repository.resumeLocalIncorporation(job.jobId, 1) { true }
                    }
                    job.status shouldBe LocalIncorporationStatus.COMPLETE
                    repository.outbox().any { it.operation.payload is ImportDecision } shouldBe true
                    val edition = EditionKey(repository.scope.collectionId, stack, 1018, "/title")
                    val item = ItemKey(edition.id, "/item")
                    if (mode == "captured-ready") {
                        while (!repository.prepareReviewedBackupProjection(128) {}) {
                            // Migrate the complete real import before testing its cached edition view.
                        }
                    }
                    val previous = ContentSessions.provider
                    try {
                        ContentSessions.provider = object : ContentSyncProvider {
                            override suspend fun target(
                                stack: Stack,
                                editionId: Long,
                                itemId: Long,
                            ): ContentSyncTarget {
                                val catalog = repository.catalogContentTarget(editionId, itemId) { true }
                                return ContentSyncTarget(
                                    repository,
                                    edition,
                                    if (itemId == -1L) null else item,
                                    catalog?.observation,
                                )
                            }

                            override suspend fun capture(
                                stack: Stack,
                                editionId: Long,
                                itemIds: List<Long>,
                                isCurrent: () -> Boolean,
                            ): ContentSessionBatchTarget? = if (mode == "legacy") {
                                null
                            } else {
                                repository.captureContentSessions(editionId, itemIds, isCurrent)?.let {
                                    ContentSessionBatchTarget(repository, it)
                                }
                            }

                            override suspend fun organizationTarget(stack: Stack) = repository
                            override fun historyIntentOwner(stack: Stack) = "fixture-owner"
                        }
                        val sessions = ContentSessions.openBatch(stack, title, listOf(-1, child), false)
                        val parent = requireNotNull(sessions[-1L])
                        val session = requireNotNull(sessions[child])
                        try {
                            session.isCurrentContext shouldBe true
                            val before = repository.outbox().size
                            session.completion(true, resetPosition = true) shouldBe true
                            session.permitsEffects(Field.COMPLETION, true) shouldBe true
                            fixture.scalar(
                                "SELECT ${fixture.completionColumn} FROM ${fixture.itemTable} WHERE id=$child",
                            ) shouldBe "1"
                            fixture.scalar(
                                "SELECT ${fixture.progressColumn} FROM ${fixture.itemTable} WHERE id=$child",
                            ) shouldBe "0"
                            session.bookmark(true) shouldBe true
                            session.permitsEffects(Field.BOOKMARK, true) shouldBe true
                            fixture.scalar("SELECT user_bookmark FROM ${fixture.itemTable} WHERE id=$child") shouldBe
                                "1"
                            parent.favorite(false) shouldBe true
                            parent.permitsEffects(Field.FAVORITE, false) shouldBe true
                            fixture.scalar("SELECT favorite FROM ${fixture.titleTable} WHERE id=$title") shouldBe "0"
                            (repository.outbox().size > before) shouldBe true
                        } finally {
                            sessions.values.forEach { it?.close() }
                        }
                    } finally {
                        ContentSessions.provider = previous
                    }
                }
            }
        }
}
