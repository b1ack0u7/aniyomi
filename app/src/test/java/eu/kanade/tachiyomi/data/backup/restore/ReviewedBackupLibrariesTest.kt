package eu.kanade.tachiyomi.data.backup.restore

import aniyomi.domain.sync.causal.Stack
import io.kotest.matchers.shouldBe
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.jupiter.api.Test

class ReviewedBackupLibrariesTest {
    @Test
    fun `both libraries can start before either finishes`() = runBlocking<Unit> {
        val animeStarted = CompletableDeferred<Unit>()
        val mangaStarted = CompletableDeferred<Unit>()
        val finished = mutableSetOf<Stack>()

        withTimeout(5_000L) {
            restoreReviewedLibraries { stack, checkRunning ->
                checkRunning()
                when (stack) {
                    Stack.ANIME -> {
                        animeStarted.complete(Unit)
                        mangaStarted.await()
                    }
                    Stack.MANGA -> {
                        mangaStarted.complete(Unit)
                        animeStarted.await()
                    }
                }
                finished += stack
            }
        }

        finished shouldBe setOf(Stack.ANIME, Stack.MANGA)
    }

    @Test
    fun `a stale decision stops new work and lets the sibling commit its current title`() = runBlocking<Unit> {
        val mangaStarted = CompletableDeferred<Unit>()
        val animeStale = CompletableDeferred<Unit>()
        val changed = ReviewedBackupSection.ANIME.id("/changed")
        val completed = mutableListOf<String>()

        val result = withTimeout(5_000L) {
            runCatching {
                restoreReviewedLibraries { stack, checkRunning ->
                    checkRunning()
                    when (stack) {
                        Stack.ANIME -> {
                            mangaStarted.await()
                            try {
                                throw ReviewedUnitChanged(setOf(changed))
                            } finally {
                                animeStale.complete(Unit)
                            }
                        }
                        Stack.MANGA -> {
                            mangaStarted.complete(Unit)
                            animeStale.await()
                            completed += "current"
                            checkRunning()
                            completed += "next"
                        }
                    }
                }
            }
        }

        (result.exceptionOrNull() as ReviewedUnitChanged).ids shouldBe setOf(changed)
        completed shouldBe listOf("current")
    }
}
