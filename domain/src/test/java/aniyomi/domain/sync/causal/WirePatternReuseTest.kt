package aniyomi.domain.sync.causal

import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.api.parallel.ResourceLock
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

@ResourceLock("java.security.Security.providers")
class WirePatternReuseTest {
    private fun operation(stack: Stack, id: String = "operation", payload: Payload = SetFavorite("edition", true)) =
        Operation("collection", stack, "epoch", "phone", 1, id, payload)

    @Test
    fun `parallel public wire operations retain exact bytes and isolate rejected inputs`() {
        val executor = Executors.newFixedThreadPool(4)
        val ready = CountDownLatch(4)
        val go = CountDownLatch(1)
        try {
            val tasks = (0 until 4).map { worker ->
                executor.submit<Unit> {
                    ready.countDown()
                    check(go.await(10, TimeUnit.SECONDS))
                    val stack = Stack.entries[worker % Stack.entries.size]
                    repeat(64) { iteration ->
                        val id = "worker$worker:$iteration"
                        val expected = "{\"basis\":[],\"collectionId\":\"collection\",\"context\":{}," +
                            "\"dataEpoch\":\"epoch\",\"deviceId\":\"phone\",\"operationId\":\"$id\"," +
                            "\"operationVersion\":1,\"origin\":\"LOCAL_PUBLIC\",\"payload\":{" +
                            "\"editionId\":\"edition\",\"kind\":\"SetFavorite\",\"value\":true}," +
                            "\"protocolMajor\":1,\"sequence\":\"1\",\"stack\":\"${stack.name}\"}"
                        val valid = operation(stack, id)
                        StoredOperation.create(valid).bytes().toString(Charsets.UTF_8) shouldBe expected
                        StoredOperation.decode(expected.toByteArray()).operation shouldBe valid
                        assertThrows<IllegalArgumentException> {
                            operation(stack, "_$id").validate()
                        }.message shouldBe "Invalid identifier"
                        val secret = EditionKey("collection", stack, 31, "/title?view=ok&ToKeN=$iteration")
                        assertThrows<IllegalArgumentException> {
                            operation(stack, id, DeclareEdition(secret, "Title", "Source")).validate()
                        }.message shouldBe "Potential secret in URL"
                        valid.validate()
                    }
                }
            }
            check(ready.await(10, TimeUnit.SECONDS))
            go.countDown()
            tasks.forEach { it.get(30, TimeUnit.SECONDS) }
        } finally {
            go.countDown()
            executor.shutdownNow()
        }
    }

    @Test
    fun `public validation preserves URL search boundaries unicode case folding and identifier limits`() {
        val secrets = listOf(
            "/title?TOKEN=value",
            "/title?view=ok&api-Key=value",
            "/title?\u017fecret=value",
            "/title?api_\u212aey=value",
            "/title?author\u0131zation=value",
        )
        val credentials = listOf("https://user:pass@example.org/title", "//user@example.org/title")
        val allowed = listOf(
            "/title?tokenish=value",
            "/title?other=token=value",
            "/token=value/title",
            "/folder/user@example.org?view=ok",
            "/\u66f8?view=ok",
        )
        for (stack in Stack.entries) {
            fun declared(url: String) = operation(
                stack,
                payload = DeclareEdition(EditionKey("collection", stack, 31, url), "Title", "Source"),
            )
            secrets.forEach { url ->
                assertThrows<IllegalArgumentException> { declared(url).validate() }
                    .message shouldBe "Potential secret in URL"
            }
            credentials.forEach { url ->
                assertThrows<IllegalArgumentException> { declared(url).validate() }
                    .message shouldBe "Credentials in URL"
            }
            allowed.forEach { url -> declared(url).validate() }
            listOf("a", "a" + ".:_-".repeat(31) + "xyz").forEach { id -> operation(stack, id).validate() }
            listOf("", "a".repeat(129), ".first", "\u00e9", "a\n").forEach { id ->
                assertThrows<IllegalArgumentException> { operation(stack, id).validate() }
                    .message shouldBe "Invalid identifier"
            }
        }
    }
}
