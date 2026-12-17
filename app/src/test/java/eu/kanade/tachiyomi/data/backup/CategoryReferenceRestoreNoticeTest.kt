package eu.kanade.tachiyomi.data.backup

import aniyomi.domain.sync.causal.Stack
import eu.kanade.domain.sync.LocalCategoryReferences.InspectionStatus
import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test

class CategoryReferenceRestoreNoticeTest {
    @Test
    fun `valid settings retain the original restore completion message`() {
        completion(mapOf(Stack.MANGA to InspectionStatus.VALID)) shouldBe "Restore complete: 0 errors"
    }

    @Test
    fun `pending local review adds the affected stack and manual route separately from restore errors`() {
        completion(mapOf(Stack.MANGA to InspectionStatus.PENDING)) shouldBe
            "Restore complete: 0 errors\nMANGA: Local review pending\nMore to local review"
    }

    @Test
    fun `unavailable local context is visible without inventing restore errors`() {
        completion(mapOf(Stack.ANIME to InspectionStatus.UNAVAILABLE)) shouldBe
            "Restore complete: 0 errors\nANIME: Local status unavailable\nMore to local review"
    }

    private fun completion(status: Map<Stack, InspectionStatus>) = BackupNotifier.restoreCompletionText(
        "Restore complete: 0 errors",
        status,
        { it.name },
        "Local review pending",
        "Local status unavailable",
        "More to local review",
    )
}
