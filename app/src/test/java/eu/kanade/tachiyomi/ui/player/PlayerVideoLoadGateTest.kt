package eu.kanade.tachiyomi.ui.player

import io.kotest.matchers.shouldBe
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test

@OptIn(ExperimentalCoroutinesApi::class)
class PlayerVideoLoadGateTest {

    @Test
    fun `resolved video admitted while paused retains explicit position without preparing native state`() = runTest {
        val harness = Harness(this)
        val explicitPosition = 45_250L
        val nativeActions = mutableListOf<String>()
        harness.active(false)
        harness.surface(false)

        harness.gate.admit({ true }, { true }) {
            nativeActions += "read-native-position"
            nativeActions += "headers"
            nativeActions += "start=$explicitPosition"
            nativeActions += "load"
        }
        runCurrent()
        nativeActions shouldBe emptyList()

        harness.surface(true)
        runCurrent()
        nativeActions shouldBe emptyList()
        harness.active(true)
        runCurrent()

        nativeActions shouldBe listOf("read-native-position", "headers", "start=45250", "load")
        harness.active(true)
        harness.surface(true)
        runCurrent()
        nativeActions.size shouldBe 4
    }

    @Test
    fun `resume before surface also dispatches accepted video exactly once`() = runTest {
        val harness = Harness(this)
        var preparations = 0
        harness.active(false)
        harness.gate.admit({ true }, { true }) { preparations++ }

        harness.active(true)
        runCurrent()
        preparations shouldBe 0
        harness.surface(true)
        runCurrent()
        preparations shouldBe 1
    }

    @Test
    fun `superseded selection with equal video and episode cannot prepare after validation`() = runTest {
        val harness = Harness(this)
        harness.surface(true)
        val validation = CompletableDeferred<Boolean>()
        var selectionEpoch = 1L
        val capturedEpoch = selectionEpoch
        val preparations = mutableListOf<String>()
        harness.gate.admit({ selectionEpoch == capturedEpoch }, { validation.await() }) { preparations += "old" }
        runCurrent()

        selectionEpoch++
        harness.gate.admit({ true }, { true }) { preparations += "new" }
        runCurrent()
        validation.complete(true)
        runCurrent()

        preparations shouldBe listOf("new")
    }

    @Test
    fun `closed owner stays rejected after an ABA transition with the same selected identity`() = runTest {
        val harness = Harness(this)
        var currentGeneration = 1L
        val capturedGeneration = currentGeneration
        var closed = false
        var preparations = 0
        harness.active(false)
        harness.gate.admit({ !closed && currentGeneration == capturedGeneration }, { true }) { preparations++ }

        currentGeneration++
        closed = true
        currentGeneration = capturedGeneration
        harness.surface(true)
        harness.active(true)
        runCurrent()

        preparations shouldBe 0
    }

    @Test
    fun `surface loss during validation requires a fresh physical check on return`() = runTest {
        val harness = Harness(this)
        harness.surface(true)
        val firstValidation = CompletableDeferred<Boolean>()
        var validationCalls = 0
        var physicallyCurrent = true
        var preparations = 0
        harness.gate.admit({ true }, {
            validationCalls++
            if (validationCalls == 1) firstValidation.await() else physicallyCurrent
        }) { preparations++ }
        runCurrent()

        harness.surface(false)
        firstValidation.complete(true)
        runCurrent()
        validationCalls shouldBe 1
        preparations shouldBe 0
        physicallyCurrent = false
        harness.surface(true)
        runCurrent()

        validationCalls shouldBe 2
        preparations shouldBe 0
    }

    @Test
    fun `pausing during validation retains validation rather than approved native preparation`() = runTest {
        val harness = Harness(this)
        harness.surface(true)
        val firstValidation = CompletableDeferred<Boolean>()
        var validations = 0
        var preparations = 0
        harness.gate.admit({ true }, {
            validations++
            if (validations == 1) firstValidation.await() else true
        }) { preparations++ }
        runCurrent()

        harness.active(false)
        firstValidation.complete(true)
        runCurrent()
        preparations shouldBe 0
        harness.active(true)
        runCurrent()

        validations shouldBe 2
        preparations shouldBe 1
    }

    @Test
    fun `clear rejects a completed old validation without discarding the new pending request`() = runTest {
        val harness = Harness(this)
        harness.surface(true)
        val oldValidation = CompletableDeferred<Boolean>()
        val preparations = mutableListOf<String>()
        harness.gate.admit({ true }, { oldValidation.await() }) { preparations += "old" }
        runCurrent()

        harness.queue.clear()
        harness.active(false)
        harness.gate.admit({ true }, { true }) { preparations += "new" }
        oldValidation.complete(true)
        runCurrent()
        harness.active(true)
        runCurrent()

        preparations shouldBe listOf("new")
    }

    @Test
    fun `late torrent completion uses the original generation and is rejected after another load`() = runTest {
        val harness = Harness(this)
        harness.surface(true)
        var torrentGeneration: Long? = null
        val loads = mutableListOf<String>()
        harness.gate.admit({ true }, { true }) { torrentGeneration = it }
        runCurrent()
        harness.gate.admit({ true }, { true }) { loads += "new" }
        runCurrent()

        harness.gate.submit(checkNotNull(torrentGeneration), { true }, { true }) { loads += "old torrent" }
        runCurrent()

        loads shouldBe listOf("new")
    }

    @Test
    fun `invalid admission does not replace the valid pending request`() = runTest {
        val harness = Harness(this)
        val preparations = mutableListOf<String>()
        harness.gate.admit({ true }, { true }) { preparations += "valid" }
        harness.gate.admit({ false }, { error("Invalid selection must not be validated") }) {
            error("Invalid selection must not prepare")
        }
        harness.surface(true)
        runCurrent()

        preparations shouldBe listOf("valid")
    }

    private class Harness(scope: TestScope) {
        val queue = SurfacePlaybackQueue()
        private var active = true
        val gate = PlayerVideoLoadGate(
            beginLoad = queue::beginLoad,
            enqueue = queue::submit,
            canRun = { active && queue.isSurfaceReady },
            launchValidation = { action -> scope.launch { action() } },
        )

        fun active(value: Boolean) {
            active = value
            queue.setActive(value)
        }

        fun surface(value: Boolean) = queue.setSurfaceReady(value)
    }
}
