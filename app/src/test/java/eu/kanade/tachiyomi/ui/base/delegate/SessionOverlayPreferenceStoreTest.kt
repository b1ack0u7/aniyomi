package eu.kanade.tachiyomi.ui.base.delegate

import io.kotest.matchers.shouldBe
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Test
import tachiyomi.core.common.preference.Preference
import tachiyomi.core.common.preference.PreferenceStore
import tachiyomi.core.common.preference.getEnum

class SessionOverlayPreferenceStoreTest {
    private enum class SampleEnum { A, B }

    @Test
    fun `overlay writes stay in memory, react across handles, and never mutate delegate`() = runBlocking<Unit> {
        val delegateBoolFlow = MutableStateFlow(false)
        val delegateBoolPref = mockk<Preference<Boolean>>(relaxed = true) {
            every { key() } returns "crop_borders"
            every { get() } answers { delegateBoolFlow.value }
            every { defaultValue() } returns false
            every { isSet() } returns false
            every { changes() } returns delegateBoolFlow
        }
        val delegateIntFlow = MutableStateFlow(0)
        val delegateIntPref = mockk<Preference<Int>>(relaxed = true) {
            every { key() } returns "stats_page"
            every { get() } answers { delegateIntFlow.value }
            every { defaultValue() } returns 0
            every { isSet() } returns false
            every { changes() } returns delegateIntFlow
        }
        val delegateEnumFlow = MutableStateFlow(SampleEnum.A)
        val delegateEnumPref = mockk<Preference<SampleEnum>>(relaxed = true) {
            every { key() } returns "enum_key"
            every { get() } answers { delegateEnumFlow.value }
            every { defaultValue() } returns SampleEnum.A
            every { isSet() } returns false
            every { changes() } returns delegateEnumFlow
        }
        val delegate = mockk<PreferenceStore> {
            every { getBoolean("crop_borders", false) } returns delegateBoolPref
            every { getInt("stats_page", 0) } returns delegateIntPref
            every { getObject("enum_key", SampleEnum.A, any(), any()) } returns delegateEnumPref
        }

        val overlay = SessionOverlayPreferenceStore(delegate)

        val boolHandle1 = overlay.getBoolean("crop_borders", false)
        val boolHandle2 = overlay.getBoolean("crop_borders", false)
        boolHandle1.get() shouldBe false
        boolHandle2.changes().first() shouldBe false

        boolHandle1.set(true)
        boolHandle2.get() shouldBe true
        boolHandle2.changes().first() shouldBe true

        // Re-opening a sheet creates a fresh handle against the same overlay and retains the session value.
        overlay.getInt("stats_page", 0).set(2)
        overlay.getInt("stats_page", 0).get() shouldBe 2
        overlay.getInt("stats_page", 0).changes().first() shouldBe 2

        overlay.getEnum("enum_key", SampleEnum.A).set(SampleEnum.B)
        overlay.getEnum("enum_key", SampleEnum.A).get() shouldBe SampleEnum.B

        overlay.getInt("stats_page", 0).delete()
        overlay.getInt("stats_page", 0).get() shouldBe 0

        verify(exactly = 0) { delegateBoolPref.set(any()) }
        verify(exactly = 0) { delegateBoolPref.delete() }
        verify(exactly = 0) { delegateIntPref.set(any()) }
        verify(exactly = 0) { delegateIntPref.delete() }
        verify(exactly = 0) { delegateEnumPref.set(any()) }
    }
}
