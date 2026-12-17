package aniyomi.domain.sync.causal

import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import kotlinx.serialization.json.Json
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import java.nio.charset.CharacterCodingException
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

class IdentityKeyCacheTest {
    @Test
    fun `warming identity caches never changes serializer fields canonical bytes equality or copy identities`() {
        for (stack in Stack.entries) {
            val edition = EditionKey("collection", stack, Long.MIN_VALUE, "/title?chapter=1")
            val item = ItemKey(edition.id, "/item?chapter=1")
            val beforeEdition = Json.encodeToString(EditionKey.serializer(), edition)
            val beforeItem = Json.encodeToString(ItemKey.serializer(), item)
            val hash = edition.hashCode()
            val operation = Operation("collection", stack, "epoch", "phone", 1, "declare", DeclareItem(item, "Item"))
            val stored = StoredOperation.create(operation)
            val id = edition.id
            val itemId = item.id
            val urlHash = item.urlHash
            repeat(20) {
                edition.id shouldBe id
                item.id shouldBe itemId
                item.urlHash shouldBe urlHash
            }
            Json.encodeToString(EditionKey.serializer(), edition) shouldBe beforeEdition
            Json.encodeToString(ItemKey.serializer(), item) shouldBe beforeItem
            beforeEdition shouldBe "{\"collectionId\":\"collection\",\"stack\":\"${stack.name}\"," +
                "\"sourceId\":\"${Long.MIN_VALUE}\",\"url\":\"/title?chapter=1\"}"
            beforeItem shouldBe "{\"editionId\":\"$id\",\"url\":\"/item?chapter=1\"}"
            edition.hashCode() shouldBe hash
            edition.copy() shouldBe edition
            item.copy() shouldBe item
            edition.copy(url = "/other").id shouldNotBe id
            item.copy(url = "/other").id shouldNotBe itemId
            item.copy(editionId = "other-parent").id shouldNotBe itemId
            Json.decodeFromString(EditionKey.serializer(), beforeEdition).id shouldBe id
            Json.decodeFromString(ItemKey.serializer(), beforeItem).id shouldBe itemId
            StoredOperation.create(operation) shouldBe stored
            StoredOperation.create(StoredOperation.decode(stored.bytes()).operation) shouldBe stored
        }
    }

    @Test
    fun `shared immutable keys retain exact identities across threads without caching malformed text`() {
        val edition = EditionKey("collection", Stack.ANIME, 1, "/title")
        val item = ItemKey(edition.id, "/item")
        val expected = item.id
        val pool = Executors.newFixedThreadPool(4)
        try {
            val jobs = (0..3).map {
                pool.submit<String> {
                    repeat(100) { item.id shouldBe expected }
                    item.id
                }
            }
            jobs.forEach { it.get(10, TimeUnit.SECONDS) shouldBe expected }
        } finally {
            pool.shutdownNow()
        }
        val malformedEdition = edition.copy(url = "/\ud800")
        val malformedItem = item.copy(url = "/\ud800")
        repeat(2) {
            assertThrows<CharacterCodingException> { malformedEdition.id }
            assertThrows<CharacterCodingException> { malformedItem.urlHash }
            assertThrows<CharacterCodingException> { malformedItem.id }
        }
        item.id shouldBe expected
    }
}
