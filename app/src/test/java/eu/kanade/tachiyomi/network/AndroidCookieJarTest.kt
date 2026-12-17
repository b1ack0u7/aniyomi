package eu.kanade.tachiyomi.network

import android.webkit.CookieManager
import io.kotest.matchers.shouldBe
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkStatic
import io.mockk.unmockkStatic
import io.mockk.verify
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test

class AndroidCookieJarTest {
    private val manager = mockk<CookieManager>(relaxed = true)

    @BeforeEach
    fun setUp() {
        mockkStatic(CookieManager::class)
        every { CookieManager.getInstance() } returns manager
    }

    @AfterEach
    fun tearDown() {
        unmockkStatic(CookieManager::class)
    }

    @Test
    fun `remove trims leading whitespace around non-first cookie names`() {
        val url = "https://example.test/manga".toHttpUrl()
        every { manager.getCookie(url.toString()) } returns "session=abc; cf_clearance=token123;  theme=dark"

        val removed = AndroidCookieJar().remove(url, cookieNames = listOf("cf_clearance"))

        removed shouldBe 1
        verify(exactly = 1) { manager.setCookie(url.toString(), "cf_clearance=;Max-Age=-1") }
        verify(exactly = 0) { manager.setCookie(url.toString(), "session=;Max-Age=-1") }
        verify(exactly = 0) { manager.setCookie(url.toString(), "theme=;Max-Age=-1") }
    }
}
