package aniyomi.domain.sync.v3

import aniyomi.domain.sync.causal.ClearHistory
import aniyomi.domain.sync.causal.HistoryScope
import aniyomi.domain.sync.causal.Operation
import aniyomi.domain.sync.causal.Stack
import aniyomi.domain.sync.causal.StoredOperation
import aniyomi.domain.sync.causal.SyncDeliveryCut
import aniyomi.domain.sync.causal.SyncScope
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test

class ServerConfirmationTest {
    private val scope = ServerScope("production", "generation-1", "collection", "epoch", Stack.MANGA, 3)
    private val operation = StoredOperation.create(
        Operation("collection", Stack.MANGA, "epoch", "writer", 1, "operation", ClearHistory(HistoryScope())),
    )

    private fun AuthenticatedServerChannel.confirm(
        response: ServerScope = scope,
        hash: String = operation.hash,
    ) = accept(response, scope, operation, "operation", "writer", 1, hash, 2, "commit")

    @Test
    fun `confirmation binds exact bytes and remains stable across authenticated retries`() {
        val channel = AuthenticatedServerChannel("https://sync.example.org", "production", "generation-1", "owner") {
            true
        }
        val first = channel.confirm()
        first.validate(operation)
        first.storageWitness().contentEquals(channel.confirm().storageWitness()) shouldBe true
        shouldThrow<IllegalArgumentException> { channel.confirm(hash = "0".repeat(64)) }
        shouldThrow<IllegalArgumentException> {
            first.validate(StoredOperation.create(operation.operation.copy(operationId = "different")))
        }
    }

    @Test
    fun `recovery privacy stack and epoch changes cannot reuse confirmations`() {
        val channel = AuthenticatedServerChannel("https://sync.example.org", "production", "generation-1", "owner") {
            true
        }
        listOf(
            scope.copy(recoveryGeneration = "generation-2"),
            scope.copy(environment = "staging"),
            scope.copy(epoch = "epoch-2"),
            scope.copy(privacyGeneration = 4),
            scope.copy(stack = Stack.ANIME),
            scope.copy(scopeId = "other"),
        ).forEach { changed -> shouldThrow<IllegalArgumentException> { channel.confirm(changed) } }
        (scope.namespace == scope.copy(recoveryGeneration = "generation-2").namespace) shouldBe false
    }

    @Test
    fun `owner fence invalidates already admitted confirmation before SQLite write`() {
        var current = true
        val channel = AuthenticatedServerChannel("https://sync.example.org", "production", "generation-1", "owner") {
            current
        }
        val confirmation = channel.confirm()
        current = false
        shouldThrow<IllegalStateException> { confirmation.validate(operation) }
        shouldThrow<IllegalStateException> { channel.confirm() }
    }

    @Test
    fun `authenticated snapshot capability binds every original operation byte`() {
        val channel = AuthenticatedServerChannel("https://sync.example.org", "production", "generation-1", "owner") {
            true
        }
        val witness = channel.acceptSnapshot(
            scope,
            "snapshot",
            "0".repeat(64),
            1,
            setOf("operation"),
            emptySet(),
            listOf(operation),
        )
        val cut = SyncDeliveryCut(
            "snapshot",
            "0".repeat(64),
            1,
            1,
            listOf(operation),
            emptyList(),
            emptyList(),
            serverSnapshot = witness,
        )
        witness.validate(SyncScope("collection", "epoch", "other-writer"), Stack.MANGA, cut)
        val altered = StoredOperation.create(operation.operation.copy(context = mapOf("foreign" to 1L)))
        shouldThrow<IllegalArgumentException> {
            witness.validate(
                SyncScope("collection", "epoch", "other-writer"),
                Stack.MANGA,
                cut.copy(snapshot = listOf(altered)),
            )
        }
    }

    @Test
    fun `authenticated server channel requires HTTPS origin without credentials or routing suffixes`() {
        listOf(
            "http://sync.example.org",
            "https://user:secret@sync.example.org",
            "https://sync.example.org/v3",
        ).forEach {
            shouldThrow<IllegalArgumentException> {
                AuthenticatedServerChannel(it, "production", "generation-1", "owner") { true }
            }
        }
    }
}
