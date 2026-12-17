package aniyomi.data.sync.causal

import aniyomi.domain.sync.causal.DeclareEdition
import aniyomi.domain.sync.causal.EditionKey
import aniyomi.domain.sync.causal.Operation
import aniyomi.domain.sync.causal.SetFavorite
import aniyomi.domain.sync.causal.Stack
import aniyomi.domain.sync.causal.StoredOperation
import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.api.parallel.ResourceLock
import java.security.MessageDigest
import java.security.MessageDigestSpi
import java.security.Provider
import java.security.Security
import java.util.concurrent.atomic.AtomicInteger

@ResourceLock("java.security.Security.providers")
class EventDecodingsCacheTest {
    private fun favorite(index: Int = 0, value: Boolean = false): StoredOperation = StoredOperation.create(
        Operation(
            "collection",
            Stack.MANGA,
            "epoch",
            "remote",
            index + 1L,
            "event-$index",
            SetFavorite("edition", value),
            if (index == 0) emptyMap() else mapOf("remote" to index.toLong()),
        ),
    )

    private fun row(stored: StoredOperation) = EventProjection(
        stored.operation.operationId,
        stored.bytes(),
        stored.hash,
        "pending",
    )

    @Test
    fun `borrowed SQL buffers cannot replace the owned preimage used for a decoded event`() {
        val edition = EditionKey("collection", Stack.MANGA, 31, "/title")
        val operation = Operation(
            "collection",
            Stack.MANGA,
            "epoch",
            "remote",
            1,
            "same-row",
            DeclareEdition(edition, "Alpha", "Source"),
        )
        val alpha = StoredOperation.create(operation)
        val bravo = StoredOperation.create(operation.copy(payload = DeclareEdition(edition, "Bravo", "Source")))
        val buffer = alpha.bytes()
        buffer.size shouldBe bravo.bytes().size
        val projection = EventProjection("same-row", buffer, alpha.hash, "applied")
        val decodings = EventDecodings()
        decodings.decode(listOf(projection)).single().decoded shouldBe operation
        bravo.bytes().copyInto(buffer)
        val updated = decodings.decode(listOf(projection)).single()
        updated.decoded shouldBe bravo.operation
        updated.operation.hash shouldBe bravo.hash
        updated.originalHash shouldBe alpha.hash
        alpha.bytes().copyInto(buffer)
        decodings.decode(listOf(projection)).single().decoded shouldBe operation
    }

    @Test
    fun `every raw tuple member invalidates reuse and removed rows or failures leave no old decoding`() {
        val first = row(favorite())
        val changedBytes = row(favorite(value = true)).bytes
        countDigests { count ->
            val decodings = EventDecodings()
            decodings.decode(listOf(first)).single().decoded.payload shouldBe SetFavorite("edition", false)
            count.get() shouldBe 1
            decodings.decode(listOf(first.copy(bytes = first.bytes.copyOf()))).single().status shouldBe "pending"
            count.get() shouldBe 1
            val applied = first.copy(status = "applied")
            decodings.decode(listOf(applied)).single().status shouldBe "applied"
            count.get() shouldBe 2
            val changedHash = applied.copy(originalHash = "a".repeat(64))
            decodings.decode(listOf(changedHash)).single().originalHash shouldBe "a".repeat(64)
            count.get() shouldBe 3
            val changed = changedHash.copy(bytes = changedBytes)
            decodings.decode(listOf(changed)).single().decoded.payload shouldBe SetFavorite("edition", true)
            count.get() shouldBe 4
            decodings.decode(emptyList()) shouldBe emptyList()
            decodings.decode(listOf(changed)).single().decoded.payload shouldBe SetFavorite("edition", true)
            count.get() shouldBe 5
            EventDecodings().decode(listOf(changed)).single().originalHash shouldBe "a".repeat(64)
            count.get() shouldBe 6
            repeat(2) {
                assertThrows<IllegalArgumentException> {
                    decodings.decode(listOf(changed.copy(bytes = byteArrayOf())))
                }
            }
            decodings.decode(listOf(changed)).single().decoded.payload shouldBe SetFavorite("edition", true)
            count.get() shouldBe 7
            val newRowId = changed.copy(operationId = "different-row-id")
            decodings.decode(listOf(newRowId)).single().decoded.payload shouldBe SetFavorite("edition", true)
            count.get() shouldBe 8
        }
    }

    @Test
    fun `entry capacity computes overflow correctly and pruning makes room without losing any row`() {
        val rows = List(4097) { row(favorite(it)) }
        countDigests { count ->
            val decodings = EventDecodings(maxEntries = 4096)
            decodings.decode(rows).map { it.decoded.operationId } shouldBe rows.map { it.operationId }
            count.get() shouldBe rows.size
            decodings.decode(rows).map { it.status } shouldBe List(rows.size) { "pending" }
            count.get() shouldBe rows.size + 1
            val remaining = rows.drop(1)
            decodings.decode(remaining).map { it.decoded.operationId } shouldBe remaining.map { it.operationId }
            count.get() shouldBe rows.size + 2
            decodings.decode(remaining).map { it.decoded.operationId } shouldBe remaining.map { it.operationId }
            count.get() shouldBe rows.size + 2
        }
    }

    @Test
    fun `encoded byte budget survives replacements and releases removed content while preserving full output`() {
        val edition = EditionKey("collection", Stack.ANIME, 31, "/title")
        val rows = List(600) { index ->
            row(
                StoredOperation.create(
                    Operation(
                        "collection",
                        Stack.ANIME,
                        "epoch",
                        "remote",
                        index + 1L,
                        "large-$index",
                        DeclareEdition(edition, "x".repeat(4096), "y".repeat(4096)),
                        if (index == 0) emptyMap() else mapOf("remote" to index.toLong()),
                    ),
                ),
            )
        }
        (rows.sumOf { it.bytes.size.toLong() } > 4L * 1024 * 1024) shouldBe true
        countDigests { count ->
            val decodings = EventDecodings(maxEncodedBytes = 4L * 1024 * 1024)
            decodings.decode(rows).size shouldBe rows.size
            val beforeRepeat = count.get()
            decodings.decode(rows).size shouldBe rows.size
            val uncached = count.get() - beforeRepeat
            (uncached > 0 && uncached < rows.size) shouldBe true
            val rejected = rows.map { it.copy(status = "rejected") }
            decodings.decode(rejected).all { it.status == "rejected" } shouldBe true
            val beforeReplacedRepeat = count.get()
            decodings.decode(rejected).all { it.status == "rejected" } shouldBe true
            count.get() - beforeReplacedRepeat shouldBe uncached
            val beforePrune = count.get()
            val last = rejected.last()
            decodings.decode(listOf(last)).single().decoded.payload shouldBe
                DeclareEdition(edition, "x".repeat(4096), "y".repeat(4096))
            count.get() - beforePrune shouldBe 1
            decodings.decode(listOf(last)).single().decoded.operationId shouldBe last.operationId
            count.get() - beforePrune shouldBe 1
        }
    }

    private fun countDigests(block: (AtomicInteger) -> Unit) {
        val provider = CountingProvider()
        CountingSha256.delegateProvider = MessageDigest.getInstance("SHA-256").provider
        Security.insertProviderAt(provider, 1) shouldBe 1
        CountingSha256.digests.set(0)
        try {
            block(CountingSha256.digests)
        } finally {
            Security.removeProvider(provider.name)
        }
    }

    @Suppress("DEPRECATION")
    class CountingProvider : Provider("Sync2b10IndependentEventSHA", 1.0, "Test-only delegated SHA-256 counter") {
        init {
            put("MessageDigest.SHA-256", CountingSha256::class.java.name)
        }
    }

    class CountingSha256 : MessageDigestSpi() {
        private val delegate = MessageDigest.getInstance("SHA-256", delegateProvider)

        override fun engineUpdate(input: Byte) = delegate.update(input)
        override fun engineUpdate(input: ByteArray, offset: Int, len: Int) = delegate.update(input, offset, len)
        override fun engineDigest(): ByteArray {
            digests.incrementAndGet()
            return delegate.digest()
        }
        override fun engineReset() = delegate.reset()
        override fun engineGetDigestLength(): Int = 32

        companion object {
            lateinit var delegateProvider: Provider
            val digests = AtomicInteger()
        }
    }
}
