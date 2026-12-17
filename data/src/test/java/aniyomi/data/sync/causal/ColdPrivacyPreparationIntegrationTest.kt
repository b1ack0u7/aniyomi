package aniyomi.data.sync.causal

import aniyomi.domain.sync.causal.ClearHistory
import aniyomi.domain.sync.causal.DeclareEdition
import aniyomi.domain.sync.causal.EditionKey
import aniyomi.domain.sync.causal.HistoryScope
import aniyomi.domain.sync.causal.Operation
import aniyomi.domain.sync.causal.Origin
import aniyomi.domain.sync.causal.PrivacyControlRequest
import aniyomi.domain.sync.causal.SetFavorite
import aniyomi.domain.sync.causal.Stack
import aniyomi.domain.sync.causal.StoredOperation
import aniyomi.domain.sync.causal.SyncDeliveryCut
import aniyomi.domain.sync.causal.SyncDeliveryPersistence
import io.kotest.matchers.shouldBe
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource
import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

class ColdPrivacyPreparationIntegrationTest {
    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `cold delivery indexes outside SQLite and skips replay with an unrelated pending event`(stack: Stack) =
        runBlocking<Unit> {
            ControlledPrivacyAuthority().use { authority ->
                val queries = Collections.synchronizedList(mutableListOf<String>())
                val readPage = AtomicBoolean()
                SyncSqliteFixture(stack, observeQuery = {
                    queries += it
                    if ("rowid AS scan_id" in it) readPage.set(true)
                }).use { fixture ->
                    val source = fixture.controlledRepository(authority) as SyncDeliveryPersistence
                    source.activateDelivery(emptyBaseline()) { true }
                    fixture.prepare(source)
                    val gap = Operation(
                        "collection", stack, "epoch", "remote", 2, "remote-pending",
                        DeclareEdition(EditionKey("collection", stack, 3, "/gap"), "Pending", "Source"),
                        mapOf("remote" to 1L), origin = Origin.REMOTE,
                    )
                    source.receive(StoredOperation.create(gap).bytes())
                    fixture.scalar("SELECT status FROM sync_event WHERE operation_id='remote-pending'") shouldBe
                        "pending"
                    fixture.execute("DELETE FROM sync_review_projection_migration")
                    fixture.execute("DELETE FROM sync_review_projection_event")
                    readPage.set(false)
                    val entered = CountDownLatch(1)
                    val resume = CountDownLatch(1)
                    queries.clear()
                    val controls = async(Dispatchers.Default) {
                        source.prepareDeliveryPrivacy {
                            if (readPage.compareAndSet(true, false)) {
                                entered.countDown()
                                check(resume.await(10, TimeUnit.SECONDS))
                            }
                            true
                        }
                    }
                    try {
                        entered.await(10, TimeUnit.SECONDS) shouldBe true
                        withTimeout(5000) {
                            fixture.execute("UPDATE ${fixture.titleTable} SET favorite=favorite")
                        }
                    } finally {
                        resume.countDown()
                    }
                    controls.await() shouldBe emptyList()
                    source.preparePrivacyControls() shouldBe emptyList()
                    queries.none(::fullReplay) shouldBe true
                    fixture.scalar("SELECT count(*) FROM sync_control") shouldBe "0"
                    fixture.scalar("SELECT complete FROM sync_review_projection_migration") shouldBe "1"
                }
            }
        }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `real controls use original marker bytes after concurrent writer and are reused without replay`(stack: Stack) =
        runBlocking<Unit> {
            ControlledPrivacyAuthority().use { authority ->
                val queries = Collections.synchronizedList(mutableListOf<String>())
                SyncSqliteFixture(stack, observeQuery = queries::add).use { fixture ->
                    val source = fixture.controlledRepository(authority) as SyncDeliveryPersistence
                    source.activateDelivery(emptyBaseline()) { true }
                    val keys = fixture.prepare(source)
                    authority.enroll("account", source.scope, stack)
                    source.author(keys.activity("session"), operationId = "held")
                    val barrier = source.author(ClearHistory(HistoryScope()), operationId = "clear")
                    val bytes =
                        requireNotNull(
                            fixture.scalar("SELECT hex(projection_bytes) FROM sync_event WHERE operation_id='held'"),
                        )
                    val expected = PrivacyControlRequest.create(
                        "account",
                        StoredOperation.decode(bytes.hexToByteArray()),
                        barrier,
                    )
                    val entered = CountDownLatch(1)
                    val resume = CountDownLatch(1)
                    val pause = AtomicBoolean(true)
                    val prepared = async(Dispatchers.Default) {
                        source.prepareDeliveryPrivacy {
                            if (pause.get() &&
                                Thread.currentThread().stackTrace.any {
                                    it.className == PrivacyPreparation.Cut::class.java.name && it.methodName == "build"
                                } &&
                                pause.compareAndSet(true, false)
                            ) {
                                entered.countDown()
                                check(resume.await(10, TimeUnit.SECONDS))
                            }
                            true
                        }
                    }
                    try {
                        entered.await(10, TimeUnit.SECONDS) shouldBe true
                        withTimeout(5000) {
                            source.author(SetFavorite(keys.edition.id, true), operationId = "intervening")
                            fixture.scalar("SELECT count(*) FROM sync_control") shouldBe "0"
                        }
                    } finally {
                        resume.countDown()
                    }
                    val request = prepared.await().single()
                    queries.count { "SELECT projection_bytes, status FROM sync_event" in it } shouldBe 2
                    request.digest shouldBe expected.digest
                    request.bytes().toList() shouldBe expected.bytes().toList()
                    queries.clear()
                    source.prepareDeliveryPrivacy { true }.single().digest shouldBe request.digest
                    source.preparePrivacyControls().single().digest shouldBe request.digest
                    queries.none(::fullReplay) shouldBe true
                    source.reconcilePrivacy(request, authority.reconcile("account", "phone", request))
                    queries.clear()
                    source.prepareDeliveryPrivacy { true } shouldBe emptyList()
                    source.preparePrivacyControls().single().digest shouldBe request.digest
                    queries.none(::fullReplay) shouldBe true
                }
            }
        }

    private fun emptyBaseline() = SyncDeliveryCut(
        "baseline",
        "0".repeat(64),
        0,
        0,
        emptyList(),
        emptyList(),
        emptyList(),
    )

    private fun fullReplay(sql: String) = "FROM sync_event" in sql && "ORDER BY writer_rowid" in sql
}
