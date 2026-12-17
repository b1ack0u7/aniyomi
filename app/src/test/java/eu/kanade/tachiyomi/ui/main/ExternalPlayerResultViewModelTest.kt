package eu.kanade.tachiyomi.ui.main

import android.content.Intent
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModelStore
import io.kotest.matchers.shouldBe
import io.mockk.mockk
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import mihon.core.database.DatabaseInitializer
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test

class ExternalPlayerResultViewModelTest {

    private val dispatcher = StandardTestDispatcher()
    private val stores = mutableListOf<ViewModelStore>()

    @BeforeEach
    fun setUp() {
        Dispatchers.setMain(dispatcher)
    }

    @AfterEach
    fun tearDown() {
        stores.forEach { it.clear() }
        Dispatchers.resetMain()
    }

    @Test
    fun `failed migration suspends results while main can retry and save the result afterward`() = runTest(dispatcher) {
        var fail = true
        val database = DatabaseInitializer({}, { if (fail) error("migration failed") }, dispatcher)
        database.open()
        val model = model()
        val data = mockk<Intent>()
        val handled = mutableListOf<Intent>()
        val initialized = mutableListOf<Pair<Long, Long>>()
        model.start(database::awaitReady, { anime, episode, _ -> initialized.add(anime to episode) }, handled::add)
        model.enqueue(1, 2, data)
        runCurrent()
        handled shouldBe emptyList()
        initialized shouldBe emptyList()

        val retry = launch {
            fail = false
            database.open()
        }
        runCurrent()
        retry.isCompleted shouldBe true
        initialized shouldBe listOf(1L to 2L)
        handled shouldBe listOf(data)
    }

    @Test
    fun `reconnecting activity does not create a second result consumer`() = runTest(dispatcher) {
        var fail = true
        val database = DatabaseInitializer({}, { if (fail) error("migration failed") }, dispatcher)
        database.open()
        val model = model()
        val handled = mutableListOf<Intent>()
        model.start(database::awaitReady, { _, _, _ -> true }, handled::add)
        model.enqueue(1, 2, mockk())
        runCurrent()
        model.start(database::awaitReady, { _, _, _ -> true }) { error("duplicate collector") }
        fail = false
        database.open()
        runCurrent()
        handled.size shouldBe 1
    }

    @Test
    fun `pending result and target survive view model recreation`() = runTest(dispatcher) {
        val saved = SavedStateHandle()
        val first = model(saved)
        val data = mockk<Intent>()
        first.enqueue(3, 4, data, legacyIds = true)
        val snapshot = saved.keys().associateWith { saved.get<Any?>(it) }
        stores.last().clear()
        val restored = model(SavedStateHandle(snapshot))
        val handled = mutableListOf<Intent>()
        val targets = mutableListOf<Pair<Long, Long>>()
        restored.start({}, { anime, episode, legacyIds ->
            legacyIds shouldBe true
            targets.add(anime to episode)
        }, handled::add)
        runCurrent()
        targets shouldBe listOf(3L to 4L)
        handled shouldBe listOf(data)
    }

    @Test
    fun `queued results retain their own targets and are consumed once in order`() = runTest(dispatcher) {
        val model = model()
        val first = mockk<Intent>()
        val second = mockk<Intent>()
        val targets = mutableListOf<Pair<Long, Long>>()
        val handled = mutableListOf<Intent>()
        model.enqueue(1, 2, first)
        model.enqueue(3, 4, second)
        model.start({}, { anime, episode, _ -> targets.add(anime to episode) }, handled::add)
        runCurrent()
        targets shouldBe listOf(1L to 2L, 3L to 4L)
        handled shouldBe listOf(first, second)
        runCurrent()
        handled.size shouldBe 2
    }

    @Test
    fun `missing target never applies progress to a previously initialized episode`() = runTest(dispatcher) {
        val model = model()
        val first = mockk<Intent>()
        val second = mockk<Intent>()
        val handled = mutableListOf<Intent>()
        model.enqueue(1, 2, first)
        model.enqueue(3, 4, second)
        model.start({}, { anime, _, _ -> anime == 3L }, handled::add)
        runCurrent()
        handled shouldBe listOf(second)
    }

    @Test
    fun `null result and invalid ids do not enqueue work`() = runTest(dispatcher) {
        val model = model()
        model.start({}, { _, _, _ -> error("no initialization expected") }) { error("no result expected") }
        model.enqueue(1, 2, null)
        model.enqueue(0, 2, mockk())
        model.enqueue(1, -1, mockk())
        runCurrent()
    }

    @Test
    fun `private launch keeps only technical marker and never queues returned content`() = runTest(dispatcher) {
        val saved = SavedStateHandle()
        val model = model(saved)
        model.registerLaunch(42, 91, privateSession = true)
        saved.keys().associateWith { saved.get<Any?>(it) }.filterValues { it !is ArrayList<*> } shouldBe
            mapOf("external_player_launch_private" to true)
        model.enqueueLaunched(mockk())
        model.start({}, { _, _, _ -> error("private result initialized") }) { error("private result consumed") }
        runCurrent()
        saved.keys().associateWith { saved.get<Any?>(it) }.values
            .filterIsInstance<ArrayList<*>>().flatten() shouldBe emptyList()
    }

    @Test
    fun `private launch remains private after process recreation and global mode change`() = runTest(dispatcher) {
        val saved = SavedStateHandle()
        model(saved).registerLaunch(11, 12, privateSession = true)
        val snapshot = saved.keys().associateWith { saved.get<Any?>(it) }
        stores.last().clear()
        val restoredState = SavedStateHandle(snapshot)
        val restored = model(restoredState)
        restored.enqueueLaunched(mockk())
        restored.start({}, { _, _, _ -> error("must discard") }) { error("must discard") }
        runCurrent()
        restoredState.get<ArrayList<Intent>>("external_player_results").orEmpty() shouldBe emptyList()
    }

    @Test
    fun `public launch target survives recreation and returns once independently of global mode`() = runTest(
        dispatcher,
    ) {
        val saved = SavedStateHandle()
        model(saved).registerLaunch(71, 72, privateSession = false)
        val snapshot = saved.keys().associateWith { saved.get<Any?>(it) }
        stores.last().clear()
        val restored = model(SavedStateHandle(snapshot))
        val targets = mutableListOf<Pair<Long, Long>>()
        val handled = mutableListOf<Intent>()
        val data = mockk<Intent>()
        restored.enqueueLaunched(data)
        restored.enqueueLaunched(data)
        restored.start({}, { anime, episode, _ -> targets.add(anime to episode) }, handled::add)
        runCurrent()
        targets shouldBe listOf(71L to 72L)
        handled shouldBe listOf(data)
    }

    @Test
    fun `unknown launch origin fails closed before storing result`() = runTest(dispatcher) {
        val saved = SavedStateHandle()
        val model = model(saved)
        model.enqueueLaunched(mockk())
        model.start({}, { _, _, _ -> error("unknown launch initialized") }) { error("unknown result consumed") }
        runCurrent()
        saved.get<ArrayList<Intent>>("external_player_results").orEmpty() shouldBe emptyList()
    }

    @Test
    fun `private return does not discard older legitimate public result`() = runTest(dispatcher) {
        val model = model()
        val public = mockk<Intent>()
        model.registerLaunch(1, 2, privateSession = false)
        model.enqueueLaunched(public)
        model.registerLaunch(3, 4, privateSession = true)
        model.enqueueLaunched(mockk())
        val handled = mutableListOf<Intent>()
        model.start({}, { anime, episode, _ -> anime == 1L && episode == 2L }, handled::add)
        runCurrent()
        handled shouldBe listOf(public)
    }

    @Test
    fun `public pending token timestamp and launch baseline survive interrupted consumption`() = runTest(dispatcher) {
        val saved = SavedStateHandle()
        val first = model(saved)
        val data = mockk<Intent>()
        first.enqueue(
            7,
            8,
            data,
            resumeToken = "captured-basis",
            occurredAtUtcMs = 1234,
            playbackBasis = "8000,9000,0.8",
        )
        val blocked = CompletableDeferred<Unit>()
        first.startWithSession({}, { _, _, _ -> true }, { _, _, _ -> }) { blocked.await() }
        runCurrent()
        val snapshot = saved.keys().associateWith { saved.get<Any?>(it) }
        stores.last().clear()
        val restored = model(SavedStateHandle(snapshot))
        val prepared = mutableListOf<Triple<String?, Long, String?>>()
        val consumed = mutableListOf<Intent>()
        restored.startWithSession({}, { anime, episode, _ -> anime == 7L && episode == 8L }, { token, time, basis ->
            prepared.add(Triple(token, time, basis))
        }, consumed::add)
        runCurrent()
        prepared shouldBe listOf(Triple("captured-basis", 1234L, "8000,9000,0.8"))
        consumed shouldBe listOf(data)
        runCurrent()
        consumed.size shouldBe 1
    }

    @Test
    fun `claim precedes preparation and cancellation releases only technical launch state`() = runTest(dispatcher) {
        val saved = SavedStateHandle()
        val model = model(saved)
        model.beginLaunch() shouldBe true
        model.beginLaunch() shouldBe false
        saved.get<Boolean>("external_player_launch_reserved") shouldBe true
        saved.get<Long>("external_player_launch_anime") shouldBe null
        model.cancelLaunch()
        model.beginLaunch() shouldBe true
        model.registerLaunch(1, 2, privateSession = true) shouldBe true
        model.registerLaunch(3, 4, privateSession = false) shouldBe false
        model.beginLaunch() shouldBe false
        model.cancelLaunch()
        model.beginLaunch() shouldBe true
    }

    @Test
    fun `pending public result blocks preparation until consumption finishes`() = runTest(dispatcher) {
        val model = model()
        model.registerLaunch(1, 2, privateSession = false) shouldBe true
        model.enqueueLaunched(mockk())
        model.beginLaunch() shouldBe false
        model.registerLaunch(3, 4, privateSession = true) shouldBe false
        val release = CompletableDeferred<Unit>()
        model.start({}, { _, _, _ -> true }) { release.await() }
        runCurrent()
        model.beginLaunch() shouldBe false
        release.complete(Unit)
        runCurrent()
        model.beginLaunch() shouldBe true
    }

    @Test
    fun `orphaned preparation is released after process recreation without releasing a launched marker`() = runTest(
        dispatcher,
    ) {
        val saved = SavedStateHandle()
        model(saved).beginLaunch() shouldBe true
        val preparing = saved.keys().associateWith { saved.get<Any?>(it) }
        stores.last().clear()
        val restoredState = SavedStateHandle(preparing)
        val restored = model(restoredState)
        restored.beginLaunch() shouldBe true
        restored.registerLaunch(11, 12, privateSession = true) shouldBe true
        val launched = restoredState.keys().associateWith { restoredState.get<Any?>(it) }
        stores.last().clear()
        val launchedModel = model(SavedStateHandle(launched))
        launchedModel.beginLaunch() shouldBe false
        launchedModel.enqueueLaunched(mockk())
        launchedModel.beginLaunch() shouldBe true
    }

    @Test
    fun `null or canceled result releases the flight and never creates public activity`() = runTest(dispatcher) {
        val model = model()
        model.beginLaunch() shouldBe true
        model.registerLaunch(1, 2, privateSession = false) shouldBe true
        model.enqueueLaunched(null)
        model.beginLaunch() shouldBe true
        model.registerLaunch(3, 4, privateSession = true) shouldBe true
        model.cancelLaunch()
        model.beginLaunch() shouldBe true
        model.start({}, { _, _, _ -> error("no result initialized") }) { error("no result consumed") }
        runCurrent()
    }

    private fun model(saved: SavedStateHandle = SavedStateHandle()) = ExternalPlayerResultViewModel(saved).also {
        stores.add(ViewModelStore().apply { put("external", it) })
    }
}
