package eu.kanade.tachiyomi.sync.v3

import aniyomi.domain.sync.causal.DeclareEdition
import aniyomi.domain.sync.causal.EditionKey
import aniyomi.domain.sync.causal.Operation
import aniyomi.domain.sync.causal.Stack
import aniyomi.domain.sync.causal.StoredOperation
import io.kotest.matchers.shouldBe
import io.mockk.spyk
import io.mockk.verify
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource
import org.junit.jupiter.params.provider.ValueSource
import java.util.Base64

class LatteOperationWireTest {
    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `publication metadata remains bound to the original immutable operation bytes`(stack: Stack) {
        val input = operation(stack).bytes()
        val expected = input.copyOf()
        val stored = StoredOperation.decode(input)
        input.fill(0)
        stored.bytes().fill(0)

        val wire = latteOperationWire(stored)
        wire.keys shouldBe setOf("operationId", "writer", "sequence", "operationHash", "wireBase64")
        wire.string("operationId") shouldBe "event-1"
        wire.string("writer") shouldBe "phone"
        wire.long("sequence") shouldBe 1L
        wire.string("operationHash") shouldBe sha256(expected)
        Base64.getDecoder().decode(wire.string("wireBase64")).toList() shouldBe expected.toList()
        latteOperationWire(stored) shouldBe wire
        StoredOperation.decode(expected).operation.stack shouldBe stack
    }

    @ParameterizedTest
    @ValueSource(ints = [128, 2048])
    fun `publication serializes each operation with one validated decode per batch entry`(size: Int) {
        val stored = spyk(operation(Stack.MANGA))
        val batch = List(size) { latteOperationWire(stored) }

        verify(exactly = size) { stored.operation }
        batch.size shouldBe size
        batch.all { it.string("operationHash") == stored.hash } shouldBe true
        batch.map { it.string("wireBase64") }.distinct().size shouldBe 1
    }

    private fun operation(stack: Stack) = StoredOperation.create(
        Operation(
            "collection",
            stack,
            "causal",
            "phone",
            1,
            "event-1",
            DeclareEdition(EditionKey("collection", stack, 1, "/title"), "Title", "Source"),
        ),
    )
}
