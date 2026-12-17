package eu.kanade.domain.sync

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class LibrarySyncTransportFenceTest {
    @Test
    fun `a held response stays stale after A switches to B and back`() = runBlocking<Unit> {
        val fence = LibrarySyncTransportFence()
        val admittedA = fence.capture()
        val release = CompletableDeferred<Unit>()
        val oldReply = async {
            release.await()
            admittedA()
        }
        fence.invalidate()
        val admittedB = fence.capture()
        assertTrue(admittedB())
        fence.invalidate()
        val newA = fence.capture()
        release.complete(Unit)
        assertFalse(oldReply.await())
        assertFalse(admittedB())
        assertTrue(newA())
    }

    @Test
    fun `closing a process scope prevents new work until a fresh process owns its fence`() {
        val oldProcess = LibrarySyncTransportFence()
        val inFlight = oldProcess.capture()
        oldProcess.close()
        oldProcess.invalidate()
        assertFalse(inFlight())
        assertFalse(oldProcess.capture()())
        assertTrue(LibrarySyncTransportFence().capture()())
    }
}
