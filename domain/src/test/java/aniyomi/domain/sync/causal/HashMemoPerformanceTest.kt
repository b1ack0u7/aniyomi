package aniyomi.domain.sync.causal

import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.api.parallel.ResourceLock
import java.nio.charset.CharacterCodingException
import java.security.MessageDigest
import java.security.MessageDigestSpi
import java.security.Provider
import java.security.Security
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

@ResourceLock("java.security.Security.providers")
class HashMemoPerformanceTest {
    private fun <T> countDigests(block: (AtomicInteger) -> T): T {
        val provider = CountingProvider()
        CountingSha256.delegateProvider = MessageDigest.getInstance("SHA-256").provider
        CountingSha256.digests.set(0)
        Security.insertProviderAt(provider, 1) shouldBe 1
        CountingSha256.digests.set(0)
        return try {
            block(CountingSha256.digests)
        } finally {
            Security.removeProvider(provider.name)
        }
    }

    @Test
    fun `successful rejected and exceptional reducers leave no identity values on the thread`() = countDigests<Unit> {
        fun outsideMustRecompute(label: String) {
            val before = it.get()
            val first = identityHash("scope-cleanup", label)
            identityHash("scope-cleanup", label) shouldBe first
            it.get() - before shouldBe 2
        }
        val operation = Operation(
            "collection",
            Stack.MANGA,
            "epoch",
            "phone",
            1,
            "title",
            DeclareEdition(EditionKey("collection", Stack.MANGA, 31, "/title"), "Title", "Source"),
        )
        SyncReducer.reduce(listOf(operation)).appliedOperationIds shouldBe setOf("title")
        outsideMustRecompute("success")
        SyncReducer.reduce(listOf(operation.copy(origin = Origin.INCOGNITO))).rejected.keys shouldBe setOf("title")
        outsideMustRecompute("rejected")
        assertThrows<IllegalArgumentException> {
            SyncReducer.reduce(listOf(operation, operation.copy(deviceId = "tablet")))
        }
        outsideMustRecompute("exception")
        SyncReducer.reduce(emptyList()).appliedOperationIds shouldBe emptySet()
        outsideMustRecompute("empty")
    }

    @Test
    fun `nested scopes recompute independently restore their caller and clean up exceptions`() = countDigests<Unit> {
        withIdentityHashMemo {
            val value = identityHash("outer", "same-input")
            identityHash("outer", "same-input") shouldBe value
            it.get() shouldBe 1
            withIdentityHashMemo {
                identityHash("outer", "same-input") shouldBe value
                identityHash("outer", "same-input") shouldBe value
                it.get() shouldBe 2
            }
            identityHash("outer", "same-input") shouldBe value
            it.get() shouldBe 2
            assertThrows<IllegalStateException> {
                withIdentityHashMemo {
                    identityHash("outer", "same-input") shouldBe value
                    error("controlled nested failure")
                }
            }
            identityHash("outer", "same-input") shouldBe value
            it.get() shouldBe 3
        }
        identityHash("outer", "same-input")
        identityHash("outer", "same-input")
        it.get() shouldBe 5
        assertThrows<IllegalStateException> {
            withIdentityHashMemo {
                identityHash("failed-root", "same-input")
                error("controlled root failure")
            }
        }
        val before = it.get()
        identityHash("failed-root", "same-input")
        identityHash("failed-root", "same-input")
        it.get() - before shouldBe 2
    }

    @Test
    fun `keys own ordered string tuples and retain exact framing despite input array and hash collisions`() =
        countDigests<Unit> {
            withIdentityHashMemo {
                val tuple = arrayOf("Aa", "tail")
                val method = Class.forName("aniyomi.domain.sync.causal.ProtocolKt")
                    .getMethod("identityHash", Array<String>::class.java)
                val first = method.invoke(null, tuple as Any) as String
                tuple[0] = "BB"
                val second = method.invoke(null, tuple as Any) as String
                first shouldNotBe second
                identityHash("Aa", "tail") shouldBe first
                it.get() shouldBe 2
                identityHash("ab", "c") shouldNotBe identityHash("a", "bc")
                identityHash("", "a") shouldNotBe identityHash("a", "")
                identityHash("é") shouldNotBe identityHash("e\u0301")
                identityHash("collection-a", "MANGA", "epoch-a") shouldNotBe
                    identityHash("collection-b", "MANGA", "epoch-a")
                identityHash("collection-a", "MANGA", "epoch-a") shouldNotBe
                    identityHash("collection-a", "ANIME", "epoch-a")
                identityHash("collection-a", "MANGA", "epoch-a") shouldNotBe
                    identityHash("collection-a", "MANGA", "epoch-b")
            }
        }

    @Test
    fun `capacity and oversized tuples preserve original hashes and malformed UTF16 rejection`() = countDigests<Unit> {
        withIdentityHashMemo {
            val first = identityHash("entry", "0")
            for (index in 1..4096) identityHash("entry", index.toString())
            val before = it.get()
            identityHash("entry", "0") shouldBe first
            it.get() shouldBe before
            val overflow = identityHash("entry", "4096")
            identityHash("entry", "4096") shouldBe overflow
            it.get() - before shouldBe 2
        }
        withIdentityHashMemo {
            val keys = List(140) { index -> index.toString().padStart(4, '0') + "x".repeat(8000) }
            keys.forEach { key -> identityHash(key) }
            val before = it.get()
            identityHash(keys.first())
            it.get() shouldBe before
            identityHash(keys.last())
            identityHash(keys.last())
            it.get() - before shouldBe 2
        }
        withIdentityHashMemo {
            for (parts in listOf(Array(17) { "$it" }, arrayOf("x".repeat(8193)))) {
                val before = it.get()
                val first = identityHash(*parts)
                identityHash(*parts) shouldBe first
                it.get() - before shouldBe 2
            }
            for (bad in listOf(arrayOf("\ud800"), arrayOf("x".repeat(8193) + "\ud800"), Array(17) { "\ud800" })) {
                repeat(2) { assertThrows<CharacterCodingException> { identityHash(*bad) } }
            }
            identityHash("valid-after-errors") shouldBe identityHash("valid-after-errors")
        }
    }

    @Test
    fun `redacted identity-only catalogs avoid deriving thousands of unchanged cycle hashes`() = countDigests<Unit> {
        val canonicalize = SyncReducer::class.java.getDeclaredMethod("canonicalize", List::class.java)
            .apply { isAccessible = true }
        Stack.entries.forEach { stack ->
            val edition = EditionKey("collection", stack, 31, "/title")
            val children = List(5000) { ItemKey(edition.id, "/child-$it") }
            fun op(sequence: Long, payload: Payload) = Operation(
                "collection",
                stack,
                "epoch",
                "phone",
                sequence,
                "op-$sequence",
                payload,
                if (sequence == 1L) emptyMap() else mapOf("phone" to sequence - 1),
            )
            val child = children.first()
            val operations = listOf(
                op(1, DeclareEdition(edition, "Title", "Source")),
                op(
                    2,
                    RedactedActivity(
                        "op-2",
                        "a".repeat(64),
                        Dot("phone", stack, 2),
                        "session",
                        editionId = edition.id,
                        itemId = child.id,
                        itemUrlHash = child.urlHash,
                    ),
                ),
            ) + children.mapIndexed { index, key -> op(index + 3L, DeclareItem(key, "Child $index")) }
            val before = it.get()
            val canonical = withIdentityHashMemo { requireNotNull(canonicalize.invoke(SyncReducer, operations)) }
            it.get() shouldBe before
            canonical.javaClass.getDeclaredMethod("getOperations").apply { isAccessible = true }
                .invoke(canonical) shouldBe operations
        }
    }

    @Test
    fun `parallel scopes neither share memoized values nor leave one on a reused worker`() = countDigests<Unit> {
        val executor = Executors.newFixedThreadPool(4)
        try {
            val ready = CountDownLatch(4)
            val go = CountDownLatch(1)
            val tasks = (0..3).map {
                executor.submit<String> {
                    ready.countDown()
                    check(go.await(10, TimeUnit.SECONDS))
                    withIdentityHashMemo {
                        val first = identityHash("parallel", "same-input")
                        repeat(12) { identityHash("parallel", "same-input") shouldBe first }
                        first
                    }
                }
            }
            check(ready.await(10, TimeUnit.SECONDS))
            go.countDown()
            val results = tasks.map { it.get(10, TimeUnit.SECONDS) }
            results.distinct().size shouldBe 1
            it.get() shouldBe 4
            val outside = executor.submit<String> {
                val first = identityHash("parallel", "same-input")
                identityHash("parallel", "same-input") shouldBe first
                first
            }.get(10, TimeUnit.SECONDS)
            outside shouldBe results.first()
            it.get() shouldBe 6
        } finally {
            executor.shutdownNow()
        }
    }

    @Suppress("DEPRECATION")
    class CountingProvider : Provider("Sync2b10IndependentSHA", 1.0, "Test-only delegated SHA-256 counter") {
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
