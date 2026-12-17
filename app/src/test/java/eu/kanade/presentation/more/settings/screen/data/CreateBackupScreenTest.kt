package eu.kanade.presentation.more.settings.screen.data

import eu.kanade.tachiyomi.data.backup.create.BackupDestination
import eu.kanade.tachiyomi.data.backup.create.BackupOptions
import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test
import tachiyomi.i18n.MR
import tachiyomi.i18n.aniyomi.AYMR

class CreateBackupScreenTest {

    @Test
    fun `toggling device and cloud destinations preserves stored options without circular deadlock`() {
        val initial = BackupOptions(
            libraryEntries = false,
            categories = false,
            appSettings = false,
            extensionRepoSettings = false,
            customButton = false,
            sourceSettings = true,
            privateSettings = false,
            extensions = false,
        )

        val deviceBefore = settingsOptionPresentations(initial, BackupDestination.DEVICE)
        deviceBefore.map { it.key } shouldBe listOf(
            "appSettings",
            "extensionRepoSettings",
            "customButton",
            "sourceSettings",
            "privateSettings",
        )
        deviceBefore.first { it.key == "sourceSettings" }.checked shouldBe true
        deviceBefore.first { it.key == "privateSettings" }.enabled shouldBe true
        initial.canCreate(BackupDestination.DEVICE) shouldBe true

        val cloudWithPrivateOff = settingsOptionPresentations(initial, BackupDestination.CLOUD)
        cloudWithPrivateOff.map { it.key } shouldBe listOf(
            "appSettings",
            "extensionRepoSettings",
            "customButton",
            "privateSettings",
            "sourceSettings",
        )
        val cloudPrivate = cloudWithPrivateOff.first { it.key == "privateSettings" }
        val cloudSource = cloudWithPrivateOff.first { it.key == "sourceSettings" }

        // Private settings remains enabled in CLOUD even when appSettings is unchecked, preventing circular deadlock.
        cloudPrivate.label shouldBe AYMR.strings.cloud_private_settings
        cloudPrivate.enabled shouldBe true
        cloudPrivate.checked shouldBe false
        cloudSource.subordinated shouldBe true
        cloudSource.enabled shouldBe false
        cloudSource.checked shouldBe false
        cloudSource.explanation shouldBe AYMR.strings.backup_cloud_source_settings_requires_private
        initial.effectiveOptions(BackupDestination.CLOUD).sourceSettings shouldBe false
        initial.canCreate(BackupDestination.CLOUD) shouldBe false

        // Toggling back to DEVICE preserves the stored sourceSettings selection intact.
        val deviceAfter = settingsOptionPresentations(initial, BackupDestination.DEVICE)
        deviceAfter.first { it.key == "sourceSettings" }.checked shouldBe true
        deviceAfter.first { it.key == "privateSettings" }.label shouldBe MR.strings.private_settings

        // Enabling privateSettings in CLOUD unlocks sourceSettings and clears the subordinated explanation.
        val withPrivateOn = cloudPrivate.setter(initial, true)
        val cloudWithPrivateOn = settingsOptionPresentations(withPrivateOn, BackupDestination.CLOUD)
        cloudWithPrivateOn.first { it.key == "privateSettings" }.checked shouldBe true
        cloudWithPrivateOn.first { it.key == "sourceSettings" }.let { source ->
            source.enabled shouldBe true
            source.checked shouldBe true
            source.subordinated shouldBe true
            source.explanation shouldBe null
        }
        withPrivateOn.effectiveOptions(BackupDestination.CLOUD).sourceSettings shouldBe true
    }
}
