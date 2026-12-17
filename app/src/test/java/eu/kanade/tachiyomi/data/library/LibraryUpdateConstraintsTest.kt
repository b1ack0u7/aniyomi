package eu.kanade.tachiyomi.data.library

import androidx.work.NetworkType
import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test
import tachiyomi.domain.library.service.LibraryPreferences.Companion.DEVICE_CHARGING
import tachiyomi.domain.library.service.LibraryPreferences.Companion.DEVICE_NETWORK_NOT_METERED

class LibraryUpdateConstraintsTest {

    @Test
    fun `default updates require a connected network and a sufficient battery`() {
        val constraints = libraryUpdateConstraints(emptySet())

        constraints.requiredNetworkType shouldBe NetworkType.CONNECTED
        constraints.requiresBatteryNotLow() shouldBe true
        constraints.requiresCharging() shouldBe false
    }

    @Test
    fun `regular updates honor charging restriction while hydration drops charging only`() {
        val restrictions = setOf(DEVICE_CHARGING, DEVICE_NETWORK_NOT_METERED)

        val regular = libraryUpdateConstraints(restrictions)
        regular.requiredNetworkType shouldBe NetworkType.UNMETERED
        regular.requiresBatteryNotLow() shouldBe true
        regular.requiresCharging() shouldBe true

        val hydration = hydrationLibraryUpdateConstraints(restrictions)
        hydration.requiredNetworkType shouldBe NetworkType.UNMETERED
        hydration.requiresBatteryNotLow() shouldBe true
        hydration.requiresCharging() shouldBe false
    }
}
