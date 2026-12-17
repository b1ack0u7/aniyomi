package eu.kanade.tachiyomi.util.system

import android.content.Context
import android.net.ConnectivityManager
import android.net.ConnectivityManager.NetworkCallback
import android.net.Network
import android.net.NetworkCapabilities
import io.kotest.matchers.shouldBe
import io.mockk.Runs
import io.mockk.every
import io.mockk.just
import io.mockk.mockk
import io.mockk.mockkStatic
import io.mockk.slot
import io.mockk.unmockkStatic
import io.mockk.verify
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test

class NetworkStateTrackerTest {
    private val context = mockk<Context>()
    private val manager = mockk<ConnectivityManager>()
    private val callback = slot<NetworkCallback>()
    private val wifi = mockk<Network>()
    private val cellular = mockk<Network>()

    @BeforeEach
    fun setUp() {
        mockkStatic("eu.kanade.tachiyomi.util.system.NetworkExtensionsKt")
        every { context.connectivityManager } returns manager
        every { wifi.networkHandle } returns WIFI_HANDLE
        every { cellular.networkHandle } returns CELLULAR_HANDLE
        every { manager.activeNetwork } returns null
        every { manager.getNetworkCapabilities(any()) } returns null
        every { manager.registerDefaultNetworkCallback(capture(callback)) } just Runs
        every { manager.unregisterNetworkCallback(any<NetworkCallback>()) } just Runs
    }

    @AfterEach
    fun tearDown() {
        unmockkStatic("eu.kanade.tachiyomi.util.system.NetworkExtensionsKt")
    }

    @Test
    fun `validated startup snapshot is available and stopping collection unregisters the callback`() = runTest {
        every { manager.activeNetwork } returns wifi
        every { manager.getNetworkCapabilities(wifi) } returns capabilities(validated = true, wifi = true)
        context.networkStateFlow().first() shouldBe NetworkState(true, true, true, WIFI_HANDLE)
        verify(exactly = 1) { manager.registerDefaultNetworkCallback(any<NetworkCallback>()) }
        verify(exactly = 1) { manager.unregisterNetworkCallback(callback.captured) }
    }

    @Test
    fun `callback capabilities win over an obsolete startup snapshot during registration`() = runTest {
        every { manager.activeNetwork } throws IllegalStateException("A callback already supplied the current network")
        every { manager.registerDefaultNetworkCallback(capture(callback)) } answers {
            callback.captured.onAvailable(wifi)
            callback.captured.onCapabilitiesChanged(wifi, capabilities(validated = true, wifi = true))
        }
        context.networkStateFlow().first() shouldBe NetworkState(true, true, true, WIFI_HANDLE)
        verify(exactly = 0) { manager.activeNetwork }
        verify(exactly = 0) { manager.getNetworkCapabilities(any()) }
        verify(exactly = 1) { manager.unregisterNetworkCallback(callback.captured) }
    }

    @Test
    fun `captive network validation loss and recovery follow callback arguments without manager polling`() = runTest {
        every { manager.activeNetwork } returns wifi
        val values = mutableListOf<NetworkState>()
        val collector = launch { context.networkStateFlow().collect(values::add) }
        runCurrent()
        callback.captured.onAvailable(wifi)
        callback.captured.onCapabilitiesChanged(wifi, capabilities(validated = false, wifi = true))
        callback.captured.onCapabilitiesChanged(wifi, capabilities(validated = true, wifi = true))
        callback.captured.onLost(wifi)
        callback.captured.onAvailable(cellular)
        callback.captured.onCapabilitiesChanged(cellular, capabilities(validated = true))
        runCurrent()
        values shouldBe listOf(
            NetworkState(false, false, false, null),
            NetworkState(true, false, true, WIFI_HANDLE),
            NetworkState(true, true, true, WIFI_HANDLE),
            NetworkState(false, false, false, null),
            NetworkState(true, true, false, CELLULAR_HANDLE),
        )
        verify(exactly = 1) { manager.activeNetwork }
        verify(exactly = 1) { manager.getNetworkCapabilities(wifi) }
        collector.cancelAndJoin()
        verify(exactly = 1) { manager.unregisterNetworkCallback(callback.captured) }
    }

    @Test
    fun `late loss or capabilities from the previous default cannot invalidate its replacement`() = runTest {
        val values = mutableListOf<NetworkState>()
        val collector = launch { context.networkStateFlow().collect(values::add) }
        runCurrent()
        callback.captured.onAvailable(wifi)
        callback.captured.onCapabilitiesChanged(wifi, capabilities(validated = true, wifi = true))
        callback.captured.onAvailable(cellular)
        callback.captured.onCapabilitiesChanged(cellular, capabilities(validated = true))
        runCurrent()
        val before = values.toList()
        callback.captured.onLost(wifi)
        callback.captured.onCapabilitiesChanged(wifi, capabilities(validated = false, wifi = true))
        runCurrent()
        values shouldBe before
        values.last() shouldBe NetworkState(true, true, false, CELLULAR_HANDLE)
        callback.captured.onLost(cellular)
        callback.captured.onCapabilitiesChanged(cellular, capabilities(validated = true))
        runCurrent()
        values.last() shouldBe NetworkState(false, false, false, null)
        collector.cancelAndJoin()
    }

    @Test
    fun `startup without a default network is offline and unregisters after cancellation`() = runTest {
        val values = mutableListOf<NetworkState>()
        val collector = launch { context.networkStateFlow().collect(values::add) }
        runCurrent()
        values shouldBe listOf(NetworkState(false, false, false, null))
        verify(exactly = 0) { manager.getNetworkCapabilities(any()) }
        collector.cancelAndJoin()
        verify(exactly = 1) { manager.unregisterNetworkCallback(callback.captured) }
    }

    @Test
    fun `snapshot requires internet and validation and derives wifi only from network capabilities`() {
        every { manager.activeNetwork } returns wifi
        every { manager.getNetworkCapabilities(wifi) } returns
            capabilities(internet = false, validated = true, wifi = true)
        context.activeNetworkState().isOnline shouldBe false
        context.activeNetworkState().isWifi shouldBe true
        context.activeNetworkState().networkHandle shouldBe WIFI_HANDLE
        every { manager.getNetworkCapabilities(wifi) } returns capabilities(validated = false, wifi = true)
        context.activeNetworkState().isOnline shouldBe false
        every { manager.getNetworkCapabilities(wifi) } returns capabilities(validated = true)
        context.activeNetworkState() shouldBe NetworkState(true, true, false, WIFI_HANDLE)
        every { manager.getNetworkCapabilities(wifi) } returns null
        context.activeNetworkState() shouldBe NetworkState(false, false, false, null)
    }

    private companion object {
        const val WIFI_HANDLE = 101L
        const val CELLULAR_HANDLE = 202L
    }

    private fun capabilities(
        internet: Boolean = true,
        validated: Boolean = false,
        wifi: Boolean = false,
    ): NetworkCapabilities = mockk {
        every { hasCapability(any()) } answers {
            when (firstArg<Int>()) {
                NetworkCapabilities.NET_CAPABILITY_INTERNET -> internet
                NetworkCapabilities.NET_CAPABILITY_VALIDATED -> validated
                else -> false
            }
        }
        every { hasTransport(any()) } answers { firstArg<Int>() == NetworkCapabilities.TRANSPORT_WIFI && wifi }
    }
}
