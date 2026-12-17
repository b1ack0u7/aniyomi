package eu.kanade.tachiyomi.ui.sync

import aniyomi.domain.sync.causal.ConflictedSeasonSummary
import aniyomi.domain.sync.causal.ConflictedTitleSummary
import aniyomi.domain.sync.causal.Field
import aniyomi.domain.sync.causal.Stack
import aniyomi.domain.sync.causal.StackConflictSummary
import aniyomi.domain.sync.causal.SyncConflictSummary
import aniyomi.domain.sync.causal.SyncDiscrepancy
import aniyomi.domain.sync.causal.SyncDiscrepancySource
import aniyomi.domain.sync.causal.SyncDisplayValue
import eu.kanade.domain.sync.LibrarySyncHealth
import eu.kanade.domain.sync.LibrarySyncProgress
import eu.kanade.domain.sync.LibrarySyncState
import eu.kanade.domain.sync.LibrarySyncStatus
import eu.kanade.presentation.components.formatPositionMilliseconds
import eu.kanade.presentation.components.groupSyncDiscrepancies
import eu.kanade.presentation.more.settings.screen.data.CloudSettingsDialogUnavailability
import eu.kanade.presentation.more.settings.screen.data.batchSettingsChoices
import eu.kanade.presentation.more.settings.screen.data.confirmationDialogUnavailability
import eu.kanade.tachiyomi.data.backup.cloud.CloudSettingsConflict
import eu.kanade.tachiyomi.data.backup.cloud.CloudSettingsResolution
import eu.kanade.tachiyomi.data.backup.cloud.CloudSettingsSyncStatus
import eu.kanade.tachiyomi.data.backup.restore.ReviewedBackupChoice
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.maps.shouldContainExactly
import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.ObjectInputStream
import java.io.ObjectOutputStream

class SyncConflictsAndDiscrepancyTest {
    @Test
    fun `defaultSyncConflictTab selects first stack or settings with conflicts`() {
        val animeTitle = ConflictedTitleSummary("ed-a", 1L, "Anime A", 2, 1, false)
        val mangaTitle = ConflictedTitleSummary("ed-m", 2L, "Manga M", 1, 1, false)
        val season = ConflictedSeasonSummary("ed-s", 3L, "Season S", isCycle = true, conflictCount = 1)

        defaultSyncConflictTab(SyncConflictSummary()) shouldBe SyncConflictTab.ANIME
        defaultSyncConflictTab(
            SyncConflictSummary(
                anime = StackConflictSummary(Stack.ANIME, seasonConflicts = listOf(season), seasonConflictCount = 1),
                manga = StackConflictSummary(Stack.MANGA, contentConflicts = listOf(mangaTitle)),
            ),
        ) shouldBe SyncConflictTab.ANIME
        defaultSyncConflictTab(
            SyncConflictSummary(
                manga = StackConflictSummary(Stack.MANGA, contentConflicts = listOf(mangaTitle)),
                settingsConflictCount = 2,
            ),
        ) shouldBe SyncConflictTab.MANGA
        defaultSyncConflictTab(
            SyncConflictSummary(settingsConflictCount = 2),
        ) shouldBe SyncConflictTab.SETTINGS
        defaultSyncConflictTab(
            SyncConflictSummary(
                anime = StackConflictSummary(Stack.ANIME, contentConflicts = listOf(animeTitle)),
            ),
        ) shouldBe SyncConflictTab.ANIME
    }

    @Test
    fun `SyncConflictsScreen preserves destination identity and tab across serialization`() {
        val screen = SyncConflictsScreen(SyncConflictTab.SETTINGS)
        val bytes = ByteArrayOutputStream().also { out ->
            ObjectOutputStream(out).use { it.writeObject(screen) }
        }.toByteArray()
        val restored = ObjectInputStream(ByteArrayInputStream(bytes)).use { it.readObject() as SyncConflictsScreen }
        restored.syncDestinationId() shouldBe "sync-conflicts"
        restored.key shouldBe screen.key
    }

    @Test
    fun `groupSyncDiscrepancies groups by edition or category and formats playback timestamps`() {
        val items = listOf(
            SyncDiscrepancy(
                source = SyncDiscrepancySource.LOCAL_CURRENT,
                subjectName = "Title One",
                field = Field.COMPLETION,
                localValue = SyncDisplayValue.BooleanVal(true),
                sharedValues = listOf(SyncDisplayValue.BooleanVal(false)),
                itemName = "Ep 1",
                editionStableId = "ed-1",
                itemStableId = "it-1",
            ),
            SyncDiscrepancy(
                source = SyncDiscrepancySource.LOCAL_CURRENT,
                subjectName = "Title One",
                field = Field.POSITION,
                localValue = SyncDisplayValue.PositionVal(aniyomi.domain.sync.causal.Position.Milliseconds(195_000)),
                sharedValues = listOf(
                    SyncDisplayValue.PositionVal(aniyomi.domain.sync.causal.Position.Milliseconds(3_665_000)),
                ),
                itemName = "Ep 1",
                editionStableId = "ed-1",
                itemStableId = "it-1",
            ),
            SyncDiscrepancy(
                source = SyncDiscrepancySource.CATEGORY_ASSOCIATION,
                subjectName = "Action",
                field = null,
                localValue = SyncDisplayValue.CategoryVal("cat-1", "Action"),
                sharedValues = listOf(SyncDisplayValue.CategoryVal("cat-2", "Action")),
                categoryStableId = "cat-1",
            ),
        )

        val groups = groupSyncDiscrepancies(items)
        groups shouldHaveSize 2
        groups[0].title shouldBe "Title One"
        groups[0].items shouldHaveSize 2
        groups[1].title shouldBe "Action"
        groups[1].items shouldHaveSize 1

        formatPositionMilliseconds(195_000) shouldBe "03:15"
        formatPositionMilliseconds(3_665_000) shouldBe "1:01:05"
        formatPositionMilliseconds(120_200, showSubSecond = true) shouldBe "02:00.2"
        formatPositionMilliseconds(120_850, showSubSecond = true) shouldBe "02:00.85"
        formatPositionMilliseconds(120_000, showSubSecond = true) shouldBe "02:00.0"
        formatPositionMilliseconds(120_234, showSubSecond = true) shouldBe "02:00.234"
    }

    @Test
    fun `batchSettingsChoices fills all conflict tokens and confirmation validates completeness`() {
        val conflicts = listOf(
            CloudSettingsConflict("tok-1", "pref_theme_mode_key", "DARK", "LIGHT"),
            CloudSettingsConflict("tok-2", "library_sorting_mode", "ALPHABETICAL,ASCENDING", "LAST_READ,DESCENDING"),
        )
        val deviceChoices = batchSettingsChoices(conflicts, ReviewedBackupChoice.KEEP_DEVICE)
        deviceChoices shouldContainExactly mapOf(
            "tok-1" to ReviewedBackupChoice.KEEP_DEVICE,
            "tok-2" to ReviewedBackupChoice.KEEP_DEVICE,
        )

        val cloudChoices = batchSettingsChoices(conflicts, ReviewedBackupChoice.USE_BACKUP)
        val resolutions = conflicts.map { CloudSettingsResolution(it.token, cloudChoices.getValue(it.token)) }

        confirmationDialogUnavailability(
            available = true,
            checking = false,
            applying = false,
            failed = false,
            conflicts = conflicts,
            choices = cloudChoices,
            resolutions = resolutions,
        ) shouldBe null

        confirmationDialogUnavailability(
            available = true,
            checking = false,
            applying = false,
            failed = false,
            conflicts = conflicts,
            choices = mapOf("tok-1" to ReviewedBackupChoice.USE_BACKUP),
            resolutions = resolutions,
        ) shouldBe CloudSettingsDialogUnavailability.DATA_CHANGED
    }

    @Test
    fun `categoryConflictPreviewRemainder reports hidden conflicts only when previews are shown`() {
        categoryConflictPreviewRemainder(totalCategoryConflicts = 3, shownPreviewCount = 2) shouldBe 1
        categoryConflictPreviewRemainder(totalCategoryConflicts = 5, shownPreviewCount = 2) shouldBe 3
        categoryConflictPreviewRemainder(totalCategoryConflicts = 2, shownPreviewCount = 2) shouldBe 0
        categoryConflictPreviewRemainder(totalCategoryConflicts = 1, shownPreviewCount = 0) shouldBe 0
    }

    @Test
    fun `global incognito does not pause conflicts or block caught up state`() {
        val currentStacks = Stack.entries.associateWith { LibrarySyncStatus.CURRENT }
        val currentProgress = Stack.entries.associateWith { LibrarySyncProgress(health = LibrarySyncHealth.CURRENT) }
        val caughtUp = LibrarySyncState(stacks = currentStacks, progress = currentProgress)

        isSettingsConflictsPrivate(caughtUp) shouldBe false
        isSettingsConflictsCaughtUp(caughtUp) shouldBe true
        isStackConflictsPrivate(caughtUp, Stack.ANIME) shouldBe false
        isStackConflictsPrivate(caughtUp, Stack.MANGA) shouldBe false

        val globalPrivate = caughtUp.copy(globalIncognito = true)
        isSettingsConflictsPrivate(globalPrivate) shouldBe false
        isSettingsConflictsCaughtUp(globalPrivate) shouldBe true
        isStackConflictsPrivate(globalPrivate, Stack.ANIME) shouldBe false
        isStackConflictsPrivate(globalPrivate, Stack.MANGA) shouldBe false

        val failedSettings = caughtUp.copy(settingsSync = CloudSettingsSyncStatus(failed = true))
        isSettingsConflictsCaughtUp(failedSettings) shouldBe false
    }

    @Test
    fun `conflictedTitleCount counts conflicted titles rather than individual field conflicts`() {
        val summary = SyncConflictSummary(
            anime = StackConflictSummary(
                stack = Stack.ANIME,
                contentConflicts = listOf(
                    ConflictedTitleSummary("ed-a1", 1L, "Anime A", conflictCount = 4, 2, true),
                ),
            ),
            manga = StackConflictSummary(
                stack = Stack.MANGA,
                contentConflicts = listOf(
                    ConflictedTitleSummary("ed-m1", 2L, "Manga M1", conflictCount = 3, 2, false),
                    ConflictedTitleSummary("ed-m2", 3L, "Manga M2", conflictCount = 2, 1, true),
                ),
            ),
        )

        conflictedTitleCount(summary) shouldBe 3
    }

    @Test
    fun `equalizedStackCardMinHeightPx matches taller card and shrinks when content shrinks`() {
        equalizedStackCardMinHeightPx(emptyMap()) shouldBe null
        equalizedStackCardMinHeightPx(mapOf(Stack.ANIME to 0, Stack.MANGA to 0)) shouldBe null
        equalizedStackCardMinHeightPx(mapOf(Stack.ANIME to 420, Stack.MANGA to 510)) shouldBe 510
        equalizedStackCardMinHeightPx(mapOf(Stack.ANIME to 420, Stack.MANGA to 420)) shouldBe 420
    }
}
