package aniyomi.data.sync.causal

import aniyomi.domain.sync.causal.ContentSessions
import aniyomi.domain.sync.causal.ContentSyncProvider
import aniyomi.domain.sync.causal.ContentSyncTarget
import aniyomi.domain.sync.causal.DeclareEdition
import aniyomi.domain.sync.causal.DeclareItem
import aniyomi.domain.sync.causal.EditionKey
import aniyomi.domain.sync.causal.ItemKey
import aniyomi.domain.sync.causal.Operation
import aniyomi.domain.sync.causal.Origin
import aniyomi.domain.sync.causal.SecondaryContentIdentity
import aniyomi.domain.sync.causal.SecondaryContentMutation
import aniyomi.domain.sync.causal.SecondaryContentSession
import aniyomi.domain.sync.causal.SecondaryContentSnapshots
import aniyomi.domain.sync.causal.SecondaryContentWitness
import aniyomi.domain.sync.causal.SetBookmark
import aniyomi.domain.sync.causal.Stack
import aniyomi.domain.sync.causal.StoredOperation
import aniyomi.domain.sync.causal.SyncPersistence
import aniyomi.domain.sync.causal.SyncReducer
import aniyomi.domain.sync.causal.SyncScope
import io.kotest.matchers.shouldBe
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

class SecondaryContentCaptureIntegrationTest {
    @AfterEach
    fun detach() {
        ContentSessions.provider = null
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `indexed capture materializes only the selected titles and survives SQLite reopen`(stack: Stack) =
        runBlocking<Unit> {
            val fixture = SyncSqliteFixture(stack)
            val bound = fixture.bound()
            bound.ready()
            val captured = bound.repository.captureSecondaryContent(bound.editions.toSet()) { true }
            captured.fullState shouldBe null
            captured.states.keys shouldBe bound.editions.map { it.id }.toSet()
            captured.states.forEach { (edition, state) -> state.editions.keys shouldBe setOf(edition) }
            fixture.scalar("SELECT COUNT(*) FROM sync_review_projection_state") shouldBe "2"
            val directory = fixture.directory
            fixture.closeConnection()
            SyncSqliteFixture(stack, directory, create = false).use { reopened ->
                val next = reopened.repository().captureSecondaryContent(bound.editions.toSet()) { true }
                next shouldBe captured
            }
        }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `repeated observations preserve every title basis without a global state read`(stack: Stack) =
        runBlocking<Unit> {
            SyncSqliteFixture(stack).use { fixture ->
                val bound = fixture.bound()
                bound.ready()
                var captures = 0
                var observing = true
                val repository = object : SyncPersistence by bound.repository {
                    override suspend fun captureSecondaryContent(
                        editions: Set<EditionKey>,
                        isCurrent: () -> Boolean,
                    ): SecondaryContentSnapshots {
                        captures++
                        return bound.repository.captureSecondaryContent(editions, isCurrent).also {
                            it.fullState shouldBe null
                        }
                    }

                    override suspend fun state() = bound.repository.state().also {
                        check(!observing) { "Observation replayed the complete collection" }
                    }
                }
                bound.install(repository)
                val view = SecondaryContentSession(stack)
                view.observe(bound.identities)
                bound.editions.zip(bound.identities).forEach { (edition, identity) ->
                    bound.repository.author(SetBookmark(edition.id, ItemKey(edition.id, identity.itemUrl!!).id, false))
                }
                view.observe(bound.identities)
                captures shouldBe 1
                observing = false
                view.prepare(bound.identities.map { SecondaryContentMutation(it, bookmark = true) }).commit()
                bound.repository.outbox().takeLast(2).forEach { it.operation.basis shouldBe emptySet() }
            }
        }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `cold index shares one global fallback across later title observations`(stack: Stack) = runBlocking<Unit> {
        SyncSqliteFixture(stack).use { fixture ->
            val bound = fixture.bound()
            var captures = 0
            val repository = object : SyncPersistence by bound.repository {
                override suspend fun captureSecondaryContent(
                    editions: Set<EditionKey>,
                    isCurrent: () -> Boolean,
                ): SecondaryContentSnapshots {
                    captures++
                    return bound.repository.captureSecondaryContent(editions, isCurrent).also {
                        requireNotNull(it.fullState)
                    }
                }

                override suspend fun state() = error("Observation bypassed the captured fallback")
            }
            bound.install(repository)
            val view = SecondaryContentSession(stack)
            bound.identities.forEach { view.observe(listOf(it)) }
            captures shouldBe 1
            view.close()
            assertThrows<IllegalStateException> { view.observe(bound.identities) }
        }
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `expired capture rolls back newly persisted projections`(stack: Stack) = runBlocking<Unit> {
        SyncSqliteFixture(stack).use { fixture ->
            val bound = fixture.bound()
            bound.ready()
            fixture.scalar("SELECT COUNT(*) FROM sync_review_projection_state") shouldBe "0"
            var checks = 0
            assertThrows<IllegalStateException> {
                bound.repository.captureSecondaryContent(bound.editions.toSet()) { ++checks < 2 }
            }
            fixture.scalar("SELECT COUNT(*) FROM sync_review_projection_state") shouldBe "0"
            checks shouldBe 2
        }
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `provider ABA during capture cannot publish an observed basis`(stack: Stack) = runBlocking<Unit> {
        SyncSqliteFixture(stack).use { fixture ->
            val bound = fixture.bound()
            bound.ready()
            val repository = object : SyncPersistence by bound.repository {
                override suspend fun captureSecondaryContent(
                    editions: Set<EditionKey>,
                    isCurrent: () -> Boolean,
                ): SecondaryContentSnapshots {
                    val previous = ContentSessions.provider
                    return bound.repository.captureSecondaryContent(editions) {
                        ContentSessions.provider = null
                        ContentSessions.provider = previous
                        isCurrent()
                    }
                }
            }
            bound.install(repository)
            val view = SecondaryContentSession(stack)
            var published = false
            assertThrows<IllegalStateException> { view.observe(bound.identities, onObserved = { published = true }) }
            published shouldBe false
            fixture.scalar("SELECT COUNT(*) FROM sync_review_projection_state") shouldBe "0"
        }
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `cold library observation reads no events and refuses a stale selection basis`(
        stack: Stack,
    ) = runBlocking<Unit> {
        val queries = mutableListOf<String>()
        SyncSqliteFixture(stack, observeQuery = queries::add).use { fixture ->
            val bound = fixture.bound()
            bound.install(bound.repository)
            val view = SecondaryContentSession(stack)
            queries.clear()
            view.observe(bound.identities, deferContent = true)
            view.validate(bound.identities) shouldBe true
            queries.none { "FROM sync_event" in it || "FROM sync_review_projection_state" in it } shouldBe true
            val identity = bound.identities.first()
            val key = bound.editions.first()
            bound.repository.author(SetBookmark(key.id, ItemKey(key.id, "/item").id, false))
            val before = bound.repository.outbox()
            assertThrows<IllegalStateException> {
                view.prepare(listOf(SecondaryContentMutation(identity, bookmark = true)))
            }
            bound.repository.outbox() shouldBe before
            val fresh = SecondaryContentSession(stack)
            fresh.observe(bound.identities, deferContent = true)
            val batch = fresh.prepare(listOf(SecondaryContentMutation(identity, bookmark = true)))
            batch.commit() shouldBe true
            bound.repository.outbox().last().operation.basis shouldBe setOf(before.last().operation.operationId)
        }
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `pinned fallback releases SQLite for a writer and rejects an expired reader`(stack: Stack) = runBlocking<Unit> {
        val detached = AtomicBoolean()
        SyncSqliteFixture(stack, observeQuery = { sql ->
            if ("SELECT projection_bytes, status FROM sync_event" in sql) detached.set(true)
        }).use { fixture ->
            val bound = fixture.bound()
            val expected = bound.repository.state()
            for (expire in listOf(false, true)) {
                val witness = requireNotNull(bound.repository.secondaryContentWitness { true })
                val entered = CountDownLatch(1)
                val resume = CountDownLatch(1)
                val live = AtomicBoolean(true)
                detached.set(false)
                fixture.clearSharedCaches(bound.repository.scope)
                val cold = fixture.repository()
                val result = async(Dispatchers.Default) {
                    runCatching {
                        cold.captureWitnessedSecondaryContent(bound.editions.toSet(), witness) {
                            if (detached.compareAndSet(true, false)) {
                                entered.countDown()
                                check(resume.await(10, TimeUnit.SECONDS))
                            }
                            live.get()
                        }
                    }
                }
                try {
                    entered.await(10, TimeUnit.SECONDS) shouldBe true
                    withTimeout(5000) {
                        fixture.execute("UPDATE ${fixture.titleTable} SET favorite=favorite")
                        fixture.scalar("SELECT count(*) FROM ${fixture.titleTable}") shouldBe "2"
                    }
                    if (expire) live.set(false)
                } finally {
                    resume.countDown()
                }
                val finished = result.await()
                if (expire) {
                    (finished.exceptionOrNull() is IllegalStateException) shouldBe true
                } else {
                    finished.getOrThrow().fullState shouldBe expected
                }
            }
        }
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `two repositories sharing the handler classify the last migration page only once`(stack: Stack) =
        runBlocking<Unit> {
            val scans = AtomicInteger()
            SyncSqliteFixture(stack, observeQuery = { sql ->
                if ("rowid AS scan_id" in sql) scans.incrementAndGet()
            }).use { fixture ->
                val first = fixture.bound().repository
                val second = fixture.repository(scope = first.scope.copy(deviceId = "second-writer"))
                scans.set(0)
                val decoding = CountDownLatch(1)
                val resume = CountDownLatch(1)
                val index = async(Dispatchers.Default) {
                    first.prepareReviewedBackupProjection(128) {
                        if (scans.get() == 1) {
                            decoding.countDown()
                            check(resume.await(10, TimeUnit.SECONDS))
                        }
                    }
                }
                try {
                    decoding.await(10, TimeUnit.SECONDS) shouldBe true
                    val other =
                        async(start = CoroutineStart.UNDISPATCHED) { second.prepareReviewedBackupProjection(128) {} }
                    fixture.scalar("SELECT count(*) FROM sync_event") shouldBe "4"
                    resume.countDown()
                    other.await() shouldBe true
                    index.await() shouldBe true
                } finally {
                    resume.countDown()
                }
                // One page read and its transactional verification. The second writer sees the completed cursor.
                scans.get() shouldBe 2
            }
        }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `backfill yields SQLite during decode and discards a changed page before indexing`(stack: Stack) =
        runBlocking<Unit> {
            val pageRead = AtomicBoolean()
            SyncSqliteFixture(stack, observeQuery = { sql ->
                if ("rowid AS scan_id, projection_bytes, status" in sql) pageRead.set(true)
            }).use { fixture ->
                val bound = fixture.bound()
                val entered = CountDownLatch(1)
                val resume = CountDownLatch(1)
                val backfill = async(Dispatchers.Default) {
                    bound.repository.prepareReviewedBackupProjection(128) {
                        if (pageRead.compareAndSet(true, false)) {
                            entered.countDown()
                            check(resume.await(10, TimeUnit.SECONDS))
                        }
                    }
                }
                try {
                    entered.await(10, TimeUnit.SECONDS) shouldBe true
                    withTimeout(5000) {
                        fixture.execute(
                            "UPDATE sync_event SET status='pending' WHERE rowid=(SELECT min(rowid) FROM sync_event)",
                        )
                    }
                } finally {
                    resume.countDown()
                }
                backfill.await() shouldBe false
                fixture.scalar("SELECT count(*) FROM sync_review_projection_migration") shouldBe "0"
                bound.repository.prepareReviewedBackupProjection(128) {} shouldBe true
                fixture.scalar(
                    "SELECT count(*) FROM sync_review_projection_event WHERE event_status='pending'",
                ) shouldBe
                    "1"
            }
        }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `first title on a large cold journal completes metadata in pages without global replay`(stack: Stack) =
        runBlocking<Unit> {
            val queries = mutableListOf<String>()
            SyncSqliteFixture(stack, observeQuery = queries::add).use { fixture ->
                val bound = fixture.bound()
                val parent = bound.identities.first()
                val scope = bound.repository.scope
                val remote = EditionKey(scope.collectionId, stack, 101, "/unrelated")
                val scopeRowId = fixture.scopeRowId("collection", "epoch")
                val writerRowId = fixture.writerRowId("remote")
                val rows = (1L..2050L).map { n ->
                    val payload = if (n == 1L) {
                        DeclareEdition(remote, "Remote", "Source")
                    } else {
                        aniyomi.domain.sync.causal.SetFavorite(remote.id, n % 2 == 0L)
                    }
                    val op = StoredOperation.create(
                        Operation(
                            scope.collectionId, stack, scope.dataEpoch, "remote", n, "bulk-$n", payload,
                            if (n == 1L) emptyMap() else mapOf("remote" to n - 1L), origin = Origin.REMOTE,
                        ),
                    )
                    "($scopeRowId,'bulk-$n',$writerRowId,$n,'${op.hash}',X'${op.bytes().toHexString()}','applied')"
                }
                rows.chunked(50).forEach { fixture.execute("INSERT INTO sync_event VALUES ${it.joinToString(",")}") }
                fixture.execute("INSERT INTO sync_checkpoint VALUES ('collection','epoch','remote',2050)")
                queries.clear()
                val unbound = fixture.seed("/not-enrolled").first
                val missing = requireNotNull(bound.repository.captureContentSessions(unbound, listOf(-1L)) { true })
                missing.edition shouldBe null
                queries.none { "rowid AS scan_id" in it || "ORDER BY writer_rowid" in it } shouldBe true
                fixture.scalar("SELECT count(*) FROM sync_review_projection_migration") shouldBe "0"
                val captured = requireNotNull(
                    bound.repository.captureContentSessions(parent.editionId, listOf(-1L, parent.itemId)) { true },
                )
                captured.fullCollection shouldBe false
                captured.state?.editions?.keys shouldBe setOf(bound.editions.first().id)
                queries.none { "FROM sync_event" in it && "ORDER BY writer_rowid" in it } shouldBe true
                fixture.scalar("SELECT complete FROM sync_review_projection_migration") shouldBe "1"
                val oracle = bound.repository.state()
                captured.state?.registers shouldBe
                    oracle.registers.filterKeys { it.editionId == bound.editions.first().id }
            }
        }

    @Test
    fun `revoking inside canonical admission releases the full replay slot for another stack`() = runBlocking<Unit> {
        val edition = EditionKey("collection", Stack.MANGA, 1, "/one")
        val other = EditionKey("collection", Stack.ANIME, 2, "/two")
        val scope = SyncScope("collection", "epoch", "phone")
        val witness = SecondaryContentWitness(scope, 1, 1, emptyMap())
        val rows = (1L..256L).map { n ->
            val operation = Operation(
                scope.collectionId, Stack.MANGA, scope.dataEpoch, "one", n, "receipt-$n",
                DeclareEdition(edition, "Title", "Source"),
                if (n == 1L) emptyMap() else mapOf("one" to n - 1), origin = Origin.REMOTE,
            )
            OpeningPayload(StoredOperation.create(operation).bytes(), "applied")
        }
        val entered = CountDownLatch(1)
        val resume = CountDownLatch(1)
        val live = AtomicBoolean(true)
        val first = async(Dispatchers.Default) {
            runCatching {
                hydrateSecondarySelection(setOf(edition), { witness }, {
                    if (Thread.currentThread().stackTrace.any {
                            it.className == SyncReducer::class.java.name && it.methodName == "reduceWithoutIdentityMemo"
                        }
                    ) {
                        entered.countDown()
                        check(resume.await(10, TimeUnit.SECONDS))
                    }
                    live.get()
                }) { _, full ->
                    if (full) DetachedSecondaryRead.Full(rows, emptySet()) else DetachedSecondaryRead.NeedsFull
                }
            }
        }
        entered.await(10, TimeUnit.SECONDS) shouldBe true
        val queued = CompletableDeferred<Unit>()
        val second = async(Dispatchers.Default) {
            hydrateSecondarySelection(setOf(other), { witness }, { true }) { _, full ->
                queued.complete(Unit)
                if (full) DetachedSecondaryRead.Full(emptyList(), emptySet()) else DetachedSecondaryRead.NeedsFull
            }
        }
        try {
            withTimeout(5000) { queued.await() }
            live.set(false)
        } finally {
            resume.countDown()
        }
        (first.await().exceptionOrNull() is IllegalStateException) shouldBe true
        withTimeout(5000) { second.await() }.states.keys shouldBe setOf(other.id)
    }

    private suspend fun SyncSqliteFixture.bound(): Bound {
        val repository = repository()
        val editions = mutableListOf<EditionKey>()
        val identities = (1..2).map { index ->
            val url = "/secondary-$index"
            val (parent, child) = seed(url = url)
            val edition = EditionKey(repository.scope.collectionId, stack, 1, url)
            val item = ItemKey(edition.id, "/item")
            repository.author(DeclareEdition(edition, "Title", "Source"))
            repository.bindEdition(edition, parent)
            repository.author(DeclareItem(item, "Item"))
            repository.bindItem(item, child)
            editions += edition
            SecondaryContentIdentity(parent, 1, url, child, "/item")
        }
        return Bound(stack, repository, editions, identities)
    }

    private data class Bound(
        val stack: Stack,
        val repository: SyncPersistence,
        val editions: List<EditionKey>,
        val identities: List<SecondaryContentIdentity>,
    ) {
        suspend fun ready() {
            while (!repository.prepareReviewedBackupProjection(128) {}) {
                // Finish the bounded index migration before measuring collection observation.
            }
        }

        fun install(source: SyncPersistence) {
            ContentSessions.provider = object : ContentSyncProvider {
                override suspend fun target(stack: Stack, editionId: Long, itemId: Long): ContentSyncTarget {
                    require(stack == this@Bound.stack)
                    val identity = identities.single { it.editionId == editionId }
                    val edition = editions.single { it.url == identity.url }
                    return ContentSyncTarget(source, edition, if (itemId == -1L) null else ItemKey(edition.id, "/item"))
                }

                override suspend fun captureSecondary(
                    stack: Stack,
                    repository: SyncPersistence,
                    editions: Set<EditionKey>,
                    isCurrent: () -> Boolean,
                ) = repository.captureSecondaryContent(editions, isCurrent)

                override suspend fun organizationTarget(stack: Stack) = source
            }
        }
    }
}
