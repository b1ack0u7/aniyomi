package eu.kanade.tachiyomi.ui.main

import android.content.Intent
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModelStore
import io.kotest.matchers.shouldBe
import io.mockk.mockk
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test

class ExternalPlayerLaunchAdversarialTest {
    private val dispatcher = StandardTestDispatcher()
    private val store = ViewModelStore()

    @BeforeEach
    fun setUp() {
        Dispatchers.setMain(dispatcher)
    }

    @AfterEach
    fun tearDown() {
        store.clear()
        Dispatchers.resetMain()
    }

    @Test
    fun `second public launch cannot relabel the first private result as public`() = runTest(dispatcher) {
        val state = SavedStateHandle()
        val model = ExternalPlayerResultViewModel(state)
        store.put("external", model)
        val privateResult = mockk<Intent>()
        model.registerLaunch(11, 12, privateSession = true)
        model.registerLaunch(21, 22, privateSession = false, resumeToken = "public-token")
        model.enqueueLaunched(privateResult)
        val consumed = mutableListOf<Intent>()
        model.start({}, { _, _, _ -> true }, consumed::add)
        runCurrent()
        consumed shouldBe emptyList()
    }

    @Test
    fun `second private launch cannot erase the first legitimate public result`() = runTest(dispatcher) {
        val model = ExternalPlayerResultViewModel(SavedStateHandle())
        store.put("external", model)
        val publicResult = mockk<Intent>()
        model.registerLaunch(11, 12, privateSession = false)
        model.registerLaunch(21, 22, privateSession = true)
        model.enqueueLaunched(publicResult)
        val consumed = mutableListOf<Intent>()
        val targets = mutableListOf<Pair<Long, Long>>()
        model.start({}, { anime, episode, _ -> targets.add(anime to episode) }, consumed::add)
        runCurrent()
        consumed shouldBe listOf(publicResult)
        targets shouldBe listOf(11L to 12L)
    }
}
