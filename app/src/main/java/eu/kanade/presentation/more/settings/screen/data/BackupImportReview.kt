package eu.kanade.presentation.more.settings.screen.data

import eu.kanade.tachiyomi.data.backup.restore.ReviewedBackupChoice
import eu.kanade.tachiyomi.data.backup.restore.ReviewedBackupEntry
import eu.kanade.tachiyomi.data.backup.restore.ReviewedBackupEntryId
import eu.kanade.tachiyomi.data.backup.restore.ReviewedBackupKind
import eu.kanade.tachiyomi.data.backup.restore.ReviewedBackupPlan
import eu.kanade.tachiyomi.data.backup.restore.ReviewedBackupSection
import eu.kanade.tachiyomi.data.backup.restore.reviewId

internal data class BackupImportReviewGroup(
    val section: ReviewedBackupSection,
    val kind: ReviewedBackupKind,
    val entries: List<ReviewedBackupEntry>,
) {
    val key: String get() = "$kind:$section"
}

internal fun backupImportReviewGroups(
    entries: List<ReviewedBackupEntry>,
    included: Set<ReviewedBackupSection>,
): List<BackupImportReviewGroup> = listOf(ReviewedBackupKind.CONFLICT, ReviewedBackupKind.ADDITION).flatMap { kind ->
    entries.filter { it.section in included && it.kind == kind }.groupBy { it.section }.map { (section, entries) ->
        BackupImportReviewGroup(section, kind, entries)
    }
}

internal fun backupImportGroupStarts(
    groups: List<BackupImportReviewGroup>,
    expanded: Set<String>,
): Map<String, Int> = buildMap {
    var index = 1
    groups.forEachIndexed { position, group ->
        if (position == 0 || groups[position - 1].kind != group.kind) index++
        put(group.key, index)
        index += 1 + if (group.key in expanded) group.entries.size else 0
    }
}

internal fun backupImportMissingAnimeParents(
    plan: ReviewedBackupPlan,
    choices: Map<ReviewedBackupEntryId, ReviewedBackupChoice>,
    included: Set<ReviewedBackupSection>,
): Set<ReviewedBackupEntryId> {
    if (ReviewedBackupSection.ANIME !in included) return emptySet()
    val entries = plan.entries.associateBy { it.id }
    val parents = plan.payload.backupAnime.filter { it.id != null }.groupBy { it.id }
    fun choice(id: ReviewedBackupEntryId): ReviewedBackupChoice? = choices[id]
        ?: entries[id]?.takeIf { it.kind == ReviewedBackupKind.ADDITION }?.let { ReviewedBackupChoice.USE_BACKUP }
    return plan.payload.backupAnime.mapNotNullTo(hashSetOf()) { title ->
        val id = title.reviewId()
        if (id !in entries ||
            choice(id) != ReviewedBackupChoice.USE_BACKUP ||
            title.parentId in plan.excludedAnimeParentIds
        ) {
            return@mapNotNullTo null
        }
        val parent = parents[title.parentId]?.singleOrNull() ?: return@mapNotNullTo null
        val parentId = parent.reviewId()
        id.takeIf {
            choice(parentId) == ReviewedBackupChoice.SKIP && plan.comparisons[parentId]?.device == null
        }
    }
}
