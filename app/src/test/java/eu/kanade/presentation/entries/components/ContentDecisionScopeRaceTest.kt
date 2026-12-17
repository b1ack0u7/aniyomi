package eu.kanade.presentation.entries.components

import aniyomi.domain.sync.causal.Stack
import eu.kanade.domain.sync.PrivateResetDecision
import io.kotest.matchers.shouldBe
import io.mockk.mockk
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test

class ContentDecisionScopeRaceTest {
    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun `a delayed reset preview cannot confirm a different item than its displayed scope`() = runTest {
        val pending = CompletableDeferred<Unit>()
        var capturedItem: Long? = null
        val controls = ContentDecisionControls(
            mockk(),
            this,
            Stack.MANGA,
            31,
            privateNow = { true },
            openPrivateReset = { id, _, _, _, current ->
                capturedItem = id
                pending.await()
                PrivateResetDecision(current) {}
            },
        ) { true }
        controls.reset(
            "Title",
            7,
            "/title",
            listOf(ContentDecisionChoice(12, "First", "/first"), ContentDecisionChoice(13, "Second", "/second")),
        )
        controls.selectedItem = 12
        controls.open()
        runCurrent()
        controls.busy shouldBe true
        controls.selectedItem = 13
        pending.complete(Unit)
        runCurrent()

        (controls.privateDecision != null && controls.selectedItem != capturedItem) shouldBe false
        controls.dispose()
    }
}
