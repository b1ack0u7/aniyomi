package aniyomi.data.sync.causal

import aniyomi.domain.sync.causal.ClearHistory
import aniyomi.domain.sync.causal.HistoryScope
import aniyomi.domain.sync.causal.OrganizationContextPersistence
import aniyomi.domain.sync.causal.Stack
import io.kotest.matchers.shouldBe
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource

class FullReplayDeadlockRegressionTest {

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `in-transaction state read completes while fullReplayWork is held`(stack: Stack) = runBlocking<Unit> {
        SyncSqliteFixture(stack).use { fixture ->
            val repository = fixture.repository()
            fixture.prepare(repository)
            val expected = repository.state()

            val lockHeld = CompletableDeferred<Unit>()
            val releaseLock = CompletableDeferred<Unit>()
            val holder = launch(Dispatchers.Default) {
                withFullReplayWork {
                    lockHeld.complete(Unit)
                    releaseLock.await()
                }
            }
            try {
                withTimeout(5_000) { lockHeld.await() }
                val actual = withTimeout(5_000) {
                    fixture.inTransaction {
                        repository.state()
                    }
                }
                actual shouldBe expected
            } finally {
                releaseLock.complete(Unit)
                holder.join()
            }
        }
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `concurrent in-transaction state read and detached organization or privacy reads do not deadlock`(
        stack: Stack,
    ) = runBlocking<Unit> {
        ControlledPrivacyAuthority().use { authority ->
            SyncSqliteFixture(stack).use { fixture ->
                val repository = fixture.controlledRepository(authority)
                val keys = fixture.prepare(repository)
                authority.enroll("account", repository.scope, stack)
                val cycle = repository.state().itemCycles.getValue(keys.item.id)
                repository.author(keys.activity("private-activity").copy(cycle = cycle))
                repository.author(ClearHistory(HistoryScope()))
                repository.outbox().filter { it.operation.payload !is ClearHistory }.forEach {
                    repository.acknowledge(requireNotNull(authority.publish("account", "phone", it.bytes())))
                }
                val expected = repository.state()

                withTimeout(10_000) {
                    val txEntered = CompletableDeferred<Unit>()
                    val allowStateRead = CompletableDeferred<Unit>()

                    val txJob = async(Dispatchers.IO) {
                        fixture.inTransaction {
                            txEntered.complete(Unit)
                            allowStateRead.await()
                            repository.state()
                        }
                    }

                    txEntered.await()

                    val orgJob = async(Dispatchers.Default) {
                        (repository as OrganizationContextPersistence).captureOrganizationContext { true }.state
                    }
                    val privacyJob = async(Dispatchers.Default) {
                        repository.preparePrivacyControls()
                    }

                    allowStateRead.complete(Unit)

                    txJob.await() shouldBe expected
                    orgJob.await() shouldBe expected
                    privacyJob.await().size shouldBe 1
                }
            }
        }
    }

    private suspend fun <T> SyncSqliteFixture.inTransaction(block: suspend () -> T): T = when (stack) {
        Stack.MANGA -> requireNotNull(mangaHandler).await(inTransaction = true) { block() }
        Stack.ANIME -> requireNotNull(animeHandler).await(inTransaction = true) { block() }
    }
}
