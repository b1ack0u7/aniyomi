package eu.kanade.tachiyomi.data.backup

import aniyomi.domain.sync.causal.Stack
import eu.kanade.domain.sync.LocalCategoryReferences.InspectionStatus
import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource

class CategoryReferenceRestoreNoticeIsolationTest {
    private val base = "Restore saved; 0 restore errors."
    private val pending = "Local category settings need review."
    private val unavailable = "Local category settings could not be checked."
    private val route = "More > Settings > Library > Edit categories > Review local category settings"

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `pending local repair has its stack and route without inventing restore errors`(stack: Stack) {
        val result = text(base, mapOf(stack to InspectionStatus.PENDING))
        result.lineSequence().first() shouldBe base
        result.contains("${label(stack)}: $pending") shouldBe true
        result.contains(label(other(stack))) shouldBe false
        result.contains(unavailable) shouldBe false
        result.lineSequence().count { it == route } shouldBe 1
        result.contains("1 restore errors") shouldBe false
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `unavailable local inspection never becomes an all clear restore message`(stack: Stack) {
        val result = text(base, mapOf(stack to InspectionStatus.UNAVAILABLE))
        result.lineSequence().first() shouldBe base
        result.contains("${label(stack)}: $unavailable") shouldBe true
        result.contains(pending) shouldBe false
        result.contains(route) shouldBe true
    }

    @Test
    fun `each stack warning is retained independently and the manual review path is not duplicated`() {
        val result = text(
            base,
            linkedMapOf(Stack.MANGA to InspectionStatus.PENDING, Stack.ANIME to InspectionStatus.UNAVAILABLE),
        )
        result.contains("Manga: $pending") shouldBe true
        result.contains("Anime: $unavailable") shouldBe true
        result.lineSequence().count { it == route } shouldBe 1
        result.lineSequence().first() shouldBe base
    }

    @Test
    fun `a restore with no invalid local references has no fabricated review warning`() {
        text(base, emptyMap()) shouldBe base
        text(base, Stack.entries.associateWith { InspectionStatus.VALID }) shouldBe base
    }

    @Test
    fun `local repair does not relabel a genuine restore error count as an additional data failure`() {
        val errors = "Restore saved; 2 restore errors."
        val result = text(errors, mapOf(Stack.MANGA to InspectionStatus.PENDING))
        result.lineSequence().first() shouldBe errors
        result.contains("3 restore errors") shouldBe false
        result.contains(pending) shouldBe true
    }

    private fun text(base: String, statuses: Map<Stack, InspectionStatus>) = BackupNotifier.restoreCompletionText(
        base,
        statuses,
        ::label,
        pending,
        unavailable,
        route,
    )

    private fun label(stack: Stack) = if (stack == Stack.MANGA) "Manga" else "Anime"
    private fun other(stack: Stack) = if (stack == Stack.MANGA) Stack.ANIME else Stack.MANGA
}
