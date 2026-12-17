package aniyomi.domain.sync.causal

import io.kotest.matchers.shouldBe
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.SerializationException
import kotlinx.serialization.descriptors.SerialDescriptor
import kotlinx.serialization.encoding.AbstractDecoder
import kotlinx.serialization.modules.EmptySerializersModule
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.api.parallel.ResourceLock

@OptIn(ExperimentalSerializationApi::class)
@ResourceLock("java.security.Security.providers")
class WireAsciiGrammarTest {
    private class Grammar(
        val name: String,
        val reference: Regex,
        val contexts: List<(String) -> String>,
    ) {
        private val method = Class.forName("aniyomi.domain.sync.causal.WireKt")
            .getDeclaredMethod(name, String::class.java).apply { isAccessible = true }

        fun check(value: String) {
            val expected = reference.matches(value)
            val actual = method.invoke(null, value) as Boolean
            if (actual != expected) {
                throw AssertionError("$name UTF16=${value.map { it.code }} expected=$expected actual=$actual")
            }
        }
    }

    private class StringDecoder(private val value: String) : AbstractDecoder() {
        override val serializersModule = EmptySerializersModule()
        override fun decodeString() = value
        override fun decodeElementIndex(descriptor: SerialDescriptor): Int = error("Scalar decoder only")
    }

    private fun operation(payload: Payload) =
        Operation("collection", Stack.MANGA, "epoch", "phone", 1, "operation", payload)

    @Test
    fun `ASCII predicates equal the original Regex languages for every UTF16 unit in distinguishing positions`() {
        val decimal = Grammar("isCanonicalDecimal", Regex("0|-?[1-9][0-9]*"), listOf({ it }, { "-$it" }, { "1$it" }))
        val identifier = Grammar(
            "isIdentifier",
            Regex("[A-Za-z0-9][A-Za-z0-9._:-]{0,127}"),
            listOf({ "${it}ab" }, { "a${it}b" }, { "ab$it" }),
        )
        val hash = Grammar(
            "isSha256",
            Regex("[0-9a-f]{64}"),
            listOf({ it + "a".repeat(63) }, { "a".repeat(31) + it + "a".repeat(32) }, { "a".repeat(63) + it }),
        )
        val grammars = listOf(decimal, identifier, hash)
        fun checkContexts(value: String) {
            grammars.forEach { grammar -> grammar.contexts.forEach { grammar.check(it(value)) } }
        }
        for (unit in 0..0xffff) {
            checkContexts(unit.toChar().toString())
        }
        for (high in 0xd800..0xdbff) {
            checkContexts(String(charArrayOf(high.toChar(), 0xdc00.toChar())))
        }
        for (low in 0xdc00..0xdfff) {
            checkContexts(String(charArrayOf(0xd800.toChar(), low.toChar())))
        }
        listOf("\udbff\udfff", "\ud83d\ude00", "\udc00\ud800", "\ud800\ud800", "\udc00\udc00")
            .forEach(::checkContexts)
        listOf(0, 1, 2, 63, 64, 65, 127, 128, 129, 256).forEach { length ->
            grammars.forEach { it.check("a".repeat(length)) }
            grammars.forEach { it.check("1".repeat(length)) }
        }
        listOf("0", "-0", "+0", "00", "01", "-01", "-1", "+1", "1.0", "1e0", " 1", "1\n", "1\u0000")
            .forEach { value -> grammars.forEach { it.check(value) } }
        decimal.check("9".repeat(8192))
        decimal.check("-" + "9".repeat(8192))
    }

    @Test
    fun `public scalar ranges and import receipt validation keep their original failures and ordering`() {
        listOf(
            "0" to 0L,
            "1" to 1L,
            "-1" to -1L,
            Long.MIN_VALUE.toString() to Long.MIN_VALUE,
            Long.MAX_VALUE.toString() to Long.MAX_VALUE,
        ).forEach { (text, expected) ->
            DecimalLongSerializer.deserialize(StringDecoder(text)) shouldBe expected
        }
        listOf("", "-", "-0", "+1", "01", "-01", "1.0", "1e0", "\u0661", "\uff11", "\u22121")
            .forEach { value ->
                val failure = assertThrows<IllegalArgumentException> {
                    DecimalLongSerializer.deserialize(StringDecoder(value))
                }
                failure::class shouldBe IllegalArgumentException::class
                failure.message shouldBe "Non-canonical decimal"
            }
        listOf("9223372036854775808", "-9223372036854775809", "9".repeat(80)).forEach { value ->
            assertThrows<SerializationException> { DecimalLongSerializer.deserialize(StringDecoder(value)) }
                .message shouldBe "Decimal outside signed 64-bit range"
        }
        listOf(
            "0" to 0,
            "-1" to -1,
            Int.MIN_VALUE.toString() to Int.MIN_VALUE,
            Int.MAX_VALUE.toString() to Int.MAX_VALUE,
        ).forEach { (text, expected) ->
            SyncWire.json.decodeFromString(StrictIntSerializer, text) shouldBe expected
        }
        listOf("2147483648", "-2147483649").forEach { value ->
            assertThrows<NumberFormatException> { SyncWire.json.decodeFromString(StrictIntSerializer, value) }
        }
        listOf("-0", "1.0", "1e0", "\"1\"", "true", "null").forEach { value ->
            assertThrows<IllegalArgumentException> { SyncWire.json.decodeFromString(StrictIntSerializer, value) }
                .message shouldBe "Expected JSON integer"
        }
        assertThrows<IllegalArgumentException> { SyncWire.json.decodeFromString(DecimalLongSerializer, "1") }
            .message shouldBe "64-bit integers require JSON strings"

        val edition = EditionKey("collection", Stack.MANGA, 31, "/title")
        val item = ItemKey(edition.id, "/item")
        val imported = ImportDecision(
            "a".repeat(64),
            "decision",
            emptySet(),
            FieldRef(Field.FAVORITE, edition.id),
            Value.BooleanValue(true),
        )
        operation(imported).validate()
        listOf("", "a".repeat(63), "a".repeat(65), "A".repeat(64), "f".repeat(63) + "\u0661").forEach { value ->
            assertThrows<IllegalArgumentException> { operation(imported.copy(importSourceId = value)).validate() }
                .message shouldBe "Import source must be SHA-256"
        }
        val marker = RedactedActivity(
            "operation", "b".repeat(64), Dot("phone", Stack.MANGA, 1), "activity",
            editionId = edition.id, itemId = item.id, invalidActivity = true,
            importSourceId = "a".repeat(64), decisionId = "decision", decisionHash = "c".repeat(64),
            itemUrlHash = item.urlHash,
        )
        operation(marker).validate()
        listOf(
            marker.copy(originalHash = "B".repeat(64)),
            marker.copy(importSourceId = "A".repeat(64)),
            marker.copy(decisionHash = "C".repeat(64)),
        ).forEach { invalid ->
            assertThrows<IllegalArgumentException> { operation(invalid).validate() }
                .message shouldBe "Failed requirement."
        }
        assertThrows<IllegalArgumentException> {
            operation(marker.copy(itemUrlHash = "A".repeat(64))).validate()
        }.message shouldBe "Invalid item fingerprint"
        assertThrows<IllegalArgumentException> {
            operation(marker.copy(itemUrlHash = "0".repeat(64))).validate()
        }.message shouldBe "Wrong item binding"
    }
}
