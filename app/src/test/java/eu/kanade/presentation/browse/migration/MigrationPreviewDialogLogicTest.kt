package eu.kanade.presentation.browse.migration

import aniyomi.domain.sync.causal.BackupImportHistory
import aniyomi.domain.sync.causal.MigrationAssociation
import aniyomi.domain.sync.causal.MigrationContinuityManifest
import aniyomi.domain.sync.causal.MigrationContinuityPair
import aniyomi.domain.sync.causal.MigrationContinuityStatus
import aniyomi.domain.sync.causal.MigrationItem
import aniyomi.domain.sync.causal.MigrationLocator
import aniyomi.domain.sync.causal.MigrationPair
import aniyomi.domain.sync.causal.MigrationPlan
import aniyomi.domain.sync.causal.MigrationSnapshot
import aniyomi.domain.sync.causal.MigrationTitle
import aniyomi.domain.sync.causal.SecondaryContentIdentity
import aniyomi.domain.sync.causal.Stack
import eu.kanade.tachiyomi.ui.sync.MigrationContinuityGroup
import eu.kanade.tachiyomi.ui.sync.classifyMigrationContinuityEntry
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource

class MigrationPreviewDialogLogicTest {
    private fun item(
        editionId: Long,
        sourceId: Long,
        itemId: Long,
        number: Double,
        name: String = "Chapter $number",
        completed: Boolean = false,
        bookmark: Boolean = false,
        position: Long = 0L,
        filler: Boolean? = null,
        historyUtcMs: Long? = null,
    ) = MigrationItem(
        identity = SecondaryContentIdentity(
            editionId = editionId,
            sourceId = sourceId,
            url = "/title-$editionId",
            itemId = itemId,
            itemUrl = "/item-$itemId",
        ),
        name = name,
        number = number,
        completed = completed,
        bookmark = bookmark,
        position = position,
        filler = filler,
        historyUtcMs = historyUtcMs,
    )

    private fun snapshot(
        stack: Stack = Stack.MANGA,
        sourceItems: List<MigrationItem> = emptyList(),
        destinationItems: List<MigrationItem> = emptyList(),
        sourceCategories: Set<Long> = emptySet(),
        destinationCategories: Set<Long> = emptySet(),
        sourceAssociations: List<MigrationAssociation> = emptyList(),
        destinationAssociations: List<MigrationAssociation> = emptyList(),
        sourceViewerFlags: Long = 0L,
        destinationViewerFlags: Long = 0L,
        destinationFavorite: Boolean = false,
        previousReceipts: List<String> = emptyList(),
        legacyHistoryBlocked: Boolean = false,
    ): MigrationSnapshot {
        val source = MigrationTitle(
            identity = SecondaryContentIdentity(1L, 10L, "/title-1"),
            name = "Origin",
            favorite = true,
            dateAddedUtcMs = 1000L,
            viewerFlags = sourceViewerFlags,
            itemFlags = 0L,
            items = sourceItems,
            categories = sourceCategories,
            associations = sourceAssociations,
            fingerprint = "src",
        )
        val destination = MigrationTitle(
            identity = SecondaryContentIdentity(2L, 20L, "/title-2"),
            name = "Destination",
            favorite = destinationFavorite,
            dateAddedUtcMs = 0L,
            viewerFlags = destinationViewerFlags,
            itemFlags = 0L,
            items = destinationItems,
            categories = destinationCategories,
            associations = destinationAssociations,
            fingerprint = "dst",
        )
        return MigrationSnapshot(
            stack = stack,
            source = source,
            destination = destination,
            categoryNames = mapOf(1L to "Action", 2L to "Fantasy"),
            categoryLifetimes = emptyMap(),
            fingerprint = "snap",
            previousReceipts = previousReceipts,
            legacyHistoryBlocked = legacyHistoryBlocked,
        )
    }

    @Test
    fun `computeUnambiguousNumberMatches skips zero and ambiguous numbers and respects cap`() {
        val snap = snapshot(
            sourceItems = listOf(
                item(1, 10, 100, 0.0, "Prologue"),
                item(1, 10, 101, 1.0),
                item(1, 10, 102, 2.0),
                item(1, 10, 103, 2.0, "Chapter 2 v2"),
                item(1, 10, 104, 3.0),
            ),
            destinationItems = listOf(
                item(2, 20, 200, 0.0, "Extra"),
                item(2, 20, 201, 1.0),
                item(2, 20, 202, 2.0),
                item(2, 20, 204, 3.0),
            ),
        )

        computeUnambiguousNumberMatches(snap, emptyList()) shouldContainExactly listOf(
            MigrationPair(101, 201),
            MigrationPair(104, 204),
        )
        computeUnambiguousNumberMatches(snap, emptyList(), maxPairs = 1) shouldContainExactly listOf(
            MigrationPair(101, 201),
        )
    }

    @Test
    fun `evaluateTrackerCopyEligibility handles empty, blocked, colliding, and allowed trackers`() {
        evaluateTrackerCopyEligibility(snapshot()) { true } shouldBe TrackerCopyEligibility.NONE

        val withTrackers = snapshot(
            sourceAssociations = listOf(
                MigrationAssociation(1, 1L, "MAL", "fp1"),
                MigrationAssociation(2, 99L, "Custom", "fp2"),
            ),
        )
        evaluateTrackerCopyEligibility(withTrackers) { services -> 1L !in services } shouldBe
            TrackerCopyEligibility.BLOCKED_BY_POLICY

        val colliding = snapshot(
            sourceAssociations = listOf(MigrationAssociation(1, 99L, "Custom", "fp1")),
            destinationAssociations = listOf(MigrationAssociation(2, 99L, "Custom", "fp2")),
        )
        evaluateTrackerCopyEligibility(colliding) { true } shouldBe TrackerCopyEligibility.COLLIDES_WITH_DESTINATION

        val allowed = snapshot(
            sourceAssociations = listOf(MigrationAssociation(1, 99L, "Custom", "fp1")),
        )
        evaluateTrackerCopyEligibility(allowed) { true } shouldBe TrackerCopyEligibility.ALLOWED
    }

    @Test
    fun `buildMigrationChoices fuses history safely and ignores default category 0`() {
        val snap = snapshot(
            sourceItems = listOf(
                item(1, 10, 101, 1.0, completed = true, historyUtcMs = 5000L),
                item(1, 10, 102, 2.0, completed = false, historyUtcMs = null),
            ),
            destinationItems = listOf(
                item(2, 20, 201, 1.0),
                item(2, 20, 202, 2.0),
            ),
            sourceCategories = setOf(0L),
            legacyHistoryBlocked = false,
        )

        val pairedWithHistory = buildMigrationChoices(
            snapshot = snap,
            replace = true,
            chaptersEnabled = true,
            selectedPairs = listOf(MigrationPair(101, 201)),
            categoriesEnabled = true,
            defaultsEnabled = true,
            associationsEnabled = true,
            trackerEligibility = TrackerCopyEligibility.NONE,
        )
        pairedWithHistory.history shouldBe true
        pairedWithHistory.categories shouldBe false
        pairedWithHistory.localDefaults shouldBe false
        pairedWithHistory.associations shouldBe false

        val pairedWithoutHistory = buildMigrationChoices(
            snapshot = snap,
            replace = true,
            chaptersEnabled = true,
            selectedPairs = listOf(MigrationPair(102, 202)),
            categoriesEnabled = true,
            defaultsEnabled = true,
            associationsEnabled = false,
            trackerEligibility = TrackerCopyEligibility.NONE,
        )
        pairedWithoutHistory.history shouldBe false

        val blockedLegacyHistory = buildMigrationChoices(
            snapshot = snap.copy(legacyHistoryBlocked = true),
            replace = true,
            chaptersEnabled = true,
            selectedPairs = listOf(MigrationPair(101, 201)),
            categoriesEnabled = true,
            defaultsEnabled = true,
            associationsEnabled = false,
            trackerEligibility = TrackerCopyEligibility.NONE,
        )
        blockedLegacyHistory.history shouldBe false
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `assessMigrationReview allows 1-tap when clean and flags partial progress or destination data`(
        stack: Stack,
    ) {
        val cleanSnap = snapshot(
            stack = stack,
            sourceItems = listOf(
                item(1, 10, 101, 1.0, completed = true, historyUtcMs = 1000L),
                item(1, 10, 102, 2.0, completed = false),
            ),
            destinationItems = listOf(
                item(2, 20, 201, 1.0),
                item(2, 20, 202, 2.0),
            ),
            sourceCategories = setOf(1L),
        )
        val cleanChoices = buildMigrationChoices(
            snapshot = cleanSnap,
            replace = true,
            chaptersEnabled = true,
            selectedPairs = computeUnambiguousNumberMatches(cleanSnap, emptyList()),
            categoriesEnabled = true,
            defaultsEnabled = true,
            associationsEnabled = false,
            trackerEligibility = TrackerCopyEligibility.NONE,
        )
        val cleanPlan = MigrationPlan("p1", cleanSnap, cleanChoices, null, null)
        assessMigrationReview(cleanSnap, cleanPlan, hasUserAdjustedPairs = false, chaptersEnabled = true)
            .requiresReview shouldBe false

        val partialSnap = cleanSnap.copy(
            source = cleanSnap.source.copy(
                items = listOf(item(1, 10, 101, 1.0, completed = false, position = 42L)),
            ),
        )
        val partialChoices = cleanChoices.copy(pairs = listOf(MigrationPair(101, 201)), history = false)
        val partialPlan = MigrationPlan("p2", partialSnap, partialChoices, null, null)
        val partialAssessment = assessMigrationReview(
            partialSnap,
            partialPlan,
            hasUserAdjustedPairs = false,
            chaptersEnabled = true,
        )
        partialAssessment.requiresReview shouldBe true
        partialAssessment.partialPositionPairs shouldContainExactly listOf(MigrationPair(101, 201))

        val legacyDestinationProgressSnap = cleanSnap.copy(
            destination = cleanSnap.destination.copy(
                items = listOf(
                    item(2, 20, 201, 1.0, completed = false, bookmark = true),
                    item(2, 20, 202, 2.0),
                ),
            ),
        )
        val legacyDestPlan = MigrationPlan("p3", legacyDestinationProgressSnap, cleanChoices, null, null)
        val legacyDestAssessment = assessMigrationReview(
            legacyDestinationProgressSnap,
            legacyDestPlan,
            hasUserAdjustedPairs = false,
            chaptersEnabled = true,
        )
        legacyDestAssessment.requiresReview shouldBe true
        legacyDestAssessment.destinationConflicts.overwrittenDestinationItems shouldBe 1

        val unmatchedSnap = cleanSnap.copy(
            source = cleanSnap.source.copy(
                items = listOf(
                    item(1, 10, 101, 1.0, completed = true),
                    item(1, 10, 103, 9.5, completed = true),
                ),
            ),
        )
        val unmatchedChoices = cleanChoices.copy(pairs = listOf(MigrationPair(101, 201)), history = false)
        val unmatchedPlan = MigrationPlan("p4", unmatchedSnap, unmatchedChoices, null, null)
        assessMigrationReview(unmatchedSnap, unmatchedPlan, hasUserAdjustedPairs = false, chaptersEnabled = true)
            .requiresReview shouldBe true
        assessMigrationReview(unmatchedSnap, unmatchedPlan, hasUserAdjustedPairs = true, chaptersEnabled = true)
            .requiresReview shouldBe false

        val recoveryPlan = cleanPlan.copy(
            sourceRecoverableHistory = listOf(
                BackupImportHistory("h1", "Origin", "Chapter 1", 1000L, setOf("b1"), 10L, "/title-1", "/item-101"),
            ),
        )
        assessMigrationReview(cleanSnap, recoveryPlan, hasUserAdjustedPairs = false, chaptersEnabled = true)
            .requiresReview shouldBe true
    }

    @Test
    fun `classifyMigrationContinuityEntry prioritizes review and conflicts above active and stopped`() {
        val base = MigrationContinuityManifest(
            migrationId = "m1",
            scopeIdentity = "scope",
            source = MigrationLocator(1L, "/old"),
            destination = MigrationLocator(2L, "/new"),
            replacesSource = true,
            pairs = emptyList(),
        )
        classifyMigrationContinuityEntry(base) shouldBe MigrationContinuityGroup.ACTIVE
        classifyMigrationContinuityEntry(base.copy(replacesSource = false)) shouldBe MigrationContinuityGroup.ACTIVE
        classifyMigrationContinuityEntry(base.copy(serverRejection = "migration-conflict")) shouldBe
            MigrationContinuityGroup.NEEDS_ATTENTION
        classifyMigrationContinuityEntry(base.copy(followingPaused = true)) shouldBe
            MigrationContinuityGroup.NEEDS_ATTENTION
        classifyMigrationContinuityEntry(base.copy(serverValidated = false)) shouldBe
            MigrationContinuityGroup.NEEDS_ATTENTION
        classifyMigrationContinuityEntry(
            base.copy(
                pairs = listOf(
                    MigrationContinuityPair(
                        MigrationLocator(1L, "/old", "/c1"),
                        MigrationLocator(2L, "/new", "/c1"),
                        "sb",
                        "db",
                        status = MigrationContinuityStatus.NEEDS_POSITION_REVIEW,
                    ),
                ),
            ),
        ) shouldBe MigrationContinuityGroup.NEEDS_ATTENTION
        classifyMigrationContinuityEntry(base.copy(followingDisabled = true)) shouldBe MigrationContinuityGroup.STOPPED
        classifyMigrationContinuityEntry(base.copy(serverRetired = true)) shouldBe MigrationContinuityGroup.STOPPED
    }
}
