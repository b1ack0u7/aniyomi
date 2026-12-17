package eu.kanade.presentation.more.settings.screen.data

import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test
import tachiyomi.i18n.MR
import tachiyomi.i18n.aniyomi.AYMR

class SyncSettingPresentationTest {

    @Test
    fun `resolveAppThemeTitleRes maps known theme enums to localized resources`() {
        resolveAppThemeTitleRes("DEFAULT") shouldBe MR.strings.label_default
        resolveAppThemeTitleRes("GREEN_APPLE") shouldBe MR.strings.theme_greenapple
        resolveAppThemeTitleRes("CLOUDFLARE") shouldBe AYMR.strings.theme_cloudflare
        resolveAppThemeTitleRes("NORD") shouldBe MR.strings.theme_nord
        resolveAppThemeTitleRes("DARK_BLUE") shouldBe null
        resolveAppThemeTitleRes("UNKNOWN_THEME") shouldBe null
    }

    @Test
    fun `humanizeEnumToken formats SCREAMING_SNAKE_CASE into readable title case`() {
        humanizeEnumToken("GREEN_APPLE") shouldBe "Green Apple"
        humanizeEnumToken("DARK_BLUE") shouldBe "Dark Blue"
        humanizeEnumToken("CLOUDFLARE") shouldBe "Cloudflare"
    }

    @Test
    fun `resolveCategorySettingName maps numeric ids to category names`() {
        val categories = mapOf(1L to "Reading", 2L to "Plan to Watch")
        resolveCategorySettingName("1", categories) shouldBe "Reading"
        resolveCategorySettingName("2", categories) shouldBe "Plan to Watch"
        resolveCategorySettingName("99", categories) shouldBe null
        resolveCategorySettingName("invalid", categories) shouldBe null
    }
}
