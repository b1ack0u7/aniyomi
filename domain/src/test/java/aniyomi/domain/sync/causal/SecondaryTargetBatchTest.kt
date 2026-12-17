package aniyomi.domain.sync.causal

import io.kotest.matchers.shouldBe
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource

class SecondaryTargetBatchTest {
    @AfterEach
    fun detach() {
        ContentSessions.provider = null
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `legacy provider fallback checks eligibility between each target`(stack: Stack) = runBlocking<Unit> {
        val seen = mutableListOf<Long>()
        var current = true
        val provider = ContentSyncProvider { _, parent, _ ->
            seen += parent
            current = false
            null
        }
        assertThrows<IllegalStateException> {
            provider.targets(stack, listOf(identity(1), identity(2))) { current }
        }
        seen shouldBe listOf(1L)
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `secondary observation uses one batch and rejects an incomplete response`(stack: Stack) = runBlocking<Unit> {
        var batches = 0
        ContentSessions.provider = object : ContentSyncProvider {
            override suspend fun target(stack: Stack, editionId: Long, itemId: Long): ContentSyncTarget? =
                error("Observation used individual target lookup")

            override suspend fun targets(
                stack: Stack,
                identities: List<SecondaryContentIdentity>,
                isCurrent: () -> Boolean,
            ): List<ContentSyncTarget?> {
                check(isCurrent())
                batches++
                return listOf(null)
            }
        }
        val session = SecondaryContentSession(stack)
        assertThrows<IllegalStateException> { session.observe(listOf(identity(1), identity(2))) }
        batches shouldBe 1
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `provider replacement during a batch publishes no observation`(stack: Stack) = runBlocking<Unit> {
        ContentSessions.provider = object : ContentSyncProvider {
            override suspend fun target(stack: Stack, editionId: Long, itemId: Long): ContentSyncTarget? =
                error("Observation used individual target lookup")

            override suspend fun targets(
                stack: Stack,
                identities: List<SecondaryContentIdentity>,
                isCurrent: () -> Boolean,
            ): List<ContentSyncTarget?> {
                ContentSessions.provider = null
                return List(identities.size) { null }
            }
        }
        var observed = false
        val session = SecondaryContentSession(stack)
        assertThrows<IllegalStateException> { session.observe(listOf(identity(1)), onObserved = { observed = true }) }
        observed shouldBe false
        session.isCurrent shouldBe false
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `secondary validate and prepare commit use batch targets without per-item target calls`(stack: Stack) =
        runBlocking<Unit> {
            var batchCalls = 0
            ContentSessions.provider = object : ContentSyncProvider {
                override suspend fun target(stack: Stack, editionId: Long, itemId: Long): ContentSyncTarget? =
                    error("Used N+1 target() instead of batch targets()")

                override suspend fun targets(
                    stack: Stack,
                    identities: List<SecondaryContentIdentity>,
                    isCurrent: () -> Boolean,
                ): List<ContentSyncTarget?> {
                    check(isCurrent())
                    batchCalls++
                    return List(identities.size) { null }
                }
            }
            val ids = listOf(identity(1), identity(2), identity(3))
            val session = SecondaryContentSession(stack)
            session.observe(ids)
            batchCalls shouldBe 1

            session.validate(ids) shouldBe true
            batchCalls shouldBe 2

            val batch = session.prepare(ids.map { SecondaryContentMutation(it, favorite = true) })
            batch.commit() shouldBe true
            batchCalls shouldBe 3
        }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `observe queries only deduplicated unseen keys and still rejects identity conflicts`(stack: Stack) =
        runBlocking<Unit> {
            val queried = mutableListOf<List<SecondaryContentIdentity>>()
            ContentSessions.provider = object : ContentSyncProvider {
                override suspend fun target(stack: Stack, editionId: Long, itemId: Long): ContentSyncTarget? =
                    error("Used N+1 target() instead of batch targets()")

                override suspend fun targets(
                    stack: Stack,
                    identities: List<SecondaryContentIdentity>,
                    isCurrent: () -> Boolean,
                ): List<ContentSyncTarget?> {
                    check(isCurrent())
                    queried += identities
                    return List(identities.size) { null }
                }
            }
            val first = identity(1)
            val second = identity(2)
            val session = SecondaryContentSession(stack)
            session.observe(listOf(first, first))
            queried shouldBe listOf(listOf(first))

            session.observe(listOf(first, second, second))
            queried shouldBe listOf(listOf(first), listOf(second))

            session.observe(listOf(first, second))
            queried.size shouldBe 2

            assertThrows<IllegalStateException> {
                session.observe(listOf(identity(3), identity(3).copy(url = "/conflict")))
            }
            session.isCurrent shouldBe false

            val secondSession = SecondaryContentSession(stack)
            secondSession.observe(listOf(first))
            assertThrows<IllegalStateException> {
                secondSession.observe(listOf(first.copy(url = "/conflict")))
            }
            secondSession.isCurrent shouldBe false
        }

    private fun identity(id: Long) = SecondaryContentIdentity(id, 1, "/title/$id")
}
