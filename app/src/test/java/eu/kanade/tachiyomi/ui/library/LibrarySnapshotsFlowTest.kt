package eu.kanade.tachiyomi.ui.library

import eu.kanade.domain.sync.SecondaryContentSnapshotExpiredException
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.shouldBe
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test

class LibrarySnapshotsFlowTest {
    @Test
    fun `expired observation resubscribes to the current library`() = runTest {
        var reads = 0
        val library = flow {
            reads++
            if (reads == 1) throw SecondaryContentSnapshotExpiredException()
            emit(listOf(2L))
        }.retryLibrarySnapshots()
        library.first() shouldBe listOf(2L)
        reads shouldBe 2
    }

    @Test
    fun `database failures do not become a retry loop or an empty library`() = runTest {
        var reads = 0
        val failure = IllegalStateException("SQLite failure")
        val library = flow<List<Long>> {
            reads++
            throw failure
        }.retryLibrarySnapshots()
        shouldThrow<IllegalStateException> { library.first() } shouldBe failure
        reads shouldBe 1
    }

    @Test
    fun `cancellation is not retried`() = runTest {
        var reads = 0
        val library = flow<List<Long>> {
            reads++
            throw CancellationException("Disposed")
        }.retryLibrarySnapshots()
        shouldThrow<CancellationException> { library.first() }
        reads shouldBe 1
    }
}
