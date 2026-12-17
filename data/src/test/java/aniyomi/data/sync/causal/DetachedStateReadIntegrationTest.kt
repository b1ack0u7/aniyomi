package aniyomi.data.sync.causal

import aniyomi.domain.sync.causal.ClearHistory
import aniyomi.domain.sync.causal.CreateCategory
import aniyomi.domain.sync.causal.HistoryScope
import aniyomi.domain.sync.causal.OrganizationContextPersistence
import aniyomi.domain.sync.causal.ResetProgress
import aniyomi.domain.sync.causal.ReviewedEditionProjectionCodec
import aniyomi.domain.sync.causal.SetCompletion
import aniyomi.domain.sync.causal.SetFavorite
import aniyomi.domain.sync.causal.Stack
import aniyomi.domain.sync.causal.StoredOperation
import aniyomi.domain.sync.causal.SyncReducer
import io.kotest.matchers.shouldBe
import io.mockk.every
import io.mockk.mockkObject
import io.mockk.unmockkObject
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

class DetachedStateReadIntegrationTest {
    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `an indexed cache encoded after a concurrent write cannot overwrite the newer cut`(stack: Stack) =
        runBlocking<Unit> {
            SyncSqliteFixture(stack).use { fixture ->
                val repository = fixture.repository()
                val keys = fixture.prepare(repository)
                while (!repository.prepareReviewedBackupProjection(128) {}) { }
                val expected = repository.state()
                val entered = CountDownLatch(1)
                val release = CountDownLatch(1)
                mockkObject(ReviewedEditionProjectionCodec)
                try {
                    every { ReviewedEditionProjectionCodec.encode(any(), any()) } answers {
                        entered.countDown()
                        check(release.await(10, TimeUnit.SECONDS))
                        callOriginal()
                    }
                    val read = async(Dispatchers.Default) {
                        repository.reviewedBackupStates(setOf(keys.edition)).getValue(keys.edition.id)
                    }
                    withContext(Dispatchers.IO) { entered.await(10, TimeUnit.SECONDS) } shouldBe true
                    withTimeout(2000) {
                        repository.author(SetFavorite(keys.edition.id, true))
                        fixture.scalar("SELECT count(*) FROM sync_review_projection_state") shouldBe "0"
                    }
                    release.countDown()
                    read.await() shouldBe expected
                    fixture.scalar("SELECT count(*) FROM sync_review_projection_state") shouldBe "0"
                } finally {
                    release.countDown()
                    unmockkObject(ReviewedEditionProjectionCodec)
                }
                val fresh = repository.reviewedBackupStates(setOf(keys.edition)).getValue(keys.edition.id)
                fresh shouldBe repository.state()
                fixture.scalar("SELECT count(*) FROM sync_review_projection_state") shouldBe "1"
                fixture.repository().reviewedBackupStates(setOf(keys.edition)).getValue(keys.edition.id) shouldBe fresh
            }
        }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `full state and cold edition reduction release the native connection before reducing`(stack: Stack) =
        runBlocking<Unit> {
            SyncSqliteFixture(stack).use { fixture ->
                val repository = fixture.repository()
                val keys = fixture.prepare(repository)
                repository.author(CreateCategory("category", "Before"))
                val expected = repository.state()
                val bindings = repository.categoryBindings()
                for (editionOnly in listOf(false, true)) {
                    val entered = CountDownLatch(1)
                    val release = CountDownLatch(1)
                    mockkObject(SyncReducer)
                    try {
                        every { SyncReducer.reduce(any(), any()) } answers {
                            entered.countDown()
                            check(release.await(10, TimeUnit.SECONDS))
                            callOriginal()
                        }
                        val read = async(Dispatchers.Default) {
                            fixture.clearSharedCaches(repository.scope)
                            val cold = fixture.repository()
                            if (editionOnly) {
                                cold.reviewedBackupStates(setOf(keys.edition)).getValue(keys.edition.id)
                            } else {
                                (cold as OrganizationContextPersistence).captureOrganizationContext { true }
                                    .also { it.categoryBindings shouldBe bindings }.state
                            }
                        }
                        withContext(Dispatchers.IO) { entered.await(10, TimeUnit.SECONDS) } shouldBe true
                        withTimeout(2000) {
                            fixture.scalar("SELECT count(*) FROM ${fixture.itemTable}") shouldBe "1"
                            fixture.execute("UPDATE category SET name='After' WHERE id>0")
                        }
                        release.countDown()
                        read.await() shouldBe expected
                    } finally {
                        release.countDown()
                        unmockkObject(SyncReducer)
                    }
                }
            }
        }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `cancelled read does not publish its captured state after reduction resumes`(stack: Stack) = runBlocking<Unit> {
        SyncSqliteFixture(stack).use { fixture ->
            val repository = fixture.repository()
            fixture.prepare(repository)
            val entered = CountDownLatch(1)
            val release = CountDownLatch(1)
            var returned = false
            mockkObject(SyncReducer)
            try {
                every { SyncReducer.reduce(any(), any()) } answers {
                    entered.countDown()
                    check(release.await(10, TimeUnit.SECONDS))
                    callOriginal()
                }
                val read = async(Dispatchers.Default) {
                    fixture.clearSharedCaches(repository.scope)
                    fixture.repository().state()
                    returned = true
                }
                withContext(Dispatchers.IO) { entered.await(10, TimeUnit.SECONDS) } shouldBe true
                read.cancel()
                withTimeout(2000) { fixture.scalar("SELECT count(*) FROM ${fixture.itemTable}") shouldBe "1" }
                release.countDown()
                read.cancelAndJoin()
                returned shouldBe false
            } finally {
                release.countDown()
                unmockkObject(SyncReducer)
            }
        }
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `detached snapshot preserves exact full reduction for negatives resets pending and privacy cancellation`(
        stack: Stack,
    ) = runBlocking<Unit> {
        ControlledPrivacyAuthority().use { authority ->
            SyncSqliteFixture(stack).use { fixture ->
                val repository = fixture.controlledRepository(authority)
                val keys = fixture.prepare(repository)
                authority.enroll("account", repository.scope, stack)
                val initial = repository.state().itemCycles.getValue(keys.item.id)
                repository.author(SetCompletion(keys.edition.id, keys.item.id, initial, true, false))
                repository.author(ResetProgress(keys.edition.id, keys.item.id, initial))
                val cycle = repository.state().itemCycles.getValue(keys.item.id)
                repository.author(SetCompletion(keys.edition.id, keys.item.id, cycle, false, false))
                repository.author(keys.activity("private-activity").copy(cycle = cycle))
                repository.author(ClearHistory(HistoryScope()))
                repository.outbox().filter { it.operation.payload !is ClearHistory }.forEach {
                    repository.acknowledge(requireNotNull(authority.publish("account", "phone", it.bytes())))
                }
                val request = repository.preparePrivacyControls().single()
                repository.reconcilePrivacy(request, authority.reconcile("account", "phone", request))
                val last = repository.outbox().last().operation
                val pending = StoredOperation.create(
                    last.copy(deviceId = "other", sequence = 2, operationId = "pending", context = mapOf("other" to 1)),
                )
                repository.receive(pending.bytes())
                val rows = fixture.rows(
                    "SELECT e.projection_bytes,e.status FROM sync_event AS e " +
                        "JOIN sync_writer_key AS w ON w.id=e.writer_rowid ORDER BY w.writer_id,e.sequence",
                    2,
                )
                val accepted = rows.filter { it[1] != "rejected" }.map {
                    StoredOperation.decode(requireNotNull(it[0]).toByteArray()).operation
                }
                val engine = DurableSyncEngine(repository.scope, stack, {})
                val cancelled = engine.cancelledIds(repository.privacyControls(), repository.privacyReceipts())
                val rejected = rows.filter { it[1] == "rejected" }.associate {
                    val id = StoredOperation.decode(requireNotNull(it[0]).toByteArray()).operation.operationId
                    id to "durable-rejection"
                }
                val expected = SyncReducer.reduce(accepted, cancelled).let {
                    it.copy(rejected = it.rejected + rejected)
                }
                repository.state() shouldBe expected
                repository.reviewedBackupStates(setOf(keys.edition)).getValue(keys.edition.id) shouldBe expected
                expected.pendingOperationIds.contains("pending") shouldBe true
                cancelled.isNotEmpty() shouldBe true
            }
        }
    }
}
