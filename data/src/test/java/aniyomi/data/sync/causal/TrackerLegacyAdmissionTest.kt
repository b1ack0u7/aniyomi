package aniyomi.data.sync.causal

import aniyomi.domain.sync.causal.ContentSessions
import aniyomi.domain.sync.causal.EditionKey
import aniyomi.domain.sync.causal.Stack
import aniyomi.domain.sync.causal.TrackerIncomingLocal
import aniyomi.domain.sync.causal.TrackerIncomingObservation
import aniyomi.domain.sync.causal.TrackerIncomingTrack
import io.kotest.matchers.shouldBe
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource

class TrackerLegacyAdmissionTest {
    @AfterEach
    fun reset() {
        ContentSessions.provider = null
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `current durable binding without provider cannot reach a legacy fetch or preview`(stack: Stack) =
        runBlocking<Unit> {
            SyncSqliteFixture(stack).use { f ->
                ContentSessions.provider = null
                val (parent, _) = f.seed("/bound", "/bound-child", 31)
                val repository = f.repository()
                repository.bindEdition(EditionKey("collection", stack, 31, "/bound"), parent)
                val local = observe(f, parent)
                local.parent.editionBindings.orEmpty().isNotEmpty() shouldBe true
                val before = repository.outbox()
                var fetched = 0
                val attempt = runCatching {
                    val request = TrackerIncomingObservation.open(local) { true }
                    fetched++
                    request.preview(remote(parent))
                }
                attempt.isFailure shouldBe true
                fetched shouldBe 0
                repository.outbox() shouldBe before
                f.scalar("SELECT count(*) FROM sync_tracker_incoming_receipt") shouldBe "0"
                assertAnotherPublicTitleCanFetch(f)
            }
        }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `orphan binding cannot become legacy admission through a caller without an entry token`(stack: Stack) =
        runBlocking<Unit> {
            SyncSqliteFixture(stack).use { f ->
                ContentSessions.provider = null
                val (parent, _) = f.seed("/orphan", "/orphan-child", 31)
                val repository = f.repository()
                repository.bindEdition(EditionKey("collection", stack, 31, "/orphan"), parent)
                f.execute("UPDATE sync_binding SET local_id=NULL WHERE entity_kind='edition'")
                f.scalar(
                    "SELECT count(*) FROM sync_binding WHERE entity_kind='edition' AND local_id IS NULL",
                ) shouldBe "1"
                val before = repository.outbox()
                var fetched = 0
                var captured: TrackerIncomingLocal? = null
                val attempt = runCatching {
                    val local = observe(f, parent).also { captured = it }
                    val request = TrackerIncomingObservation.open(local) { true }
                    fetched++
                    request.preview(remote(parent))
                }
                attempt.isFailure shouldBe true
                captured?.parent?.editionBindings?.isEmpty()?.shouldBe(true)
                fetched shouldBe 0
                repository.outbox() shouldBe before
                f.scalar("SELECT count(*) FROM sync_tracker_incoming_receipt") shouldBe "0"
                assertAnotherPublicTitleCanFetch(f)
            }
        }

    private suspend fun assertAnotherPublicTitleCanFetch(f: SyncSqliteFixture) {
        val (other, _) = f.seed("/unbound-public", "/unbound-child", 31)
        val local = observe(f, other)
        local.parent.editionBindings.orEmpty().isEmpty() shouldBe true
        val request = TrackerIncomingObservation.open(local) { true }
        val plan = request.preview(remote(other))
        plan.isCurrent shouldBe true
        plan.local.parent.editionId shouldBe other
        request.close()
    }

    private suspend fun observe(f: SyncSqliteFixture, parent: Long): TrackerIncomingLocal = when (f.stack) {
        Stack.MANGA -> TrackerIncomingRows.observe(requireNotNull(f.mangaHandler), parent, 7)
        Stack.ANIME -> TrackerIncomingRows.observe(requireNotNull(f.animeHandler), parent, 7)
    }

    private fun remote(parent: Long) = TrackerIncomingTrack(
        -1, parent, 7, 81, null, "Controlled remote", 1.0, 10, 1, 0.0, "/controlled/81", 0, 0, false,
    )
}
