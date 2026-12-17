package eu.kanade.domain.sync

import aniyomi.domain.sync.causal.Stack
import eu.kanade.tachiyomi.sync.v3.LatteSyncFailure
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class LibrarySyncFailureTraceTest {
    @Test
    fun `trace includes only stack phase exception class and eight frame coordinates`() {
        for (stack in Stack.entries) {
            val error = IllegalStateException("secret-token https://private.example/payload")
            error.stackTrace = Array(12) { index ->
                StackTraceElement("example.Sync$index", "activate", "secret-file-$index", index + 1)
            }
            val trace = librarySyncFailureTrace(stack, "delivery", error)
            assertTrue(
                trace.startsWith(
                    "LibrarySyncFailure stack=${stack.name} phase=delivery exception=IllegalStateException",
                ),
            )
            assertEquals(8, Regex(" frame=").findAll(trace).count())
            assertTrue(trace.endsWith("frame=example.Sync7#activate:8"))
            assertFalse(trace.contains("secret"))
            assertFalse(trace.contains("https"))
            assertFalse(trace.contains("Sync8"))
        }
    }

    @Test
    fun `trace never reads exception message or string and does not accept arbitrary phase data`() {
        val error = SensitiveException()
        error.stackTrace = emptyArray()
        assertEquals(
            "LibrarySyncFailure stack=MANGA phase=unknown exception=SensitiveException",
            librarySyncFailureTrace(Stack.MANGA, "secret-session", error),
        )
    }

    @Test
    fun `trace includes sanitized LatteSyncFailure code http status and retryable flag`() {
        val classified = LatteSyncFailure(
            code = "delivery-conflict",
            retryable = false,
            httpStatus = 409,
        ).apply { stackTrace = emptyArray() }
        assertEquals(
            "LibrarySyncFailure stack=ANIME phase=delivery exception=LatteSyncFailure" +
                " code=delivery-conflict http=409 retryable=false",
            librarySyncFailureTrace(Stack.ANIME, "delivery", classified),
        )

        val sensitive = LatteSyncFailure(
            code = "secret https://private.example/token",
            retryable = true,
            httpStatus = null,
        ).apply { stackTrace = emptyArray() }
        val trace = librarySyncFailureTrace(Stack.MANGA, "open", sensitive)
        assertEquals(
            "LibrarySyncFailure stack=MANGA phase=open exception=LatteSyncFailure" +
                " code=unclassified http=0 retryable=true",
            trace,
        )
        assertFalse(trace.contains("secret"))
        assertFalse(trace.contains("https"))
    }

    private class SensitiveException : Exception() {
        override val message: String get() = error("message must not be inspected")
        override fun toString(): String = error("throwable must not be formatted")
    }
}
