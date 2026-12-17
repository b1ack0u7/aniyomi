package eu.kanade.tachiyomi.ui.player

import aniyomi.domain.sync.causal.ContentSessions
import aniyomi.domain.sync.causal.ContentSyncProvider
import aniyomi.domain.sync.causal.Stack
import eu.kanade.domain.sync.PrivateProgressLaunches
import eu.kanade.domain.sync.PrivateProgressSession
import io.kotest.matchers.shouldBe
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test
import kotlin.coroutines.intrinsics.suspendCoroutineUninterceptedOrReturn

@OptIn(ExperimentalCoroutinesApi::class)
class PlayerVideoLoadGateAdversarialTest {

    @Test
    fun `replaced native context cannot disturb replacement preparation with its suspended result`() = runTest {
        val harness = Harness(this)
        harness.surface(true)
        val firstContext = MpvPlaybackContexts.begin(true)
        val validation = CompletableDeferred<Boolean>()
        val prepared = mutableListOf<String>()
        harness.gate.admit({ firstContext.isCurrent }, { validation.await() }) { prepared += "old" }
        runCurrent()

        val replacement = MpvPlaybackContexts.begin(true)
        try {
            harness.active(false)
            harness.gate.admit({ replacement.isCurrent }, { true }) { prepared += "replacement" }
            validation.complete(true)
            runCurrent()
            prepared shouldBe emptyList()
            harness.active(true)
            runCurrent()

            prepared shouldBe listOf("replacement")
        } finally {
            firstContext.close()
            replacement.close()
        }
    }

    @Test
    fun `reentrant selection replacement inside validation cannot issue old native preparation`() = runTest {
        val harness = Harness(this)
        harness.surface(true)
        val prepared = mutableListOf<String>()
        harness.gate.admit({ true }, {
            harness.gate.admit({ true }, { true }) { prepared += "replacement" }
            true
        }) { prepared += "old" }
        runCurrent()

        prepared shouldBe listOf("replacement")
    }

    @Test
    fun `failed old validation cannot discard a newer request already waiting for its surface`() = runTest {
        val harness = Harness(this)
        harness.surface(true)
        val oldValidation = CompletableDeferred<Boolean>()
        val prepared = mutableListOf<String>()
        harness.gate.admit({ true }, { oldValidation.await() }) { prepared += "old" }
        runCurrent()

        harness.surface(false)
        harness.gate.admit({ true }, { true }) { prepared += "new" }
        oldValidation.complete(false)
        runCurrent()
        harness.surface(true)
        runCurrent()

        prepared shouldBe listOf("new")
    }

    @Test
    fun `return to equal selected values does not revive an older selection epoch`() = runTest {
        val harness = Harness(this)
        var selectedVideo = "same-video"
        var epoch = 1L
        val capturedEpoch = epoch
        var validations = 0
        var prepared = 0
        harness.active(false)
        harness.gate.admit({ selectedVideo == "same-video" && epoch == capturedEpoch }, {
            validations++
            true
        }) { prepared++ }

        selectedVideo = "other-video"
        epoch++
        selectedVideo = "same-video"
        epoch++
        harness.surface(true)
        harness.active(true)
        runCurrent()

        validations shouldBe 0
        prepared shouldBe 0
    }

    @Test
    fun `repeated pause and surface loss require a new physical validation at every accepted return`() = runTest {
        val harness = Harness(this)
        harness.surface(true)
        val first = CompletableDeferred<Boolean>()
        val second = CompletableDeferred<Boolean>()
        var calls = 0
        var physicalLife = 1L
        val observedLife = physicalLife
        var prepared = 0
        harness.gate.admit({ true }, {
            calls++
            when (calls) {
                1 -> first.await()
                2 -> second.await()
                else -> physicalLife == observedLife
            }
        }) { prepared++ }
        runCurrent()

        harness.active(false)
        first.complete(true)
        runCurrent()
        harness.active(true)
        runCurrent()
        calls shouldBe 2
        harness.surface(false)
        second.complete(true)
        runCurrent()
        physicalLife++
        harness.surface(true)
        runCurrent()

        calls shouldBe 3
        prepared shouldBe 0
    }

    @Test
    fun `closing an owner during physical validation prevents preparation even if the surface stays ready`() = runTest {
        val harness = Harness(this)
        harness.surface(true)
        val context = MpvPlaybackContexts.begin(false)
        val validation = CompletableDeferred<Boolean>()
        var prepared = 0
        try {
            harness.gate.admit({ context.isCurrent }, { validation.await() }) { prepared++ }
            runCurrent()
            context.close()
            validation.complete(true)
            runCurrent()

            prepared shouldBe 0
        } finally {
            context.close()
        }
    }

    @Test
    fun `late torrent completion rechecks physical identity instead of reusing its old grant`() = runTest {
        val harness = Harness(this)
        harness.surface(true)
        var generation: Long? = null
        var physicalLife = 1L
        val capturedLife = physicalLife
        var validations = 0
        var loads = 0
        val validate: suspend () -> Boolean = {
            validations++
            physicalLife == capturedLife
        }
        harness.gate.admit({ true }, validate) { generation = it }
        runCurrent()
        validations shouldBe 1

        physicalLife++
        harness.gate.submit(checkNotNull(generation), { true }, validate) { loads++ }
        runCurrent()

        validations shouldBe 2
        loads shouldBe 0
    }

    @Test
    fun `actual private validator cannot expire an independent replacement request after an old physical failure`() =
        runTest {
            val oldResult = CompletableDeferred<Boolean>()
            val oldItem = PrivateProgressSession.Item(11, 10, "/old")
            val newItem = PrivateProgressSession.Item(21, 20, "/new")
            val oldSession = PrivateProgressSession(Stack.ANIME, 10, 1, "/old-title", { true }, { oldResult.await() })
            val newSession = PrivateProgressSession(Stack.ANIME, 20, 1, "/new-title") { true }
            try {
                val oldRequest = PrivateProgressLaunches.Request(oldSession, oldSession.cycle(oldItem))
                val newRequest = PrivateProgressLaunches.Request(newSession, newSession.cycle(newItem))
                val (model, expired) = modelWithRequest(oldRequest)
                val validation = async { validateItem(model, oldItem, oldRequest) { true } }
                runCurrent()

                setField(model, "privateProgressRequest", newRequest)
                oldResult.complete(false)
                runCurrent()

                validation.await() shouldBe false
                expired.value shouldBe false
                newRequest.isCurrent shouldBe true
            } finally {
                oldSession.close()
                newSession.close()
            }
        }

    @Test
    fun `actual private validator rejects a selection changed during its physical check`() = runTest {
        val result = CompletableDeferred<Boolean>()
        val item = PrivateProgressSession.Item(11, 10, "/selected")
        val session = PrivateProgressSession(Stack.ANIME, 10, 1, "/title", { true }, { result.await() })
        try {
            val request = PrivateProgressLaunches.Request(session, session.cycle(item))
            val (model, expired) = modelWithRequest(request)
            var selectionEpoch = 1L
            val observedEpoch = selectionEpoch
            val validation = async { validateItem(model, item, request) { selectionEpoch == observedEpoch } }
            runCurrent()

            selectionEpoch++
            result.complete(true)
            runCurrent()

            validation.await() shouldBe false
            expired.value shouldBe false
            request.isCurrent shouldBe true
        } finally {
            session.close()
        }
    }

    @Test
    fun `public deferred validation never reopens its provider target`() = runTest {
        val previousProvider = ContentSessions.provider
        var targetCalls = 0
        ContentSessions.provider = ContentSyncProvider { _, _, _ ->
            targetCalls++
            error("Deferred preparation must retain the original public session")
        }
        try {
            val (model, expired) = modelWithRequest(null)

            validateItem(model, PrivateProgressSession.Item(11, 10, "/public"), null) { true } shouldBe true

            targetCalls shouldBe 0
            expired.value shouldBe false
        } finally {
            ContentSessions.provider = previousProvider
        }
    }

    private fun modelWithRequest(
        request: PrivateProgressLaunches.Request?,
    ): Pair<PlayerViewModel, MutableStateFlow<Boolean>> {
        val unsafeClass = Class.forName("sun.misc.Unsafe")
        val unsafe = unsafeClass.getDeclaredField("theUnsafe").apply { isAccessible = true }.get(null)
        val model = unsafeClass.getMethod("allocateInstance", Class::class.java)
            .invoke(unsafe, PlayerViewModel::class.java) as PlayerViewModel
        val expired = MutableStateFlow(false)
        setField(model, "privateProgressRequest", request)
        setField(model, "privateProgressExpiredState", expired)
        return model to expired
    }

    private fun setField(model: PlayerViewModel, name: String, value: Any?) {
        PlayerViewModel::class.java.getDeclaredField(name).apply { isAccessible = true }.set(model, value)
    }

    private suspend fun validateItem(
        model: PlayerViewModel,
        item: PrivateProgressSession.Item,
        request: PrivateProgressLaunches.Request?,
        selected: () -> Boolean,
    ): Boolean {
        val method = PlayerViewModel::class.java.declaredMethods.single { it.name == "validatePrivateItem" }
            .apply { isAccessible = true }
        return suspendCoroutineUninterceptedOrReturn { continuation ->
            method.invoke(model, item, request, selected, continuation)
        }
    }

    private class Harness(scope: TestScope) {
        private var active = true
        private val queue = SurfacePlaybackQueue()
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
