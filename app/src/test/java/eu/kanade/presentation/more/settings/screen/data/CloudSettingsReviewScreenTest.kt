package eu.kanade.presentation.more.settings.screen.data

import eu.kanade.tachiyomi.data.backup.cloud.CloudSettingsConflict
import eu.kanade.tachiyomi.data.backup.cloud.CloudSettingsResolution
import eu.kanade.tachiyomi.data.backup.restore.ReviewedBackupChoice
import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test
import tachiyomi.i18n.aniyomi.AYMR

class CloudSettingsReviewScreenTest {

    private val conflict = CloudSettingsConflict(
        token = "tok-1",
        label = "pref_theme_mode_key",
        device = "LIGHT",
        cloud = "DARK",
    )

    private val choices = mapOf(conflict.token to ReviewedBackupChoice.USE_BACKUP)
    private val resolutions = listOf(CloudSettingsResolution(conflict.token, ReviewedBackupChoice.USE_BACKUP))

    @Test
    fun `summarizeSettingsResolutions counts device and cloud choices accurately`() {
        val mixed = listOf(
            CloudSettingsResolution("tok-1", ReviewedBackupChoice.KEEP_DEVICE),
            CloudSettingsResolution("tok-2", ReviewedBackupChoice.USE_BACKUP),
            CloudSettingsResolution("tok-3", ReviewedBackupChoice.KEEP_DEVICE),
        )

        summarizeSettingsResolutions(mixed) shouldBe CloudSettingsConfirmSummary(deviceCount = 2, cloudCount = 1)
        summarizeSettingsResolutions(emptyList()) shouldBe CloudSettingsConfirmSummary(deviceCount = 0, cloudCount = 0)
    }

    @Test
    fun `batchSettingsChoices assigns the selected origin to every conflict token`() {
        val second = conflict.copy(token = "tok-2", label = "pref_theme_dark_amoled_key")
        val result = batchSettingsChoices(listOf(conflict, second), ReviewedBackupChoice.KEEP_DEVICE)

        result shouldBe mapOf(
            "tok-1" to ReviewedBackupChoice.KEEP_DEVICE,
            "tok-2" to ReviewedBackupChoice.KEEP_DEVICE,
        )
    }

    @Test
    fun `confirmation dialog is available when editable and resolutions match current conflicts and choices`() {
        val result = confirmationDialogUnavailability(
            available = true,
            checking = false,
            applying = false,
            failed = false,
            conflicts = listOf(conflict),
            choices = choices,
            resolutions = resolutions,
        )

        result shouldBe null
    }

    @Test
    fun `confirmation dialog reports checking during transient checking or applying`() {
        confirmationDialogUnavailability(
            available = true,
            checking = true,
            applying = false,
            failed = false,
            conflicts = listOf(conflict),
            choices = choices,
            resolutions = resolutions,
        ) shouldBe CloudSettingsDialogUnavailability.CHECKING

        confirmationDialogUnavailability(
            available = true,
            checking = false,
            applying = true,
            failed = false,
            conflicts = listOf(conflict),
            choices = choices,
            resolutions = resolutions,
        ) shouldBe CloudSettingsDialogUnavailability.CHECKING
    }

    @Test
    fun `confirmation dialog reports waiting libraries when libraries not ready or sync disabled`() {
        val result = confirmationDialogUnavailability(
            available = false,
            checking = false,
            applying = false,
            failed = false,
            conflicts = emptyList(),
            choices = choices,
            resolutions = resolutions,
        )

        result shouldBe CloudSettingsDialogUnavailability.WAITING_LIBRARIES
        result!!.toStringResource() shouldBe AYMR.strings.sync_settings_waiting_libraries
    }

    @Test
    fun `confirmation dialog reports failed when settings sync failed`() {
        val result = confirmationDialogUnavailability(
            available = true,
            checking = false,
            applying = false,
            failed = true,
            conflicts = listOf(conflict),
            choices = choices,
            resolutions = resolutions,
        )

        result shouldBe CloudSettingsDialogUnavailability.FAILED
        result!!.toStringResource() shouldBe AYMR.strings.sync_manage_settings_failed
    }

    @Test
    fun `confirmation dialog reports data changed when conflicts or choices diverged from resolutions`() {
        val changedChoices = mapOf(conflict.token to ReviewedBackupChoice.KEEP_DEVICE)
        confirmationDialogUnavailability(
            available = true,
            checking = false,
            applying = false,
            failed = false,
            conflicts = listOf(conflict),
            choices = changedChoices,
            resolutions = resolutions,
        ) shouldBe CloudSettingsDialogUnavailability.DATA_CHANGED

        confirmationDialogUnavailability(
            available = true,
            checking = false,
            applying = false,
            failed = false,
            conflicts = emptyList(),
            choices = choices,
            resolutions = resolutions,
        ) shouldBe CloudSettingsDialogUnavailability.DATA_CHANGED
    }

    @Test
    fun `unavailability string resources map to accurate existing AYMR strings`() {
        CloudSettingsDialogUnavailability.CHECKING.toStringResource() shouldBe
            AYMR.strings.sync_manage_settings_checking
        CloudSettingsDialogUnavailability.WAITING_LIBRARIES.toStringResource() shouldBe
            AYMR.strings.sync_settings_waiting_libraries
        CloudSettingsDialogUnavailability.FAILED.toStringResource() shouldBe
            AYMR.strings.sync_manage_settings_failed
        CloudSettingsDialogUnavailability.DATA_CHANGED.toStringResource() shouldBe
            AYMR.strings.backup_sync_review_changed
    }

    @Test
    fun `incognito extension conflicts format readable names and enable safe union when sets diverge`() {
        val diverging = CloudSettingsConflict(
            token = "tok-incog",
            label = INCOGNITO_MANGA_EXTENSIONS_SETTING_KEY,
            device = "eu.kanade.tachiyomi.extension.en.mangadex",
            cloud = "eu.kanade.tachiyomi.extension.all.komga",
        )
        canSafelyCombineIncognitoConflict(diverging) shouldBe true

        val subset = diverging.copy(
            device = "eu.kanade.tachiyomi.extension.all.komga, eu.kanade.tachiyomi.extension.en.mangadex",
            cloud = "eu.kanade.tachiyomi.extension.all.komga",
        )
        canSafelyCombineIncognitoConflict(subset) shouldBe false

        val unrelated = conflict
        canSafelyCombineIncognitoConflict(unrelated) shouldBe false

        val formatted = formatIncognitoExtensionNames(
            parseIncognitoExtensionPackages(subset.device),
        ) { pkg ->
            if (pkg == "eu.kanade.tachiyomi.extension.en.mangadex") "MangaDex" else null
        }
        formatted shouldBe "all.komga, MangaDex"
    }

    @Test
    fun `six plus long incognito extension packages over 300 chars resolve and combine without truncation`() {
        val cloudPackages = listOf(
            "eu.kanade.tachiyomi.animeextension.en.animepahe",
            "eu.kanade.tachiyomi.animeextension.en.kickassanime",
            "eu.kanade.tachiyomi.animeextension.es.animeav1",
            "eu.kanade.tachiyomi.animeextension.es.animejl",
            "eu.kanade.tachiyomi.animeextension.es.jkanime",
            "eu.kanade.tachiyomi.animeextension.es.monoschinos",
            "eu.kanade.tachiyomi.animeextension.all.jellyfin",
        )
        val devicePackages = listOf(
            "eu.kanade.tachiyomi.animeextension.en.animepahe",
            "eu.kanade.tachiyomi.animeextension.en.hianime",
        )
        val cloudRaw = cloudPackages.joinToString(", ")
        val deviceRaw = devicePackages.joinToString(", ")
        (cloudRaw.length > 300) shouldBe true

        val longConflict = CloudSettingsConflict(
            token = "tok-long-incog",
            label = INCOGNITO_ANIME_EXTENSIONS_SETTING_KEY,
            device = deviceRaw,
            cloud = cloudRaw,
        )
        canSafelyCombineIncognitoConflict(longConflict) shouldBe true

        val knownNames = mapOf(
            "eu.kanade.tachiyomi.animeextension.en.animepahe" to "AnimePahe",
            "eu.kanade.tachiyomi.animeextension.en.kickassanime" to "KickAssAnime",
            "eu.kanade.tachiyomi.animeextension.es.animeav1" to "AnimeAv1",
            "eu.kanade.tachiyomi.animeextension.es.animejl" to "Animejl",
            "eu.kanade.tachiyomi.animeextension.es.jkanime" to "JKAnime",
            "eu.kanade.tachiyomi.animeextension.es.monoschinos" to "MonosChinos",
            "eu.kanade.tachiyomi.animeextension.all.jellyfin" to "Jellyfin",
        )
        formatIncognitoExtensionNames(parseIncognitoExtensionPackages(longConflict.cloud), knownNames::get) shouldBe
            "AnimePahe, KickAssAnime, AnimeAv1, Animejl, JKAnime, MonosChinos, Jellyfin"

        combineIncognitoExtensionPackages(devicePackages.toSet(), longConflict) shouldBe
            (devicePackages + cloudPackages).toSet()
    }

    @Test
    fun `extension store conflicts bypass setting key rewriting, value translation, and incognito combine`() {
        val storeConflict = CloudSettingsConflict(
            token = "tok-store",
            label = INCOGNITO_MANGA_EXTENSIONS_SETTING_KEY,
            device = "https://store.example/index.pb\nFormat: v2",
            cloud = "https://store.example/index.pb\nFormat: legacy",
            isExtensionStore = true,
        )
        canSafelyCombineIncognitoConflict(storeConflict) shouldBe false
        resolveConflictLabelForDisplay(storeConflict) shouldBe INCOGNITO_MANGA_EXTENSIONS_SETTING_KEY
        resolveConflictValueForDisplay(
            conflict = storeConflict,
            value = storeConflict.device,
            absentLabel = "Not set",
            settingValueFallback = { _, _ -> "TRANSLATED" },
        ) shouldBe storeConflict.device
        resolveConflictValueForDisplay(
            conflict = storeConflict,
            value = null,
            absentLabel = "Not set",
            settingValueFallback = { _, _ -> "TRANSLATED" },
        ) shouldBe "Not set"

        val underscoredStore = CloudSettingsConflict(
            token = "tok-store-v2",
            label = "my_custom_store_v2 (Manga)",
            device = "LIGHT",
            cloud = "DARK",
            isExtensionStore = true,
        )
        resolveConflictLabelForDisplay(underscoredStore) shouldBe "my_custom_store_v2 (Manga)"
        resolveConflictValueForDisplay(
            conflict = underscoredStore,
            value = "LIGHT",
            absentLabel = "Not set",
            settingValueFallback = { _, _ -> "Light theme" },
        ) shouldBe "LIGHT"
    }
}
