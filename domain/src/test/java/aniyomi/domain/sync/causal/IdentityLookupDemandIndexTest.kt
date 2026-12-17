package aniyomi.domain.sync.causal

import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.api.parallel.ResourceLock
import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import java.nio.CharBuffer
import java.nio.charset.CharacterCodingException
import java.nio.charset.CodingErrorAction
import java.security.MessageDigest
import java.security.MessageDigestSpi
import java.security.Provider
import java.security.Security
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

@ResourceLock("java.security.Security.providers")
class IdentityLookupDemandIndexTest {
    private fun fixed(parts: List<String>): String = when (parts.size) {
        2 -> identityHash(parts[0], parts[1])
        3 -> identityHash(parts[0], parts[1], parts[2])
        4 -> identityHash(parts[0], parts[1], parts[2], parts[3])
        5 -> identityHash(parts[0], parts[1], parts[2], parts[3], parts[4])
        7 -> identityHash(parts[0], parts[1], parts[2], parts[3], parts[4], parts[5], parts[6])
        else -> error("Unsupported contract fixture arity")
    }

    private fun oracle(parts: List<String>): String {
        val bytes = ByteArrayOutputStream()
        DataOutputStream(bytes).use { output ->
            parts.forEach { part ->
                val encoded = Charsets.UTF_8.newEncoder().onMalformedInput(CodingErrorAction.REPORT)
                    .onUnmappableCharacter(CodingErrorAction.REPORT).encode(CharBuffer.wrap(part))
                val value = ByteArray(encoded.remaining()).also { encoded.get(it) }
                output.writeInt(value.size)
                output.write(value)
            }
        }
        return MessageDigest.getInstance("SHA-256", DelegatingSha.provider).digest(bytes.toByteArray())
            .joinToString("") { (it.toInt() and 255).toString(16).padStart(2, '0') }
    }

    private fun memo(): Any? = Class.forName("aniyomi.domain.sync.causal.ProtocolKt")
        .getDeclaredField("identityHashMemo").apply { isAccessible = true }.get(null)
        .let { (it as ThreadLocal<*>).get() }

    private fun field(owner: Any, name: String): Any? = owner.javaClass.getDeclaredField(name)
        .apply { isAccessible = true }.get(owner)

    private fun assertProbeClear(owner: Any) {
        val probe = requireNotNull(field(owner, "lookupProbe"))
        field(probe, "count") shouldBe 0
        (0..6).forEach { field(probe, "p$it") shouldBe null }
        val values = field(owner, "values") as Map<*, *>
        values.keys.any { it === probe } shouldBe false
        (field(owner, "retainedChars") as Long <= 1_048_576L) shouldBe true
        (values.size <= 4096) shouldBe true
    }

    private fun counting(block: (AtomicInteger) -> Unit) {
        DelegatingSha.provider = MessageDigest.getInstance("SHA-256").provider
        val provider = CountingProvider()
        Security.insertProviderAt(provider, 1) shouldBe 1
        DelegatingSha.count.set(0)
        DelegatingSha.callback = null
        try {
            block(DelegatingSha.count)
        } finally {
            DelegatingSha.callback = null
            Security.removeProvider(provider.name)
        }
    }

    @Test
    fun `fixed lookup shares owned tuple entries without collisions retained probes or relaxed budgets`() = counting {
        val arities = listOf(2, 3, 4, 5, 7)
        arities.forEach { size ->
            val parts = List(size) { "outside-$it" }
            val before = it.get()
            fixed(parts) shouldBe oracle(parts)
            fixed(parts) shouldBe oracle(parts)
            it.get() - before shouldBe 2
        }
        withIdentityHashMemo {
            val outer = requireNotNull(memo())
            arities.forEach { size ->
                val parts = List(size) { "arity-$size-$it" }
                val before = it.get()
                identityHash(*parts.toTypedArray()) shouldBe oracle(parts)
                fixed(parts) shouldBe oracle(parts)
                identityHash(*parts.toTypedArray()) shouldBe oracle(parts)
                it.get() - before shouldBe 1
                assertProbeClear(outer)
            }
            listOf("Aa", "Aa").hashCode() shouldBe listOf("BB", "BB").hashCode()
            val collisionA = listOf("Aa", "Aa")
            val collisionB = listOf("BB", "BB")
            fixed(collisionA) shouldBe oracle(collisionA)
            fixed(collisionB) shouldBe oracle(collisionB)
            fixed(collisionA) shouldBe oracle(collisionA)
            listOf(listOf("a", "bc"), listOf("ab", "c"), listOf("a", "b", "c"), listOf("a", "b", "c", ""))
                .forEach { parts -> fixed(parts) shouldBe oracle(parts) }
            val borrowed = arrayOf("copied", "before")
            identityHash(*borrowed) shouldBe oracle(borrowed.toList())
            borrowed[1] = "after"
            val beforeHit = it.get()
            fixed(listOf("copied", "before")) shouldBe oracle(listOf("copied", "before"))
            it.get() shouldBe beforeHit
            val warm = fixed(listOf("warm", "hit"))
            var callbackSeen = false
            DelegatingSha.callback = {
                DelegatingSha.callback = null
                assertProbeClear(outer)
                fixed(listOf("warm", "hit")) shouldBe warm
                callbackSeen = true
            }
            fixed(listOf("callback", "miss")) shouldBe oracle(listOf("callback", "miss"))
            callbackSeen shouldBe true
            repeat(2) {
                assertThrows<CharacterCodingException> { fixed(listOf("malformed", "\ud800")) }
                assertProbeClear(outer)
            }
            withIdentityHashMemo {
                (memo() === outer) shouldBe false
                fixed(listOf("warm", "hit")) shouldBe warm
                assertProbeClear(requireNotNull(memo()))
            }
            (memo() === outer) shouldBe true
            assertProbeClear(outer)
        }
        memo() shouldBe null
        withIdentityHashMemo {
            val current = requireNotNull(memo())
            repeat(4096) { index -> fixed(listOf("entry", index.toString())) }
            (field(current, "values") as Map<*, *>).size shouldBe 4096
            val before = it.get()
            repeat(2) { fixed(listOf("overflow", "uncached")) }
            it.get() - before shouldBe 2
            assertProbeClear(current)
        }
        withIdentityHashMemo {
            val current = requireNotNull(memo())
            repeat(300) { index -> fixed(listOf("budget-$index", "x".repeat(4000))) }
            val size = (field(current, "values") as Map<*, *>).size
            (size in 1 until 300) shouldBe true
            val before = it.get()
            repeat(2) { fixed(listOf("oversized", "x".repeat(8193))) }
            it.get() - before shouldBe 2
            (field(current, "values") as Map<*, *>).size shouldBe size
            assertProbeClear(current)
        }
        var exited: Any? = null
        assertThrows<IllegalStateException> {
            withIdentityHashMemo {
                exited = memo()
                fixed(listOf("exception", "scope"))
                error("controlled scope failure")
            }
        }
        assertProbeClear(requireNotNull(exited))
        (field(requireNotNull(exited), "values") as Map<*, *>).isEmpty() shouldBe true
        memo() shouldBe null
        val executor = Executors.newFixedThreadPool(4)
        try {
            val tasks = (0..3).map { worker ->
                executor.submit<String> {
                    withIdentityHashMemo {
                        val parts = listOf("parallel", worker.toString())
                        val result = fixed(parts)
                        repeat(8) { fixed(parts) shouldBe result }
                        assertProbeClear(requireNotNull(memo()))
                        result
                    }
                }
            }
            tasks.forEachIndexed { worker, future ->
                future.get(20, TimeUnit.SECONDS) shouldBe oracle(listOf("parallel", worker.toString()))
            }
        } finally {
            executor.shutdownNow()
        }
    }

    @Test
    fun `demand indexes preserve nonempty field basis and late transitive category review`() = counting {
        val stack = Stack.MANGA
        val edition = EditionKey("collection", stack, 31, "/title")
        val child = ItemKey(edition.id, "/child")
        fun chain(payloads: List<Payload>) = payloads.mapIndexed { index, payload ->
            Operation(
                "collection",
                stack,
                "epoch",
                "phone",
                index + 1L,
                "op-$index",
                payload,
                if (index == 0) emptyMap() else mapOf("phone" to index.toLong()),
            )
        }
        val prefix = chain(
            listOf(
                DeclareEdition(edition, "Title", "Source"),
                DeclareItem(child, "Child"),
                SetFavorite(edition.id, true),
            ),
        )
        val valid = Operation(
            "collection", stack, "epoch", "tablet", 1, "valid", SetFavorite(edition.id, false),
            mapOf("phone" to 3), setOf("op-2"),
        )
        SyncReducer.reduce(prefix + valid).rejected shouldBe emptyMap()
        val wrongField = valid.copy(operationId = "wrong-field", payload = SetBookmark(edition.id, child.id, true))
        SyncReducer.reduce(prefix + wrongField).rejected["wrong-field"] shouldBe "wrong-field-basis"
        val emptyBasis = wrongField.copy(operationId = "empty-basis", basis = emptySet())
        SyncReducer.reduce(prefix + emptyBasis).rejected shouldBe emptyMap()

        val applied = chain(
            listOf(
                DeclareEdition(edition, "Title", "Source"),
                CreateCategory("category", "Category"),
                DeleteCategory("category"),
                ClearHistory(HistoryScope(edition.id)),
            ),
        ).toMutableList()
        applied[3] = applied[3].copy(basis = setOf("op-2"))
        SyncReducer.reduce(applied).rejected shouldBe emptyMap()
        val changingBasis = mutableSetOf<String>()
        val current = Operation(
            "collection", stack, "epoch", "tablet", 1, "review",
            SetMembership(edition.id, "category", true), mapOf("phone" to 4), changingBasis,
        )
        val semantic = SyncReducer::class.java.getDeclaredMethod(
            "semanticError",
            Operation::class.java,
            List::class.java,
            Set::class.java,
        ).apply { isAccessible = true }
        var callbackSeen = false
        DelegatingSha.callback = {
            DelegatingSha.callback = null
            changingBasis.add("op-3")
            callbackSeen = true
        }
        val result = withIdentityHashMemo { semantic.invoke(SyncReducer, current, applied, emptySet<String>()) }
        callbackSeen shouldBe true
        changingBasis shouldBe setOf("op-3")
        result shouldBe "category-deleted"
    }

    @Suppress("DEPRECATION")
    class CountingProvider : Provider("Sync2b12IndependentLookupSHA", 1.0, "Delegated contract test SHA-256") {
        init {
            put("MessageDigest.SHA-256", DelegatingSha::class.java.name)
        }
    }

    class DelegatingSha : MessageDigestSpi() {
        private val delegate = MessageDigest.getInstance("SHA-256", provider)
        override fun engineUpdate(input: Byte) = delegate.update(input)
        override fun engineUpdate(input: ByteArray, offset: Int, len: Int) = delegate.update(input, offset, len)
        override fun engineDigest(): ByteArray {
            count.incrementAndGet()
            callback?.invoke()
            return delegate.digest()
        }
        override fun engineReset() = delegate.reset()
        override fun engineGetDigestLength(): Int = 32
        companion object {
            lateinit var provider: Provider
            val count = AtomicInteger()
            var callback: (() -> Unit)? = null
        }
    }
}
