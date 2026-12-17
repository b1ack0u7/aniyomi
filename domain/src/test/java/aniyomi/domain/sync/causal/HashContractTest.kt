package aniyomi.domain.sync.causal

import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.api.parallel.ResourceLock
import java.math.BigInteger
import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.security.MessageDigest
import java.util.Locale
import kotlin.random.Random

class HashContractTest {
    private fun oracle(bytes: ByteArray): String = BigInteger(1, MessageDigest.getInstance("SHA-256").digest(bytes))
        .toString(16).padStart(64, '0')

    private fun baseline(bytes: ByteArray): String = MessageDigest.getInstance("SHA-256").digest(bytes)
        .joinToString("") { "%02x".format(it) }

    private fun framed(vararg parts: String): ByteArray {
        val bytes = parts.map { it.toByteArray(Charsets.UTF_8) }
        return ByteBuffer.allocate(bytes.sumOf { 4 + it.size }).apply {
            bytes.forEach { putInt(it.size).put(it) }
        }.array()
    }

    @Test
    fun `SHA256 retains published vectors and leading zero output`() {
        sha256(byteArrayOf()) shouldBe "e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855"
        sha256("abc".toByteArray()) shouldBe "ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad"
        sha256(
            "abcdbcdecdefdefgefghfghighijhijkijkljklmklmnlmnomnopnopq".toByteArray(),
        ) shouldBe "248d6a61d20638b8e5c026930c3e6039a33ce45964ff2167f6ecedd419db06c1"
        sha256("286".toByteArray()) shouldBe "00328ce57bbc14b33bd6695bc8eb32cdf2fb5f3a7d89ec14a42825e15d39df60"
    }

    @Test
    fun `all byte values and deterministic variable lengths match independent integer and baseline encodings`() {
        val random = Random(0x2b10)
        val corpus = (0..255).map { byteArrayOf(it.toByte()) } +
            listOf(ByteArray(256) { it.toByte() }, ByteArray(4096) { 0xff.toByte() }) +
            listOf(1, 31, 32, 55, 56, 63, 64, 65, 127, 128, 255, 256, 4096, 8192).map {
                random.nextBytes(it)
            } + List(64) { random.nextBytes(random.nextInt(0, 1024)) }
        corpus.forEach { input ->
            val expected = oracle(input)
            sha256(input) shouldBe expected
            sha256(input) shouldBe baseline(input)
            expected.length shouldBe 64
            expected.all { it in '0'..'9' || it in 'a'..'f' } shouldBe true
        }
    }

    @Test
    @ResourceLock("java.util.Locale.default")
    fun `identity and receipt hashes retain exact ASCII under distinct locales`() {
        val initial = Locale.getDefault()
        val input = ByteArray(256) { it.toByte() }
        val expected = oracle(input)
        val identity = oracle(framed("İı", "第1/🍵", "e\u0301", "é"))
        try {
            listOf(Locale.ROOT, Locale.forLanguageTag("tr-TR"), Locale.forLanguageTag("ar-EG")).forEach {
                Locale.setDefault(it)
                sha256(input) shouldBe expected
                identityHash("İı", "第1/🍵", "e\u0301", "é") shouldBe identity
                baseline(input) shouldBe expected
            }
        } finally {
            Locale.setDefault(initial)
        }
    }

    @Test
    fun `length framing preserves empty strings Unicode and exact parent stack and signed source identities`() {
        val parts = arrayOf("", "a\u0000b", "第1/🍵", "e\u0301", "é")
        identityHash(*parts) shouldBe oracle(framed(*parts))
        identityHash("ab", "c") shouldBe oracle(byteArrayOf(0, 0, 0, 2, 97, 98, 0, 0, 0, 1, 99))
        identityHash("ab", "c") shouldNotBe identityHash("a", "bc")
        identityHash("") shouldNotBe identityHash()
        identityHash("é") shouldNotBe identityHash("e\u0301")
        for (stack in Stack.entries) {
            for (source in listOf(Long.MIN_VALUE, -1L, 0L, 1L, Long.MAX_VALUE)) {
                val edition = EditionKey("collection-🍵", stack, source, "/書?x=1#X")
                edition.id shouldBe oracle(
                    framed(
                        "aniyomi-sync/v1/edition",
                        edition.collectionId,
                        stack.name.lowercase(),
                        "$source",
                        edition.url,
                    ),
                )
                val child = ItemKey(edition.id, "/第1?x=2")
                child.urlHash shouldBe oracle(framed("aniyomi-sync/v1/item-url", child.url))
                child.id shouldBe oracle(framed("aniyomi-sync/v1/item", edition.id, child.urlHash))
                val root = ProgressCycles.editionRoot(edition.collectionId, stack, edition.id)
                root shouldBe oracle(
                    framed("aniyomi-sync/v1/edition-cycle", edition.collectionId, stack.name, edition.id, "root"),
                )
                ProgressCycles.itemRoot(root, child.id) shouldBe oracle(
                    framed("aniyomi-sync/v1/item-cycle", root, child.id, "root"),
                )
            }
        }
    }

    @Test
    fun `malformed UTF16 never becomes a replacement character identity`() {
        listOf("\ud800", "\udc00", "a\ud800b", "\ud800\ud800").forEach {
            assertThrows<CharacterCodingException> { identityHash(it) }
        }
        identityHash("\ufffd") shouldBe oracle(framed("\ufffd"))
    }

    @Test
    fun `stored operations keep exact canonical bytes and receipt hashes on both stacks`() {
        for (stack in Stack.entries) {
            val edition = EditionKey("collection", stack, Long.MIN_VALUE, "/書?x=1")
            val operation = Operation(
                "collection", stack, "epoch", "phone", 3, "operation", SetFavorite(edition.id, false),
                linkedMapOf("tablet" to 7, "phone" to 2), linkedSetOf("prior-z", "prior-a"),
            )
            val stored = StoredOperation.create(operation)
            val expected = "{\"basis\":[\"prior-a\",\"prior-z\"],\"collectionId\":\"collection\"," +
                "\"context\":{\"phone\":\"2\",\"tablet\":\"7\"},\"dataEpoch\":\"epoch\"," +
                "\"deviceId\":\"phone\",\"operationId\":\"operation\",\"operationVersion\":1," +
                "\"origin\":\"LOCAL_PUBLIC\",\"payload\":{\"editionId\":\"${edition.id}\"," +
                "\"kind\":\"SetFavorite\",\"value\":false},\"protocolMajor\":1,\"sequence\":\"3\"," +
                "\"stack\":\"${stack.name}\"}"
            stored.bytes().toString(Charsets.UTF_8) shouldBe expected
            stored.hash shouldBe oracle(expected.toByteArray())
            stored.hash shouldBe baseline(expected.toByteArray())
            StoredOperation.decode(stored.bytes()).operation shouldBe operation
            StoredOperation.create(
                operation.copy(
                    context = linkedMapOf("phone" to 2, "tablet" to 7),
                    basis = linkedSetOf("prior-a", "prior-z"),
                ),
            ) shouldBe stored
        }
    }
}
