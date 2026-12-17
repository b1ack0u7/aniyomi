package eu.kanade.presentation.more.settings.screen.data

import eu.kanade.tachiyomi.data.backup.models.Backup
import eu.kanade.tachiyomi.data.backup.models.BackupAnime
import eu.kanade.tachiyomi.data.backup.restore.ReviewedBackupChoice
import eu.kanade.tachiyomi.data.backup.restore.ReviewedBackupComparison
import eu.kanade.tachiyomi.data.backup.restore.ReviewedBackupEntry
import eu.kanade.tachiyomi.data.backup.restore.ReviewedBackupIdentity
import eu.kanade.tachiyomi.data.backup.restore.ReviewedBackupKind
import eu.kanade.tachiyomi.data.backup.restore.ReviewedBackupPlan
import eu.kanade.tachiyomi.data.backup.restore.ReviewedBackupSection
import eu.kanade.tachiyomi.data.backup.restore.ReviewedBackupTitleFacts
import eu.kanade.tachiyomi.data.backup.restore.id
import eu.kanade.tachiyomi.data.backup.restore.reviewId
import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test

class BackupImportReviewTest {
    private val manga = ReviewedBackupSection.MANGA
    private val anime = ReviewedBackupSection.ANIME
    private val addition = ReviewedBackupEntry(manga.id("new", "1"), "New manga", ReviewedBackupKind.ADDITION)
    private val conflict = ReviewedBackupEntry(manga.id("old", "1"), "Existing manga", ReviewedBackupKind.CONFLICT)
    private val animeConflict = ReviewedBackupEntry(anime.id("old", "1"), "Existing anime", ReviewedBackupKind.CONFLICT)

    @Test
    fun `review puts decisions before additions without exposing excluded sections`() {
        val groups = backupImportReviewGroups(listOf(addition, animeConflict, conflict), setOf(manga))

        groups.map { it.entries } shouldBe listOf(listOf(conflict), listOf(addition))
        groups.map { it.key }.distinct().size shouldBe 2
    }

    @Test
    fun `pending navigation includes the kind headings and expanded rows`() {
        val groups = backupImportReviewGroups(listOf(addition, animeConflict, conflict), setOf(manga, anime))
        val expanded = setOf(groups.first().key, groups.last().key)

        backupImportGroupStarts(groups, expanded).values.toList() shouldBe listOf(2, 4, 6)
        backupImportGroupStarts(groups, emptySet()).values.toList() shouldBe listOf(2, 3, 5)
    }

    @Test
    fun `skipping a missing parent warns without accepting it or blocking an independent stack`() {
        val plan = seasonPlan()
        val parent = plan.payload.backupAnime.first().reviewId()
        val child = plan.payload.backupAnime.last().reviewId()
        val choices = mapOf(parent to ReviewedBackupChoice.SKIP)

        backupImportMissingAnimeParents(plan, choices, setOf(anime)) shouldBe setOf(child)
        backupImportMissingAnimeParents(plan, choices, setOf(manga)) shouldBe emptySet()
        choices shouldBe mapOf(parent to ReviewedBackupChoice.SKIP)
    }

    @Test
    fun `an existing or filtered parent and a skipped child do not warn`() {
        val plan = seasonPlan()
        val parent = plan.payload.backupAnime.first().reviewId()
        val child = plan.payload.backupAnime.last().reviewId()
        val choices = mapOf(parent to ReviewedBackupChoice.SKIP)

        backupImportMissingAnimeParents(seasonPlan(existingParent = true), choices, setOf(anime)) shouldBe emptySet()
        backupImportMissingAnimeParents(seasonPlan(excludedParent = true), choices, setOf(anime)) shouldBe emptySet()
        backupImportMissingAnimeParents(
            plan,
            choices + (child to ReviewedBackupChoice.SKIP),
            setOf(anime),
        ) shouldBe emptySet()
    }

    private fun seasonPlan(existingParent: Boolean = false, excludedParent: Boolean = false): ReviewedBackupPlan {
        val parent = BackupAnime(1, "parent", title = "Parent", id = 42)
        val child = BackupAnime(1, "child", title = "Child", parentId = 42)
        val entries = listOf(parent, child).map {
            ReviewedBackupEntry(it.reviewId(), it.title, ReviewedBackupKind.ADDITION)
        }
        return ReviewedBackupPlan(
            isLegacy = false,
            entries = entries,
            retainedChoices = emptyMap(),
            payload = Backup(backupAnime = listOf(parent, child)),
            observations = entries.associate { it.id to null },
            identity = ReviewedBackupIdentity("file", false, false),
            completed = emptySet(),
            providerGeneration = 0,
            privacyGeneration = 0,
            excludedAnimeParentIds = if (excludedParent) setOf(42) else emptySet(),
            comparisons = mapOf(
                parent.reviewId() to ReviewedBackupComparison(
                    device = ReviewedBackupTitleFacts.from(parent).takeIf { existingParent },
                    file = ReviewedBackupTitleFacts.from(parent),
                ),
            ),
        )
    }
}
