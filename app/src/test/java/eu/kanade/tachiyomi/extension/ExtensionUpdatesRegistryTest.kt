package eu.kanade.tachiyomi.extension

import aniyomi.domain.sync.causal.Stack
import eu.kanade.tachiyomi.extension.sync.ExtensionUpdatesRegistry
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test

class ExtensionUpdatesRegistryTest {
    @AfterEach
    fun clearUpdates() {
        ExtensionUpdatesRegistry.resetForTest()
    }

    @Test
    fun `one physical package used by both stacks only contributes one update to Browse`() {
        ExtensionUpdatesRegistry.update(Stack.ANIME, mapOf("shared.package" to "Shared", "anime.package" to "Anime"))
        ExtensionUpdatesRegistry.update(Stack.MANGA, mapOf("shared.package" to "Shared"))

        ExtensionUpdatesRegistry.packages.value shouldBe setOf("shared.package", "anime.package")

        ExtensionUpdatesRegistry.update(Stack.MANGA, emptyMap())
        ExtensionUpdatesRegistry.packages.value shouldBe setOf("shared.package", "anime.package")
        ExtensionUpdatesRegistry.update(Stack.ANIME, emptyMap())
        ExtensionUpdatesRegistry.packages.value shouldBe emptySet()
    }

    @Test
    fun `badgeCount falls back to persisted preferences until both stacks are scanned`() {
        ExtensionUpdatesRegistry.badgeCount(
            livePackages = emptySet(),
            scanned = emptySet(),
            persistedAnimeCount = 2,
            persistedMangaCount = 1,
        ) shouldBe 3

        ExtensionUpdatesRegistry.badgeCount(
            livePackages = setOf("anime.ext"),
            scanned = setOf(Stack.ANIME),
            persistedAnimeCount = 2,
            persistedMangaCount = 1,
        ) shouldBe 2

        ExtensionUpdatesRegistry.badgeCount(
            livePackages = setOf("shared.ext"),
            scanned = setOf(Stack.ANIME, Stack.MANGA),
            persistedAnimeCount = 2,
            persistedMangaCount = 1,
        ) shouldBe 1
    }

    @Test
    fun `notification plan targets the stack with updates and updates when remaining stack changes`() {
        ExtensionUpdatesRegistry.computeNotificationPlan().shouldBeNull()

        ExtensionUpdatesRegistry.update(Stack.MANGA, mapOf("shared.pkg" to "Shared", "manga.pkg" to "Manga"))
        ExtensionUpdatesRegistry.update(Stack.ANIME, mapOf("shared.pkg" to "Shared"))
        val initial = ExtensionUpdatesRegistry.computeNotificationPlan()
        initial?.anime shouldBe false
        initial?.names?.toSet() shouldBe setOf("Shared", "Manga")

        ExtensionUpdatesRegistry.computeNotificationPlan().shouldBeNull()

        ExtensionUpdatesRegistry.update(Stack.MANGA, emptyMap())
        val shifted = ExtensionUpdatesRegistry.computeNotificationPlan()
        shifted?.anime shouldBe true
        shifted?.names shouldBe listOf("Shared")

        ExtensionUpdatesRegistry.update(Stack.ANIME, emptyMap())
        val dismissed = ExtensionUpdatesRegistry.computeNotificationPlan()
        dismissed?.names shouldBe emptyList()
    }
}
