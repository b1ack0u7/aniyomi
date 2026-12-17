package aniyomi.data.sync.causal

import aniyomi.domain.sync.causal.ClearHistory
import aniyomi.domain.sync.causal.ContentDecision
import aniyomi.domain.sync.causal.ContentSessions
import aniyomi.domain.sync.causal.ContentSyncProvider
import aniyomi.domain.sync.causal.ContentSyncTarget
import aniyomi.domain.sync.causal.CreateCategory
import aniyomi.domain.sync.causal.DeclareEdition
import aniyomi.domain.sync.causal.DeclareItem
import aniyomi.domain.sync.causal.EditionKey
import aniyomi.domain.sync.causal.Field
import aniyomi.domain.sync.causal.FieldRef
import aniyomi.domain.sync.causal.HistoryScope
import aniyomi.domain.sync.causal.ItemKey
import aniyomi.domain.sync.causal.Operation
import aniyomi.domain.sync.causal.OrganizationSessions
import aniyomi.domain.sync.causal.Position
import aniyomi.domain.sync.causal.SetBookmark
import aniyomi.domain.sync.causal.SetFavorite
import aniyomi.domain.sync.causal.SetMembership
import aniyomi.domain.sync.causal.SetMemberships
import aniyomi.domain.sync.causal.SimulatedReplica
import aniyomi.domain.sync.causal.Stack
import aniyomi.domain.sync.causal.StackConflictSummary
import aniyomi.domain.sync.causal.StoredOperation
import aniyomi.domain.sync.causal.SyncDeliveryCut
import aniyomi.domain.sync.causal.SyncDeliveryRecord
import aniyomi.domain.sync.causal.SyncPersistence
import aniyomi.domain.sync.causal.SyncReducer
import aniyomi.domain.sync.causal.SyncScope
import aniyomi.domain.sync.causal.Value
import aniyomi.domain.sync.v3.ServerDeliveryPersistence
import io.kotest.matchers.shouldBe
import io.mockk.every
import io.mockk.mockkObject
import io.mockk.unmockkObject
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.parallel.ResourceLock
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource
import java.security.MessageDigest
import java.security.MessageDigestSpi
import java.security.Provider
import java.security.Security
import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

@ResourceLock("java.security.Security.providers")
class Wave1CausalDataFixesTest {
    @AfterEach
    fun tearDown() {
        ContentSessions.provider = null
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `C-20 cached DetachedStateCut never poisons stateCache and ConflictSummaryCache is monotonic`(
        stack: Stack,
    ) = runBlocking<Unit> {
        SyncSqliteFixture(stack).use { fixture ->
            val repo = fixture.repository()
            val keys = fixture.prepare(repo)
            val remote = SimulatedReplica(repo.scope.collectionId, stack, repo.scope.dataEpoch, "tablet")
            repo.outbox().forEach { remote.receive(it) }
            repo.author(SetFavorite(keys.edition.id, true))
            repo.receive(remote.author(SetFavorite(keys.edition.id, false)).bytes())
            val expectedState = repo.state()
            expectedState.blockedEditions shouldBe setOf(keys.edition.id)

            // Direct C-20 unit invariant: a cached DetachedStateCut has empty events/controls;
            // reduce() must return cachedState directly without invoking SyncReducer.reduce().
            val cachedCut = DetachedStateCut(
                events = emptyList(),
                controls = emptyList(),
                categoryBindings = emptyMap(),
                cacheKey = SyncStateCacheKey(42L, "fp"),
                cachedState = expectedState,
            )
            var reduceCalls = 0
            mockkObject(SyncReducer)
            try {
                every { SyncReducer.reduce(any(), any()) } answers {
                    reduceCalls++
                    callOriginal()
                }
                val engine = DurableSyncEngine(repo.scope, stack, {})
                cachedCut.reduce(engine, EventDecodings()) {} shouldBe expectedState
                reduceCalls shouldBe 0
            } finally {
                unmockkObject(SyncReducer)
            }

            // Concurrent race simulation: Thread A starts conflictSummary() on cold cache while Thread B
            // populates shared stateCache right before Thread A runs detachedStateCut().
            fixture.clearSharedCaches(repo.scope)
            val secondRepo = fixture.repository()
            val firstCheck = AtomicBoolean(true)
            val cacheWarmed = CountDownLatch(1)
            val warmJob = async(Dispatchers.Default) {
                secondRepo.state()
                cacheWarmed.countDown()
            }
            val summary = repo.conflictSummary {
                if (firstCheck.compareAndSet(true, false)) {
                    cacheWarmed.await(5, TimeUnit.SECONDS)
                }
                true
            }
            warmJob.await()
            summary.contentConflictCount shouldBe 1
            summary.totalConflicts shouldBe 1
            // Shared stateCache must NOT be poisoned with empty state.
            repo.state() shouldBe expectedState
            secondRepo.state() shouldBe expectedState

            // Shared stateCache + eventDecodings across separate transport & capture repos avoid cold replay.
            var sharedReplays = 0
            mockkObject(SyncReducer)
            try {
                every { SyncReducer.reduce(any(), any()) } answers {
                    sharedReplays++
                    callOriginal()
                }
                secondRepo.state() shouldBe expectedState
                secondRepo.conflictSummary { true }.contentConflictCount shouldBe 1
                sharedReplays shouldBe 0
            } finally {
                unmockkObject(SyncReducer)
            }

            // ConflictSummaryCache.put() monotonic revision guard rejects older syncRevision / nativeRevision.
            val cache = ConflictSummaryCache()
            val key9 = SyncStateCacheKey(9L, "fp")
            val key10 = SyncStateCacheKey(10L, "fp")
            val key11 = SyncStateCacheKey(11L, "fp")
            val sNew = summary
            val sStale = StackConflictSummary.empty(stack)
            cache.put(key10, 5L, sNew)
            cache.put(key9, 99L, sStale)
            cache.get(key10, 5L) shouldBe sNew
            cache.put(key10, 4L, sStale)
            cache.get(key10, 5L) shouldBe sNew
            cache.put(key10, 6L, sStale)
            cache.get(key10, 6L) shouldBe sStale
            cache.put(key11, 1L, sNew)
            cache.get(key11, 1L) shouldBe sNew
        }
    }

    @Test
    fun `C-09 EventDecodings evicts least-recently-used entries past entry and byte caps`() {
        fun favoriteRow(index: Int): EventProjection {
            val stored = StoredOperation.create(
                Operation(
                    "collection",
                    Stack.MANGA,
                    "epoch",
                    "remote",
                    index + 1L,
                    "lru-$index",
                    SetFavorite("edition", index % 2 == 0),
                    if (index == 0) emptyMap() else mapOf("remote" to index.toLong()),
                ),
            )
            return EventProjection(stored.operation.operationId, stored.bytes(), stored.hash, "applied")
        }

        // Entry-count LRU eviction via decode(row).
        val rows = List(5) { favoriteRow(it) }
        countDigests { count ->
            val decodings = EventDecodings(maxEntries = 3)
            decodings.decode(rows[0])
            decodings.decode(rows[1])
            decodings.decode(rows[2])
            count.get() shouldBe 3

            // Touch row 0 -> promotes 0 to MRU, making row 1 the LRU entry.
            decodings.decode(rows[0])
            count.get() shouldBe 3

            // Insert row 3 -> must evict row 1 (not freeze at 0% hit rate for new rows!).
            decodings.decode(rows[3])
            count.get() shouldBe 4

            // Rows 0, 2, 3 are all hits (0 additional digests).
            decodings.decode(rows[0])
            decodings.decode(rows[2])
            decodings.decode(rows[3])
            count.get() shouldBe 4

            // Row 1 was evicted -> misses and decodes once.
            decodings.decode(rows[1])
            count.get() shouldBe 5
        }

        // Byte-budget LRU eviction via decode(row).
        val edition = EditionKey("collection", Stack.ANIME, 7L, "/big")
        val largeRows = List(3) { index ->
            val stored = StoredOperation.create(
                Operation(
                    "collection",
                    Stack.ANIME,
                    "epoch",
                    "remote",
                    index + 1L,
                    "big-$index",
                    DeclareEdition(edition, "x".repeat(2048), "y".repeat(2048)),
                    if (index == 0) emptyMap() else mapOf("remote" to index.toLong()),
                ),
            )
            EventProjection(stored.operation.operationId, stored.bytes(), stored.hash, "applied")
        }
        val singleSize = largeRows[0].bytes.size.toLong()
        countDigests { count ->
            // Budget holds exactly 2 large entries.
            val decodings = EventDecodings(maxEntries = 100, maxEncodedBytes = singleSize * 2 + 16)
            decodings.decode(largeRows[0])
            decodings.decode(largeRows[1])
            count.get() shouldBe 2

            // Promote row 0 to MRU.
            decodings.decode(largeRows[0])
            count.get() shouldBe 2

            // Inserting row 2 evicts row 1, keeping rows 0 and 2 hot.
            decodings.decode(largeRows[2])
            count.get() shouldBe 3
            decodings.decode(largeRows[0])
            decodings.decode(largeRows[2])
            count.get() shouldBe 3
        }

        // After a full scan exceeding maxEntries, hot new point lookups evict LRU and stay cached.
        val scanRows = List(10) { favoriteRow(it) }
        countDigests { count ->
            val decodings = EventDecodings(maxEntries = 4)
            decodings.decode(scanRows).size shouldBe 10
            val afterScan = count.get()
            // New hot event #9 is decoded via point lookup -> evicts LRU and stays cached.
            decodings.decode(scanRows[9])
            count.get() shouldBe afterScan + 1
            decodings.decode(scanRows[9])
            count.get() shouldBe afterScan + 1
        }
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `C-01 and C-19 page turns conflictSummary and conflict resolutions avoid full sync_event scans`(
        stack: Stack,
    ) = runBlocking<Unit> {
        val queries = Collections.synchronizedList(mutableListOf<String>())
        SyncSqliteFixture(stack, observeQuery = queries::add).use { fixture ->
            val repo = fixture.repository()
            val keys = fixture.prepare(repo)
            val titleId = requireNotNull(fixture.scalar("SELECT id FROM ${fixture.titleTable}")).toLong()
            val itemId = requireNotNull(fixture.scalar("SELECT id FROM ${fixture.itemTable}")).toLong()
            fixture.seedCategory(10L, "Reading")
            repo.bindCategory("cat-reading", 10L)
            repo.author(CreateCategory("cat-reading", "Reading"))
            while (!repo.prepareReviewedBackupProjection(128) {}) Unit

            // Warm shared caches once.
            repo.conflictSummary { true }.totalConflicts shouldBe 0
            repo.state()

            ContentSessions.provider = object : ContentSyncProvider {
                override suspend fun target(stack: Stack, editionId: Long, itemId: Long): ContentSyncTarget =
                    ContentSyncTarget(repo, keys.edition, if (itemId == -1L) null else keys.item)

                override suspend fun organizationTarget(stack: Stack): SyncPersistence = repo
            }

            val session = ContentSessions.open(stack, titleId, itemId, false)
            fun pos(v: Long) = if (stack == Stack.MANGA) Position.Pages(v) else Position.Milliseconds(v)

            var fullReduces = 0
            queries.clear()
            mockkObject(SyncReducer)
            try {
                every { SyncReducer.reduce(any(), any()) } answers {
                    fullReduces++
                    callOriginal()
                }
                for (step in 1..4) {
                    session.checkpoint(
                        pos(step.toLong()),
                        occurredAtUtcMs = 1_700_000_000_000L + step * 1_000L,
                        historyObservation = session.historyObservation(),
                    ) shouldBe true
                    repo.conflictSummary { true }.totalConflicts shouldBe 0
                }
                fullReduces shouldBe 0
                queries.none {
                    "SELECT sync_event.* FROM sync_event" in it ||
                        "SELECT projection_bytes, status FROM sync_event" in it
                } shouldBe true
            } finally {
                unmockkObject(SyncReducer)
            }

            // Cached state advanced incrementally on page turns must match fresh full reduction bit-for-bit.
            val cachedAfterPages = repo.state()
            fixture.clearSharedCaches(repo.scope)
            cachedAfterPages shouldBe repo.state()

            // Mid-session ClearHistory barrier must still be caught even when caller passes updated observation!
            val barrier = repo.author(ClearHistory(HistoryScope(keys.edition.id)))
            val obsAfterBarrier = session.historyObservation()
            session.checkpoint(
                pos(5L),
                occurredAtUtcMs = 1_700_000_010_000L,
                historyObservation = obsAfterBarrier,
            ) shouldBe true
            val activity = repo.state().history.eligibleActivities.values.single()
            activity.observedBarriers shouldBe setOf(barrier.operation.operationId)
            activity.checkpoint shouldBe 0L
            fixture.scalar("PRAGMA integrity_check") shouldBe "ok"
        }
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `C-01 and C-19 membership and content conflict resolutions avoid full sync_event scans`(
        stack: Stack,
    ) = runBlocking<Unit> {
        val queries = Collections.synchronizedList(mutableListOf<String>())
        SyncSqliteFixture(stack, observeQuery = queries::add).use { fixture ->
            val repo = fixture.repository()
            val keys = fixture.prepare(repo)
            val titleId = requireNotNull(fixture.scalar("SELECT id FROM ${fixture.titleTable}")).toLong()
            fixture.seedCategory(10L, "Reading")
            repo.bindCategory("cat-reading", 10L)
            repo.author(CreateCategory("cat-reading", "Reading"))

            ContentSessions.provider = object : ContentSyncProvider {
                override suspend fun target(stack: Stack, editionId: Long, itemId: Long): ContentSyncTarget =
                    ContentSyncTarget(repo, keys.edition, if (itemId == -1L) null else keys.item)

                override suspend fun organizationTarget(stack: Stack): SyncPersistence = repo
            }

            // Create concurrent FAVORITE and MEMBERSHIP conflicts and verify resolution runs with 0 full reduces.
            val remote = SimulatedReplica(repo.scope.collectionId, stack, repo.scope.dataEpoch, "tablet")
            repo.outbox().forEach { remote.receive(it) }
            repo.author(SetFavorite(keys.edition.id, true))
            repo.author(SetMemberships(keys.edition.id, setOf("cat-reading")))
            repo.receive(remote.author(SetFavorite(keys.edition.id, false)).bytes())
            repo.receive(remote.author(SetMembership(keys.edition.id, "cat-reading", false)).bytes())
            while (!repo.prepareReviewedBackupProjection(128) {}) Unit
            val conflictedSummary = repo.conflictSummary { true }
            conflictedSummary.contentConflictCount shouldBe 1
            conflictedSummary.membershipConflicts.size shouldBe 1

            // Resolve MEMBERSHIP conflict via OrganizationSession and FAVORITE conflict via ContentDecision.
            var resolveReduces = 0
            queries.clear()
            mockkObject(SyncReducer)
            try {
                every { SyncReducer.reduce(any(), any()) } answers {
                    resolveReduces++
                    callOriginal()
                }
                val orgSession = OrganizationSessions.open(stack, false)
                val memField = FieldRef(Field.MEMBERSHIP, editionId = keys.edition.id, categoryId = "cat-reading")
                val memPreview = orgSession.previewConflict(memField)
                orgSession.resolveConflict(memPreview, Value.BooleanValue(true)) { true } shouldBe true
                orgSession.requiresConflictDecision shouldBe false
                repo.conflictSummary { true }.membershipConflicts.size shouldBe 0

                val contentDecision = ContentDecision.open(stack, titleId, null, false)
                contentDecision.resolve(FieldRef(Field.FAVORITE, keys.edition.id), Value.BooleanValue(true))
                repo.conflictSummary { true }.totalConflicts shouldBe 0
                resolveReduces shouldBe 0
                queries.none {
                    "SELECT sync_event.* FROM sync_event" in it ||
                        "SELECT projection_bytes, status FROM sync_event" in it
                } shouldBe true
            } finally {
                unmockkObject(SyncReducer)
            }

            // Incrementally patched stateCache matches fresh cold full reduction bit-for-bit.
            val warmFinal = repo.state()
            fixture.clearSharedCaches(repo.scope)
            warmFinal shouldBe repo.state()
            fixture.scalar("PRAGMA integrity_check") shouldBe "ok"
        }
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `C-02 concurrent multi-device delivery takes indexed fast path and rejects nonclosed-context identically`(
        stack: Stack,
    ) = runBlocking<Unit> {
        SyncSqliteFixture(stack).use { fixture ->
            val phoneScope = SyncScope("collection", "epoch", "phone")
            val phone = fixture.deliveryRepo(phoneScope)
            phone.activateDelivery(emptyCut()) { true }
            val (local1, itemLocal1) = fixture.seed(url = "/e1", itemUrl = "/c1")
            val (local2, _) = fixture.seed(url = "/e2", itemUrl = "/c2")
            val e1 = EditionKey("collection", stack, 1L, "/e1")
            val e2 = EditionKey("collection", stack, 1L, "/e2")
            val c1 = ItemKey(e1.id, "/c1")
            phone.bindEdition(e1, local1)
            phone.bindEdition(e2, local2)
            phone.bindItem(c1, itemLocal1)

            val tablet = SimulatedReplica("collection", stack, "epoch", "tablet")
            val seedOps = listOf(
                tablet.author(DeclareEdition(e1, "E1", "Src")),
                tablet.author(DeclareEdition(e2, "E2", "Src")),
                tablet.author(DeclareItem(c1, "C1")),
            )
            phone.deliver(0L, seedOps) shouldBe 3L
            while (!phone.prepareReviewedBackupProjection(128) {}) Unit
            phone.conflictSummary { true }.totalConflicts shouldBe 0
            phone.state()

            // Phone authors local ops concurrently (advancing phone's checkpoint beyond tablet's knowledge).
            val phoneFav = phone.author(SetFavorite(e1.id, true))
            val phoneBm = phone.author(SetBookmark(e1.id, c1.id, true))

            // Tablet concurrently authors ops on E1 (conflicting favorite) and E2 (non-conflicting favorite),
            // with context = {tablet: 3..4} (NOT observing phone:1..2!).
            val tabletE2Fav = tablet.author(SetFavorite(e2.id, true))
            val tabletE1Fav = tablet.author(SetFavorite(e1.id, false))
            val concurrentIncoming = listOf(tabletE2Fav, tabletE1Fav)

            var fullReduces = 0
            mockkObject(SyncReducer)
            try {
                every { SyncReducer.reduce(any(), any()) } answers {
                    fullReduces++
                    callOriginal()
                }
                phone.deliver(3L, concurrentIncoming) shouldBe 5L
                phone.conflictSummary { true }.contentConflictCount shouldBe 1
                fullReduces shouldBe 0
            } finally {
                unmockkObject(SyncReducer)
            }

            val allOps = (seedOps + phoneFav + phoneBm + concurrentIncoming).map { it.operation }
            val expected = SyncReducer.reduce(allOps)
            val warmState = phone.state()
            warmState shouldBe expected
            fixture.clearSharedCaches(phoneScope)
            phone.state() shouldBe expected
            fixture.scalar("SELECT favorite FROM ${fixture.titleTable} WHERE id = $local2") shouldBe "1"
            fixture.scalar("SELECT user_bookmark FROM ${fixture.itemTable} WHERE id = $itemLocal1") shouldBe "1"
            fixture.scalar("PRAGMA integrity_check") shouldBe "ok"

            // Adversarial nonclosed-context test:
            // devX authors (devX, 1, ctx={}) on E2; devY authors (devY, 1, ctx={devX: 1}) on E2;
            // devZ authors INVALID (devZ, 1, ctx={devY: 1}) missing devX: 1 on E1!
            val opX = StoredOperation.create(
                Operation("collection", stack, "epoch", "devX", 1L, "op-x", SetFavorite(e2.id, false)),
            )
            val opY = StoredOperation.create(
                Operation(
                    "collection",
                    stack,
                    "epoch",
                    "devY",
                    1L,
                    "op-y",
                    SetFavorite(e2.id, true),
                    context = mapOf("devX" to 1L),
                ),
            )
            phone.deliver(5L, listOf(opX, opY)) shouldBe 7L

            val invalidNonClosed = StoredOperation.create(
                Operation(
                    "collection",
                    stack,
                    "epoch",
                    "devZ",
                    1L,
                    "op-z-nonclosed",
                    SetFavorite(e1.id, true),
                    context = mapOf("devY" to 1L),
                ),
            )
            // Delivery indexed fast path MUST reject nonclosed-context rather than accepting it.
            runCatching { phone.deliver(7L, listOf(invalidNonClosed)) }.isFailure shouldBe true
            phone.deliveryRevision { true } shouldBe 7L

            phone.receive(invalidNonClosed.bytes())
            val afterInvalid = phone.state()
            ("op-z-nonclosed" in afterInvalid.appliedOperationIds) shouldBe false
            afterInvalid.rejected["op-z-nonclosed"] shouldBe "nonclosed-context"
            afterInvalid shouldBe SyncReducer.reduce(
                allOps + listOf(opX.operation, opY.operation, invalidNonClosed.operation),
            )
            fixture.scalar("SELECT status FROM sync_event WHERE operation_id = 'op-z-nonclosed'") shouldBe "rejected"
            fixture.scalar("PRAGMA integrity_check") shouldBe "ok"
        }
    }

    private fun SyncSqliteFixture.deliveryRepo(scope: SyncScope): ServerDeliveryPersistence = when (stack) {
        Stack.MANGA -> MangaSyncRepository(requireNotNull(mangaHandler), scope, controlAccountId = "owner")
        Stack.ANIME -> AnimeSyncRepository(requireNotNull(animeHandler), scope, controlAccountId = "owner")
    }

    private suspend fun ServerDeliveryPersistence.deliver(after: Long, events: List<StoredOperation>): Long =
        applyServerDelivery(
            after,
            after + events.size,
            events.mapIndexed { index, event -> SyncDeliveryRecord(after + index + 1, event) },
            emptyList(),
        ) { true }

    private fun emptyCut() = SyncDeliveryCut("empty", "0".repeat(64), 0, 0, emptyList(), emptyList(), emptyList())

    @Suppress("DEPRECATION")
    private fun countDigests(block: (AtomicInteger) -> Unit) {
        val count = AtomicInteger()
        val delegate = MessageDigest.getInstance("SHA-256").provider
        val name = "Wave1CountingSha256-${System.nanoTime()}"
        val provider = object : Provider(name, 1.0, "Counting SHA-256") {
            init {
                putService(
                    object : Service(this, "MessageDigest", "SHA-256", CountingDigest::class.java.name, null, null) {
                        override fun newInstance(constructorParameter: Any?): Any = CountingDigest(delegate, count)
                    },
                )
            }
        }
        Security.insertProviderAt(provider, 1)
        try {
            block(count)
        } finally {
            Security.removeProvider(name)
        }
    }

    private class CountingDigest(delegateProvider: Provider, private val count: AtomicInteger) : MessageDigestSpi() {
        private val delegate = MessageDigest.getInstance("SHA-256", delegateProvider)
        override fun engineUpdate(input: Byte) = delegate.update(input)
        override fun engineUpdate(input: ByteArray, offset: Int, len: Int) = delegate.update(input, offset, len)
        override fun engineDigest(): ByteArray {
            count.incrementAndGet()
            return delegate.digest()
        }
        override fun engineReset() = delegate.reset()
    }
}
