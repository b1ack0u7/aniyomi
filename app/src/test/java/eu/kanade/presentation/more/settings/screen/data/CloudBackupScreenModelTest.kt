package eu.kanade.presentation.more.settings.screen.data

import eu.kanade.tachiyomi.data.backup.cloud.CloudBackupOverview
import eu.kanade.tachiyomi.data.backup.cloud.CloudBackupService
import io.kotest.matchers.shouldBe
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.mockk
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test

class CloudBackupScreenModelTest {
    @BeforeEach
    fun prepare() {
        Dispatchers.setMain(StandardTestDispatcher())
    }

    @AfterEach
    fun cleanup() {
        Dispatchers.resetMain()
    }

    @Test
    fun `retry uses the newly available service without reopening the screen`() = runTest {
        var current: CloudBackupService? = null
        val model = CloudBackupScreenModel { current }
        runCurrent()
        model.state.value.failure shouldBe true
        current = service()
        model.refresh()
        runCurrent()
        model.state.value.failure shouldBe false
        model.state.value.overview shouldBe overview
        model.onDispose()
    }

    @Test
    fun `a setting action is not transferred to a service that the user has not reviewed`() = runTest {
        val first = service()
        val next = service()
        var current: CloudBackupService? = first
        val model = CloudBackupScreenModel { current }
        runCurrent()
        current = next
        model.daily(true)
        runCurrent()
        coVerify(exactly = 0) { first.setDaily(any()) }
        coVerify(exactly = 0) { next.setDaily(any()) }
        model.state.value.overview shouldBe overview
        model.daily(true)
        runCurrent()
        coVerify(exactly = 1) { next.setDaily(true) }
        model.onDispose()
    }

    @Test
    fun `a response from the previous service cannot repopulate a cleared overview`() = runTest {
        val first = service()
        val next = service()
        val nextOverview = overview.copy(daily = true)
        coEvery { next.list() } returns nextOverview
        var current: CloudBackupService? = first
        val model = CloudBackupScreenModel { current }
        runCurrent()
        val delayed = CompletableDeferred<CloudBackupOverview>()
        coEvery { first.list() } coAnswers { delayed.await() }
        model.refresh()
        runCurrent()
        current = next
        model.connectionChanged()
        model.state.value.overview shouldBe null
        delayed.complete(overview)
        runCurrent()
        model.state.value.overview shouldBe nextOverview
        model.state.value.failure shouldBe false
        model.onDispose()
    }

    @Test
    fun `navigation reuses a fresh overview without repeating the request`() = runTest {
        val remote = service()
        val cache = CloudBackupOverviewCache()
        val first = CloudBackupScreenModel(cache) { remote }
        runCurrent()
        first.connectionChanged()
        runCurrent()
        val next = CloudBackupScreenModel(cache) { remote }
        next.connectionChanged()
        runCurrent()
        next.state.value.overview shouldBe overview
        next.state.value.working shouldBe false
        coVerify(exactly = 1) { remote.list() }
        first.onDispose()
        next.onDispose()
    }

    @Test
    fun `expired data remains visible during refresh and a temporary failure`() = runTest {
        var now = 0L
        val remote = service()
        val cache = CloudBackupOverviewCache { now }
        val first = CloudBackupScreenModel(cache) { remote }
        runCurrent()
        first.onDispose()
        now = 60_001
        val delayed = CompletableDeferred<CloudBackupOverview>()
        coEvery { remote.list() } coAnswers { delayed.await() }
        val next = CloudBackupScreenModel(cache) { remote }
        next.state.value.overview shouldBe overview
        runCurrent()
        next.state.value.working shouldBe true
        next.state.value.overview shouldBe overview
        delayed.completeExceptionally(java.io.IOException("offline"))
        runCurrent()
        next.state.value.failure shouldBe true
        next.state.value.overview shouldBe overview
        next.onDispose()
    }

    @Test
    fun `a different service cannot reuse cached account data`() = runTest {
        val cache = CloudBackupOverviewCache()
        val firstService = service()
        val first = CloudBackupScreenModel(cache) { firstService }
        runCurrent()
        first.onDispose()
        val nextService = service()
        val next = CloudBackupScreenModel(cache) { nextService }
        next.state.value.overview shouldBe null
        next.onDispose()
    }

    @Test
    fun `disconnect immediately removes cached data`() = runTest {
        val cache = CloudBackupOverviewCache()
        var remote: CloudBackupService? = service()
        val model = CloudBackupScreenModel(cache) { remote }
        runCurrent()
        remote = null
        model.connectionChanged()
        model.state.value.overview shouldBe null
        model.onDispose()
    }

    private fun service(): CloudBackupService = mockk<CloudBackupService>(relaxed = true).also {
        coEvery { it.list() } returns overview
    }

    private val overview = CloudBackupOverview(emptyList(), daily = false, privateSettings = false, extensions = false)
}
