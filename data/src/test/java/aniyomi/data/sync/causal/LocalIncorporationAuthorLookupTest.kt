package aniyomi.data.sync.causal

import aniyomi.domain.sync.causal.DeclareEdition
import aniyomi.domain.sync.causal.EditionKey
import aniyomi.domain.sync.causal.Operation
import aniyomi.domain.sync.causal.Origin
import aniyomi.domain.sync.causal.Payload
import aniyomi.domain.sync.causal.Stack
import aniyomi.domain.sync.causal.StoredOperation
import aniyomi.domain.sync.causal.SyncScope
import aniyomi.domain.sync.causal.identityHash
import io.kotest.matchers.shouldBe
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource
import java.lang.reflect.InvocationTargetException

class LocalIncorporationAuthorLookupTest {
    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `fallback resumes the exact import by id without scanning other events`(stack: Stack) {
        val scope = SyncScope("collection", "epoch", "phone")
        val payload = DeclareEdition(EditionKey(scope.collectionId, stack, 1, "/title"), "Title", "Source")
        val id = identityHash("local-incorporation-operation", "same-step")
        val existing = StoredOperation.create(
            Operation(
                scope.collectionId,
                stack,
                scope.dataEpoch,
                scope.deviceId,
                1,
                id,
                payload,
                origin = Origin.IMPORT,
            ),
        )
        val store = mockk<SyncStore>()
        val engine = mockk<DurableSyncEngine>()
        every { store.eventById(id) } returns Event(existing, existing.hash, "applied")
        val local = LocalIncorporationEngine(scope, stack, engine)

        local.authorFallback(store, payload, "same-step") shouldBe existing
        local.authorFallback(store, payload, "same-step") shouldBe existing

        verify(exactly = 2) { store.eventById(id) }
        verify(exactly = 0) { store.events() }
        verify(exactly = 0) { engine.author(any(), any(), any(), any(), any(), any()) }
        val otherId = identityHash("local-incorporation-operation", "different-step")
        every { store.eventById(otherId) } returns null
        val other = StoredOperation.create(
            existing.operation.copy(operationId = otherId, sequence = 2, context = mapOf(scope.deviceId to 1L)),
        )
        every { engine.author(store, payload, emptySet(), Origin.IMPORT, otherId, null) } returns other
        local.authorFallback(store, payload, "different-step") shouldBe other
        verify(exactly = 1) { engine.author(store, payload, emptySet(), Origin.IMPORT, otherId, null) }
        verify(exactly = 0) { store.events() }
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `fallback rejects a lookup with a different id payload or origin`(stack: Stack) {
        val scope = SyncScope("collection", "epoch", "phone")
        val payload = DeclareEdition(EditionKey(scope.collectionId, stack, 1, "/title"), "Title", "Source")
        val id = identityHash("local-incorporation-operation", "same-step")
        val original = Operation(
            scope.collectionId,
            stack,
            scope.dataEpoch,
            scope.deviceId,
            1,
            id,
            payload,
            origin = Origin.IMPORT,
        )
        val store = mockk<SyncStore>()
        val engine = mockk<DurableSyncEngine>()
        val local = LocalIncorporationEngine(scope, stack, engine)
        val changes = listOf(
            original.copy(operationId = "another-operation"),
            original.copy(payload = payload.copy(name = "Changed")),
            original.copy(origin = Origin.LOCAL_PUBLIC),
        )
        for (changed in changes) {
            val stored = StoredOperation.create(changed)
            every { store.eventById(id) } returns Event(stored, stored.hash, "applied")
            val failure = runCatching { local.authorFallback(store, payload, "same-step") }.exceptionOrNull()
            (failure is InvocationTargetException && failure.cause is IllegalArgumentException) shouldBe true
        }
        verify(exactly = 0) { store.events() }
        verify(exactly = 0) { engine.author(any(), any(), any(), any(), any(), any()) }
    }

    private fun LocalIncorporationEngine.authorFallback(
        store: SyncStore,
        payload: Payload,
        id: String,
    ): StoredOperation =
        javaClass.getDeclaredMethod("author", SyncStore::class.java, Payload::class.java, String::class.java)
            .apply { isAccessible = true }
            .invoke(this, store, payload, id) as StoredOperation
}
