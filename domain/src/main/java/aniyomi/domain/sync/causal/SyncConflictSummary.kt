package aniyomi.domain.sync.causal

data class ConflictOperationOrigin(
    val deviceId: String,
    val origin: Origin,
)

data class ConflictedTitleSummary(
    val editionStableId: String,
    val editionLocalId: Long?,
    val titleName: String,
    val conflictCount: Int,
    val affectedItemCount: Int,
    val hasTitleLevelConflict: Boolean,
)

data class ConflictedSeasonSummary(
    val editionStableId: String,
    val editionLocalId: Long?,
    val titleName: String,
    val isCycle: Boolean,
    val conflictCount: Int,
)

data class ConflictedMembershipSummary(
    val field: FieldRef,
    val editionStableId: String,
    val editionLocalId: Long?,
    val titleName: String,
    val categoryStableId: String,
    val categoryLocalId: Long?,
    val categoryName: String,
)

data class StackConflictSummary(
    val stack: Stack,
    val contentConflicts: List<ConflictedTitleSummary> = emptyList(),
    val categoryConflictCount: Int = 0,
    val seasonConflictCount: Int = 0,
    val migrationReviewCount: Int = 0,
    val seasonConflicts: List<ConflictedSeasonSummary> = emptyList(),
    val membershipConflicts: List<ConflictedMembershipSummary> = emptyList(),
) {
    val contentConflictCount: Int get() = contentConflicts.sumOf { it.conflictCount }
    val totalConflicts: Int
        get() = contentConflictCount + categoryConflictCount + seasonConflictCount + migrationReviewCount

    companion object {
        fun empty(stack: Stack): StackConflictSummary = StackConflictSummary(stack = stack)
    }
}

data class SyncConflictSummary(
    val manga: StackConflictSummary = StackConflictSummary.empty(Stack.MANGA),
    val anime: StackConflictSummary = StackConflictSummary.empty(Stack.ANIME),
    val settingsConflictCount: Int = 0,
) {
    val totalConflicts: Int
        get() = manga.totalConflicts + anime.totalConflicts + settingsConflictCount

    val hasConflicts: Boolean
        get() = totalConflicts > 0

    fun forStack(stack: Stack): StackConflictSummary = when (stack) {
        Stack.MANGA -> manga
        Stack.ANIME -> anime
    }
}
